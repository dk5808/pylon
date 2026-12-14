// Pylon ANR collector.
//
// Goal: when the main thread stops responding, write a native stack trace for
// *every* thread of the process, from inside the process, without ptrace and
// without fork(). The trace is written to a file before the ANR dialog shows
// up, so it survives the process being killed afterwards.
//
// How the stacks are obtained:
//
//   1. the dump runs on a normal thread (the "dumper");
//   2. the dumper sends SIGRTMIN+4 to one thread at a time with tgkill();
//   3. the signal handler copies the interrupted `ucontext_t` into a slot that
//      is pre-registered for that tid, publishes it, and then sleeps in
//      futex(2) so the stack cannot move while it is being read;
//   4. the dumper rebuilds the registers from the copy and lets
//      libunwindstack walk the stack (DWARF CFI, with fp/unwind-info fallbacks);
//   5. the dumper formats the frames, wakes the parked thread and moves on.
//
// Steps 3-4 split the work on purpose: malloc is not async-signal-safe, so the
// handler must not run the unwinder. Doing the unwind from a normal thread is
// exactly what debuggerd's ThreadUnwinder does; the only difference is that
// this one also supports the main thread (tid == pid), which is the thread
// that matters for an ANR.
//
// Everything is best effort. A thread that ignores the signal, sits in an
// uninterruptible syscall or disappears between enumeration and tgkill is
// reported as such instead of failing the whole dump.

#include <jni.h>

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/futex.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/system_properties.h>
#include <sys/types.h>
#include <sys/utsname.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cxxabi.h>
#include <inttypes.h>
#include <memory>
#include <string>
#include <vector>

#include <unwindstack/Maps.h>
#include <unwindstack/Memory.h>
#include <unwindstack/Regs.h>
#include <unwindstack/RegsGetLocal.h>
#include <unwindstack/Unwinder.h>

namespace {

// Real-time signals 32.. are not used by bionic or ART; ART owns SIGQUIT and
// bionic's thread debugger uses SIGRTMIN. +4 keeps a comfortable distance from
// both, and is what xCrash/Matrix style collectors conventionally pick.
//
// SIGRTMIN is a function call on bionic, so this cannot be constexpr.
int DumpSignal() {
  static const int signal = SIGRTMIN + 4;
  return signal;
}

// Enough for any realistic leak-free app; beyond this the dump degrades to
// "threads not captured" instead of allocating without bound.
constexpr size_t kMaxSlots = 256;

constexpr size_t kMaxFrames = 64;

// How long the handler parks a thread waiting for the dumper to read its
// stack. Only reached when the dumper itself dies mid-dump.
constexpr int kParkTimeoutMs = 3000;

// How long the dumper waits for one thread to publish its ucontext. A healthy
// thread reacts in microseconds; anything slower is not going to make it.
constexpr int kThreadWaitMs = 50;

// Slot states. `0` means "free for a new capture", so the handler can claim a
// slot with a single compare-and-swap.
enum SlotState : int32_t {
  kIdle = 0,
  // The handler is copying the ucontext right now.
  kCapturing = 1,
  // The ucontext is complete and the thread is parked.
  kReady = 2,
  // The dumper is done with the slot; the handler may leave.
  kReleased = 3
};

struct CaptureSlot {
  std::atomic<int32_t> tid{0};
  std::atomic<int32_t> state{kIdle};
  ucontext_t context{};
};

// Static storage: allocated before any stall, never freed, so the handler
// never touches the allocator.
CaptureSlot g_slots[kMaxSlots];

// Set once by `install()` from the Kotlin side, which is the only place that
// knows whether the *app* is debuggable. `ro.debuggable` describes the system
// image (user/userdebug), not this APK, and would be `0` on a debuggable app.
std::atomic<bool> g_app_debuggable{false};

int64_t MonotonicMillis() {
  struct timespec now{};
  clock_gettime(CLOCK_MONOTONIC, &now);
  return static_cast<int64_t>(now.tv_sec) * 1000 + now.tv_nsec / 1000000;
}

int CurrentTid() {
  return static_cast<int>(syscall(__NR_gettid));
}

void FutexWake(std::atomic<int32_t>* address) {
  syscall(__NR_futex, reinterpret_cast<int32_t*>(address), FUTEX_WAKE, 1, nullptr, nullptr, 0);
}

// Parks the calling thread until the state changes or the timeout expires.
// futex is used instead of spinning so a stalled thread does not burn CPU for
// the whole duration of the dump.
void FutexWait(std::atomic<int32_t>* address, int32_t expected, int timeout_ms) {
  struct timespec timeout{};
  timeout.tv_sec = timeout_ms / 1000;
  timeout.tv_nsec = static_cast<long>(timeout_ms % 1000) * 1000000L;
  syscall(__NR_futex, reinterpret_cast<int32_t*>(address), FUTEX_WAIT, expected, &timeout,
          nullptr, 0);
}

CaptureSlot* FindSlot(int tid) {
  for (auto& slot : g_slots) {
    if (slot.tid.load(std::memory_order_acquire) == tid) {
      return &slot;
    }
  }
  return nullptr;
}

// Runs on the thread that is being inspected. Must not allocate, must not lock
// and must not call anything that is not async-signal-safe.
void DumpSignalHandler(int, siginfo_t*, void* raw_context) {
  int saved_errno = errno;
  CaptureSlot* slot = FindSlot(CurrentTid());
  if (slot == nullptr) {
    // No capture was requested for this thread (a late signal after the dump
    // finished, or a signal the host sent itself). Leave it alone.
    errno = saved_errno;
    return;
  }

  int32_t expected = kIdle;
  if (!slot->state.compare_exchange_strong(expected, kCapturing, std::memory_order_acq_rel,
                                           std::memory_order_relaxed)) {
    // Already captured, or the dumper already gave up on this slot.
    errno = saved_errno;
    return;
  }

  memcpy(&slot->context, raw_context, sizeof(ucontext_t));
  slot->state.store(kReady, std::memory_order_release);

  const int64_t deadline = MonotonicMillis() + kParkTimeoutMs;
  while (true) {
    int32_t state = slot->state.load(std::memory_order_acquire);
    if (state == kReleased) {
      break;
    }
    if (MonotonicMillis() >= deadline) {
      break;
    }
    FutexWait(&slot->state, state, 100);
  }

  errno = saved_errno;
}

bool InstallDumpHandler(std::string* error) {
  struct sigaction current{};
  if (sigaction(DumpSignal(), nullptr, &current) != 0) {
    *error = "sigaction(query) failed: " + std::string(strerror(errno));
    return false;
  }

  void (*handler)(int, siginfo_t*, void*) = nullptr;
  if ((current.sa_flags & SA_SIGINFO) != 0) {
    handler = current.sa_sigaction;
  }
  if (handler == DumpSignalHandler) {
    return true;
  }
  if (handler != nullptr || (!(current.sa_flags & SA_SIGINFO) && current.sa_handler != SIG_DFL)) {
    // Something else already owns this signal. Hijacking it would break the
    // host, so the collector disables itself and says why.
    *error = "SIGRTMIN+4 is already handled by another component";
    return false;
  }

  struct sigaction action{};
  action.sa_sigaction = DumpSignalHandler;
  // No `SA_ONSTACK`: an alternate stack is per-thread and we cannot install one
  // on Java threads. The handler only copies a ucontext_t and waits on a futex,
  // so it does not need a large stack of its own.
  action.sa_flags = SA_SIGINFO | SA_RESTART;
  sigemptyset(&action.sa_mask);
  if (sigaction(DumpSignal(), &action, nullptr) != 0) {
    *error = "sigaction(install) failed: " + std::string(strerror(errno));
    return false;
  }
  return true;
}

CaptureSlot* ClaimSlot(int tid) {
  for (auto& slot : g_slots) {
    int32_t expected = 0;
    if (slot.tid.load(std::memory_order_relaxed) != 0) {
      continue;
    }
    slot.state.store(kIdle, std::memory_order_relaxed);
    if (slot.tid.compare_exchange_strong(expected, tid, std::memory_order_release,
                                        std::memory_order_relaxed)) {
      return &slot;
    }
  }
  return nullptr;
}

// Wakes a parked thread and returns the slot to the pool. Ordering matters:
// the tid is cleared last, so a late signal cannot find the slot while it is
// still marked released.
void ReleaseSlot(CaptureSlot* slot) {
  slot->state.store(kReleased, std::memory_order_release);
  FutexWake(&slot->state);
  slot->tid.store(0, std::memory_order_release);
}

std::string ReadFileTrimmed(const std::string& path, size_t capacity = 512) {
  int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
  if (fd < 0) {
    return std::string();
  }
  std::string value(capacity, '\0');
  ssize_t count = read(fd, value.data(), value.size());
  close(fd);
  if (count <= 0) {
    return std::string();
  }
  value.resize(static_cast<size_t>(count));
  while (!value.empty() && (value.back() == '\n' || value.back() == '\r' || value.back() == ' ')) {
    value.pop_back();
  }
  return value;
}

struct ThreadStat {
  char state = '?';
  long cpu_millis = 0;
  long nice = 0;
  long priority = 0;
};

// /proc/<pid>/task/<tid>/stat. The comm field can contain spaces and parens,
// so parsing starts after the last ')' - field 3 (state) is then the first
// token, and field N is token N-3.
ThreadStat ReadThreadStat(int tid) {
  ThreadStat stat;
  char path[64];
  snprintf(path, sizeof(path), "/proc/self/task/%d/stat", tid);
  std::string raw = ReadFileTrimmed(path);
  size_t close = raw.rfind(')');
  if (close == std::string::npos || close + 2 >= raw.size()) {
    return stat;
  }

  char* cursor = raw.data() + close + 2;
  char* save = nullptr;
  int index = 0;
  long ticks_per_second = sysconf(_SC_CLK_TCK);
  if (ticks_per_second <= 0) {
    ticks_per_second = 100;
  }
  long utime = 0;
  long stime = 0;
  for (char* token = strtok_r(cursor, " ", &save); token != nullptr;
       token = strtok_r(nullptr, " ", &save), ++index) {
    switch (index) {
      case 0:
        stat.state = token[0];
        break;
      case 11:
        utime = strtol(token, nullptr, 10);
        break;
      case 12:
        stime = strtol(token, nullptr, 10);
        break;
      case 15:
        stat.priority = strtol(token, nullptr, 10);
        break;
      case 16:
        stat.nice = strtol(token, nullptr, 10);
        break;
      default:
        break;
    }
  }
  stat.cpu_millis = (utime + stime) * 1000 / ticks_per_second;
  return stat;
}

std::vector<int> ListThreads() {
  std::vector<int> tids;
  DIR* dir = opendir("/proc/self/task");
  if (dir == nullptr) {
    return tids;
  }
  while (dirent* entry = readdir(dir)) {
    if (entry->d_name[0] == '.') {
      continue;
    }
    long tid = strtol(entry->d_name, nullptr, 10);
    if (tid > 0) {
      tids.push_back(static_cast<int>(tid));
    }
  }
  closedir(dir);

  // The main thread is what an ANR is about, so it is dumped first even if the
  // budget runs out afterwards.
  const int pid = static_cast<int>(getpid());
  std::sort(tids.begin(), tids.end(), [pid](int left, int right) {
    if (left == pid) return true;
    if (right == pid) return false;
    return left < right;
  });
  return tids;
}

std::string FormatTimestamp() {
  struct timespec now{};
  clock_gettime(CLOCK_REALTIME, &now);
  struct tm local{};
  localtime_r(&now.tv_sec, &local);
  char buffer[64];
  size_t written = strftime(buffer, sizeof(buffer), "%Y-%m-%d %H:%M:%S", &local);
  snprintf(buffer + written, sizeof(buffer) - written, ".%03ld",
           static_cast<long>(now.tv_nsec / 1000000));
  return std::string(buffer);
}

std::string FormatAbi() {
#if defined(__aarch64__)
  return "arm64-v8a";
#elif defined(__arm__)
  return "armeabi-v7a";
#elif defined(__x86_64__)
  return "x86_64";
#elif defined(__i386__)
  return "x86";
#else
  return "unknown";
#endif
}

std::string Property(const char* name) {
  char value[PROP_VALUE_MAX] = {0};
  int length = __system_property_get(name, value);
  if (length <= 0) {
    return std::string();
  }
  return std::string(value, static_cast<size_t>(length));
}

void WriteHeader(FILE* out, const std::string& trigger, const std::string& cmdline) {
  struct utsname uts{};
  uname(&uts);

  fprintf(out, "----- pylon anr -----\n");
  fprintf(out, "time: %s\n", FormatTimestamp().c_str());
  if (!trigger.empty()) {
    fprintf(out, "trigger: %s\n", trigger.c_str());
  }
  fprintf(out, "pid: %d  ppid: %d  uid: %d\n", static_cast<int>(getpid()),
          static_cast<int>(getppid()), static_cast<int>(getuid()));
  fprintf(out, "cmdline: %s\n", cmdline.c_str());
  fprintf(out, "abi: %s  sdk: %s  release: %s  type: %s  debuggable: %d\n", FormatAbi().c_str(),
          Property("ro.build.version.sdk").c_str(), Property("ro.build.version.release").c_str(),
          Property("ro.build.type").c_str(), g_app_debuggable.load() ? 1 : 0);
  fprintf(out, "kernel: %s %s %s\n", uts.sysname, uts.release, uts.machine);
  fprintf(out, "abi list: %s\n", Property("ro.product.cpu.abilist").c_str());

  std::string loadavg = ReadFileTrimmed("/proc/loadavg");
  if (!loadavg.empty()) {
    fprintf(out, "loadavg: %s\n", loadavg.c_str());
  }

  // Threads/VmRSS make it obvious whether the process was thrashing or just
  // waiting on a lock.
  std::string status = ReadFileTrimmed("/proc/self/status", 8192);
  if (!status.empty()) {
    const char* keys[] = {"Threads:", "VmSize:", "VmRSS:", "VmPeak:"};
    fprintf(out, "status:");
    for (const char* key : keys) {
      size_t at = status.find(std::string("\n") + key);
      if (at != std::string::npos) {
        size_t begin = at + 1;
        size_t end = status.find('\n', begin);
        fprintf(out, " %s", status.substr(begin, end - begin).c_str());
      }
    }
    fprintf(out, "\n");
  }
}

// Everything the header needs about one thread, read before it is signalled:
// after the signal the thread is parked in futex, so /proc would report "S"
// and hide whether it was spinning or sleeping at capture time.
struct ThreadInfo {
  int tid = 0;
  std::string name;
  ThreadStat stat;
  std::string wchan;
  std::string syscall;
  std::string status;
  std::string sched;
};

std::string ReadTaskFile(int tid, const char* file, size_t capacity) {
  char path[64];
  snprintf(path, sizeof(path), "/proc/self/task/%d/%s", tid, file);
  return ReadFileTrimmed(path, capacity);
}

// Extracts a `key : value` pair from a /proc text file.
bool FindProcField(const std::string& raw, const char* key, std::string* value) {
  const std::string needle(key);
  size_t line_start = 0;
  while (line_start < raw.size()) {
    size_t line_end = raw.find('\n', line_start);
    if (line_end == std::string::npos) {
      line_end = raw.size();
    }
    std::string line = raw.substr(line_start, line_end - line_start);
    size_t colon = line.find(':');
    if (colon != std::string::npos) {
      size_t key_begin = line.find_first_not_of(" \t");
      if (key_begin != std::string::npos && key_begin < colon) {
        size_t key_end = colon;
        while (key_end > key_begin && (line[key_end - 1] == ' ' || line[key_end - 1] == '\t')) {
          --key_end;
        }
        if (line.compare(key_begin, key_end - key_begin, needle) == 0) {
          size_t value_begin = line.find_first_not_of(" \t", colon + 1);
          if (value_begin == std::string::npos) {
            value->clear();
          } else {
            *value = line.substr(value_begin);
          }
          return true;
        }
      }
    }
    line_start = line_end + 1;
  }
  return false;
}

// `/proc/self/task/<tid>/status` context switch counters.
std::string FormatContextSwitches(const std::string& raw) {
  if (raw.empty()) {
    return std::string();
  }
  std::string out;
  auto append = [&](const char* key, const char* label) {
    std::string value;
    if (!FindProcField(raw, key, &value) || value.empty()) {
      return;
    }
    if (!out.empty()) {
      out += ' ';
    }
    out += label;
    out += '=';
    out += value;
  };
  append("voluntary_ctxt_switches", "voluntary");
  append("nonvoluntary_ctxt_switches", "nonvoluntary");
  return out;
}

// Selected scheduler counters from `/proc/self/task/<tid>/sched`. Shows
// whether a thread was running, waiting to run or sleeping before the signal.
std::string FormatSched(const std::string& raw) {
  if (raw.empty()) {
    return std::string();
  }
  struct Field {
    const char* key;
    const char* label;
  };
  static const Field kFields[] = {
      {"se.exec_start", "exec_start"},
      {"se.sum_exec_runtime", "runtime"},
      {"se.statistics.wait_sum", "wait_sum"},
      {"se.statistics.wait_count", "wait_count"},
      {"se.statistics.iowait_sum", "iowait_sum"},
      {"nr_switches", "switches"},
      {"nr_voluntary_switches", "voluntary_switches"},
      {"nr_involuntary_switches", "involuntary_switches"},
  };
  std::string out;
  for (const Field& field : kFields) {
    std::string value;
    if (!FindProcField(raw, field.key, &value) || value.empty()) {
      continue;
    }
    if (!out.empty()) {
      out += ' ';
    }
    out += field.label;
    out += '=';
    out += value;
  }
  return out;
}

ThreadInfo ReadThreadInfo(int tid, const char* fallback_name) {
  ThreadInfo info;
  info.tid = tid;

  info.name = ReadTaskFile(tid, "comm", 512);
  if (info.name.empty() && fallback_name != nullptr) {
    info.name = fallback_name;
  }
  if (info.name.empty()) {
    info.name = "?";
  }

  info.stat = ReadThreadStat(tid);

  info.wchan = ReadTaskFile(tid, "wchan", 512);
  if (info.wchan == "0") {
    info.wchan.clear();
  }

  info.syscall = ReadTaskFile(tid, "syscall", 256);
  info.status = FormatContextSwitches(ReadTaskFile(tid, "status", 2048));
  info.sched = FormatSched(ReadTaskFile(tid, "sched", 4096));
  return info;
}

// One thread section: header with scheduler facts, then the frames in the same
// shape debuggerd prints them.
void WriteThreadHeader(FILE* out, const ThreadInfo& info) {
  const bool is_main = info.tid == static_cast<int>(getpid());
  const char* label = is_main ? "main" : info.name.c_str();
  fprintf(out, "\n----- thread %d (%s) state=%c cpu=%ld.%03lds nice=%ld prio=%ld", info.tid, label,
          info.stat.state, info.stat.cpu_millis / 1000, info.stat.cpu_millis % 1000, info.stat.nice,
          info.stat.priority);
  if (!info.wchan.empty()) {
    fprintf(out, " wchan=%s", info.wchan.c_str());
  }
  fprintf(out, " -----\n");
  if (!info.syscall.empty()) {
    fprintf(out, "  syscall: %s\n", info.syscall.c_str());
  }
  if (!info.status.empty()) {
    fprintf(out, "  ctxt: %s\n", info.status.c_str());
  }
  if (!info.sched.empty()) {
    fprintf(out, "  sched: %s\n", info.sched.c_str());
  }
}

// debuggerd's format, without the `!soname` and `(offset ...)` decorations
// that libunwindstack adds for libraries mapped from an APK: in an ANR trace
// they are noise on every frame of every system library.
std::string FormatFrame(const unwindstack::FrameData& frame) {
  char pc[32];
  snprintf(pc, sizeof(pc), "%016" PRIx64, frame.rel_pc);

  std::string line = "  #";
  if (frame.num < 10) {
    line += '0';
  }
  line += std::to_string(frame.num);
  line += " pc ";
  line += pc;

  if (frame.map_start == frame.map_end) {
    line += "  <unknown>";
  } else if (!frame.map_name.empty()) {
    line += "  ";
    line += static_cast<const std::string&>(frame.map_name);
  } else {
    char anonymous[32];
    snprintf(anonymous, sizeof(anonymous), "<anonymous:%" PRIx64 ">", frame.map_start);
    line += "  ";
    line += anonymous;
  }

  if (!frame.function_name.empty()) {
    line += " (";
    int status = 0;
    char* demangled =
        abi::__cxa_demangle(frame.function_name.c_str(), nullptr, nullptr, &status);
    if (demangled != nullptr) {
      line += demangled;
      free(demangled);
    } else {
      line += static_cast<const std::string&>(frame.function_name);
    }
    if (frame.function_offset != 0) {
      line += '+';
      line += std::to_string(frame.function_offset);
    }
    line += ')';
  }
  return line;
}

void WriteFrames(FILE* out, unwindstack::Unwinder& unwinder) {
  auto& frames = unwinder.frames();
  if (frames.empty()) {
    fprintf(out, "  <no frames> (%s)\n", unwinder.LastErrorCodeString());
    return;
  }
  for (auto& frame : frames) {
    fprintf(out, "%s\n", FormatFrame(frame).c_str());
  }
}

// Dumps a thread that was parked by the signal handler.
bool DumpParkedThread(FILE* out, unwindstack::LocalUpdatableMaps* maps,
                      std::shared_ptr<unwindstack::Memory>& memory, const ThreadInfo& info,
                      int wait_ms) {
  const int tid = info.tid;
  CaptureSlot* slot = ClaimSlot(tid);
  if (slot == nullptr) {
    fprintf(out, "\n----- thread %d (%s) -----\n  <skipped: slot table full>\n", tid,
            info.name.c_str());
    return false;
  }

  const int64_t deadline = MonotonicMillis() + wait_ms;
  if (syscall(__NR_tgkill, getpid(), tid, DumpSignal()) != 0) {
    fprintf(out, "\n----- thread %d (%s) -----\n  <skipped: %s>\n", tid, info.name.c_str(),
            errno == ESRCH ? "thread exited" : strerror(errno));
    ReleaseSlot(slot);
    return false;
  }

  while (slot->state.load(std::memory_order_acquire) != kReady) {
    if (MonotonicMillis() >= deadline) {
      // The thread is not taking the signal: blocked mask, uninterruptible
      // sleep or a stopped process. The kernel state read before the signal is
      // still the most useful thing to report.
      ReleaseSlot(slot);
      fprintf(out, "\n----- thread %d (%s) -----\n  <no ucontext: state=%c, signal not taken>\n",
              tid, info.name.c_str(), info.stat.state);
      return false;
    }
    FutexWait(&slot->state, kCapturing, 1);
  }

  WriteThreadHeader(out, info);

  std::unique_ptr<unwindstack::Regs> regs(unwindstack::Regs::CreateFromUcontext(
      unwindstack::Regs::CurrentArch(), &slot->context));
  if (regs == nullptr) {
    fprintf(out, "  <no registers for this architecture>\n");
  } else {
    unwindstack::Unwinder unwinder(kMaxFrames, maps, regs.get(), memory);
    unwinder.SetEmbeddedSoname(false);
    unwinder.Unwind();
    WriteFrames(out, unwinder);
  }

  ReleaseSlot(slot);
  return true;
}

void DumpSelfThread(FILE* out, unwindstack::LocalUpdatableMaps* maps,
                    std::shared_ptr<unwindstack::Memory>& memory) {
  ThreadInfo info = ReadThreadInfo(CurrentTid(), "pylon-dump");
  std::unique_ptr<unwindstack::Regs> regs(unwindstack::Regs::CreateFromLocal());
  if (regs == nullptr) {
    return;
  }
  unwindstack::RegsGetLocal(regs.get());
  WriteThreadHeader(out, info);
  unwindstack::Unwinder unwinder(kMaxFrames, maps, regs.get(), memory);
  unwinder.SetEmbeddedSoname(false);
  unwinder.Unwind();
  WriteFrames(out, unwinder);
}

std::string DumpAllThreads(const std::string& path, const std::string& trigger, int budget_ms) {
  const int64_t started = MonotonicMillis();
  FILE* out = fopen(path.c_str(), "we");
  if (out == nullptr) {
    return "open(" + path + ") failed: " + strerror(errno);
  }

  std::string cmdline = ReadFileTrimmed("/proc/self/cmdline");
  std::replace(cmdline.begin(), cmdline.end(), '\0', ' ');
  WriteHeader(out, trigger, cmdline);

  std::string error;
  if (!InstallDumpHandler(&error)) {
    fprintf(out, "\n<no stacks: %s>\n", error.c_str());
    fclose(out);
    return "unavailable: " + error;
  }

  // One maps snapshot and one memory reader for the whole dump: ELF headers
  // and symbols are then parsed once per library, not once per thread.
  unwindstack::LocalUpdatableMaps maps;
  if (!maps.Parse()) {
    fprintf(out, "\n<no stacks: /proc/self/maps not readable>\n");
    fclose(out);
    return "unavailable: maps";
  }
  std::shared_ptr<unwindstack::Memory> memory =
      unwindstack::Memory::CreateProcessMemoryThreadCached(getpid());

  const std::vector<int> tids = ListThreads();
  const int self_tid = CurrentTid();
  int captured = 0;
  int failed = 0;

  fprintf(out, "threads: %zu\n", tids.size());
  for (int tid : tids) {
    if (tid == self_tid) {
      // The dumper cannot park itself with a signal; it is dumped at the end.
      continue;
    }
    if (MonotonicMillis() - started >= budget_ms) {
      fprintf(out, "\n----- thread %d -----\n  <skipped: dump budget exceeded>\n", tid);
      ++failed;
      continue;
    }
    ThreadInfo info = ReadThreadInfo(tid, nullptr);
    if (DumpParkedThread(out, &maps, memory, info, kThreadWaitMs)) {
      ++captured;
    } else {
      ++failed;
    }
  }

  DumpSelfThread(out, &maps, memory);

  const int64_t elapsed = MonotonicMillis() - started;
  fprintf(out, "\n----- end: captured=%d failed=%d elapsed=%lldms -----\n", captured, failed,
          static_cast<long long>(elapsed));
  fclose(out);

  char summary[128];
  snprintf(summary, sizeof(summary), "ok threads=%zu captured=%d failed=%d elapsed=%lldms",
           tids.size(), captured, failed, static_cast<long long>(elapsed));
  return std::string(summary);
}

std::string ToString(JNIEnv* env, jstring value) {
  if (value == nullptr) {
    return std::string();
  }
  const char* chars = env->GetStringUTFChars(value, nullptr);
  if (chars == nullptr) {
    return std::string();
  }
  std::string result(chars);
  env->ReleaseStringUTFChars(value, chars);
  return result;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_dk_pylon_tracking_anr_PylonAnrNative_nativeInstall(JNIEnv* env, jclass,
                                                            jboolean debuggable) {
  g_app_debuggable.store(debuggable == JNI_TRUE, std::memory_order_relaxed);
  std::string error;
  if (!InstallDumpHandler(&error)) {
    return env->NewStringUTF(error.c_str());
  }
  return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_dk_pylon_tracking_anr_PylonAnrNative_nativeDump(JNIEnv* env, jclass, jstring path,
                                                         jstring trigger,
                                                         jint budget_millis) {
  const std::string file_path = ToString(env, path);
  if (file_path.empty()) {
    return env->NewStringUTF("unavailable: empty path");
  }
  const std::string description = ToString(env, trigger);
  int budget = budget_millis > 0 ? budget_millis : 1500;

  std::string result;
  try {
    result = DumpAllThreads(file_path, description, budget);
  } catch (const std::exception& exception) {
    result = std::string("failed: ") + exception.what();
  } catch (...) {
    result = "failed: unknown native exception";
  }
  return env->NewStringUTF(result.c_str());
}

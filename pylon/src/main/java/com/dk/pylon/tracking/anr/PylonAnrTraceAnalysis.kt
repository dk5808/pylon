package com.dk.pylon.tracking.anr

/**
 * Coarse classification of why the main thread is blocked, derived from the
 * native and Java stacks captured with the trace.
 *
 * The classifier is deliberately conservative: it only names a cause when a
 * well-known runtime or libc frame is present, and otherwise returns
 * [UNKNOWN]. Wrongly blaming a lock is worse than saying nothing.
 */
internal enum class PylonAnrBlocker(val wire: String) {
    BINDER("binder"),
    JAVA_LOCK("java_lock"),
    NATIVE_LOCK("native_lock"),
    IO("io"),
    GC("gc"),
    SLEEP("sleep"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(raw: String?): PylonAnrBlocker? =
            entries.firstOrNull { it.wire == raw }
    }
}

/**
 * Parses the text trace written by the native dumper plus the appended Java
 * stack section.
 *
 * Pure Kotlin: the parser is unit tested against fixture traces without a
 * device, and the monitor calls it on the dumper thread right after the dump.
 */
internal object PylonAnrTraceAnalysis {

    data class MainThread(
        val blocker: PylonAnrBlocker = PylonAnrBlocker.UNKNOWN,
        val state: String? = null,
        val wchan: String? = null,
        val cpuMillis: Long? = null
    )

    private const val JAVA_SECTION_START = "----- java stacks -----"
    private const val JAVA_SECTION_END = "----- end java stacks -----"
    private const val THREAD_HEADER = "----- thread "

    private val stateRegex = Regex("""\bstate=(\S)""")
    private val wchanRegex = Regex("""\bwchan=(\S+)""")
    private val cpuRegex = Regex("""\bcpu=(\d+)\.(\d+)s""")

    fun analyze(traceText: String): MainThread {
        val nativeMainFrames = ArrayList<String>()
        val javaMainFrames = ArrayList<String>()
        var state: String? = null
        var wchan: String? = null
        var cpuMillis: Long? = null

        var inNativeMain = false
        var inJavaSection = false
        var inJavaMain = false

        traceText.lineSequence().forEach { line ->
            when {
                line == JAVA_SECTION_START -> {
                    inNativeMain = false
                    inJavaSection = true
                    inJavaMain = false
                }

                line == JAVA_SECTION_END -> {
                    inJavaSection = false
                    inJavaMain = false
                }

                inJavaSection -> {
                    if (line.startsWith("\"main\"")) {
                        inJavaMain = true
                    } else if (line.startsWith("\"")) {
                        inJavaMain = false
                    } else if (inJavaMain) {
                        val trimmed = line.trimStart()
                        if (trimmed.startsWith("at ")) {
                            javaMainFrames.add(trimmed.removePrefix("at ").trim())
                        }
                    }
                }

                line.startsWith(THREAD_HEADER) -> {
                    inNativeMain = line.contains(" (main) ")
                    if (inNativeMain) {
                        state = stateRegex.find(line)?.groupValues?.getOrNull(1)
                        wchan = wchanRegex.find(line)?.groupValues?.getOrNull(1)
                        cpuMillis = parseCpuMillis(line)
                    }
                }

                line.startsWith("----- ") -> {
                    inNativeMain = false
                }

                inNativeMain -> {
                    val trimmed = line.trimStart()
                    if (trimmed.startsWith("#")) nativeMainFrames.add(trimmed)
                }
            }
        }

        return MainThread(
            blocker = classify(nativeMainFrames, javaMainFrames),
            state = state,
            wchan = wchan,
            cpuMillis = cpuMillis
        )
    }

    fun classify(nativeFrames: List<String>, javaFrames: List<String>): PylonAnrBlocker {
        val native = nativeFrames.joinToString("\n")
        val java = javaFrames.joinToString("\n")

        fun nativeHas(vararg needles: String): Boolean =
            needles.any { native.contains(it) }

        fun nativeFunction(vararg names: String): Boolean =
            nativeFrames.any { line ->
                names.any { name -> line.contains("($name+") || line.contains("($name)") }
            }

        fun javaHas(vararg needles: String): Boolean =
            needles.any { java.contains(it) }

        return when {
            nativeHas(
                "IPCThreadState::talkWithDriver",
                "IPCThreadState::transact",
                "BpBinder::transact",
                "ProcessState::self"
            ) -> PylonAnrBlocker.BINDER

            nativeHas("art::gc::", "HeapTaskDaemon") -> PylonAnrBlocker.GC

            javaHas("java.lang.Thread.sleep") ||
                nativeHas("art::Thread::Sleep", "nanosleep", "clock_nanosleep") ->
                PylonAnrBlocker.SLEEP

            nativeHas(
                "art::Monitor::Lock",
                "art::Monitor::Wait",
                "art::Monitor::TryLock"
            ) || javaHas("java.lang.Object.wait") ->
                PylonAnrBlocker.JAVA_LOCK

            nativeFunction(
                "pthread_mutex_lock",
                "pthread_mutex_timedlock",
                "pthread_mutex_trylock",
                "pthread_cond_wait",
                "pthread_cond_timedwait",
                "pthread_rwlock_rdlock",
                "pthread_rwlock_wrlock",
                "pthread_join",
                "__futex_wait_ex"
            ) -> PylonAnrBlocker.NATIVE_LOCK

            nativeFunction(
                "read",
                "__read_chk",
                "write",
                "__write_chk",
                "open",
                "__openat",
                "openat",
                "fsync",
                "fdatasync",
                "pread64",
                "pwrite64",
                "readv",
                "writev",
                "sendto",
                "recvfrom"
            ) -> PylonAnrBlocker.IO

            else -> PylonAnrBlocker.UNKNOWN
        }
    }

    private fun parseCpuMillis(header: String): Long? {
        val match = cpuRegex.find(header) ?: return null
        val seconds = match.groupValues[1].toLongOrNull() ?: return null
        val fraction = match.groupValues[2].take(3).padEnd(3, '0').toLongOrNull() ?: 0L
        return seconds * 1000L + fraction
    }
}

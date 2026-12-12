# libunwindstack (vendored)

This directory is a copy of AOSP's `system/unwinding` (libunwindstack), consumed
through the NDK packaging at https://github.com/backtrace-labs/libunwindstack-ndk,
commit `68ef486f75edfc0bdf50552acd96e4dea91634f0` (2021-08-05).

License: Apache License 2.0, see `LICENSE` in this directory.

## What was removed

Tools, tests, `Android.bp`, `cmake/`, `OWNERS`, `.clang-format` and
`AndroidVersions.md` are not needed by the collector and were dropped.

## What is actually compiled

`pylon/src/main/cpp/CMakeLists.txt` picks a subset:

- the DWARF unwinder (`Dwarf*.cpp`, `Elf*.cpp`, `Unwinder.cpp`, `Maps.cpp`,
  `Memory.cpp`, `Regs*.cpp`, `Symbols.cpp`);
- `JitDebug.cpp` and `DexFiles.cpp` (the latter compiles to a stub because
  `DEXFILE_SUPPORT` is off, so managed frames are not resolved to Java
  methods);
- the `android-base` helpers the unwinder uses (`file`, `stringprintf`,
  `strings`).

`ThreadUnwinder.cpp` / `ThreadEntry.cpp` are intentionally not compiled: Pylon
has its own ucontext capture because the upstream thread unwinder refuses
`tid == pid`, i.e. exactly the main thread an ANR is about.

## Local changes

No changes were made to the vendored sources themselves. Keep it that way: it
makes future re-syncs a straight copy and keeps the diff auditable.

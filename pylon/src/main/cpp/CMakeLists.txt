# Builds the Pylon ANR collector.
#
# `third_party/libunwindstack` is a vendored copy of AOSP's libunwindstack
# (Apache-2.0), taken from https://github.com/backtrace-labs/libunwindstack-ndk
# which repackages the AOSP sources for the NDK. The collector uses it exactly
# like debuggerd does: rebuild the registers from a ucontext_t and walk the
# stack with DWARF CFI.
#
# Only the parts needed for an in-process, signal-context unwind are compiled.
# ART's dex symbolization is compiled out (`CreateDexFiles` returns null), so
# managed frames show up as `libart.so` frames instead of Java methods.

cmake_minimum_required(VERSION 3.18)
project(pylon-anr C CXX ASM)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(UNWINDSTACK_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/libunwindstack)

add_library(unwindstack STATIC
    ${UNWINDSTACK_DIR}/ArmExidx.cpp
    ${UNWINDSTACK_DIR}/DexFiles.cpp
    ${UNWINDSTACK_DIR}/DwarfCfa.cpp
    ${UNWINDSTACK_DIR}/DwarfEhFrameWithHdr.cpp
    ${UNWINDSTACK_DIR}/DwarfMemory.cpp
    ${UNWINDSTACK_DIR}/DwarfOp.cpp
    ${UNWINDSTACK_DIR}/DwarfSection.cpp
    ${UNWINDSTACK_DIR}/Elf.cpp
    ${UNWINDSTACK_DIR}/ElfInterface.cpp
    ${UNWINDSTACK_DIR}/ElfInterfaceArm.cpp
    ${UNWINDSTACK_DIR}/Global.cpp
    ${UNWINDSTACK_DIR}/JitDebug.cpp
    ${UNWINDSTACK_DIR}/LocalUnwinder.cpp
    ${UNWINDSTACK_DIR}/Log.cpp
    ${UNWINDSTACK_DIR}/MapInfo.cpp
    ${UNWINDSTACK_DIR}/Maps.cpp
    ${UNWINDSTACK_DIR}/Memory.cpp
    ${UNWINDSTACK_DIR}/MemoryMte.cpp
    ${UNWINDSTACK_DIR}/Regs.cpp
    ${UNWINDSTACK_DIR}/RegsArm.cpp
    ${UNWINDSTACK_DIR}/RegsArm64.cpp
    ${UNWINDSTACK_DIR}/RegsMips.cpp
    ${UNWINDSTACK_DIR}/RegsMips64.cpp
    ${UNWINDSTACK_DIR}/RegsX86.cpp
    ${UNWINDSTACK_DIR}/RegsX86_64.cpp
    ${UNWINDSTACK_DIR}/Symbols.cpp
    ${UNWINDSTACK_DIR}/Unwinder.cpp
    ${UNWINDSTACK_DIR}/android-base/file.cpp
    ${UNWINDSTACK_DIR}/android-base/stringprintf.cpp
    ${UNWINDSTACK_DIR}/android-base/strings.cpp
)

# The x86 register capture is assembly; the ARM/AArch64 one is inline.
if(ANDROID_ABI STREQUAL "x86_64")
    target_sources(unwindstack PRIVATE ${UNWINDSTACK_DIR}/AsmGetRegsX86_64.S)
elseif(ANDROID_ABI STREQUAL "x86")
    target_sources(unwindstack PRIVATE ${UNWINDSTACK_DIR}/AsmGetRegsX86.S)
endif()

target_include_directories(unwindstack PUBLIC
    ${UNWINDSTACK_DIR}
    ${UNWINDSTACK_DIR}/include
)

# Vendored code: keep its warnings out of the build log.
target_compile_options(unwindstack PRIVATE -w)
target_link_libraries(unwindstack PUBLIC log)

add_library(pylon-anr SHARED anr/pylon_anr.cpp)
target_link_libraries(pylon-anr PRIVATE unwindstack log)
target_compile_options(pylon-anr PRIVATE -Wall -Wextra -Wno-unused-parameter)

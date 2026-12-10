package com.dk.pylon

/**
 * Stable short codes for anomaly archives and their dedicated log files.
 *
 * A code is used both as the archive folder prefix (`<code>_<time>/`) and as
 * the log file name (`<code>.log`), so adding a new anomaly type does not
 * require inventing a second naming scheme.
 */
internal enum class PylonAnomaly(
    val code: String,
    val tag: String
) {
    /** Java/Kotlin uncaught exception. */
    JAVA_EXCEPTION("je", "JavaException"),

    /** Native crash (SIGSEGV/SIGABRT and similar). */
    NATIVE_EXCEPTION("ne", "NativeException"),

    /** Application Not Responding. */
    ANR("anr", "ANR"),

    /** Memory leak report. */
    MEMORY_LEAK("ml", "MemoryLeak"),

    /** Main-thread stall / user-perceived jank. */
    JANK("jank", "Jank")
}

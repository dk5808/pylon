package com.dk.pylon.tracking.anr

import java.io.File

/**
 * JNI bridge to the native ANR collector (`libpylon-anr.so`).
 *
 * The native side owns the signal used to park threads and the unwinder; this
 * object only hides the `UnsatisfiedLinkError` that appears when the library
 * is not packaged for the current ABI. Everything is best effort: a build
 * without the native library keeps working with Java-level evidence only.
 */
internal object PylonAnrNative {

    /**
     * Time budget for one dump. The system shows the ANR dialog around 5s, so
     * the trace has to be on disk well before that; a normal dump finished in
     * tens of milliseconds in practice.
     */
    const val DUMP_BUDGET_MILLIS: Int = 1_500

    private val loaded: Boolean = runCatching {
        System.loadLibrary("pylon-anr")
    }.isSuccess

    /** True when the shared library is present for this ABI. */
    val available: Boolean get() = loaded

    /**
     * Installs the signal handler that lets the dumper park and read threads.
     *
     * [debuggable] is recorded in the trace header; `ro.debuggable` describes
     * the system image and would be `0` even for a debuggable app on a user
     * build.
     *
     * @return `null` on success, otherwise the reason the native layer is off.
     */
    fun install(debuggable: Boolean): String? {
        if (!loaded) return "libpylon-anr.so not packaged for this ABI"
        return runCatching { nativeInstall(debuggable) }
            .getOrElse { describe(it) }
    }

    /**
     * Writes an all-thread native trace to [file] and returns a one line
     * status. The native side creates the file before doing any work, so a
     * failed dump still leaves an explanation on disk.
     */
    fun dump(file: File, trigger: String, budgetMillis: Int = DUMP_BUDGET_MILLIS): String {
        if (!loaded) return "unavailable: libpylon-anr.so not loaded"
        return runCatching { nativeDump(file.absolutePath, trigger, budgetMillis) }
            .getOrElse { describe(it) }
    }

    private fun describe(throwable: Throwable): String =
        "error ${throwable.message ?: throwable.javaClass.simpleName}"

    @JvmStatic
    private external fun nativeInstall(debuggable: Boolean): String?

    @JvmStatic
    private external fun nativeDump(path: String, trigger: String, budgetMillis: Int): String
}

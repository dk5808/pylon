package com.dk.pylon.log

import com.dk.pylon.PylonAnomaly

/**
 * Captures uncaught Java exceptions and archives the current logs into a
 * dedicated `pylon_log/je_<time>/` folder.
 *
 * The handler is installed automatically from [PylonLogInitializer], so the
 * host does not need to call anything. The previously installed handler is
 * always invoked afterwards, which keeps platform crash reporting and other
 * SDKs (for example Crashlytics) working.
 *
 * Only uncaught exceptions from Java/Kotlin threads are covered. ANR, native
 * crashes and `System.exit` are outside this handler.
 */
internal object PylonUncaughtExceptionHandler : Thread.UncaughtExceptionHandler {

    private val anomaly = PylonAnomaly.JAVA_EXCEPTION

    @Volatile
    private var previous: Thread.UncaughtExceptionHandler? = null

    @Synchronized
    fun install() {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current === this) return
        previous = current
        Thread.setDefaultUncaughtExceptionHandler(this)
    }

    @Suppress("DEPRECATION")
    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        try {
            // The exception entry and all buffered events go into the same
            // archive folder because flush() drains pending lines first.
            PylonLog.e(
                anomaly.tag,
                "Uncaught exception | thread=${thread.name} | id=${thread.id}",
                throwable,
                fileName = anomaly.code
            )
            PylonLog.flush(
                anomaly.code,
                PylonDeviceInfo.attachment(anomaly, "uncaught_exception")
            )
        } catch (_: Throwable) {
            // Never let crash logging hide the original exception.
        } finally {
            previous?.uncaughtException(thread, throwable)
        }
    }

    internal fun resetForTest() {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current === this) {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        previous = null
    }
}

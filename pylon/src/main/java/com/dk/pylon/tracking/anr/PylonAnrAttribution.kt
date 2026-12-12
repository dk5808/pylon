package com.dk.pylon.tracking.anr

/**
 * The message the main thread is stuck in, reconstructed from
 * `Looper.setMessageLogging`.
 *
 * The printer prints one line before dispatch and one after it. A line that
 * starts with [PylonAnrMessageParser.DISPATCH_PREFIX] and never gets its
 * matching finish line is exactly the message the stall is stuck in, which is
 * far more useful than a list of the last messages.
 */
internal data class PylonAnrPending(
    val message: String,
    val handler: String?,
    val callback: String?,
    val what: String?,
    val sinceUptimeMillis: Long,
    val elapsedMillis: Long
)

/**
 * Parses the lines produced by `Looper.setMessageLogging`.
 *
 * `MessageQueue.dumpMessage` writes:
 *
 * ```text
 * >>>>> Dispatching to Handler (android.app.ActivityThread$H) {7509078} null: 159
 * <<<<< Finished to Handler (android.app.ActivityThread$H) {7509078} null
 * ```
 *
 * The format is a platform detail, so everything here is best effort: the raw
 * line is kept as well, and unknown shapes still yield a pending entry without
 * handler/what.
 */
internal object PylonAnrMessageParser {

    const val DISPATCH_PREFIX: String = ">>>>> Dispatching to "
    const val FINISH_PREFIX: String = "<<<<< Finished to "

    data class Dispatch(
        val handler: String,
        val callback: String?,
        val what: String?
    )

    fun isDispatch(line: String): Boolean = line.startsWith(DISPATCH_PREFIX)

    fun isFinished(line: String): Boolean = line.startsWith(FINISH_PREFIX)

    fun parseDispatch(line: String): Dispatch? {
        if (!isDispatch(line)) return null

        val rest = line.substring(DISPATCH_PREFIX.length)
        val brace = rest.indexOf(" {")
        val rawHandler = if (brace >= 0) rest.substring(0, brace) else rest.substringBefore(' ')
        val handler = cleanHandler(rawHandler)

        // Everything after the handler's `{hash}` is `<callback or null>: <what>`.
        val tailStart = if (brace >= 0) rest.indexOf("} ", brace).let { if (it < 0) -1 else it + 2 } else -1
        val tail = if (tailStart >= 0) rest.substring(tailStart).trim() else ""
        if (tail.isEmpty()) return Dispatch(handler, null, null)

        val separator = tail.lastIndexOf(": ")
        if (separator < 0) return Dispatch(handler, null, tail)
        val callback = tail.substring(0, separator).trim().takeIf { it.isNotEmpty() && it != "null" }
        val what = tail.substring(separator + 2).trim().takeIf { it.isNotEmpty() }
        return Dispatch(handler, callback, what)
    }

    /**
     * Guesses which system timer the blocked message belongs to. This is only
     * attribution: an input ANR can be raised while the main thread is stuck in
     * any message, so [PylonAnrType.UNKNOWN] stays the answer whenever the
     * handler does not identify a component dispatch.
     */
    fun inferType(dispatch: Dispatch?): PylonAnrType {
        if (dispatch == null) return PylonAnrType.UNKNOWN
        val handler = dispatch.handler
        return when {
            handler.contains("Broadcast", ignoreCase = true) -> PylonAnrType.BROADCAST
            handler.contains("ViewRootImpl", ignoreCase = true) ||
                handler.contains("Choreographer", ignoreCase = true) ||
                handler.contains("InputEvent", ignoreCase = true) -> PylonAnrType.INPUT

            handler.contains("Service", ignoreCase = true) -> PylonAnrType.SERVICE
            handler.contains("provider", ignoreCase = true) -> PylonAnrType.PROVIDER
            // ActivityThread.H multiplexes receivers and services through `what`.
            // The constants move between releases, so only the long-standing
            // ones are mapped and everything else stays unknown.
            handler.endsWith("ActivityThread\$H") -> when (dispatch.what) {
                "113" -> PylonAnrType.BROADCAST
                "114", "115", "121", "122" -> PylonAnrType.SERVICE
                else -> PylonAnrType.UNKNOWN
            }

            else -> PylonAnrType.UNKNOWN
        }
    }

    /** `Handler (android.app.ActivityThread$H)` -> `android.app.ActivityThread$H`. */
    private fun cleanHandler(raw: String): String {
        val open = raw.indexOf('(')
        val close = raw.lastIndexOf(')')
        return if (open >= 0 && close > open) raw.substring(open + 1, close).trim() else raw.trim()
    }

    /**
     * Fallback attribution for stalls that are invisible to `Looper` message
     * logging, most notably input events: on modern Android they are delivered
     * from the looper's file-descriptor callback inside `MessageQueue.next()`,
     * not as a `Message`, so no `>>>>>` line is ever printed for them.
     *
     * The system's own ANR message then names the timer that expired, which is
     * the only attribution available in process.
     */
    fun inferTypeFromSystemDetail(detail: String?): PylonAnrType? {
        if (detail.isNullOrBlank()) return null
        return when {
            detail.contains("Input dispatching", ignoreCase = true) -> PylonAnrType.INPUT
            detail.contains("Broadcast of", ignoreCase = true) -> PylonAnrType.BROADCAST
            detail.contains("executing service", ignoreCase = true) -> PylonAnrType.SERVICE
            detail.contains("ContentProvider", ignoreCase = true) -> PylonAnrType.PROVIDER
            else -> null
        }
    }

    /** Text after the handler, with the class name and hash of a real handler. */
    fun handlerClassName(line: String): String? = parseDispatch(line)?.handler
}

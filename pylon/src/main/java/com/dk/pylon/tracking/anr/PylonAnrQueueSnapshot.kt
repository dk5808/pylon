package com.dk.pylon.tracking.anr

import android.os.Looper
import android.os.Message
import android.os.MessageQueue
import android.util.Printer
import java.lang.reflect.Field

/**
 * Best-effort snapshot of the main thread's message queue.
 *
 * A stall trace says where the main thread is; the queue says what is waiting
 * behind it.
 *
 * The primary path goes through the public `Looper.dump(Printer, String)`,
 * which formats the queue without touching hidden fields. Reflection on
 * `MessageQueue.mMessages` / `Message.next` is kept as a fallback because the
 * textual dump format is a platform detail and hidden API filtering varies
 * between builds.
 *
 * The snapshot is taken from the watchdog thread while the main thread is
 * blocked, so there is no writer racing with the walk; the chain is still
 * capped in case a message links back into the list.
 */
internal object PylonAnrQueueSnapshot {

    /** How many queued messages are written into the record. */
    const val MAX_MESSAGES: Int = 12

    /** Hard cap on the walk, so a corrupted chain cannot hang the dump. */
    private const val MAX_SCAN: Int = 64

    /** Keep one queue entry bounded even when Message.toString is verbose. */
    private const val MAX_LINE_CHARS: Int = 240

    data class Snapshot(val size: Int, val messages: List<String>)

    private val headField: Field? by lazy {
        runCatching {
            MessageQueue::class.java.getDeclaredField("mMessages").apply { isAccessible = true }
        }.getOrNull()
    }

    private val nextField: Field? by lazy {
        runCatching {
            Message::class.java.getDeclaredField("next").apply { isAccessible = true }
        }.getOrNull()
    }

    fun capture(): Snapshot? = captureViaDump() ?: captureViaReflection()

    private fun captureViaDump(): Snapshot? {
        val lines = ArrayList<String>()
        val error = runCatching {
            Looper.getMainLooper().dump(
                Printer { line -> if (line != null) lines.add(line) },
                ""
            )
        }.exceptionOrNull()
        if (error != null || lines.isEmpty()) return null

        val messages = lines.asSequence()
            .map { it.trim().replace('\n', ' ').replace('\r', ' ') }
            .map { line ->
                if (line.length <= MAX_LINE_CHARS) line else line.take(MAX_LINE_CHARS) + "..."
            }
            .filter(::isDumpedMessage)
            .take(MAX_SCAN)
            .toList()
        if (messages.isEmpty()) return null
        return Snapshot(messages.size, messages.take(MAX_MESSAGES))
    }

    /** Matches `MessageQueue.dump`'s `Message 0: { when=... }` lines. */
    private fun isDumpedMessage(line: String): Boolean {
        if (!line.startsWith("Message ")) return false
        val rest = line.substring("Message ".length)
        val colon = rest.indexOf(':')
        if (colon <= 0) return false
        for (index in 0 until colon) {
            if (!rest[index].isDigit()) return false
        }
        return true
    }

    private fun captureViaReflection(): Snapshot? {
        val head = headField ?: return null
        val next = nextField ?: return null

        val queue: MessageQueue = runCatching { Looper.getMainLooper().queue }.getOrNull()
            ?: return null
        val message = runCatching { head.get(queue) as? Message }.getOrNull() ?: return null

        val lines = ArrayList<String>(MAX_MESSAGES)
        var current: Message? = message
        var scanned = 0
        while (current != null && scanned < MAX_SCAN) {
            val node = current
            if (lines.size < MAX_MESSAGES) lines.add(describe(node))
            scanned++
            current = runCatching { next.get(node) as? Message }.getOrNull()
        }
        return Snapshot(scanned, lines)
    }

    private fun describe(message: Message): String = buildString {
        append("what=").append(message.what)
        append(" when=").append(message.`when`)
        message.obj?.let { append(" obj=").append(it.javaClass.name) }
    }
}

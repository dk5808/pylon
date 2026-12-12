package com.dk.pylon.tracking.anr

import android.os.Looper
import android.os.Message
import android.os.MessageQueue
import java.lang.reflect.Field

/**
 * Best-effort snapshot of the main thread's message queue.
 *
 * A stall trace says where the main thread is; the queue says what is waiting
 * behind it. Both `MessageQueue.mMessages` and `Message.next` are hidden
 * fields, so on builds where hidden API access is blocked the snapshot simply
 * comes back `null` and the record keeps its other evidence.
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

    fun capture(): Snapshot? {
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
        append(" what=").append(message.`when`)
        message.obj?.let { append(" obj=").append(it.javaClass.name) }
    }
}

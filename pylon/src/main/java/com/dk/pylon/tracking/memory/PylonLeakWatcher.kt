package com.dk.pylon.tracking.memory

import android.os.SystemClock
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/**
 * Weak-reference watcher for destroyed components.
 *
 * The map and every entry only hold weak references, so watching cannot keep
 * an Activity, Fragment or View alive. Calls happen on the main thread and only
 * enqueue a small entry; all cleanup and reporting run on the monitor thread.
 */
internal object PylonLeakWatcher {

    private const val MAX_WATCHED = 256

    class Entry(
        referent: Any,
        val key: String,
        val type: String,
        val className: String,
        val hostActivity: String?,
        val destroyedAtWallMillis: Long,
        val watchedAtUptimeMillis: Long,
        queue: ReferenceQueue<Any>
    ) : WeakReference<Any>(referent, queue)

    private val lock = Any()
    private val queue = ReferenceQueue<Any>()
    private val watched = LinkedHashMap<String, Entry>()
    private var nextId = 1L

    internal fun nowUptimeMillis(): Long =
        runCatching { SystemClock.uptimeMillis() }
            .getOrElse { System.nanoTime() / 1_000_000L }

    fun watch(
        target: Any,
        type: String,
        className: String,
        hostActivity: String?
    ): String? = runCatching {
        val nowUptime = nowUptimeMillis()
        val nowWall = System.currentTimeMillis()
        synchronized(lock) {
            val id = nextId
            nextId = if (id == Long.MAX_VALUE) 1L else id + 1L
            val key = "ml-$id"
            val entry = Entry(
                referent = target,
                key = key,
                type = type,
                className = className,
                hostActivity = hostActivity,
                destroyedAtWallMillis = nowWall,
                watchedAtUptimeMillis = nowUptime,
                queue = queue
            )
            while (watched.size >= MAX_WATCHED) {
                val oldest = watched.keys.firstOrNull() ?: break
                watched.remove(oldest)
            }
            watched[key] = entry
            key
        }
    }.getOrNull()

    /**
     * Removes cleared references and returns entries that have reached the
     * watch delay. Returned entries stay in the map until the monitor calls
     * [remove], so a cooldown can defer reporting without losing the object.
     */
    fun dueEntries(nowUptimeMillis: Long, delayMillis: Long): List<Entry> {
        val due = ArrayList<Entry>()
        synchronized(lock) {
            while (true) {
                val ref = queue.poll() ?: break
                if (ref is Entry && watched[ref.key] === ref) {
                    watched.remove(ref.key)
                }
            }
            val iterator = watched.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                val referent = entry.get()
                if (referent == null) {
                    iterator.remove()
                    continue
                }
                if (nowUptimeMillis - entry.watchedAtUptimeMillis >= delayMillis) {
                    due.add(entry)
                }
            }
        }
        return due
    }

    fun remove(entry: Entry) {
        synchronized(lock) {
            if (watched[entry.key] === entry) {
                watched.remove(entry.key)
            }
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            watched.clear()
            while (queue.poll() != null) {
                // drain
            }
        }
    }

    internal fun sizeForTest(): Int = synchronized(lock) { watched.size }
}

package com.dk.pylon.tracking.memory

import android.app.Activity
import android.content.Context
import android.view.View
import androidx.fragment.app.Fragment
import com.dk.pylon.PylonAnomaly
import com.dk.pylon.PylonConfig
import com.dk.pylon.log.PylonDeviceInfo
import com.dk.pylon.log.PylonLog
import java.util.HashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Lightweight destroyed-component leak monitor (`ml`).
 *
 * It never forces a GC, dumps the heap or blocks the main thread. Destroyed
 * Activities, Fragments and Fragment views are watched through weak references;
 * a daemon `pylon-memory` thread checks them after a delay, asks
 * [PylonLeakEdgeStore] for candidate reference edges (collected by AOP), writes
 * `ml.log` and archives with the one-shot `info.log` snapshot.
 */
internal object PylonMemoryLeakMonitor {

    private val anomaly = PylonAnomaly.MEMORY_LEAK
    private const val SCAN_INTERVAL_MILLIS = 1_000L

    private val lock = Any()

    @Volatile
    private var installed = false

    private var scheduler: ScheduledExecutorService? = null

    @Volatile
    private var lastArchiveAtUptimeMillis = Long.MIN_VALUE

    private val lastClassReportAt = HashMap<String, Long>()

    fun install(context: Context) {
        if (installed) return
        synchronized(lock) {
            if (installed) return
            installed = true
            val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "pylon-memory").apply { isDaemon = true }
            }
            scheduler = executor
            executor.scheduleWithFixedDelay(
                { runCatching { scan() } },
                SCAN_INTERVAL_MILLIS,
                SCAN_INTERVAL_MILLIS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    fun onActivityDestroyed(activity: Activity) {
        if (!PylonConfig.memoryLeakEnabled) return
        runCatching {
            PylonLeakWatcher.watch(
                target = activity,
                type = "activity",
                className = activity.javaClass.name,
                hostActivity = null
            )
        }
    }

    fun onFragmentDestroyed(fragment: Fragment) {
        if (!PylonConfig.memoryLeakEnabled) return
        runCatching {
            PylonLeakWatcher.watch(
                target = fragment,
                type = "fragment",
                className = fragment.javaClass.name,
                hostActivity = fragment.activity?.javaClass?.name
            )
        }
    }

    fun onFragmentViewDestroyed(fragment: Fragment, view: View) {
        if (!PylonConfig.memoryLeakEnabled) return
        runCatching {
            PylonLeakWatcher.watch(
                target = view,
                type = "fragment_view",
                className = view.javaClass.name,
                hostActivity = fragment.activity?.javaClass?.name ?: fragment.javaClass.name
            )
        }
    }

    private fun scan() {
        if (!PylonConfig.memoryLeakEnabled) return
        val nowUptime = PylonLeakWatcher.nowUptimeMillis()
        val delayMillis = PylonConfig.memoryLeakWatchDelayMillis
        val due = PylonLeakWatcher.dueEntries(nowUptime, delayMillis)
        if (due.isEmpty()) return

        val nowWall = System.currentTimeMillis()
        for (entry in due) {
            val target = entry.get() ?: continue
            if (!shouldReport(entry.className, nowUptime)) continue
            report(entry, target, nowWall, nowUptime)
        }
    }

    private fun shouldReport(className: String, nowUptime: Long): Boolean {
        val cooldownMillis = PylonConfig.memoryLeakCooldownMillis
        if (lastArchiveAtUptimeMillis != Long.MIN_VALUE &&
            nowUptime - lastArchiveAtUptimeMillis < cooldownMillis
        ) {
            return false
        }
        val lastClass = synchronized(lock) { lastClassReportAt[className] }
        if (lastClass != null && nowUptime - lastClass < cooldownMillis) {
            return false
        }
        return true
    }

    private fun report(
        entry: PylonLeakWatcher.Entry,
        target: Any,
        checkedAtWallMillis: Long,
        nowUptime: Long
    ) {
        val suspects = runCatching { PylonLeakEdgeStore.findSuspects(target) }
            .getOrDefault(emptyList())
        val retainedMillis = (nowUptime - entry.watchedAtUptimeMillis).coerceAtLeast(0L)
        val record = PylonLeakRecord.toJson(
            entry = entry,
            checkedAtWallMillis = checkedAtWallMillis,
            retainedMillis = retainedMillis,
            foregroundActivity = PylonDeviceInfo.foregroundActivityName(),
            pageStack = PylonDeviceInfo.pageStackSnapshot(),
            lastClick = PylonDeviceInfo.lastClickLabel(),
            suspects = suspects
        )
        synchronized(lock) {
            lastArchiveAtUptimeMillis = nowUptime
            lastClassReportAt[entry.className] = nowUptime
            if (lastClassReportAt.size > 64) {
                val cutoff = nowUptime - maxOf(PylonConfig.memoryLeakCooldownMillis, 60_000L)
                val iterator = lastClassReportAt.entries.iterator()
                while (iterator.hasNext()) {
                    if (iterator.next().value < cutoff) iterator.remove()
                }
            }
        }
        PylonLeakWatcher.remove(entry)
        runCatching {
            PylonLog.w(anomaly.tag, record, fileName = anomaly.code)
            PylonLog.flushAsync(
                anomaly.code,
                PylonDeviceInfo.attachment(anomaly, "destroyed_retained")
            )
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            scheduler?.shutdownNow()
            scheduler = null
            installed = false
            lastArchiveAtUptimeMillis = Long.MIN_VALUE
            lastClassReportAt.clear()
        }
        PylonLeakWatcher.resetForTest()
        PylonLeakEdgeStore.clearForTest()
    }
}

package com.dk.pylon.tracking.anr

import android.app.ActivityManager
import android.os.Process
import java.io.File

/**
 * In-process confirmation that the system itself considers this process
 * unresponsive (`confirmed_a`).
 *
 * Three independent probes, cheapest first:
 *
 * 1. `ActivityManager.getProcessesInErrorState()` — public since API 24 and the
 *    only probe that carries the system's own ANR message and stack trace.
 *    It is a binder call, so it only runs after the suspect threshold.
 * 2. `ActivityManager.getRunningAppProcesses()` — the `notResponding` flag is a
 *    hidden field, readable on some builds and blocked on others.
 * 3. `/proc` — the system collects a trace from the process before raising the
 *    dialog, which shows up as CPU time spent by the `Signal Catcher` thread
 *    between the beginning of the stall and now. This needs no permissions and
 *    survives builds that block hidden APIs.
 *
 * None of them can be called from a *different* process, and none is a
 * guarantee: when all three are unavailable the stall stays `suspected` and the
 * next launch still reconciles it through [PylonAnrExitInfo].
 */
internal object PylonAnrSystemState {

    data class Evidence(
        val source: String,
        val shortMsg: String? = null,
        val longMsg: String? = null,
        val tag: String? = null,
        val stackTrace: String? = null
    )

    /** Signal Catcher CPU time that a real trace dump leaves behind. */
    private const val SIGNAL_CATCHER_MIN_CPU_MILLIS: Long = 20L

    /** The system trace is written to its own file, but must stay bounded. */
    private const val MAX_STACKTRACE_CHARS: Int = 512 * 1024

    @Volatile
    private var notRespondingFieldBlocked = false

    /**
     * ART creates the Signal Catcher once per process, so its tid is stable.
     * Caching avoids listing `/proc/self/task` and reading every `comm` on each
     * confirmation probe.
     */
    @Volatile
    private var cachedSignalCatcherTid: Int? = null

    fun probe(manager: ActivityManager?, signalCatcherBaselineMillis: Long?): Evidence? {
        if (manager != null) {
            errorState(manager)?.let { return it }
            runningApp(manager)?.let { return it }
        }
        return signalCatcher(signalCatcherBaselineMillis)
    }

    /**
     * CPU time of the `Signal Catcher` thread, in milliseconds, or `null` when
     * the thread or `/proc` is not readable. Sampled once when the stall starts
     * and compared on later ticks.
     */
    fun signalCatcherCpuMillis(): Long? {
        val tid = signalCatcherTid() ?: return null
        val stat = runCatching { File("/proc/self/task/$tid/stat").readText() }.getOrNull()
        if (stat == null) {
            // The cached tid disappeared (or /proc is unreadable); rescan next time.
            cachedSignalCatcherTid = null
            return null
        }
        return parseCpuMillis(stat)
    }

    /**
     * CPU time the whole process has consumed so far, in milliseconds, from
     * `/proc/self/stat`. Comparing this with a baseline tells whether a stall
     * was a busy loop/GC (CPU advancing) or a wait (CPU flat).
     */
    fun processCpuMillis(): Long? {
        val stat = runCatching { File("/proc/self/stat").readText() }.getOrNull() ?: return null
        return parseCpuMillis(stat)
    }

    /**
     * utime/stime out of a `/proc/.../stat` line. The comm field can contain
     * spaces and parens, so parsing starts after the last `)`.
     */
    private fun parseCpuMillis(stat: String): Long? {
        val close = stat.lastIndexOf(')')
        if (close < 0 || close + 2 >= stat.length) return null
        val fields = stat.substring(close + 2).trim().split(' ')
        // state ppid pgrp session tty_nr tpgid flags minflt cminflt majflt
        // cmajflt utime stime ...
        if (fields.size < 13) return null
        val utime = fields[11].toLongOrNull() ?: return null
        val stime = fields[12].toLongOrNull() ?: return null
        return ticksToMillis(utime + stime)
    }

    private fun errorState(manager: ActivityManager): Evidence? {
        // Own-process error state only; anything else in the list is ignored.
        val states = runCatching { manager.processesInErrorState }.getOrNull() ?: return null
        val pid = Process.myPid()
        states.forEach { state ->
            if (state.pid == pid &&
                state.condition == ActivityManager.ProcessErrorStateInfo.NOT_RESPONDING
            ) {
                return Evidence(
                    source = "processes_in_error_state",
                    shortMsg = state.shortMsg,
                    longMsg = state.longMsg,
                    tag = state.tag,
                    stackTrace = state.stackTrace?.take(MAX_STACKTRACE_CHARS)
                )
            }
        }
        return null
    }

    private fun runningApp(manager: ActivityManager): Evidence? {
        if (notRespondingFieldBlocked) return null

        val processes = runCatching { manager.runningAppProcesses }.getOrNull() ?: return null
        val pid = Process.myPid()
        val info = processes.firstOrNull { it.pid == pid } ?: return null

        val notResponding = try {
            val field = ActivityManager.RunningAppProcessInfo::class.java
                .getDeclaredField("notResponding")
                .apply { isAccessible = true }
            field.getBoolean(info)
        } catch (_: Throwable) {
            // Hidden API filtering or a platform where the field is gone: do
            // not retry on every tick.
            notRespondingFieldBlocked = true
            return null
        }
        return if (notResponding) Evidence("running_app_process_info") else null
    }

    private fun signalCatcher(baselineMillis: Long?): Evidence? {
        if (baselineMillis == null) return null
        val current = signalCatcherCpuMillis() ?: return null
        return if (current - baselineMillis >= SIGNAL_CATCHER_MIN_CPU_MILLIS) {
            Evidence("signal_catcher_cpu")
        } else {
            null
        }
    }

    private fun signalCatcherTid(): Int? {
        cachedSignalCatcherTid?.let { return it }
        val tasks = File("/proc/self/task").list() ?: return null
        tasks.forEach { tid ->
            val comm = runCatching { File("/proc/self/task/$tid/comm").readText().trim() }
                .getOrNull()
            if (comm == "Signal Catcher") {
                val parsed = tid.toIntOrNull() ?: return@forEach
                cachedSignalCatcherTid = parsed
                return parsed
            }
        }
        return null
    }

    private val ticksPerSecond: Long = runCatching {
        android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK)
    }.getOrDefault(100L).coerceAtLeast(1L)

    private fun ticksToMillis(ticks: Long): Long = ticks * 1000L / ticksPerSecond
}

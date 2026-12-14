package com.dk.pylon.tracking.anr

import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Java stack snapshot taken while the main thread is blocked.
 *
 * The native unwinder only sees native frames (and JIT frames often stop it
 * early), and input ANRs never produce a `>>>>>` printer line, so without this
 * the record cannot name the Java method that is stuck.
 *
 * [Thread.getAllStackTraces] relies on VM safepoints. A thread stuck in a long
 * JNI call that never returns to a safepoint could keep the capture waiting
 * indefinitely, so the capture runs on a throwaway daemon thread with a
 * timeout. The dumper never waits longer than [CAPTURE_TIMEOUT_MILLIS] and a
 * previous stuck capture prevents a second one from piling up.
 */
internal object PylonAnrJavaStack {

    private const val MAX_THREADS = 64
    private const val MAX_FRAMES_PER_THREAD = 64
    private const val MAX_CHARS = 192 * 1024

    const val CAPTURE_TIMEOUT_MILLIS: Long = 300L

    private val inFlight = AtomicBoolean(false)

    /**
     * @return the formatted `----- java stacks -----` section, or `null` when
     *   the VM did not answer in time or the capture failed.
     */
    fun capture(timeoutMillis: Long = CAPTURE_TIMEOUT_MILLIS): String? {
        if (!inFlight.compareAndSet(false, true)) return null

        val result = AtomicReference<String?>()
        val done = CountDownLatch(1)
        val worker = Thread({
            try {
                result.set(format(Thread.getAllStackTraces()))
            } catch (_: Throwable) {
                result.set(null)
            } finally {
                inFlight.set(false)
                done.countDown()
            }
        }, "pylon-anr-java-stack").apply {
            isDaemon = true
        }
        worker.start()

        return try {
            if (!done.await(timeoutMillis, TimeUnit.MILLISECONDS)) null else result.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    private fun format(stacks: Map<Thread, Array<StackTraceElement>>): String? {
        if (stacks.isEmpty()) return null

        val mainThread = runCatching { Looper.getMainLooper()?.thread }.getOrNull()
        val ordered = stacks.entries.sortedWith(
            compareBy({ it.key !== mainThread }, { it.key.name })
        )

        val builder = StringBuilder(4096)
        builder.append("----- java stacks -----\n")

        var threads = 0
        var aborted = false
        for ((thread, frames) in ordered) {
            // Our own watchdog/dumper/capture threads are already in the native
            // section and only add noise here.
            if (thread.name.startsWith("pylon-")) continue
            if (threads >= MAX_THREADS) {
                builder.append("... ").append(ordered.size - threads).append(" more threads omitted\n")
                break
            }

            val label = if (thread === mainThread) "main" else sanitize(thread.name)
            builder.append('"').append(label).append("\" state=")
                .append(thread.state.name).append('\n')

            var count = 0
            for (frame in frames) {
                if (count >= MAX_FRAMES_PER_THREAD) {
                    builder.append("  ... more frames omitted\n")
                    break
                }
                val line = "  at $frame\n"
                if (builder.length + line.length > MAX_CHARS) {
                    builder.append("... truncated\n")
                    aborted = true
                    break
                }
                builder.append(line)
                count++
            }
            if (aborted) break
            threads++
        }
        builder.append("----- end java stacks -----\n")
        return builder.toString()
    }

    private fun sanitize(name: String): String =
        name.replace('\n', ' ').replace('\r', ' ').replace('"', '\'')
}

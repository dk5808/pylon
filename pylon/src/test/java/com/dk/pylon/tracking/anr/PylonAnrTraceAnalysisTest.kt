package com.dk.pylon.tracking.anr

import org.junit.Assert.assertEquals
import org.junit.Test

class PylonAnrTraceAnalysisTest {

    private fun trace(mainFrames: List<String>, javaFrames: List<String> = emptyList()): String {
        val text = StringBuilder()
        text.append("----- pylon anr -----\n")
        text.append("threads: 3\n")
        text.append(
            "----- thread 100 (main) state=S cpu=1.030s nice=-10 prio=10 " +
                "wchan=futex_wait -----\n"
        )
        text.append("  syscall: 202 0x0 0x0 0x0 0x0 0x0 0x0\n")
        mainFrames.forEach { text.append("  #00 pc 0000000000000000  /lib.so ($it+1)\n") }
        text.append("----- thread 101 (worker) state=R cpu=0.100s nice=0 prio=0 -----\n")
        text.append("  #00 pc 0000000000000000  /lib.so (IPCThreadState::talkWithDriver+1)\n")
        if (javaFrames.isNotEmpty()) {
            text.append("----- java stacks -----\n")
            text.append("\"main\" state=WAITING\n")
            javaFrames.forEach { text.append("  at $it\n") }
            text.append("\"worker\" state=RUNNABLE\n")
            text.append("  at com.foo.Worker.run(Worker.kt:1)\n")
            text.append("----- end java stacks -----\n")
        }
        return text.toString()
    }

    @Test
    fun readsTheMainThreadHeader() {
        val result = PylonAnrTraceAnalysis.analyze(trace(listOf("epoll_wait")))

        assertEquals("S", result.state)
        assertEquals("futex_wait", result.wchan)
        assertEquals(1_030L, result.cpuMillis)
    }

    @Test
    fun classifiesBinderBeforeOtherFrames() {
        val result = PylonAnrTraceAnalysis.analyze(
            trace(listOf("futex_wait", "IPCThreadState::talkWithDriver"))
        )
        assertEquals(PylonAnrBlocker.BINDER, result.blocker)
    }

    @Test
    fun classifiesJavaMonitorLock() {
        val result = PylonAnrTraceAnalysis.analyze(
            trace(
                listOf("art::Monitor::Lock"),
                javaFrames = listOf("com.dk.demo.MainActivity.blocked(MainActivity.kt:10)")
            )
        )
        assertEquals(PylonAnrBlocker.JAVA_LOCK, result.blocker)
    }

    @Test
    fun classifiesThreadSleepFromJavaOrNative() {
        val javaOnly = PylonAnrTraceAnalysis.analyze(
            trace(listOf("syscall"), javaFrames = listOf("java.lang.Thread.sleep(Native Method)"))
        )
        assertEquals(PylonAnrBlocker.SLEEP, javaOnly.blocker)

        val nativeOnly = PylonAnrTraceAnalysis.analyze(
            trace(listOf("nanosleep"))
        )
        assertEquals(PylonAnrBlocker.SLEEP, nativeOnly.blocker)
    }

    @Test
    fun classifiesGcNativeLockAndIo() {
        assertEquals(
            PylonAnrBlocker.GC,
            PylonAnrTraceAnalysis.analyze(trace(listOf("art::gc::collector::MarkCompact::Run"))).blocker
        )
        assertEquals(
            PylonAnrBlocker.NATIVE_LOCK,
            PylonAnrTraceAnalysis.analyze(trace(listOf("pthread_mutex_lock"))).blocker
        )
        assertEquals(
            PylonAnrBlocker.IO,
            PylonAnrTraceAnalysis.analyze(trace(listOf("read"))).blocker
        )
    }

    @Test
    fun leavesUnknownWhenNothingMatches() {
        assertEquals(
            PylonAnrBlocker.UNKNOWN,
            PylonAnrTraceAnalysis.analyze(trace(listOf("mystery_frame"))).blocker
        )
    }

    @Test
    fun ignoresFramesOfOtherThreads() {
        val text = trace(listOf("mystery_frame")).replace(
            "  #00 pc 0000000000000000  /lib.so (mystery_frame+1)\n",
            "  #00 pc 0000000000000000  /lib.so (mystery_frame+1)\n"
        )
        // Worker frames contain binder_ioctl, but the classifier only looks at
        // the main thread section.
        assertEquals(PylonAnrBlocker.UNKNOWN, PylonAnrTraceAnalysis.analyze(text).blocker)
    }
}

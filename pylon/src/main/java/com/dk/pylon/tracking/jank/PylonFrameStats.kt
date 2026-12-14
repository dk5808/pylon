package com.dk.pylon.tracking.jank

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToLong

internal class PylonFrameHistogram(
    private val bucketUpperMillis: LongArray = DEFAULT_BUCKET_UPPER_MILLIS
) {
    private val counts = LongArray(bucketUpperMillis.size + 1)
    private var total: Long = 0L
    private var maxMillis: Long = 0L

    fun record(durationNanos: Long) {
        val nanos = durationNanos.coerceAtLeast(0L)
        val index = bucketIndex(nanos)
        counts[index]++
        total++
        val millis = nanosToMillisRounded(nanos)
        if (millis > maxMillis) maxMillis = millis
    }

    fun percentile(percent: Double): Long {
        if (total <= 0L) return 0L
        val bounded = percent.coerceIn(0.0, 1.0)
        val rank = ceil(bounded * total).toLong().coerceAtLeast(1L)
        var cumulative = 0L
        for (index in counts.indices) {
            cumulative += counts[index]
            if (cumulative >= rank) {
                return if (index < bucketUpperMillis.size) {
                    bucketUpperMillis[index]
                } else {
                    maxMillis
                }
            }
        }
        return maxMillis
    }

    private fun bucketIndex(durationNanos: Long): Int {
        for (index in bucketUpperMillis.indices) {
            if (durationNanos <= bucketUpperMillis[index] * NANOS_PER_MILLI) {
                return index
            }
        }
        return bucketUpperMillis.size
    }

    private companion object {
        val DEFAULT_BUCKET_UPPER_MILLIS = longArrayOf(
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20,
            22, 24, 26, 28, 30, 33, 36, 40, 45, 50, 60, 75, 100, 150, 200, 300,
            500, 700, 1000, 2000, 5000
        )
    }
}

internal data class PylonFrameSummary(
    val activityName: String,
    val fragmentName: String?,
    val lastClick: String?,
    val windowMillis: Long,
    val totalFrames: Long,
    val jankFrames: Long,
    val jankRatePercent: Double,
    val stallFrames: Long,
    val inputStalls: Long,
    val droppedFrames: Long,
    val systemDrops: Long,
    val maxFrameMillis: Long,
    val maxUiMillis: Long,
    val p50Millis: Long,
    val p90Millis: Long,
    val p99Millis: Long,
    val refreshRate: Float,
    val budgetMillis: Long,
    val frameMultiplier: Float,
    val stallThresholdMillis: Long
) {
    fun toLogMessage(): String = buildString {
        append("Frame summary")
        append(" | activity=").append(activityName)
        fragmentName?.let { append(" | fragment=").append(it) }
        lastClick?.let { append(" | lastClick=").append(it) }
        append(" | windowMs=").append(windowMillis)
        append(" | frames=").append(totalFrames)
        append(" | jankFrames=").append(jankFrames)
        append(" | jankRatePct=").append(String.format(Locale.US, "%.1f", jankRatePercent))
        append(" | stallFrames=").append(stallFrames)
        append(" | inputStalls=").append(inputStalls)
        append(" | droppedFrames=").append(droppedFrames)
        append(" | systemDrops=").append(systemDrops)
        append(" | maxFrameMs=").append(maxFrameMillis)
        append(" | maxUiMs=").append(maxUiMillis)
        append(" | p50Ms=").append(p50Millis)
        append(" | p90Ms=").append(p90Millis)
        append(" | p99Ms=").append(p99Millis)
        append(" | refreshRate=").append(refreshRate)
        append(" | budgetMs=").append(budgetMillis)
        append(" | multiplier=").append(frameMultiplier)
        append(" | thresholdMs=").append(stallThresholdMillis)
    }
}

internal class PylonFrameStats(
    private val startedAtNanos: Long
) {
    private val histogram = PylonFrameHistogram()

    var totalFrames: Long = 0L
        private set
    var jankFrames: Long = 0L
        private set
    var stallFrames: Long = 0L
        private set
    var inputStalls: Long = 0L
        private set
    var droppedFrames: Long = 0L
        private set
    var systemDrops: Long = 0L
        private set
    var maxFrameMillis: Long = 0L
        private set
    var maxUiMillis: Long = 0L
        private set
    var framesSinceLastSummary: Long = 0L
        private set

    private var lastBudgetNanos: Long = 0L
    private var lastRefreshRate: Float = PylonJankClassifier.DEFAULT_REFRESH_RATE

    fun record(sample: PylonFrameSample, classification: PylonJankClassification) {
        totalFrames++
        framesSinceLastSummary++
        if (classification.isJank) jankFrames++
        if (classification.isMainThreadStall) stallFrames++
        droppedFrames += classification.droppedFrames
        systemDrops += sample.dropCountSinceLastInvocation.coerceAtLeast(0)
        val frameMillis = nanosToMillisRounded(sample.totalNanos)
        if (frameMillis > maxFrameMillis) maxFrameMillis = frameMillis
        val uiMillis = nanosToMillisRounded(sample.uiNanos)
        if (uiMillis > maxUiMillis) maxUiMillis = uiMillis
        histogram.record(sample.frameUiNanos)
        lastBudgetNanos = classification.budgetNanos
        lastRefreshRate = PylonJankClassifier.normalizeRefreshRate(sample.refreshRate)
    }

    fun recordInputStall(refreshRate: Float? = null) {
        inputStalls++
        if (refreshRate != null) {
            lastRefreshRate = PylonJankClassifier.normalizeRefreshRate(refreshRate)
        }
    }

    fun markSummaryEmitted() {
        framesSinceLastSummary = 0L
    }

    fun hasData(): Boolean = totalFrames > 0L || inputStalls > 0L

    fun snapshot(
        nowNanos: Long,
        activityName: String,
        fragmentName: String?,
        lastClick: String?,
        frameMultiplier: Float,
        stallThresholdMillis: Long
    ): PylonFrameSummary {
        val jankRate = if (totalFrames > 0L) {
            jankFrames.toDouble() * 100.0 / totalFrames.toDouble()
        } else {
            0.0
        }
        val budgetNanos = if (lastBudgetNanos > 0L) {
            lastBudgetNanos
        } else {
            (NANOS_PER_SECOND.toDouble() / lastRefreshRate)
                .roundToLong()
                .coerceAtLeast(1L)
        }
        return PylonFrameSummary(
            activityName = activityName,
            fragmentName = fragmentName,
            lastClick = lastClick,
            windowMillis = (nowNanos - startedAtNanos).coerceAtLeast(0L) / NANOS_PER_MILLI,
            totalFrames = totalFrames,
            jankFrames = jankFrames,
            jankRatePercent = jankRate,
            stallFrames = stallFrames,
            inputStalls = inputStalls,
            droppedFrames = droppedFrames,
            systemDrops = systemDrops,
            maxFrameMillis = maxFrameMillis,
            maxUiMillis = maxUiMillis,
            p50Millis = histogram.percentile(0.50),
            p90Millis = histogram.percentile(0.90),
            p99Millis = histogram.percentile(0.99),
            refreshRate = lastRefreshRate,
            budgetMillis = nanosToMillisRounded(budgetNanos),
            frameMultiplier = frameMultiplier,
            stallThresholdMillis = stallThresholdMillis
        )
    }
}

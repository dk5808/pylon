package com.dk.pylon.tracking.anr

/**
 * Decides when a main-thread stall deserves an `anr.log` entry.
 *
 * The main thread missing heartbeats is a continuous signal, but one ANR must
 * produce one entry, not one per heartbeats interval. The tracker therefore
 * treats everything between two heartbeats as a single episode:
 *
 * - the first crossing of the stall threshold emits [PylonAnrConfidence.LONG_STALL];
 * - reaching the suspect threshold upgrades the same episode to
 *   [PylonAnrConfidence.SUSPECTED];
 * - [confirm] marks the same episode as [PylonAnrConfidence.CONFIRMED_A] when
 *   the system confirms it, after which the ladder is closed: a later tick must
 *   not downgrade the entry back to `suspected`;
 * - a new episode that starts within [dedupMillis] of the previous emission is
 *   dropped, because the system itself needs several seconds to raise an ANR
 *   and short back-to-back stalls are the same user-visible freeze.
 *
 * Pure Kotlin on purpose: the timing rules are the part most likely to be
 * wrong, so they are unit tested without a device.
 */
internal class PylonAnrEpisode(private val dedupMillis: Long = DEFAULT_DEDUP_MILLIS) {

    private var emitted: PylonAnrConfidence? = null
    private var lastEmitAtMillis: Long = -dedupMillis

    /**
     * Returns the confidence that should be written now, or `null` when the
     * current silence window is already covered by a previous entry.
     */
    fun evaluate(
        nowMillis: Long,
        silenceMillis: Long,
        stallMillis: Long,
        suspectMillis: Long
    ): PylonAnrConfidence? {
        if (silenceMillis < stallMillis) {
            emitted = null
            return null
        }

        val confidence = if (silenceMillis >= suspectMillis) {
            PylonAnrConfidence.SUSPECTED
        } else {
            PylonAnrConfidence.LONG_STALL
        }

        val current = emitted
        when {
            current == PylonAnrConfidence.SUSPECTED -> return null
            current != null && current.isConfirmed -> return null
            current == confidence -> return null
            // Only the first entry of an episode is rate limited; the upgrade
            // to SUSPECTED belongs to the same freeze and must not be lost.
            current == null && nowMillis - lastEmitAtMillis < dedupMillis -> return null
        }

        emitted = confidence
        lastEmitAtMillis = nowMillis
        return confidence
    }

    /**
     * Marks the current episode as confirmed by the system.
     *
     * If the confirmation arrives on the very first tick of the episode, the
     * entry is written directly as [PylonAnrConfidence.CONFIRMED_A] instead of
     * walking through `long_stall`/`suspected` first.
     *
     * @return `true` when an entry should be written now; later confirmations
     *   of the same episode and deduplicated episodes report `false`.
     */
    fun confirm(nowMillis: Long): Boolean {
        val current = emitted
        if (current != null && current.isConfirmed) return false
        if (current == null && nowMillis - lastEmitAtMillis < dedupMillis) return false
        emitted = PylonAnrConfidence.CONFIRMED_A
        lastEmitAtMillis = nowMillis
        return true
    }

    /** True once the current episode was backed by the system. */
    val isConfirmed: Boolean
        get() = emitted?.isConfirmed == true

    /** Forgets the current episode without touching the rate limit window. */
    fun reset() {
        emitted = null
    }

    companion object {
        const val DEFAULT_DEDUP_MILLIS: Long = 15_000L
    }
}

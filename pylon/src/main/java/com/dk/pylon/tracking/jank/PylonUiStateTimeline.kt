package com.dk.pylon.tracking.jank

internal data class PylonUiState(
    val atNanos: Long = 0L,
    val activity: String? = null,
    val fragment: String? = null,
    val lastClick: String? = null
)

/**
 * Bounded timeline of UI context changes for one window.
 *
 * Kept in-memory and populated only on lifecycle/click events, so looking up a
 * state has no per-frame allocation cost.
 */
internal class PylonUiStateTimeline(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    private val entries = ArrayList<PylonUiState>()

    val size: Int
        get() = entries.size

    fun recordActivity(nowNanos: Long, activityName: String) {
        val previous = entries.lastOrNull() ?: PylonUiState()
        append(previous.copy(atNanos = nowNanos, activity = activityName))
    }

    fun recordFragment(nowNanos: Long, fragmentName: String) {
        val previous = entries.lastOrNull() ?: PylonUiState()
        append(previous.copy(atNanos = nowNanos, fragment = fragmentName))
    }

    fun clearFragment(nowNanos: Long, fragmentName: String) {
        val previous = entries.lastOrNull() ?: return
        if (previous.fragment != fragmentName) return
        append(previous.copy(atNanos = nowNanos, fragment = null))
    }

    fun recordClick(nowNanos: Long, label: String) {
        val previous = entries.lastOrNull() ?: PylonUiState()
        append(previous.copy(atNanos = nowNanos, lastClick = sanitizeClick(label)))
    }

    fun snapshotAt(atNanos: Long): PylonUiState? {
        for (index in entries.lastIndex downTo 0) {
            val state = entries[index]
            if (state.atNanos <= atNanos) return state
        }
        return entries.firstOrNull()
    }

    fun snapshotNow(): PylonUiState? = entries.lastOrNull()

    fun clear() {
        entries.clear()
    }

    private fun append(state: PylonUiState) {
        val limit = maxEntries.coerceAtLeast(1)
        if (entries.size >= limit) entries.removeAt(0)
        entries.add(state)
    }

    private fun sanitizeClick(raw: String): String? {
        val cleaned = raw
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('|', '/')
            .trim()
        if (cleaned.isEmpty()) return null
        return if (cleaned.length <= MAX_CLICK_LENGTH) {
            cleaned
        } else {
            cleaned.take(MAX_CLICK_LENGTH - 1) + "…"
        }
    }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 32
        const val MAX_CLICK_LENGTH = 80
    }
}

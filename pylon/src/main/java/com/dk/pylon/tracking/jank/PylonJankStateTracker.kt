package com.dk.pylon.tracking.jank

import android.view.Window
import java.util.WeakHashMap

/**
 * Maps a Window to its bounded UI state timeline.
 *
 * Values only contain strings/timestamps and never retain the Window or
 * Activity, so the WeakHashMap key can still be collected if a lifecycle
 * callback is skipped.
 */
internal object PylonJankStateTracker {

    private val lock = Any()
    private val timelines = WeakHashMap<Window, PylonUiStateTimeline>()

    fun onActivityResumed(window: Window, activityName: String) {
        synchronized(lock) {
            timelineLocked(window).recordActivity(System.nanoTime(), activityName)
        }
    }

    fun onFragmentResumed(window: Window, fragmentName: String) {
        synchronized(lock) {
            timelineLocked(window).recordFragment(System.nanoTime(), fragmentName)
        }
    }

    fun onFragmentPaused(window: Window, fragmentName: String) {
        synchronized(lock) {
            timelines[window]?.clearFragment(System.nanoTime(), fragmentName)
        }
    }

    fun onClick(window: Window, label: String) {
        synchronized(lock) {
            timelineLocked(window).recordClick(System.nanoTime(), label)
        }
    }

    fun snapshotAt(window: Window, atNanos: Long): PylonUiState? =
        synchronized(lock) { timelines[window]?.snapshotAt(atNanos) }

    fun snapshotNow(window: Window): PylonUiState? =
        synchronized(lock) { timelines[window]?.snapshotNow() }

    fun clear(window: Window) {
        synchronized(lock) {
            timelines.remove(window)
        }
    }

    private fun timelineLocked(window: Window): PylonUiStateTimeline =
        timelines.getOrPut(window) { PylonUiStateTimeline() }
}

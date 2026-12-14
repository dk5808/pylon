package com.dk.pylon.tracking

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.TextView
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.dk.pylon.log.PylonDeviceInfo
import com.dk.pylon.log.PylonLog
import com.dk.pylon.tracking.anr.PylonAnrMonitor
import com.dk.pylon.tracking.jank.PylonJankStateTracker
import com.dk.pylon.tracking.memory.PylonMemoryLeakMonitor

/**
 * Runtime auto-tracking entry point.
 *
 * Covers:
 * - Activity lifecycle through [Application.ActivityLifecycleCallbacks]
 * - Main-thread jank through `FrameMetrics` and touch dispatch delay
 * - AndroidX Fragment lifecycle through [FragmentManager.FragmentLifecycleCallbacks]
 * - View clicks through a touch-aware [Window.Callback] wrapper
 * - Compose clicks through the semantics tree of the Compose root
 * - All declared component names through [PackageManager]
 *
 * Service, BroadcastReceiver and ContentProvider lifecycle methods are
 * instrumented at build time by the `com.dk.pylon` Gradle
 * plugin. The integrated app does not need to extend any library class or call
 * any tracking API.
 *
 * All events are written to `event.log`.
 */
internal object PylonEventTracker {

    private const val EVENT_FILE = "event"
    private const val LIBRARY_PACKAGE_PREFIX = "com.dk.pylon."
    private const val MAX_CLICK_DURATION = 1_000L

    private val semanticsOwnerMethods = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Method>()
    private val noSemanticsOwnerClasses =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Class<*>, Boolean>())

    private var installed = false

    fun install(application: Application) {
        if (installed) return
        installed = true
        trackDeclaredComponents(application)
        application.registerActivityLifecycleCallbacks(activityCallbacks)
    }

    /**
     * Writes one component lifecycle event to `event.log`.
     */
    fun trackComponent(kind: String, lifecycle: String, name: String, detail: String? = null) {
        // Any component callback proves the main thread is alive; sharing the
        // ANR heartbeat here keeps the watchdog free of extra main-thread work.
        PylonAnrMonitor.beat()
        if (lifecycle == "click" && (kind == "View" || kind == "Compose")) {
            PylonDeviceInfo.onClick(name)
        }
        val message = buildString {
            append(kind).append('.').append(lifecycle).append(": ").append(name)
            if (!detail.isNullOrBlank()) {
                append(" | ").append(detail)
            }
        }
        PylonLog.i("Event", message, fileName = EVENT_FILE)
    }

    fun trackService(service: Service, lifecycle: String, detail: String? = null) {
        trackComponent("Service", lifecycle, service.javaClass.name, detail)
    }

    fun trackReceiver(receiver: BroadcastReceiver, lifecycle: String, detail: String? = null) {
        trackComponent("BroadcastReceiver", lifecycle, receiver.javaClass.name, detail)
    }

    fun trackProvider(provider: ContentProvider, lifecycle: String, detail: String? = null) {
        trackComponent("ContentProvider", lifecycle, provider.javaClass.name, detail)
    }

    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            trackComponent("Activity", "onCreate", activity.javaClass.name)
            installWindowCallback(activity)
            installFragmentTracking(activity)
        }

        override fun onActivityStarted(activity: Activity) {
            trackComponent("Activity", "onStart", activity.javaClass.name)
        }

        override fun onActivityResumed(activity: Activity) {
            installWindowCallback(activity)
            PylonDeviceInfo.onActivityResumed(activity.javaClass.name)
            trackComponent("Activity", "onResume", activity.javaClass.name)
            PylonAnrMonitor.onActivityResumed(activity.javaClass.name)
            // FrameMetrics are attached per window, so split-screen and
            // multi-window sessions are covered independently.
            runCatching { PylonJankMonitor.start(activity) }
        }

        override fun onActivityPaused(activity: Activity) {
            runCatching { PylonJankMonitor.stop(activity) }
            PylonDeviceInfo.onActivityPaused(activity.javaClass.name)
            trackComponent("Activity", "onPause", activity.javaClass.name)
            PylonAnrMonitor.onActivityPaused(activity.javaClass.name)
        }

        override fun onActivityStopped(activity: Activity) {
            trackComponent("Activity", "onStop", activity.javaClass.name)
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
            trackComponent("Activity", "onSaveInstanceState", activity.javaClass.name)
        }

        override fun onActivityDestroyed(activity: Activity) {
            // Safe even when onPause already detached the window.
            runCatching { PylonJankMonitor.stop(activity) }
            PylonDeviceInfo.onActivityDestroyed(activity.javaClass.name)
            PylonMemoryLeakMonitor.onActivityDestroyed(activity)
            trackComponent("Activity", "onDestroy", activity.javaClass.name)
        }
    }

    private val fragmentCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentCreated(
            fm: FragmentManager,
            f: Fragment,
            savedInstanceState: Bundle?
        ) {
            trackFragment("onCreate", f)
        }

        override fun onFragmentViewCreated(
            fm: FragmentManager,
            f: Fragment,
            v: View,
            savedInstanceState: Bundle?
        ) {
            trackFragment("onViewCreated", f)
        }

        override fun onFragmentStarted(fm: FragmentManager, f: Fragment) {
            trackFragment("onStart", f)
        }

        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            PylonDeviceInfo.onFragmentResumed(f.javaClass.name)
            f.activity?.window?.let { window ->
                PylonJankStateTracker.onFragmentResumed(window, f.javaClass.name)
            }
            trackFragment("onResume", f)
        }

        override fun onFragmentPaused(fm: FragmentManager, f: Fragment) {
            PylonDeviceInfo.onFragmentPaused(f.javaClass.name)
            f.activity?.window?.let { window ->
                PylonJankStateTracker.onFragmentPaused(window, f.javaClass.name)
            }
            trackFragment("onPause", f)
        }

        override fun onFragmentStopped(fm: FragmentManager, f: Fragment) {
            trackFragment("onStop", f)
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            f.view?.let { view -> PylonMemoryLeakMonitor.onFragmentViewDestroyed(f, view) }
            trackFragment("onDestroyView", f)
        }

        override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) {
            PylonDeviceInfo.onFragmentDestroyed(f.javaClass.name)
            PylonMemoryLeakMonitor.onFragmentDestroyed(f)
            f.activity?.window?.let { window ->
                PylonJankStateTracker.onFragmentPaused(window, f.javaClass.name)
            }
            trackFragment("onDestroy", f)
        }
    }

    private fun trackFragment(lifecycle: String, fragment: Fragment) {
        trackComponent("Fragment", lifecycle, fragment.javaClass.name)
    }

    private fun installFragmentTracking(activity: Activity) {
        if (activity is FragmentActivity) {
            activity.supportFragmentManager
                .registerFragmentLifecycleCallbacks(fragmentCallbacks, true)
        }
    }

    private fun installWindowCallback(activity: Activity) {
        val window = activity.window ?: return
        val current = window.callback ?: return
        if (current is PylonWindowCallback) return
        window.callback = PylonWindowCallback(current, activity)
    }

    private class PylonWindowCallback(
        private val delegate: Window.Callback,
        private val activity: Activity
    ) : Window.Callback by delegate {

        private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var downTime = 0L
        private var inputStallReported = false

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // Input is dispatched outside the message queue, so the printer
            // alone would not see it.
            PylonAnrMonitor.beat()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    downTime = event.eventTime
                    // A blocked main thread cannot dispatch the touch; report
                    // the first late event of each gesture, not every queued
                    // ACTION_MOVE that follows it.
                    if (!inputStallReported) {
                        inputStallReported = runCatching {
                            PylonJankMonitor.reportInputDelay(
                                activity,
                                event.eventTime
                            )
                        }.getOrDefault(false)
                    }
                }

                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    val withinSlop = dx * dx + dy * dy <= touchSlop * touchSlop
                    val withinDuration = event.eventTime - downTime <= MAX_CLICK_DURATION
                    if (withinSlop && withinDuration) {
                        runCatching { handleTouch(activity, event) }
                    }
                    inputStallReported = false
                }

                MotionEvent.ACTION_CANCEL -> {
                    inputStallReported = false
                }
            }
            return delegate.dispatchTouchEvent(event)
        }
    }

    private fun handleTouch(activity: Activity, event: MotionEvent) {
        val decor = activity.window?.decorView ?: return
        val target = findViewAt(decor, event.rawX, event.rawY) ?: return

        if (trackComposeClick(target, activity, event)) return

        val clickable = findClickableAncestor(target) ?: return
        val (label, detail) = describeView(activity, clickable)
        activity.window?.let { window ->
            PylonJankStateTracker.onClick(window, label)
        }
        trackComponent("View", "click", label, detail.ifEmpty { null })
    }

    /**
     * Builds a human and machine readable identity for a clicked View.
     *
     * Identity priority: resource id -> content description -> visible text ->
     * class name. The detail string always carries the class, structural path,
     * screen bounds and fragment, so a click can still be located when the View
     * has no id at all.
     */
    private fun describeView(activity: Activity, view: View): Pair<String, String> {
        val id = view.id
        val idName = if (id == View.NO_ID) {
            null
        } else {
            runCatching { view.resources.getResourceName(id) }.getOrNull()
        }
        val description = view.contentDescription?.toString()?.trim().orEmpty()
        val text = viewText(view)
        val tag = view.tag?.toString()?.trim().orEmpty()

        val label = idName
            ?: description.takeIf { it.isNotEmpty() }?.let(::clip)
            ?: text?.let(::clip)
            ?: view.javaClass.simpleName.ifEmpty { view.javaClass.name }

        val location = IntArray(2)
        view.getLocationOnScreen(location)

        val detail = buildString {
            append("class=").append(view.javaClass.name)
            if (id != View.NO_ID) {
                append(" | id=0x").append(Integer.toHexString(id))
            }
            if (idName != null && idName != label) {
                append(" | idName=").append(idName)
            }
            if (!text.isNullOrEmpty()) {
                append(" | text=").append(clip(text))
            }
            if (description.isNotEmpty()) {
                append(" | desc=").append(clip(description))
            }
            if (tag.isNotEmpty() && tag != text) {
                append(" | tag=").append(clip(tag))
            }
            append(" | path=").append(viewPath(view))
            append(" | bounds=")
                .append(location[0]).append(',').append(location[1]).append(',')
                .append(view.width).append(',').append(view.height)
            findFragmentName(activity, view)?.let { append(" | fragment=").append(it) }
        }

        return label to detail
    }

    /**
     * Visible text of a View, or `null` for text inputs to avoid writing user
     * input (passwords, messages, search terms) into the event log.
     */
    private fun viewText(view: View): String? {
        if (view is EditText) return null
        val textView = view as? TextView ?: return null
        return textView.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Structural path from the root to [view], e.g.
     * `DecorView/.../FrameLayout[0]/MaterialButton[2]`. Child indexes make the
     * path usable even when the View has no id.
     */
    private fun viewPath(view: View): String {
        val segments = ArrayList<String>()
        var current: View? = view
        while (current != null) {
            val name = current.javaClass.simpleName.ifEmpty { current.javaClass.name }
            val parent = current.parent as? ViewGroup
            val segment = if (parent == null) {
                name
            } else {
                val index = (0 until parent.childCount)
                    .firstOrNull { parent.getChildAt(it) === current } ?: -1
                "$name[$index]"
            }
            segments.add(segment)
            current = parent
        }
        segments.reverse()

        val maxSegments = 8
        val start = (segments.size - maxSegments).coerceAtLeast(0)
        val prefix = if (start > 0) "…/" else ""
        return prefix + segments.subList(start, segments.size).joinToString("/")
    }

    private fun clip(value: String, maxLength: Int = 60): String {
        val singleLine = value.replace('\n', ' ').trim()
        return if (singleLine.length <= maxLength) {
            singleLine
        } else {
            singleLine.take(maxLength) + "…"
        }
    }

    private fun trackComposeClick(
        target: View,
        activity: Activity,
        event: MotionEvent
    ): Boolean {
        val (ownerView, semanticsOwner) = findSemanticsOwner(target) ?: return false

        val location = IntArray(2)
        ownerView.getLocationOnScreen(location)
        val x = event.rawX - location[0]
        val y = event.rawY - location[1]

        val node = semanticsOwner
            .getAllSemanticsNodes(true)
            .asSequence()
            .filter { it.config.contains(SemanticsActions.OnClick) }
            .filter { it.boundsInRoot.containsPoint(x, y) }
            .minByOrNull { it.boundsInRoot.width * it.boundsInRoot.height }
            ?: return false

        val label = composeLabel(node)

        val testTag = node.config.getOrElseNullable(SemanticsProperties.TestTag) { null }
        val description = node.config
            .getOrElseNullable(SemanticsProperties.ContentDescription) { null }
            ?.joinToString(" ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val text = composeText(node)
        val role = node.config.getOrElseNullable(SemanticsProperties.Role) { null }
        val bounds = node.boundsInRoot

        val detail = buildString {
            append("nodeId=").append(node.id)
            if (!testTag.isNullOrBlank() && testTag != label) {
                append(" | testTag=").append(testTag)
            }
            if (!text.isNullOrEmpty() && text != label) {
                append(" | text=").append(clip(text))
            }
            if (description != null && description != label) {
                append(" | desc=").append(clip(description))
            }
            if (role != null) {
                append(" | role=").append(role)
            }
            append(" | path=").append(composePath(node))
            append(" | bounds=")
                .append(bounds.left.toInt()).append(',').append(bounds.top.toInt()).append(',')
                .append(bounds.width.toInt()).append(',').append(bounds.height.toInt())
            append(" | click=").append(x.toInt()).append(',').append(y.toInt())
            findFragmentName(activity, ownerView)?.let {
                append(" | fragment=").append(it)
            }
        }
        activity.window?.let { window ->
            PylonJankStateTracker.onClick(window, label)
        }
        trackComponent("Compose", "click", label, detail)
        return true
    }

    /**
     * Label priority for a Compose node: `testTag` -> content description ->
     * merged/descendant text -> role -> generated id. `testTag` is the only
     * truly stable identifier; the rest are best-effort labels.
     */
    private fun composeLabel(node: SemanticsNode): String {
        node.config.getOrElseNullable(SemanticsProperties.TestTag) { null }
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        node.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null }
            ?.joinToString(" ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return clip(it) }

        composeText(node)?.let { return clip(it) }

        node.config.getOrElseNullable(SemanticsProperties.Role) { null }
            ?.let { return it.toString() }

        return "compose_${node.id}"
    }

    /**
     * Text carried by the node or, when semantics were not merged into the
     * clickable node, by its nearest descendants.
     */
    private fun composeText(node: SemanticsNode, depth: Int = 0): String? {
        val own = node.config.getOrElseNullable(SemanticsProperties.Text) { null }
            ?.joinToString(" ") { it.text }
            ?.trim()
        if (!own.isNullOrEmpty()) return own
        if (depth >= 3) return null

        return node.children
            .asSequence()
            .mapNotNull { composeText(it, depth + 1) }
            .take(3)
            .joinToString(" ")
            .trim()
            .ifEmpty { null }
    }

    /**
     * Semantics tree path from the root to [node], using role/label/testTag for
     * each segment plus the child index. Compose node ids are only stable for
     * one composition, so they are not used as path segments.
     */
    private fun composePath(node: SemanticsNode): String {
        val segments = ArrayList<String>()
        var current: SemanticsNode? = node
        while (current != null) {
            val parent = current.parent
            val index = parent?.children
                ?.indexOfFirst { it === current }
                ?.takeIf { it >= 0 }
            val base = current.config.getOrElseNullable(SemanticsProperties.TestTag) { null }
                ?.takeIf { it.isNotBlank() }
                ?: composeText(current)
                    ?.let { clip(it, 16) }
                    ?.takeIf { it.isNotBlank() }
                ?: current.config.getOrElseNullable(SemanticsProperties.Role) { null }
                    ?.toString()
                ?: if (parent == null) "root" else "node"
            segments.add(if (index == null) base else "$base[$index]")
            current = parent
        }
        segments.reverse()

        val maxSegments = 6
        val start = (segments.size - maxSegments).coerceAtLeast(0)
        val prefix = if (start > 0) "…/" else ""
        return prefix + segments.subList(start, segments.size).joinToString("/")
    }

    private fun findSemanticsOwner(view: View): Pair<View, SemanticsOwner>? {
        var current: View? = view
        while (current != null) {
            val clazz = current.javaClass
            if (!noSemanticsOwnerClasses.contains(clazz)) {
                val method = semanticsOwnerMethods[clazz] ?: run {
                    try {
                        clazz.getMethod("getSemanticsOwner").also {
                            semanticsOwnerMethods[clazz] = it
                        }
                    } catch (_: NoSuchMethodException) {
                        noSemanticsOwnerClasses.add(clazz)
                        null
                    }
                }
                if (method != null) {
                    val owner = runCatching {
                        method.invoke(current) as? SemanticsOwner
                    }.getOrNull()
                    if (owner != null) return current to owner
                }
            }
            current = current.parent as? View
        }
        return null
    }

    private fun Rect.containsPoint(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom

    private fun findViewAt(root: View, rawX: Float, rawY: Float): View? {
        if (root.visibility != View.VISIBLE || root.width <= 0 || root.height <= 0) return null

        val location = IntArray(2)
        root.getLocationOnScreen(location)
        val x = rawX - location[0]
        val y = rawY - location[1]
        if (x < 0f || y < 0f || x >= root.width || y >= root.height) return null

        if (root is ViewGroup) {
            for (index in root.childCount - 1 downTo 0) {
                val child = root.getChildAt(index) ?: continue
                findViewAt(child, rawX, rawY)?.let { return it }
            }
        }
        return root
    }

    private fun findClickableAncestor(view: View?): View? {
        var current = view
        while (current != null) {
            if (current.isClickable || current.hasOnClickListeners()) return current
            current = current.parent as? View
        }
        return null
    }

    private fun findFragmentName(activity: Activity, view: View): String? {
        if (activity !is FragmentActivity) return null

        var match: Fragment? = null

        fun search(manager: FragmentManager) {
            for (fragment in manager.fragments) {
                val fragmentView = fragment.view
                if (fragmentView != null && isAncestorOf(fragmentView, view)) {
                    match = fragment
                    search(fragment.childFragmentManager)
                }
            }
        }

        search(activity.supportFragmentManager)
        return match?.javaClass?.name
    }

    private fun isAncestorOf(ancestor: View, view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun trackDeclaredComponents(application: Application) {
        runCatching {
            val info = application.packageManager.getPackageInfo(
                application.packageName,
                PackageManager.GET_ACTIVITIES or
                    PackageManager.GET_SERVICES or
                    PackageManager.GET_RECEIVERS or
                    PackageManager.GET_PROVIDERS
            )
            info.activities
                ?.mapNotNull { it.name }
                ?.filterNot { it.startsWith(LIBRARY_PACKAGE_PREFIX) }
                ?.forEach { trackComponent("Activity", "declared", it) }
            info.services
                ?.mapNotNull { it.name }
                ?.filterNot { it.startsWith(LIBRARY_PACKAGE_PREFIX) }
                ?.forEach { trackComponent("Service", "declared", it) }
            info.receivers
                ?.mapNotNull { it.name }
                ?.filterNot { it.startsWith(LIBRARY_PACKAGE_PREFIX) }
                ?.forEach { trackComponent("BroadcastReceiver", "declared", it) }
            info.providers
                ?.mapNotNull { it.name }
                ?.filterNot { it.startsWith(LIBRARY_PACKAGE_PREFIX) }
                ?.forEach { trackComponent("ContentProvider", "declared", it) }
        }
    }
}

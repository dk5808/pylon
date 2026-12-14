package com.dk.pylon.tracking.memory

import android.app.Activity
import android.app.Dialog
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import androidx.fragment.app.Fragment
import com.dk.pylon.PylonConfig
import java.util.concurrent.Executor

/**
 * Bytecode injection target for the lightweight leak reference probe.
 *
 * Everything here must be cheap for the common case and must never change host
 * behaviour. The original method call is always delegated; recording edges is
 * best effort and isolated with runCatching.
 */
internal object PylonLeakProbe {

    @JvmStatic
    fun onStaticFieldWrite(value: Any?, owner: String, field: String, site: String) {
        if (!PylonConfig.memoryLeakEnabled) return
        if (value == null || !isInterestingTarget(value)) return
        runCatching { PylonLeakEdgeStore.recordStaticField(owner, field, value, site) }
    }

    @JvmStatic
    fun onInstanceFieldWrite(
        holder: Any?,
        value: Any?,
        owner: String,
        field: String,
        site: String
    ) {
        if (!PylonConfig.memoryLeakEnabled) return
        if (holder == null || value == null || holder === value) return
        if (!isInterestingTarget(value)) return
        runCatching { PylonLeakEdgeStore.recordInstanceField(holder, owner, field, value, site) }
    }

    @JvmStatic
    fun post(handler: Handler?, runnable: Runnable?, site: String): Boolean {
        val target = handler!!
        val result = target.post(runnable!!)
        recordHandler(target, runnable, site, null)
        return result
    }

    @JvmStatic
    fun postDelayed(handler: Handler?, runnable: Runnable?, delayMillis: Long, site: String): Boolean {
        val target = handler!!
        val result = target.postDelayed(runnable!!, delayMillis)
        recordHandler(target, runnable, site, "delayMs=$delayMillis")
        return result
    }

    @JvmStatic
    fun post(view: View?, runnable: Runnable?, site: String): Boolean {
        val target = view!!
        val result = target.post(runnable)
        recordCallback("view_post", target, runnable, site, null)
        return result
    }

    @JvmStatic
    fun postDelayed(view: View?, runnable: Runnable?, delayMillis: Long, site: String): Boolean {
        val target = view!!
        val result = target.postDelayed(runnable, delayMillis)
        recordCallback("view_post", target, runnable, site, "delayMs=$delayMillis")
        return result
    }

    @JvmStatic
    fun execute(executor: Executor?, command: Runnable?, site: String) {
        val target = executor!!
        target.execute(command)
        if (command != null && PylonConfig.memoryLeakEnabled) {
            runCatching {
                PylonLeakEdgeStore.recordCallback(
                    kind = "executor",
                    holder = target,
                    sourceLabel = "Executor(${target.javaClass.name})",
                    target = command,
                    site = site
                )
            }
        }
    }

    @JvmStatic
    fun setOnClickListener(view: View?, listener: View.OnClickListener?, site: String) {
        val target = view!!
        target.setOnClickListener(listener)
        recordCallback("view_listener", target, listener, site, null)
    }

    @JvmStatic
    fun setOnLongClickListener(view: View?, listener: View.OnLongClickListener?, site: String) {
        val target = view!!
        target.setOnLongClickListener(listener)
        recordCallback("view_listener", target, listener, site, null)
    }

    @JvmStatic
    fun setOnTouchListener(view: View?, listener: View.OnTouchListener?, site: String) {
        val target = view!!
        target.setOnTouchListener(listener)
        recordCallback("view_listener", target, listener, site, null)
    }

    @JvmStatic
    fun addOnAttachStateChangeListener(
        view: View?,
        listener: View.OnAttachStateChangeListener?,
        site: String
    ) {
        val target = view!!
        target.addOnAttachStateChangeListener(listener)
        recordCallback("view_listener", target, listener, site, null)
    }

    @JvmStatic
    fun addOnGlobalLayoutListener(
        observer: ViewTreeObserver?,
        listener: ViewTreeObserver.OnGlobalLayoutListener?,
        site: String
    ) {
        val target = observer!!
        target.addOnGlobalLayoutListener(listener)
        recordCallback("view_tree_listener", target, listener, site, null)
    }

    private fun recordHandler(handler: Handler, runnable: Runnable?, site: String, detail: String?) {
        if (runnable == null || !PylonConfig.memoryLeakEnabled) return
        runCatching {
            val mainLooper = Looper.getMainLooper()
            val isMain = handler.looper === mainLooper
            val label = if (isMain) "MainLooper" else "Handler(${handler.javaClass.name})"
            PylonLeakEdgeStore.recordCallback(
                kind = "handler",
                holder = null,
                sourceLabel = label,
                target = runnable,
                site = site,
                detail = detail
            )
        }
    }

    private fun recordCallback(
        kind: String,
        holder: Any,
        callback: Any?,
        site: String,
        detail: String?
    ) {
        if (callback == null || !PylonConfig.memoryLeakEnabled) return
        runCatching {
            PylonLeakEdgeStore.recordCallback(
                kind = kind,
                holder = holder,
                sourceLabel = "${holder.javaClass.name}.$kind",
                target = callback,
                site = site,
                detail = detail
            )
        }
    }

    private fun isInterestingTarget(value: Any): Boolean =
        value is Activity ||
            value is Fragment ||
            value is View ||
            value is Context ||
            value is Handler ||
            value is Runnable ||
            value is Thread ||
            value is Window ||
            value is Dialog ||
            value is Service ||
            value is BroadcastReceiver ||
            value is View.OnClickListener ||
            value is View.OnLongClickListener ||
            value is View.OnTouchListener ||
            value is View.OnAttachStateChangeListener ||
            value is ViewTreeObserver.OnGlobalLayoutListener
}

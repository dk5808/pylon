package com.dk.pylon.tracking

import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.Intent
import com.dk.pylon.log.PylonLog

/**
 * Bytecode injection target. The Gradle instrumentation plugin calls these
 * static methods from app component classes.
 */
internal object PylonInjected {

    @JvmStatic
    fun service(service: Service, lifecycle: String) {
        PylonEventTracker.trackService(service, lifecycle)
    }

    @JvmStatic
    fun receiver(receiver: BroadcastReceiver, intent: Intent?) {
        PylonEventTracker.trackReceiver(receiver, "onReceive", intent?.action)
    }

    @JvmStatic
    fun provider(provider: ContentProvider) {
        provider.context?.applicationContext?.let(PylonLog::init)
        PylonEventTracker.trackProvider(provider, "onCreate")
    }
}

package com.adcoin.client

import android.content.Context
import com.google.android.gms.ads.MobileAds

/** Initializes the Google demo-ad SDK once for all independent QA windows. */
internal object QaGoogleTestAdInitializer {
    private val lock = Any()
    private var initialized = false
    private var initializing = false
    private val pendingCallbacks = mutableListOf<() -> Unit>()

    fun initialize(context: Context, callback: () -> Unit) {
        var shouldStart = false
        var alreadyReady = false
        synchronized(lock) {
            if (initialized) {
                alreadyReady = true
            } else {
                pendingCallbacks += callback
                if (!initializing) {
                    initializing = true
                    shouldStart = true
                }
            }
        }
        if (alreadyReady) {
            callback()
            return
        }
        if (!shouldStart) return

        try {
            MobileAds.initialize(context.applicationContext) {
                val callbacks: List<() -> Unit>
                synchronized(lock) {
                    initialized = true
                    initializing = false
                    callbacks = pendingCallbacks.toList()
                    pendingCallbacks.clear()
                }
                callbacks.forEach { pending -> runCatching { pending() } }
            }
        } catch (error: Throwable) {
            val callbacks: List<() -> Unit>
            synchronized(lock) {
                initializing = false
                callbacks = pendingCallbacks.toList()
                pendingCallbacks.clear()
            }
            android.util.Log.e(TAG, "Google Mobile Ads initialization failed", error)
            // Let the subsequent load attempt surface the SDK's concrete error.
            callbacks.forEach { pending -> runCatching { pending() } }
        }
    }

    private const val TAG = "AdReverse.GoogleTestAds"
}

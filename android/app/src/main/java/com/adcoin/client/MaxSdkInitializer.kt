package com.adcoin.client
import android.content.Context
import com.applovin.sdk.AppLovinSdk
import com.applovin.sdk.AppLovinSdkInitializationConfiguration
internal object MaxSdkInitializer {
    private val lock = Any()
    private var initialized = false
    private var initializing = false
    private val pending = mutableListOf<(Throwable?) -> Unit>()
    fun initialize(context: Context, sdkKey: String, callback: (Throwable?) -> Unit) {
        var start = false; var ready = false
        synchronized(lock) {
            if (initialized) ready = true else {
                pending += callback
                if (!initializing) { initializing = true; start = true }
            }
        }
        if (ready) { callback(null); return }
        if (!start) return
        try {
            val config = AppLovinSdkInitializationConfiguration.builder(sdkKey).setMediationProvider("max").build()
            AppLovinSdk.getInstance(context).initialize(config) { complete(null) }
        } catch (error: Throwable) { complete(error) }
    }
    private fun complete(error: Throwable?) {
        val callbacks: List<(Throwable?) -> Unit>
        synchronized(lock) {
            initializing = false
            if (error == null) initialized = true
            callbacks = pending.toList(); pending.clear()
        }
        callbacks.forEach { callback -> runCatching { callback(error) } }
    }
}

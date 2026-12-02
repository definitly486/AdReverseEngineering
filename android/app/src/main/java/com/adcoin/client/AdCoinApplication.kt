package com.adcoin.client

import android.app.Activity
import android.app.Application
import android.util.Log

/**
 * Tracks MAX fullscreen Activity lifecycle without changing its window size,
 * brightness, or display power state.
 */
class AdCoinApplication : Application(), Application.ActivityLifecycleCallbacks {

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity.javaClass.name in MAX_FULLSCREEN_ACTIVITIES) {
            Log.i(
                TAG,
                "MAX Activity resumed: ${activity.javaClass.name}, " +
                    "multiWindow=${activity.isInMultiWindowMode}, " +
                    "viewSize=${activity.window.decorView.width}x${activity.window.decorView.height}"
            )
        }
    }

    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object {
        const val TAG = "AdCoin.MAX.Window"
        val MAX_FULLSCREEN_ACTIVITIES = setOf(
            "com.applovin.adview.AppLovinFullscreenActivity",
            "com.applovin.adview.AppLovinFullscreenImmersiveActivity"
        )
    }
}

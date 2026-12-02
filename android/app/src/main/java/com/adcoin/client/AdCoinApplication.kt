package com.adcoin.client

import android.app.Activity
import android.app.Application
import android.util.Log
import android.view.WindowManager

/**
 * Keeps MAX fullscreen activities out of PiP and prevents Android from
 * timing out the display while an ad window is active. Brightness remains
 * entirely under Android and user control.
 */
class AdCoinApplication : Application(), Application.ActivityLifecycleCallbacks {
    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (activity.javaClass.name in MAX_FULLSCREEN_ACTIVITIES) {
            activity.window.decorView.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                Log.i(TAG, "MAX Activity resumed: ${activity.javaClass.name}, multiWindow=${activity.isInMultiWindowMode}, pip=${activity.isInPictureInPictureMode}, viewSize=${activity.window.decorView.width}x${activity.window.decorView.height}")
            }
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

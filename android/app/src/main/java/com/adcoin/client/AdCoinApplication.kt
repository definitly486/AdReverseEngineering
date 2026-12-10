package com.adcoin.client

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log

/**
 * Application bootstrap and process-wide tracking of the currently resumed MAX ad Activity.
 * Tracking starts before any Activity or ad can be displayed, so a watchdog service
 * started immediately before showAd() cannot miss the MAX onResume callback.
 */
class AdCoinApplication : Application() {

    @Volatile
    var currentMaxAdActivity: Activity? = null
        private set

    private val activityTracker = object : ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (activity.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen")) {
                currentMaxAdActivity = activity
                val processName = if (android.os.Build.VERSION.SDK_INT >= 28) Application.getProcessName() else "unknown"
                Log.i(TAG, "MAX_FULLSCREEN_RESUMED activity=${activity.javaClass.name} pid=${android.os.Process.myPid()} process=$processName taskId=${activity.taskId}")
            }
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (activity === currentMaxAdActivity) currentMaxAdActivity = null
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(activityTracker)
        val processName = if (android.os.Build.VERSION.SDK_INT >= 28) Application.getProcessName() else "unknown"
        Log.i(TAG, "APPLICATION_PROCESS_START pid=${android.os.Process.myPid()} process=$processName")
    }

    companion object {
        private const val TAG = "AdReverse.Process"
    }
}

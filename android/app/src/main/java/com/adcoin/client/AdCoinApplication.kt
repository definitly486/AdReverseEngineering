package com.adcoin.client

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.WebView

/**
 * Application bootstrap and process-wide tracking of the currently resumed MAX ad Activity.
 * Tracking starts before any Activity or ad can be displayed, so a watchdog service
 * started immediately before showAd() cannot miss the MAX onResume callback.
 */
class AdCoinApplication : Application() {

    /**
     * Android 9+ permits WebView in multiple app processes only when each secondary
     * process uses a distinct data directory. MAX renders fullscreen ads with WebView,
     * so configure the suffix before any SDK/Activity can initialize WebView.
     */
    override fun attachBaseContext(base: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val processName = Application.getProcessName()
            if (processName != base.packageName) {
                val processSuffix = processName.substringAfterLast(':')
                    .replace(Regex("[^A-Za-z0-9_-]"), "_")
                WebView.setDataDirectorySuffix("adreverse_$processSuffix")
                Log.i(TAG, "WEBVIEW_DATA_DIRECTORY_ISOLATED process=$processName suffix=adreverse_$processSuffix")
            }
        }
        super.attachBaseContext(base)
    }

    @Volatile
    var currentMaxAdActivity: Activity? = null
        private set

    private val activityTracker = object : ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (activity.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen")) {
                currentMaxAdActivity = activity
                val processName = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else "unknown"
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
        val processName = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else "unknown"
        Log.i(TAG, "APPLICATION_PROCESS_START pid=${android.os.Process.myPid()} process=$processName")
    }

    companion object {
        private const val TAG = "AdReverse.Process"
    }
}

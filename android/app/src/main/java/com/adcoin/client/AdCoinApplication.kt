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
     * Experimental: explicitly prohibit WebView use only in the isolated MAX QA processes.
     *
     * This must run before super.attachBaseContext() and before MAX SDK initialization.
     * If MAX requires WebView for an ad creative, loading/showing that creative may fail;
     * this branch is intentionally isolated so the behavior can be tested without
     * changing the working multi-process branch.
     *
     * WebView.disableWebView() is available from Android 9 (API 28). Older versions
     * cannot use this public process-level switch and are left unchanged.
     */
    override fun attachBaseContext(base: Context) {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            ""
        }

        val processSuffix = processName.substringAfterLast(':')
        val isMaxQaProcess = processSuffix in MAX_QA_PROCESSES

        if (isMaxQaProcess) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                WebView.disableWebView()
                Log.w(
                    TAG,
                    "WEBVIEW_DISABLED_FOR_MAX_PROCESS process=$processName pid=${android.os.Process.myPid()}"
                )
            } else {
                Log.w(
                    TAG,
                    "WEBVIEW_DISABLE_UNSUPPORTED process=$processName sdk=${Build.VERSION.SDK_INT}; keeping default behavior"
                )
            }
        }

        super.attachBaseContext(base)
    }

    @Volatile
    var currentMaxAdActivity: Activity? = null
        private set

    private val activityTracker = object : ActivityLifecycleCallbacks {
        private fun keepDisplayAwake(activity: Activity) {
            // FLAG_KEEP_SCREEN_ON is the supported Android mechanism. SCREEN_BRIGHT_WAKE_LOCK
            // is deprecated and ignored/restricted on modern Android releases.
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Log.i(TAG, "KEEP_SCREEN_ON_APPLIED activity=${activity.javaClass.name} pid=${android.os.Process.myPid()}")
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) {
            keepDisplayAwake(activity)
        }

        override fun onActivityResumed(activity: Activity) {
            // Apply again on resume in case an SDK or window transition cleared the flag.
            keepDisplayAwake(activity)
            if (activity.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen")) {
                currentMaxAdActivity = activity
                val processName = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else "unknown"
                Log.i(TAG, "MAX_FULLSCREEN_RESUMED activity=${activity.javaClass.name} pid=${android.os.Process.myPid()} process=$processName taskId=${activity.taskId}")
            }
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (activity === currentMaxAdActivity) currentMaxAdActivity = null
        }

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
        private val MAX_QA_PROCESSES = setOf("qa1", "qa2", "qa3", "qa4", "qa5", "qa6", "qa7", "qa8", "qa9", "qa10", "qa11", "qa12", "qa13", "qa14", "qa15", "qa16", "qa17", "qa18", "qa19", "qa20", "qa21", "qa22", "qa23", "qa24", "qa25", "qa26", "qa27", "qa28", "qa29", "qa30", "qa31", "qa32", "qa33", "qa34", "qa35", "qa36", "qa37", "qa38", "qa39", "qa40", "qa41", "qa42", "qa43", "qa44", "qa45", "qa46", "qa47", "qa48", "qa49", "qa50")
    }
}

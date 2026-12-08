package com.adcoin.client

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Tracks the single MAX ad Activity shown in Freeform.
 * The Activity is not closed merely because it resumed; black-content detection
 * in AdCloseAccessibilityService decides when the ad window should be dismissed.
 */
class AdAutoCloser(
    private val app: Application,
    private val onLog: (String) -> Unit = {}
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var adActivity: Activity? = null
    private var tick: Runnable? = null
    private var lastHeartbeatAt: Long = 0L
    @Volatile private var adPackageName: String? = null
    @Volatile private var armedAtElapsed: Long = 0L

    private val prefs get() = app.getSharedPreferences(PREFS, 0)

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) {
            if (a.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen")) {
                adActivity = a
                if (armedAtElapsed != 0L || prefs.getBoolean(KEY_ACTIVE, false)) {
                    val expectedPackage = adPackageName
                    if (expectedPackage == null || a.packageName == expectedPackage) {
                        if (adPackageName == null) {
                            adPackageName = a.packageName
                            prefs.edit().putString(KEY_AD_PACKAGE, adPackageName).apply()
                        }
                        ProfileAdWatchState.publish(true, armedAtElapsed, adPackageName)
                        Log.i(TAG, "ad Activity observed: ${a.javaClass.name} package=${a.packageName}")
                        // Track the ad Activity only. Do not close a normal,
                        // actively playing ad; the black-content detector owns
                        // the decision to dismiss a black ad window.
                    } else {
                        Log.i(TAG, "ignored Activity package=${a.packageName}; expected=$expectedPackage")
                    }
                }
            }
        }

        // Keep the last MAX Activity reference while it is merely paused:
        // timeout recovery brings MainActivity forward before finishing the ad.
        override fun onActivityPaused(a: Activity) { /* retained until destroyed */ }
        override fun onActivityDestroyed(a: Activity) { if (a === adActivity) adActivity = null }
        override fun onActivityCreated(a: Activity, b: Bundle?) {}
        override fun onActivityStarted(a: Activity) {}
        override fun onActivityStopped(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    }

    init { app.registerActivityLifecycleCallbacks(lifecycle) }

    /** Start observing the MAX window; closing is triggered only by black-content detection. */
    fun startWatchingForClose(timeoutMs: Long = 180_000) {
        stop()
        adPackageName = adActivity?.packageName
        armedAtElapsed = SystemClock.elapsedRealtime()
        prefs.edit()
            .putBoolean(KEY_ACTIVE, true)
            .putLong("armed_at", armedAtElapsed)
            .putLong(KEY_LAST_CLICK, 0L)
            .putBoolean("close_control_clicked", false)
            .putString(KEY_AD_PACKAGE, adPackageName)
            .putString(KEY_LAST_RESULT, "MAX ad window observed; waiting for black-content detection")
            .apply()
        ProfileAdWatchState.publish(true, armedAtElapsed, adPackageName)

        val startedAt = SystemClock.elapsedRealtime()
        onLog("рекламное окно MAX обнаружено; ожидание чёрного контента.")
        Log.i(TAG, "MAX ad observation started; waiting for black-content detection")
        val watcher = object : Runnable {
            override fun run() {
                if (!prefs.getBoolean(KEY_ACTIVE, false)) return

                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val currentAd = adActivity
                val liveAdObserved = currentAd != null &&
                    !currentAd.isFinishing && !currentAd.isDestroyed

                // timeoutMs is a no-show timeout, not a maximum ad-viewing
                // duration. A live MAX window must remain watched until MAX
                // reports onAdHidden (or the Activity is actually gone).
                if (elapsed >= timeoutMs && !liveAdObserved) {
                    onLog("MAX Activity не появилась или уже закрыта; наблюдение остановлено.")
                    stop()
                    return
                }

                val now = SystemClock.elapsedRealtime()
                if (now - lastHeartbeatAt >= PROFILE_HEARTBEAT_INTERVAL_MS) {
                    lastHeartbeatAt = now
                    ProfileAdWatchState.publish(true, armedAtElapsed, adPackageName)
                }
                main.postDelayed(this, WATCH_INTERVAL_MS)
            }
        }
        lastHeartbeatAt = startedAt
        tick = watcher
        main.postDelayed(watcher, WATCH_INTERVAL_MS)
    }

    /** Finish only the tracked MAX fullscreen Activity, leaving AdReverse alive. */
    fun forceCloseAdActivity() {
        main.post {
            val current = adActivity
            if (current != null) {
                closeAdActivity(current, "explicit close request")
            } else {
                Log.w(TAG, "No resumed MAX Activity found to finish")
                stop()
            }
        }
    }

    private fun closeAdActivity(activity: Activity, reason: String) {
        if (activity.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen") &&
            !activity.isFinishing && !activity.isDestroyed
        ) {
            Log.w(TAG, "Finishing MAX ad Activity immediately: ${activity.javaClass.name}; reason=$reason")
            activity.finish()
        } else {
            Log.d(TAG, "MAX Activity already finishing/destroyed or not an ad; reason=$reason")
        }
        stop()
    }

    /** Backward-compatible entry point for older call sites. */
    fun startAfterReward(delayMs: Long = 300, timeoutMs: Long = 180_000) {
        main.postDelayed({ startWatchingForClose(timeoutMs) }, delayMs)
    }

    fun stop() {
        tick?.let(main::removeCallbacks)
        tick = null
        prefs.edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_AD_PACKAGE)
            .putString(KEY_LAST_RESULT, "diagnostics stopped; no input was sent")
            .apply()
        armedAtElapsed = 0L
        lastHeartbeatAt = 0L
        adPackageName = null
        ProfileAdWatchState.publish(false, 0L, null)
        // Keep the last Activity reference until Android reports destruction.
        // The 3-minute observer timeout can coincide with reward-timeout recovery.
    }

    fun dispose() {
        stop()
        app.unregisterActivityLifecycleCallbacks(lifecycle)
    }

    companion object {
        const val PREFS = "ad_auto_close"
        const val KEY_ACTIVE = "waiting_for_close"
        const val KEY_LAST_CLICK = "last_accessibility_click"
        const val KEY_LAST_RESULT = "last_result"
        const val KEY_AD_PACKAGE = "ad_package"
        private const val WATCH_INTERVAL_MS = 1_000L
        private const val PROFILE_HEARTBEAT_INTERVAL_MS = 30_000L
        private const val TAG = "AdCoin.AutoClose"
    }
}

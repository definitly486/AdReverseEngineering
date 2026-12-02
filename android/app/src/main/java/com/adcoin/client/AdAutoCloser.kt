package com.adcoin.client

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager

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
    @Volatile private var adPackageName: String? = null
    @Volatile private var displayWakeLock: PowerManager.WakeLock? = null

    private val prefs get() = app.getSharedPreferences(PREFS, 0)

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) {
            if (a.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen")) {
                adActivity = a
                val active = prefs.getBoolean(KEY_ACTIVE, false)
                val expectedPackage = adPackageName
                if (active && (expectedPackage == null || a.packageName == expectedPackage)) {
                    if (adPackageName == null) {
                        adPackageName = a.packageName
                        prefs.edit().putString(KEY_AD_PACKAGE, adPackageName).apply()
                    }
                    setAdScreenOn(a, true)
                    acquireDisplayWakeLock()
                    Log.i(TAG, "ad Activity observed: ${a.javaClass.name} package=${a.packageName}; keep-screen-on enabled")
                    // Track the ad Activity only. Do not close a normal,
                    // actively playing ad; the black-content detector owns
                    // the decision to dismiss a black ad window.
                } else {
                    setAdScreenOn(a, false)
                    if (active) {
                        Log.i(TAG, "ignored Activity package=${a.packageName}; expected=$expectedPackage")
                    }
                }
            }
        }

        // Keep the last MAX Activity reference while it is merely paused:
        // timeout recovery brings MainActivity forward before finishing the ad.
        override fun onActivityPaused(a: Activity) { /* retained until destroyed */ }
        override fun onActivityDestroyed(a: Activity) {
            if (a === adActivity) {
                setAdScreenOn(a, false)
                releaseDisplayWakeLock()
                adActivity = null
            }
        }
        override fun onActivityCreated(a: Activity, b: Bundle?) {}
        override fun onActivityStarted(a: Activity) {}
        override fun onActivityStopped(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    }

    init { app.registerActivityLifecycleCallbacks(lifecycle) }

    /**
     * Keep the display awake only while the observed MAX ad session is active.
     * The flag belongs on MAX's own Activity window, so it works in Freeform
     * without a permanent screen wake lock or changing the user's timeout.
     */
    private fun setAdScreenOn(activity: Activity, enabled: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            if (enabled) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }.onFailure {
            Log.w(TAG, "Could not update MAX keep-screen-on flag enabled=$enabled", it)
        }
    }

    /**
     * Keep the physical display awake while MAX is playing an ad.
     * The Activity flag handles normal window policy; this display wake lock
     * is a fallback for Freeform/OEM window-manager behavior.
     */
    @Suppress("DEPRECATION")
    private fun acquireDisplayWakeLock() {
        val current = displayWakeLock
        if (current?.isHeld == true) return
        runCatching {
            val powerManager = app.getSystemService(PowerManager::class.java)
            val wakeLock = powerManager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "${app.packageName}:MAXAdDisplay"
            )
            wakeLock.setReferenceCounted(false)
            wakeLock.acquire()
            displayWakeLock = wakeLock
            Log.i(TAG, "MAX display wake lock acquired")
        }.onFailure {
            Log.e(TAG, "Could not acquire MAX display wake lock", it)
        }
    }

    private fun releaseDisplayWakeLock() {
        displayWakeLock?.let { wakeLock ->
            runCatching {
                if (wakeLock.isHeld) wakeLock.release()
            }.onFailure {
                Log.w(TAG, "Could not release MAX display wake lock", it)
            }
        }
        displayWakeLock = null
    }

    /** Start observing the MAX window; closing is triggered only by black-content detection. */
    fun startWatchingForClose(timeoutMs: Long = 180_000) {
        stop()
        adPackageName = adActivity?.packageName
        prefs.edit()
            .putBoolean(KEY_ACTIVE, true)
            .putLong("armed_at", SystemClock.elapsedRealtime())
            .putLong(KEY_LAST_CLICK, 0L)
            .putBoolean("close_control_clicked", false)
            .putString(KEY_AD_PACKAGE, adPackageName)
            .putString(KEY_LAST_RESULT, "MAX ad window observed; waiting for black-content detection")
            .apply()

        adActivity?.let { activity ->
            if (adPackageName == null || activity.packageName == adPackageName) {
                setAdScreenOn(activity, true)
                acquireDisplayWakeLock()
                Log.i(TAG, "keep-screen-on enabled for active MAX ad package=${activity.packageName}")
            }
        }

        val startedAt = SystemClock.elapsedRealtime()
        onLog("рекламное окно MAX обнаружено; ожидание чёрного контента.")
        Log.i(TAG, "MAX ad observation started; waiting for black-content detection")
        val watcher = object : Runnable {
            override fun run() {
                if (!prefs.getBoolean(KEY_ACTIVE, false)) return
                if (SystemClock.elapsedRealtime() - startedAt >= timeoutMs && adActivity == null) {
                    onLog("MAX Activity не появилась до таймаута; наблюдение остановлено.")
                    stop()
                    return
                }
                main.postDelayed(this, WATCH_INTERVAL_MS)
            }
        }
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
        adActivity?.let { setAdScreenOn(it, false) }
        releaseDisplayWakeLock()
        prefs.edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_AD_PACKAGE)
            .putString(KEY_LAST_RESULT, "diagnostics stopped; no input was sent")
            .apply()
        adPackageName = null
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
        private const val TAG = "AdCoin.AutoClose"
    }
}

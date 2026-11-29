package com.adcoin.client

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.lang.ref.WeakReference

/**
 * Tracks the MAX ad Activity and exposes its package to the AccessibilityService.
 * The service may click an explicit ad close control, but never an advertiser CTA,
 * dispatches gestures, or presses BACK.
 */
class AdAutoCloser(
    private val app: Application,
    private val onLog: (String) -> Unit = {}
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var adActivity: Activity? = null
    private var tick: Runnable? = null
    @Volatile private var adPackageName: String? = null

    private val prefs get() = app.getSharedPreferences(PREFS, 0)

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) {
            if (a.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen")) {
                adActivity = a
                synchronized(trackedActivityLock) {
                    trackedMaxActivity = WeakReference(a)
                }
                if (prefs.getBoolean(KEY_ACTIVE, false)) {
                    val expectedPackage = adPackageName
                    if (expectedPackage == null || a.packageName == expectedPackage) {
                        if (adPackageName == null) {
                            adPackageName = a.packageName
                            prefs.edit().putString(KEY_AD_PACKAGE, adPackageName).apply()
                        }
                        Log.i(TAG, "ad Activity observed: ${a.javaClass.name} package=${a.packageName} taskId=${a.taskId}")
                    } else {
                        Log.i(TAG, "ignored Activity package=${a.packageName}; expected=$expectedPackage")
                    }
                }
            } else if (a is MainActivity) {
                // Keep the host Activity so recovery can prove that MAX is in a
                // different Android task before finishing anything.
                synchronized(trackedActivityLock) {
                    trackedHostActivity = WeakReference(a)
                }
            }
        }

        // Keep the last MAX Activity reference while it is merely paused:
        // timeout recovery brings MainActivity forward before finishing the ad.
        override fun onActivityPaused(a: Activity) { /* retained until destroyed */ }
        override fun onActivityDestroyed(a: Activity) {
            if (a === adActivity) adActivity = null
            synchronized(trackedActivityLock) {
                if (trackedMaxActivity?.get() === a) trackedMaxActivity = null
                if (trackedHostActivity?.get() === a) trackedHostActivity = null
            }
        }
        override fun onActivityCreated(a: Activity, b: Bundle?) {}
        override fun onActivityStarted(a: Activity) {}
        override fun onActivityStopped(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    }

    init { app.registerActivityLifecycleCallbacks(lifecycle) }

    /** Start read-only observation after MAX reports that the ad is displayed. */
    fun startWatchingForClose(timeoutMs: Long = 180_000) {
        stop()
        adPackageName = adActivity?.packageName
        prefs.edit()
            .putBoolean(KEY_ACTIVE, true)
            .putLong("armed_at", SystemClock.elapsedRealtime())
            .putLong(KEY_LAST_CLICK, 0L)
            .putBoolean("close_control_clicked", false)
            .putBoolean("black_screen_detected", false)
            .putFloat("black_screen_ratio", 0f)
            .putBoolean("black_screen_recovery_attempted", false)
            .remove("black_screen_detected_at")
            .putString(KEY_AD_PACKAGE, adPackageName)
            .putString(KEY_LAST_RESULT, "ad control inspection active; only explicit close controls may be clicked")
            .apply()

        val startedAt = SystemClock.elapsedRealtime()
        onLog("реклама открыта; поиск Google Play и кнопки закрытия активирован.")
        Log.i(TAG, "ad control inspection started; only explicit close control clicks are allowed")
        val watcher = object : Runnable {
            override fun run() {
                if (!prefs.getBoolean(KEY_ACTIVE, false)) return
                if (SystemClock.elapsedRealtime() - startedAt >= timeoutMs) {
                    onLog("таймаут диагностики; рекламное окно оставлено открытым.")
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
            if (current != null && !current.isFinishing && !current.isDestroyed) {
                Log.w(TAG, "Finishing stalled MAX Activity: ${current.javaClass.name}")
                current.finish()
            } else {
                Log.w(TAG, "No resumed MAX Activity found to finish")
            }
            stop()
        }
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
        adPackageName = null
        // Keep the last Activity reference until Android reports destruction.
        // The 3-minute observer timeout can coincide with reward-timeout recovery.
    }

    fun dispose() {
        stop()
        app.unregisterActivityLifecycleCallbacks(lifecycle)
    }

    companion object {
        private val trackedActivityLock = Any()
        private var trackedMaxActivity: WeakReference<Activity>? = null
        private var trackedHostActivity: WeakReference<Activity>? = null

        /**
         * Close only the currently tracked AppLovin fullscreen Activity after a
         * confirmed black creative. This is intentionally narrower than BACK or
         * a global task dismissal and leaves AdReverse's own Activity untouched.
         */
        fun forceCloseTrackedActivity(expectedPackage: String, reason: String): Boolean {
            val (target, host) = synchronized(trackedActivityLock) {
                trackedMaxActivity?.get() to trackedHostActivity?.get()
            }

            if (target == null) {
                Log.w(TAG, "black-screen recovery skipped: no tracked MAX Activity")
                return false
            }
            if (host == null || host.isFinishing || host.isDestroyed) {
                Log.w(TAG, "black-screen recovery skipped: host MainActivity is unavailable")
                return false
            }
            if (target.packageName != expectedPackage ||
                !target.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen")
            ) {
                Log.w(TAG, "black-screen recovery skipped: tracked Activity/package mismatch")
                return false
            }

            // Never finish an Activity if Android placed it in the same task as
            // AdReverse's MainActivity. In that case finishing the task root can
            // make the whole app disappear from the screen.
            val adTaskId = target.taskId
            val hostTaskId = host.taskId
            if (adTaskId == hostTaskId) {
                Log.e(
                    TAG,
                    "black-screen recovery BLOCKED: MAX and MainActivity share taskId=$adTaskId"
                )
                return false
            }

            Handler(Looper.getMainLooper()).post {
                // Re-check identity and task separation on the main thread immediately
                // before finishing, because Activity/task state may have changed.
                val currentHost = synchronized(trackedActivityLock) {
                    trackedHostActivity?.get()
                }
                if (target.isFinishing || target.isDestroyed) {
                    Log.i(TAG, "black-screen recovery skipped: MAX Activity already finishing/destroyed")
                    return@post
                }
                if (currentHost == null || currentHost.isFinishing || currentHost.isDestroyed ||
                    target.taskId == currentHost.taskId ||
                    target.packageName != expectedPackage ||
                    !target.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen")
                ) {
                    Log.e(TAG, "black-screen recovery BLOCKED: task or Activity identity changed before finish")
                    return@post
                }

                Log.w(
                    TAG,
                    "closing MAX Activity only: ${target.javaClass.name}; " +
                        "adTaskId=${target.taskId} hostTaskId=${currentHost.taskId}; reason=$reason"
                )
                target.finish()
                target.getSharedPreferences(PREFS, 0).edit()
                    .putBoolean(KEY_ACTIVE, false)
                    .remove(KEY_AD_PACKAGE)
                    .putString(KEY_LAST_RESULT, "black-screen recovery: $reason")
                    .putBoolean("black_screen_recovery_attempted", true)
                    .apply()
            }
            return true
        }

        const val PREFS = "ad_auto_close"
        const val KEY_ACTIVE = "waiting_for_close"
        const val KEY_LAST_CLICK = "last_accessibility_click"
        const val KEY_LAST_RESULT = "last_result"
        const val KEY_AD_PACKAGE = "ad_package"
        private const val WATCH_INTERVAL_MS = 1_000L
        private const val TAG = "AdCoin.AutoClose"
    }
}

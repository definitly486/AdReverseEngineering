package com.adcoin.client

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.WindowManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.SurfaceView
import android.view.TextureView
import android.util.Log

/**
 * Keeps the user-started infinite-view session visible to Android while the
 * app is backgrounded. MAX itself remains owned by its Activity and cannot
 * be driven by this service.
 */
class BackgroundViewingService : Service() {

    private var modeWakeLock: PowerManager.WakeLock? = null
    private val watchdogHandler = Handler(Looper.getMainLooper())
    @Volatile private var maxAdActivity: Activity? = null
    private val videoMaskWindows = java.util.IdentityHashMap<View, View>()

    private val activityLifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (activity.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen")) {
                maxAdActivity = activity
                Log.i(TAG, "Watchdog tracked MAX Activity: ${activity.javaClass.name}")
                if (sessionPrefs().getBoolean(KEY_HIDE_AD_VIDEO, false)) {
                    hideAdVideoSurfaces(activity)
                }
            }
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (activity === maxAdActivity) {
                maxAdActivity = null
                restoreAdVideoSurfaces()
            }
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    }

    private val watchdog = object : Runnable {
        override fun run() {
            val prefs = sessionPrefs()
            val adActive = prefs.getBoolean(KEY_AD_ACTIVE, false)
            val adPending = prefs.getBoolean(KEY_AD_PENDING, false)
            if (adActive && prefs.getBoolean(KEY_HIDE_AD_VIDEO, false)) {
                maxAdActivity?.let(::hideAdVideoSurfaces)
            } else if (!prefs.getBoolean(KEY_HIDE_AD_VIDEO, false)) {
                restoreAdVideoSurfaces()
            }
            if (!prefs.getBoolean(KEY_INFINITE_MODE, false) && !adActive && !adPending) {
                restoreAdVideoSurfaces()
                Log.i(TAG, "Watchdog idle: no active ad and infinite mode is disabled")
                stopSelf()
                return
            }

            val displayedAt = prefs.getLong(KEY_LAST_REWARD_AT, 0L)
            val elapsed = if (displayedAt > 0L) System.currentTimeMillis() - displayedAt else 0L
            if (adActive && displayedAt > 0L && elapsed >= AD_DISPLAY_TIMEOUT_MS) {
                prefs.edit()
                .putBoolean(KEY_AD_ACTIVE, false)
                .putBoolean(KEY_AD_PENDING, false)
                .putBoolean(KEY_HIDE_AD_VIDEO, false)
                .apply()
                restoreAdVideoSurfaces()
                Log.e(TAG, "AD_DISPLAY_TIMEOUT: elapsed=${elapsed}ms; forcing MAX Activity close")

                val ad = maxAdActivity ?: (application as? AdCoinApplication)?.currentMaxAdActivity
                if (ad == null || ad.isFinishing || ad.isDestroyed) {
                    Log.e(TAG, "AD_DISPLAY_TIMEOUT: no live MAX Activity reference to finish")
                }

                // Bring AdReverse forward while the MAX Activity is still visible.
                // Then finish MAX, avoiding a background-activity launch after its task disappears.
                runCatching {
                    startActivity(
                        Intent(this@BackgroundViewingService, MainActivity::class.java).apply {
                            addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                            )
                        }
                    )
                }.onFailure { Log.e(TAG, "Unable to reopen MainActivity after ad timeout", it) }

                if (ad != null && !ad.isFinishing && !ad.isDestroyed) {
                    watchdogHandler.postDelayed({
                        if (!ad.isFinishing && !ad.isDestroyed) {
                            Log.w(TAG, "Finishing timed-out MAX Activity: ${ad.javaClass.name}")
                            ad.finish()
                        }
                    }, 250L)
                }
            }
            if (prefs.getBoolean(KEY_INFINITE_MODE, false) ||
                prefs.getBoolean(KEY_AD_ACTIVE, false) ||
                prefs.getBoolean(KEY_AD_PENDING, false)
            ) {
                watchdogHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        application.registerActivityLifecycleCallbacks(activityLifecycle)
        // The Application tracker is registered before any Activity, so recover
        // a MAX Activity that resumed just before this service was created.
        val currentAd = (application as? AdCoinApplication)?.currentMaxAdActivity
        if (currentAd != null) {
            maxAdActivity = currentAd
            if (sessionPrefs().getBoolean(KEY_HIDE_AD_VIDEO, false)) {
                hideAdVideoSurfaces(currentAd)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = sessionPrefs()
        if (!prefs.getBoolean(KEY_INFINITE_MODE, false) &&
            !prefs.getBoolean(KEY_AD_ACTIVE, false) &&
            !prefs.getBoolean(KEY_AD_PENDING, false)
        ) {
            Log.i(TAG, "Service start ignored: no active ad or infinite session")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        Log.i(TAG, "Watchdog service started: infinite=${prefs.getBoolean(KEY_INFINITE_MODE, false)} adActive=${prefs.getBoolean(KEY_AD_ACTIVE, false)} displayedAt=${prefs.getLong(KEY_LAST_REWARD_AT, 0L)}")
        acquireSessionWakeLock()
        watchdogHandler.removeCallbacks(watchdog)
        watchdogHandler.post(watchdog)

        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (error: Exception) {
            Log.e(TAG, "Unable to start foreground session service", error)
            releaseModeWakeLock()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Do not stop: the user explicitly enabled an ongoing session.
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        watchdogHandler.removeCallbacks(watchdog)
        application.unregisterActivityLifecycleCallbacks(activityLifecycle)
        restoreAdVideoSurfaces()
        maxAdActivity = null
        releaseModeWakeLock()
        super.onDestroy()
        Log.i(TAG, "background session service stopped")
    }

    /**
     * Covers each MAX video renderer with a small, non-touchable system overlay.
     * This works even when SurfaceView is composed in a separate SurfaceFlinger
     * layer and ignores View.alpha. The underlying player is never paused,
     * detached, hidden, or resized; MAX controls and the Freeform caption stay
     * outside the mask.
     */
    private fun hideAdVideoSurfaces(activity: Activity) {
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Log.e(TAG, "VIDEO_MASK_UNAVAILABLE: draw-over-other-apps permission is missing")
            return
        }
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        content.post {
            var attempt = 0
            val scan = object : Runnable {
                override fun run() {
                    if (activity.isFinishing || activity.isDestroyed ||
                        !sessionPrefs().getBoolean(KEY_HIDE_AD_VIDEO, false)
                    ) return

                    val windowManager = getSystemService(WindowManager::class.java)
                    val seen = java.util.Collections.newSetFromMap(
                        java.util.IdentityHashMap<View, Boolean>()
                    )
                    var found = 0

                    fun visit(view: View) {
                        if ((view is SurfaceView || view is TextureView) &&
                            view.isAttachedToWindow && view.width > 0 && view.height > 0
                        ) {
                            seen.add(view)
                            val position = IntArray(2)
                            view.getLocationOnScreen(position)
                            val mask = videoMaskWindows[view] ?: View(this@BackgroundViewingService).apply {
                                setBackgroundColor(Color.BLACK)
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                isFocusable = false
                                isClickable = false
                            }.also { videoMaskWindows[view] = it }

                            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            } else {
                                @Suppress("DEPRECATION")
                                WindowManager.LayoutParams.TYPE_PHONE
                            }
                            val params = WindowManager.LayoutParams(
                                view.width,
                                view.height,
                                type,
                                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                                PixelFormat.OPAQUE
                            ).apply {
                                gravity = Gravity.TOP or Gravity.LEFT
                                x = position[0]
                                y = position[1]
                                alpha = 1f
                                title = "AdReverse MAX video mask"
                            }

                            runCatching {
                                if (mask.parent == null) {
                                    windowManager.addView(mask, params)
                                } else {
                                    windowManager.updateViewLayout(mask, params)
                                }
                                found++
                                Log.i(
                                    TAG,
                                    "MAX_VIDEO_MASK_WINDOW class=\${view.javaClass.name} " +
                                        "bounds=\${position[0]},\${position[1]} \${view.width}x\${view.height}"
                                )
                            }.onFailure {
                                Log.e(TAG, "Unable to place MAX video mask", it)
                            }
                        }
                        if (view is ViewGroup) {
                            for (index in 0 until view.childCount) visit(view.getChildAt(index))
                        }
                    }

                    visit(content)

                    // Remove masks whose renderer was detached/replaced by MAX.
                    val stale = videoMaskWindows.keys.filter { it !in seen }
                    stale.forEach { renderer ->
                        videoMaskWindows.remove(renderer)?.let { mask ->
                            runCatching { windowManager.removeViewImmediate(mask) }
                        }
                    }

                    Log.i(TAG, "MAX_VIDEO_MASK_SCAN attempt=$attempt found=$found activeMasks=\${videoMaskWindows.size}")
                    attempt++
                    if (attempt < 32) content.postDelayed(this, 250L)
                }
            }
            content.post(scan)
        }
    }

    private fun restoreAdVideoSurfaces() {
        if (videoMaskWindows.isEmpty()) return
        val windowManager = getSystemService(WindowManager::class.java)
        val count = videoMaskWindows.size
        videoMaskWindows.values.forEach { mask ->
            runCatching { windowManager.removeViewImmediate(mask) }
                .onFailure { Log.w(TAG, "Could not remove MAX video mask", it) }
        }
        videoMaskWindows.clear()
        Log.i(TAG, "MAX_VIDEO_MASK_WINDOWS_REMOVED count=$count")
    }

    /**
     * Keep the display on for the entire user-started session. A PARTIAL_WAKE_LOCK
     * only keeps the CPU awake and still allows Android to turn the screen off.
     * SCREEN_BRIGHT_WAKE_LOCK also wakes the display if it was already asleep.
     */
    @Suppress("DEPRECATION")
    private fun acquireSessionWakeLock() {
        releaseModeWakeLock()
        val powerManager = getSystemService(PowerManager::class.java)
        val screenWakeLock = powerManager.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "${packageName}:AdReverseKeepScreenOn"
        )
        try {
            screenWakeLock.setReferenceCounted(false)
            screenWakeLock.acquire()
            modeWakeLock = screenWakeLock
            Log.i(TAG, "Screen wake lock acquired; display will remain on during the active session")
        } catch (error: Exception) {
            Log.e(TAG, "Could not acquire screen wake lock", error)
            runCatching { if (screenWakeLock.isHeld) screenWakeLock.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseModeWakeLock() {
        modeWakeLock?.let { wakeLock ->
            runCatching { if (wakeLock.isHeld) wakeLock.release() }
                .onFailure { Log.w(TAG, "Could not release screen wake lock", it) }
        }
        modeWakeLock = null
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("AdReverse · контроль рекламы")
            .setContentText("Контроль активного рекламного окна MAX и бесконечного просмотра.")
            .setContentIntent(openApp)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Фоновый просмотр AdReverse",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Показывает состояние включённой сессии бесконечного просмотра"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun sessionPrefs() =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

    companion object {
        private const val TAG = "AdReverse.Background"
        private const val CHANNEL_ID = "adreverse_background_session"
        private const val NOTIFICATION_ID = 7401
        const val PREFS_NAME = "adreverse_background_session"
        const val KEY_INFINITE_MODE = "infinite_mode"
        const val KEY_VIDEOS_COMPLETED = "videos_completed"
        const val KEY_LAST_REWARD_AT = "last_reward_at"
        const val KEY_AD_ACTIVE = "ad_active"
        const val KEY_AD_PENDING = "ad_pending"
        const val KEY_HIDE_AD_VIDEO = "hide_ad_video"
        private const val AD_DISPLAY_TIMEOUT_MS = 90_000L
        private const val WATCHDOG_INTERVAL_MS = 1_000L

        fun start(context: android.content.Context) {
            val intent = Intent(context, BackgroundViewingService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (error: Exception) {
                Log.e(TAG, "Could not request foreground service start", error)
            }
        }

        fun onAdShowRequested(context: android.content.Context, hideVideo: Boolean = false) {
            val prefs = context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            prefs.edit()
                .putBoolean(KEY_AD_PENDING, true)
                .putBoolean(KEY_HIDE_AD_VIDEO, hideVideo)
                .apply()
            Log.i(TAG, "MAX show requested; starting watchdog before fullscreen Activity launch")
            start(context)
        }

        fun onAdDisplayed(context: android.content.Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val displayedAt = System.currentTimeMillis()
            prefs.edit()
                .putLong(KEY_LAST_REWARD_AT, displayedAt)
                .putBoolean(KEY_AD_ACTIVE, true)
                .putBoolean(KEY_AD_PENDING, false)
                .apply()
            Log.i(TAG, "MAX ad display recorded; 90-second watchdog armed at $displayedAt")
            start(context)
        }

        fun onAdHidden(context: android.content.Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            prefs.edit()
                .putBoolean(KEY_AD_ACTIVE, false)
                .putBoolean(KEY_AD_PENDING, false)
                .putBoolean(KEY_HIDE_AD_VIDEO, false)
                .apply()
            Log.i(TAG, "MAX ad hidden; active display timer cleared")
            if (!prefs.getBoolean(KEY_INFINITE_MODE, false)) stop(context)
        }

        /**
         * Called when the user brings AdReverse's own window to the foreground.
         * Stop masking MAX's renderer without closing the ad or changing its
         * playback/callback lifecycle.
         */
        fun onMainActivityForegrounded(context: android.content.Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_HIDE_AD_VIDEO, false)) return
            prefs.edit().putBoolean(KEY_HIDE_AD_VIDEO, false).apply()
            Log.i(TAG, "AdReverse window focused; MAX video masking disabled")
            if (prefs.getBoolean(KEY_AD_ACTIVE, false) ||
                prefs.getBoolean(KEY_AD_PENDING, false) ||
                prefs.getBoolean(KEY_INFINITE_MODE, false)
            ) {
                start(context)
            }
        }

        fun stop(context: android.content.Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_AD_ACTIVE, false) ||
                prefs.getBoolean(KEY_AD_PENDING, false)
            ) {
                Log.i(TAG, "Keeping watchdog alive: a MAX ad is still displayed")
                return
            }
            context.stopService(Intent(context, BackgroundViewingService::class.java))
        }
    }
}

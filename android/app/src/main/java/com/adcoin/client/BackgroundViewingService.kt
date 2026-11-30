package com.adcoin.client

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
import android.util.Log

/**
 * Keeps the user-started infinite-view session visible to Android while the
 * app is backgrounded. MAX itself remains owned by its Activity and cannot
 * be driven by this service.
 */
class BackgroundViewingService : Service() {

    private var modeWakeLock: PowerManager.WakeLock? = null
    private var displayWakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!sessionPrefs().getBoolean(KEY_INFINITE_MODE, false)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        applyScreenPowerMode()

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
            releaseDisplayWakeLock()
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
        releaseModeWakeLock()
        releaseDisplayWakeLock()
        super.onDestroy()
        Log.i(TAG, "background session service stopped")
    }

    /**
     * Keep CPU work alive in either mode.
     *
     * DIM additionally holds the display in Android's dimmed-on state. This is
     * deliberately separate from the Activity window flag: it protects the
     * display during long-running Freeform/MAX sessions even if Android
     * temporarily stops treating one of those windows as resumed.
     *
     * SCREEN_OFF keeps only the CPU wake lock and lets the display turn off.
     */
    private fun applyScreenPowerMode() {
        releaseModeWakeLock()
        releaseDisplayWakeLock()

        val powerManager = getSystemService(PowerManager::class.java)
        val mode = sessionPrefs().getString(KEY_SCREEN_MODE, SCREEN_MODE_DIM)
            ?: SCREEN_MODE_DIM

        val cpuWakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "${packageName}:FreeformSession"
        )
        try {
            cpuWakeLock.setReferenceCounted(false)
            cpuWakeLock.acquire()
            modeWakeLock = cpuWakeLock
            Log.i(TAG, "CPU wake lock acquired")
        } catch (error: Exception) {
            Log.e(TAG, "Could not acquire CPU wake lock", error)
            runCatching { if (cpuWakeLock.isHeld) cpuWakeLock.release() }
        }

        if (mode == SCREEN_MODE_DIM) {
            @Suppress("DEPRECATION")
            val screenWakeLock = powerManager.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK,
                "${packageName}:DimDisplay"
            )
            try {
                screenWakeLock.setReferenceCounted(false)
                screenWakeLock.acquire()
                displayWakeLock = screenWakeLock
                Log.i(TAG, "Display wake lock acquired for DIM mode")
            } catch (error: Exception) {
                Log.e(TAG, "Could not acquire DIM display wake lock", error)
                runCatching { if (screenWakeLock.isHeld) screenWakeLock.release() }
            }
        } else {
            Log.i(TAG, "Display wake lock not used for screen-off mode")
        }
    }

    private fun releaseModeWakeLock() {
        modeWakeLock?.let { wakeLock ->
            runCatching { if (wakeLock.isHeld) wakeLock.release() }
                .onFailure { Log.w(TAG, "Could not release CPU wake lock", it) }
        }
        modeWakeLock = null
    }

    private fun releaseDisplayWakeLock() {
        displayWakeLock?.let { wakeLock ->
            runCatching { if (wakeLock.isHeld) wakeLock.release() }
                .onFailure { Log.w(TAG, "Could not release display wake lock", it) }
        }
        displayWakeLock = null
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
            .setContentTitle("AdReverse · бесконечный просмотр")
            .setContentText("Сессия сохранена. Для следующего полноэкранного показа MAX вернитесь в AdReverse.")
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
        const val KEY_SCREEN_MODE = "screen_power_mode"
        const val SCREEN_MODE_DIM = "dim"
        const val SCREEN_MODE_OFF = "screen_off"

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

        fun stop(context: android.content.Context) {
            context.stopService(Intent(context, BackgroundViewingService::class.java))
        }
    }
}

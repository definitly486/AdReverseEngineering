package com.adcoin.client

import android.content.Context
import android.provider.Settings
import android.util.Log
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/**
 * Bridges only the ad-watch control state from a managed-profile app process
 * to the AccessibilityService bound in the parent user.
 *
 * Settings.Global is device-wide; writes are performed by the authorized
 * Shizuku shell. Detection results and click cooldowns remain service-local.
 */
internal object ProfileAdWatchState {
    private const val TAG = "AdCoin.ProfileBridge"

    private const val GLOBAL_ACTIVE = "adreverse_accessibility_watch_active"
    private const val GLOBAL_ARMED_AT = "adreverse_accessibility_watch_armed_at"
    private const val GLOBAL_AD_PACKAGE = "adreverse_accessibility_watch_package"
    private const val MAX_WATCH_AGE_MS = 180_000L

    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "adreverse-profile-state").apply { isDaemon = true }
    }

    fun isActive(context: Context): Boolean {
        if (Settings.Global.getInt(context.contentResolver, GLOBAL_ACTIVE, 0) != 1) return false
        val startedAt = armedAt(context)
        // A killed app process cannot run AdAutoCloser's timeout callback.
        // Expire the shared flag defensively so the service cannot stay armed forever.
        return startedAt == 0L ||
            android.os.SystemClock.elapsedRealtime() - startedAt < MAX_WATCH_AGE_MS
    }

    fun armedAt(context: Context): Long =
        Settings.Global.getLong(context.contentResolver, GLOBAL_ARMED_AT, 0L)

    fun adPackage(context: Context): String? =
        Settings.Global.getString(context.contentResolver, GLOBAL_AD_PACKAGE)
            ?.takeIf { it.isNotBlank() }

    fun publish(active: Boolean, armedAt: Long, adPackage: String?) {
        val safePackage = adPackage?.takeIf { it.matches(Regex("[A-Za-z0-9_.]+")) }.orEmpty()
        writer.execute {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    Log.e(TAG, "Cannot publish ad-watch state: Shizuku unavailable or permission missing")
                    return@execute
                }

                val activeValue = if (active) "1" else "0"
                val armedValue = armedAt.coerceAtLeast(0L).toString()
                val command = """
                    settings put global $GLOBAL_ACTIVE '$activeValue' || exit 10
                    settings put global $GLOBAL_ARMED_AT '$armedValue' || exit 11
                    settings put global $GLOBAL_AD_PACKAGE '$safePackage' || exit 12
                    echo PROFILE_AD_WATCH_STATE_UPDATED
                """.trimIndent()

                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                if (exitCode == 0) {
                    Log.i(TAG, "published active=$active armedAt=$armedValue package=$safePackage")
                } else {
                    Log.e(TAG, "state publish failed exit=$exitCode output=$output")
                }
            } catch (error: Exception) {
                Log.e(TAG, "Unable to publish ad-watch state", error)
            }
        }
    }
}

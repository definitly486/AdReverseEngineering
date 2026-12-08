package com.adcoin.client

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/**
 * Bridges independent ad-watch state slots from every profile to the
 * AccessibilityService bound in the parent user.
 *
 * Settings.Global is device-wide. Each Android user writes only its own
 * namespaced slot, so stopping one profile cannot disarm another profile.
 */
internal object ProfileAdWatchState {
    private const val TAG = "AdCoin.ProfileBridge"

    private const val GLOBAL_ACTIVE = "adreverse_accessibility_watch_active"
    private const val GLOBAL_ARMED_AT = "adreverse_accessibility_watch_armed_at"
    private const val GLOBAL_AD_PACKAGE = "adreverse_accessibility_watch_package"
    private const val GLOBAL_HEARTBEAT = "adreverse_accessibility_watch_heartbeat"
    private const val MAX_WATCH_AGE_MS = 180_000L

    data class WatchState(
        val userId: Int,
        val active: Boolean,
        val armedAt: Long,
        val adPackage: String?
    )

    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "adreverse-profile-state").apply { isDaemon = true }
    }

    private fun key(base: String, userId: Int) = "${base}_u${userId}"

    /**
     * Return active watch slots for this user and its associated profiles.
     * UserManager supplies the profile group; the service does not assume
     * that the managed profile has a fixed user ID.
     */
    fun activeStates(context: Context): List<WatchState> {
        val currentUserId = Process.myUid() / 100000
        val userIds: MutableSet<Int> = runCatching {
            val userManager = context.getSystemService(UserManager::class.java)
            val profiles: List<android.os.UserHandle> = userManager?.userProfiles ?: emptyList()
            profiles.mapNotNull { profile: android.os.UserHandle ->
                runCatching {
                    val method = android.os.UserHandle::class.java.getMethod("getIdentifier")
                    method.invoke(profile) as? Int
                }.getOrNull() ?: Regex("UserHandle\\{(\\d+)\\}")
                    .find(profile.toString())
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull()
            }.toMutableSet().apply { add(currentUserId) }
        }.getOrElse { mutableSetOf(currentUserId) }

        val now = SystemClock.elapsedRealtime()
        return userIds.mapNotNull { userId ->
            val active = Settings.Global.getInt(
                context.contentResolver, key(GLOBAL_ACTIVE, userId), 0
            ) == 1
            if (!active) return@mapNotNull null

            val startedAt = Settings.Global.getLong(
                context.contentResolver, key(GLOBAL_ARMED_AT, userId), 0L
            )
            val heartbeatAt = Settings.Global.getLong(
                context.contentResolver, key(GLOBAL_HEARTBEAT, userId), startedAt
            )
            val lastSeenAt = heartbeatAt.takeIf { it > 0L } ?: startedAt
            if (lastSeenAt != 0L && now - lastSeenAt >= MAX_WATCH_AGE_MS) {
                Log.w(TAG, "watch slot expired userId=$userId armedAt=$startedAt heartbeatAt=$lastSeenAt")
                return@mapNotNull null
            }

            val adPackage = Settings.Global.getString(
                context.contentResolver, key(GLOBAL_AD_PACKAGE, userId)
            )?.takeIf { it.isNotBlank() }

            WatchState(userId, true, startedAt, adPackage)
        }
    }

    fun isActive(context: Context): Boolean = activeStates(context).isNotEmpty()

    fun armedAt(context: Context): Long =
        activeStates(context).minOfOrNull { it.armedAt.takeIf { value -> value > 0L } ?: Long.MAX_VALUE }
            ?.takeIf { it != Long.MAX_VALUE } ?: 0L

    fun adPackage(context: Context): String? =
        activeStates(context).firstNotNullOfOrNull { it.adPackage }

    fun publish(active: Boolean, armedAt: Long, adPackage: String?) {
        val userId = Process.myUid() / 100000
        val safePackage = adPackage?.takeIf { it.matches(Regex("[A-Za-z0-9_.]+")) }.orEmpty()
        writer.execute {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    Log.e(TAG, "Cannot publish ad-watch state: Shizuku unavailable or permission missing userId=$userId")
                    return@execute
                }

                val activeValue = if (active) "1" else "0"
                val armedValue = armedAt.coerceAtLeast(0L).toString()
                val activeKey = key(GLOBAL_ACTIVE, userId)
                val armedKey = key(GLOBAL_ARMED_AT, userId)
                val packageKey = key(GLOBAL_AD_PACKAGE, userId)
                val heartbeatKey = key(GLOBAL_HEARTBEAT, userId)
                val heartbeatValue = if (active) SystemClock.elapsedRealtime().toString() else "0"
                val command = """
                    settings put global $activeKey '$activeValue' || exit 10
                    settings put global $armedKey '$armedValue' || exit 11
                    settings put global $packageKey '$safePackage' || exit 12
                    settings put global $heartbeatKey '$heartbeatValue' || exit 13
                    echo PROFILE_AD_WATCH_STATE_UPDATED userId=$userId
                """.trimIndent()

                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                if (exitCode == 0) {
                    Log.i(TAG, "published userId=$userId active=$active armedAt=$armedValue package=$safePackage")
                } else {
                    Log.e(TAG, "state publish failed userId=$userId exit=$exitCode output=$output")
                }
            } catch (error: Exception) {
                Log.e(TAG, "Unable to publish ad-watch state userId=$userId", error)
            }
        }
    }
}

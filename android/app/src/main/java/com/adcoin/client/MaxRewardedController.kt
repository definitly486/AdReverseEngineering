package com.adcoin.client

import android.app.Activity
import android.util.Log
import com.applovin.mediation.MaxAd
import com.applovin.mediation.MaxError
import com.applovin.mediation.MaxReward
import com.applovin.mediation.MaxRewardedAdListener
import com.applovin.mediation.ads.MaxRewardedAd
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import android.os.Handler
import android.os.Looper

class MaxRewardedController(
    private val activity: Activity,
    private val adUnitId: String,
    private val onRewardGranted: (MaxReward) -> Unit,
    private val onAdLoaded: () -> Unit,
    private val onAdHidden: () -> Unit,
    private val onAdDisplayed: () -> Unit,
    private val autoCloser: AdAutoCloser? = null
) : MaxRewardedAdListener {

    private val rewardedAd: MaxRewardedAd = MaxRewardedAd.getInstance(adUnitId, activity)
    private val isShowing = AtomicBoolean(false)
    private val loadInFlight = AtomicBoolean(false)
    private val recovering = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    private var loadRetryAttempt = 0
    private var loadRetry: Runnable? = null

    init {
        rewardedAd.setListener(this)
        requestLoad()
    }

    fun load() {
        main.post { requestLoad() }
    }

    private fun requestLoad() {
        if (rewardedAd.isReady) {
            loadInFlight.set(false)
            return
        }
        if (!loadInFlight.compareAndSet(false, true)) {
            Log.d("AdCoin.MaxRewarded", "Load already in progress; skip duplicate request")
            return
        }
        Log.i("AdCoin.MaxRewarded", "Requesting rewarded ad load")
        rewardedAd.loadAd()
    }

    private fun scheduleLoadRetry(reason: String) {
        loadRetry?.let(main::removeCallbacks)
        loadRetryAttempt = (loadRetryAttempt + 1).coerceAtMost(5)
        val delayMs = longArrayOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L)[loadRetryAttempt - 1]
        Log.w("AdCoin.MaxRewarded", "Retry ad load in ${delayMs}ms: $reason")
        loadRetry = Runnable { requestLoad() }
        main.postDelayed(loadRetry!!, delayMs)
    }

    fun isReady(): Boolean = rewardedAd.isReady

    /**
     * Recover from a MAX fullscreen Activity that remained open without a
     * server-confirmed AdCoin reward. Finish only that ad Activity, then reload.
     */
    fun recoverAfterTimeout() {
        if (!recovering.compareAndSet(false, true)) {
            Log.w("AdCoin.MaxRewarded", "Recovery already in progress; ignore duplicate request")
            return
        }
        Log.w("AdCoin.MaxRewarded", "Recovering stalled MAX ad after reward timeout")
        isShowing.set(false)
        loadRetry?.let(main::removeCallbacks)
        loadRetry = null
        loadInFlight.set(false)

        val reload: () -> Unit = {
            main.postDelayed({
                if (rewardedAd.isReady) {
                    recovering.set(false)
                    Log.i("AdCoin.MaxRewarded", "Rewarded ad already ready after Activity close")
                    onAdLoaded()
                } else {
                    requestLoad()
                }
            }, 900L)
            Unit
        }

        if (autoCloser != null) {
            autoCloser.forceCloseAdActivity(reload)
        } else {
            reload()
        }
    }

    /**
     * Ищет доступные приложению локальные видеофайлы.
     *
     * MAX не предоставляет публичный API для получения URL/потока рекламного
     * ролика. Поэтому поиск ограничен файлами, которые Android разрешает читать
     * нашему приложению; приватное хранилище других приложений и защищённые
     * DRM-потоки таким способом недоступны.
     */
    fun getLatestVideoFile(): File? {
        val roots = listOfNotNull(
            activity.cacheDir,
            activity.codeCacheDir,
            activity.noBackupFilesDir,
            activity.filesDir,
            activity.externalCacheDir,
            activity.getExternalFilesDir(null)
        ).distinctBy { it.absolutePath }

        val queue = ArrayDeque<Pair<File, Int>>()
        roots.filter { it.exists() && it.canRead() }.forEach { queue.add(it to 0) }

        var inspected = 0
        var latest: File? = null
        var latestModified = Long.MIN_VALUE
        var videoCandidates = 0
        var streamManifests = 0

        while (queue.isNotEmpty() && inspected < MAX_SCAN_ENTRIES) {
            val (current, depth) = queue.removeFirst()
            inspected++

            if (current.isDirectory) {
                if (depth >= MAX_SCAN_DEPTH || !current.canRead()) continue
                val children = try {
                    current.listFiles()
                } catch (error: SecurityException) {
                    Log.d(LOG_TAG, "Skip unreadable directory: ${current.name}")
                    null
                }
                children?.forEach { child ->
                    if (child.isDirectory) {
                        queue.add(child to depth + 1)
                    } else if (child.isFile && child.canRead()) {
                        queue.add(child to depth + 1)
                    }
                }
                continue
            }

            val name = current.name.lowercase()
            if (name.endsWith(".m3u8") || name.endsWith(".mpd")) {
                streamManifests++
                Log.d(LOG_TAG, "Found cached stream manifest (not necessarily playable): ${current.absolutePath}")
                continue
            }

            if (!isVideoCandidate(current)) continue
            videoCandidates++

            val modified = current.lastModified()
            if (modified > latestModified) {
                latestModified = modified
                latest = current
            }
        }

        Log.i(
            LOG_TAG,
            "Media scan: inspected=$inspected videoCandidates=$videoCandidates " +
                "streamManifests=$streamManifests selected=${latest?.absolutePath ?: "none"}"
        )
        return latest
    }

    /**
     * Проверяет расширение и сигнатуру контейнера. Это находит MP4/WebM/3GP
     * даже если SDK сохранил файл без расширения, и отсекает случайные .dat.
     */
    private fun isVideoCandidate(file: File): Boolean {
        if (file.length() < MIN_VIDEO_BYTES) return false

        return try {
            java.io.RandomAccessFile(file, "r").use { input ->
                if (input.length() < 12L) return false
                val header = ByteArray(16)
                input.readFully(header, 0, minOf(header.size.toLong(), input.length()).toInt())

                val isIsoBmff =
                    header[4] == 'f'.code.toByte() &&
                    header[5] == 't'.code.toByte() &&
                    header[6] == 'y'.code.toByte() &&
                    header[7] == 'p'.code.toByte()
                val isWebm =
                    header[0] == 0x1A.toByte() &&
                    header[1] == 0x45.toByte() &&
                    header[2] == 0xDF.toByte() &&
                    header[3] == 0xA3.toByte()
                val isAvi =
                    header[0] == 'R'.code.toByte() &&
                    header[1] == 'I'.code.toByte() &&
                    header[2] == 'F'.code.toByte() &&
                    header[3] == 'F'.code.toByte() &&
                    header[8] == 'A'.code.toByte() &&
                    header[9] == 'V'.code.toByte() &&
                    header[10] == 'I'.code.toByte()
                val extension = file.extension.lowercase()
                val knownVideoExtension = extension in setOf(
                    "mp4", "m4v", "3gp", "webm", "mov", "avi"
                )

                isIsoBmff || isWebm || isAvi ||
                    (knownVideoExtension && file.length() >= MIN_VIDEO_BYTES)
            }
        } catch (error: Exception) {
            Log.d(LOG_TAG, "Cannot inspect media candidate ${file.name}: ${error.message}")
            false
        }
    }

    private companion object {
        const val LOG_TAG = "AdCoin.MaxRewarded.MediaScan"
        const val MAX_SCAN_ENTRIES = 2500
        const val MAX_SCAN_DEPTH = 10
        const val MIN_VIDEO_BYTES = 32L * 1024L
    }

    fun show(): Boolean {
        if (rewardedAd.isReady && isShowing.compareAndSet(false, true)) {
            autoCloser?.startWatchingForClose()
            rewardedAd.showAd()
            return true
        }
        return false
    }

    override fun onAdLoaded(ad: MaxAd) {
        Log.i("AdCoin.MaxRewarded", "Ad loaded")
        loadInFlight.set(false)
        loadRetryAttempt = 0
        recovering.set(false)
        onAdLoaded()
    }

    override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
        Log.e("AdCoin.MaxRewarded", "Ad load failed: ${error.message}")
        loadInFlight.set(false)
        isShowing.set(false)
        scheduleLoadRetry(error.message ?: "unknown load error")
    }

    override fun onAdDisplayed(ad: MaxAd) {
        Log.i("AdCoin.MaxRewarded", "Ad displayed")
        onAdDisplayed()
    }

    override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {
        Log.e("AdCoin.MaxRewarded", "Ad display failed: ${error.message}")
        isShowing.set(false)
        autoCloser?.stop() // Исправлено: было disarm()
        onAdHidden()
    }

    override fun onAdHidden(ad: MaxAd) {
        Log.i("AdCoin.MaxRewarded", "Ad hidden")
        isShowing.set(false)
        autoCloser?.stop()
        onAdHidden()
        requestLoad()
    }

    override fun onAdClicked(ad: MaxAd) {
        Log.i("AdCoin.MaxRewarded", "Ad clicked")
    }

    override fun onUserRewarded(ad: MaxAd, reward: MaxReward) {
        Log.i("AdCoin.MaxRewarded", "User rewarded: ${reward.label} - ${reward.amount}")
        onRewardGranted(reward)
    }
}

package com.adcoin.client

import android.app.Activity
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.applovin.mediation.MaxAd
import com.applovin.mediation.MaxError
import com.applovin.mediation.MaxReward
import com.applovin.mediation.MaxRewardedAdListener
import com.applovin.mediation.ads.MaxRewardedAd
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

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
    private val retryHandler = Handler(Looper.getMainLooper())
    private var loadRetryAttempt = 0
    private var retryScheduled = false
    private val isLoading = AtomicBoolean(false)
    @Volatile private var loadStartedAtMs = 0L
    @Volatile private var awaitingDisplayCallback = false

    // MAX normally reports load completion through a listener callback. If it does
    // not, log the stalled request but do not issue another loadAd() while MAX may
    // still internally be in LOADING state.
    private val loadCallbackWatchdog = Runnable {
        if (isLoading.get()) {
            val elapsed = SystemClock.elapsedRealtime() - loadStartedAtMs
            Log.e(
                "AdCoin.MaxRewarded",
                "LOAD_CALLBACK_TIMEOUT: no MAX load callback after ${elapsed}ms; " +
                    "package=${activity.packageName}, adUnitId=$adUnitId. " +
                    "Keeping request marked as loading to avoid duplicate loadAd()."
            )
        }
    }

    // This watchdog covers only the interval between showAd() and onAdDisplayed().
    // It is cancelled as soon as MAX confirms display, so a valid ad is never
    // closed or timed out based on its viewing duration.
    private val displayCallbackWatchdog = Runnable {
        if (awaitingDisplayCallback) {
            awaitingDisplayCallback = false
            isShowing.set(false)
            autoCloser?.stop()
            Log.e("AdCoin.MaxRewarded", "DISPLAY_TIMEOUT: MAX did not call onAdDisplayed() within ${DISPLAY_CALLBACK_TIMEOUT_MS}ms")
            // Ask MAX for a fresh placement. If it is still not ready, the normal
            // retry schedule below will continue with backoff.
            requestAdLoad("DISPLAY_TIMEOUT")
            scheduleLoadRetry("DISPLAY_TIMEOUT")
        }
    }

    private companion object {
        const val LOG_TAG = "AdCoin.MaxRewarded.MediaScan"
        const val MAX_SCAN_ENTRIES = 2500
        const val MAX_SCAN_DEPTH = 10
        const val MIN_VIDEO_BYTES = 32L * 1024L
        const val DISPLAY_CALLBACK_TIMEOUT_MS = 20_000L
        const val LOAD_CALLBACK_TIMEOUT_MS = 60_000L
    }

    private val loadRetryRunnable = Runnable {
        retryScheduled = false
        if (!rewardedAd.isReady) {
            Log.i("AdCoin.MaxRewarded", "Retrying ad load (attempt ${loadRetryAttempt + 1})")
            requestAdLoad("retry_${loadRetryAttempt + 1}")
        }
    }

    init {
        Log.i(
            "AdCoin.MaxRewarded",
            "Controller created: package=${activity.packageName}, uid=${android.os.Process.myUid()}, " +
                "activity=${activity.javaClass.name}@${System.identityHashCode(activity)}, adUnitId=$adUnitId"
        )
        rewardedAd.setListener(this)
        requestAdLoad("controller_init")
    }

    private fun requestAdLoad(reason: String) {
        if (rewardedAd.isReady) {
            isLoading.set(false)
            retryHandler.removeCallbacks(loadCallbackWatchdog)
            cancelLoadRetry()
            return
        }
        if (!isLoading.compareAndSet(false, true)) {
            Log.w(
                "AdCoin.MaxRewarded",
                "Duplicate load request suppressed: reason=$reason, " +
                    "elapsed=${SystemClock.elapsedRealtime() - loadStartedAtMs}ms"
            )
            return
        }

        loadStartedAtMs = SystemClock.elapsedRealtime()
        retryHandler.removeCallbacks(loadCallbackWatchdog)
        retryHandler.postDelayed(loadCallbackWatchdog, LOAD_CALLBACK_TIMEOUT_MS)
        Log.i(
            "AdCoin.MaxRewarded",
            "loadAd() requested: reason=$reason package=${activity.packageName} " +
                "uid=${android.os.Process.myUid()} adUnitId=$adUnitId"
        )
        try {
            rewardedAd.loadAd()
        } catch (error: Exception) {
            isLoading.set(false)
            retryHandler.removeCallbacks(loadCallbackWatchdog)
            Log.e("AdCoin.MaxRewarded", "loadAd() threw for reason=$reason", error)
            scheduleLoadRetry("loadAd exception: ${error.message}")
        }
    }

    fun load() {
        if (rewardedAd.isReady) {
            cancelLoadRetry()
            return
        }
        if (!retryScheduled) requestAdLoad("load()")
    }

    private fun scheduleLoadRetry(reason: String) {
        if (rewardedAd.isReady || isLoading.get() || retryScheduled) return
        loadRetryAttempt++
        val delayMs = when (loadRetryAttempt) {
            1 -> 2_000L
            2 -> 5_000L
            3 -> 10_000L
            4 -> 20_000L
            else -> 30_000L
        }
        retryScheduled = true
        Log.w(
            "AdCoin.MaxRewarded",
            "Scheduling ad load retry in ${delayMs}ms; reason=$reason attempt=$loadRetryAttempt"
        )
        retryHandler.removeCallbacks(loadRetryRunnable)
        retryHandler.postDelayed(loadRetryRunnable, delayMs)
    }

    private fun cancelLoadRetry() {
        retryHandler.removeCallbacks(loadRetryRunnable)
        retryScheduled = false
        loadRetryAttempt = 0
    }

    fun isReady(): Boolean = rewardedAd.isReady

    /**
     * Recover from a MAX fullscreen Activity that remained open without a
     * server-confirmed AdCoin reward. Finish only that ad Activity, then reload.
     */
    fun recoverAfterTimeout() {
        Log.w("AdCoin.MaxRewarded", "Recovering stalled MAX ad after reward timeout")
        isShowing.set(false)
        autoCloser?.forceCloseAdActivity()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            load()
        }, 700L)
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

    fun isShowing(): Boolean = isShowing.get()

    fun showBlockReason(checkingReward: Boolean = false): String? = when {
        checkingReward -> "REWARD_CHECKING"
        isShowing.get() -> "AD_ALREADY_SHOWING"
        !rewardedAd.isReady -> "MAX_NOT_READY"
        else -> null
    }

    fun show(): Boolean {
        val blockedBy = showBlockReason()
        if (blockedBy != null) {
            Log.i("AdCoin.MaxRewarded", "show() blocked: $blockedBy")
            return false
        }
        // Prevent a manual tap and the automatic "Watch ad" trigger from opening
        // the same rewarded placement twice.
        if (!isShowing.compareAndSet(false, true)) {
            Log.i("AdCoin.MaxRewarded", "show() ignored: an ad is already opening/showing")
            return false
        }

        return try {
            awaitingDisplayCallback = true
            retryHandler.removeCallbacks(displayCallbackWatchdog)
            retryHandler.postDelayed(displayCallbackWatchdog, DISPLAY_CALLBACK_TIMEOUT_MS)
            autoCloser?.startWatchingForClose()
            // Register the watchdog before MAX launches its fullscreen Activity,
            // so the service can observe that Activity's onResume callback.
            BackgroundViewingService.onAdShowRequested(activity)
            rewardedAd.showAd()
            Log.i("AdCoin.MaxRewarded", "showAd() accepted; waiting for onAdDisplayed()")
            true
        } catch (error: Exception) {
            awaitingDisplayCallback = false
            retryHandler.removeCallbacks(displayCallbackWatchdog)
            isShowing.set(false)
            autoCloser?.stop()
            BackgroundViewingService.onAdHidden(activity)
            Log.e("AdCoin.MaxRewarded", "Unable to show rewarded ad; retrying", error)
            scheduleLoadRetry("showAd exception: ${error.message}")
            false
        }
    }

    override fun onAdLoaded(ad: MaxAd) {
        isLoading.set(false)
        retryHandler.removeCallbacks(loadCallbackWatchdog)
        val latencyMs = SystemClock.elapsedRealtime() - loadStartedAtMs
        Log.i("AdCoin.MaxRewarded", "Ad loaded: latency=${latencyMs}ms adUnitId=$adUnitId")
        cancelLoadRetry()
        onAdLoaded()
    }

    override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
        isLoading.set(false)
        retryHandler.removeCallbacks(loadCallbackWatchdog)
        Log.e(
            "AdCoin.MaxRewarded",
            "Ad load failed: code=${error.code}, message=${error.message}, " +
                "mediatedCode=${error.mediatedNetworkErrorCode}, " +
                "mediatedMessage=${error.mediatedNetworkErrorMessage}, " +
                "waterfall=${error.waterfall}"
        )
        if (awaitingDisplayCallback) {
            awaitingDisplayCallback = false
            retryHandler.removeCallbacks(displayCallbackWatchdog)
            isShowing.set(false)
            autoCloser?.stop()
        }
        scheduleLoadRetry("ad load failed: ${error.message}")
    }

    override fun onAdDisplayed(ad: MaxAd) {
        awaitingDisplayCallback = false
        retryHandler.removeCallbacks(displayCallbackWatchdog)
        isShowing.set(true)
        Log.i("AdCoin.MaxRewarded", "Ad displayed; display watchdog cancelled")
        onAdDisplayed()
    }

    override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {
        awaitingDisplayCallback = false
        retryHandler.removeCallbacks(displayCallbackWatchdog)
        isShowing.set(false)
        autoCloser?.stop()
        Log.e("AdCoin.MaxRewarded", "Ad display failed: ${error.message}; scheduling reload")
        onAdHidden()
        scheduleLoadRetry("ad display failed: ${error.message}")
    }

    override fun onAdHidden(ad: MaxAd) {
        awaitingDisplayCallback = false
        retryHandler.removeCallbacks(displayCallbackWatchdog)
        isShowing.set(false)
        autoCloser?.stop()
        Log.i("AdCoin.MaxRewarded", "Ad hidden; loading next placement")
        onAdHidden()
        load()
    }

    override fun onAdClicked(ad: MaxAd) {
        Log.i("AdCoin.MaxRewarded", "Ad clicked")
    }

    override fun onUserRewarded(ad: MaxAd, reward: MaxReward) {
        Log.i("AdCoin.MaxRewarded", "User rewarded: ${reward.label} - ${reward.amount}")
        onRewardGranted(reward)
    }
}

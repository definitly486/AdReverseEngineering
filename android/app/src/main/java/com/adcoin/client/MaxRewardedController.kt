package com.adcoin.client

import android.app.Activity
import android.util.Log
import android.os.Handler
import android.os.Looper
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

    private var rewardedAd: MaxRewardedAd = MaxRewardedAd.getInstance(adUnitId, activity)
    private val isShowing = AtomicBoolean(false)
    private val retryHandler = Handler(Looper.getMainLooper())
    private var loadRetryAttempt = 0
    private var consecutiveLoadCallbackTimeouts = 0
    private var retryScheduled = false
    // Tracks whether the current ready placement has already been reported to the UI.
    private var readyStateReported = false
    @Volatile private var sharedQaPauseRequested = false
    @Volatile private var sharedQaPaused = false

    private fun reportReadyIfAvailable(source: String): Boolean {
        if (!rewardedAd.isReady) return false
        cancelLoadRetry()
        loadAttemptInFlight = false
        consecutiveLoadCallbackTimeouts = 0
        if (!readyStateReported) {
            readyStateReported = true
            rewardVerifiedAtElapsed = 0L
            retryHandler.removeCallbacks(rewardedCloseCallbackWatchdog)
            Log.i("AdCoin.MaxRewarded", "MAX_READY_STATE_SYNC source=$source; notifying UI")
            onAdLoaded()
        } else {
            Log.d("AdCoin.MaxRewarded", "MAX_READY_STATE_SYNC source=$source; already reported")
        }
        return true
    }
    @Volatile private var awaitingDisplayCallback = false
    @Volatile private var loadAttemptInFlight = false
    @Volatile private var lastDisplayedAtElapsed = 0L
    @Volatile private var rewardVerifiedAtElapsed = 0L
    private val rewardedCloseCallbackWatchdog = Runnable {
        val verifiedAt = rewardVerifiedAtElapsed
        val age = android.os.SystemClock.elapsedRealtime() - verifiedAt
        if (verifiedAt <= 0L) return@Runnable

        if (isShowing.get() && !awaitingDisplayCallback &&
            age >= REWARDED_CLOSE_CALLBACK_GRACE_MS
        ) {
            Log.w("AdCoin.MaxRewarded", "REWARDED_HIDE_CALLBACK_MISSING: recovering stuck MAX Activity after verified reward")
            rewardVerifiedAtElapsed = 0L
            isShowing.set(false)
            awaitingDisplayCallback = false
            lastDisplayedAtElapsed = 0L
            autoCloser?.forceCloseAdActivity()
            autoCloser?.stop()
            BackgroundViewingService.onAdHidden(activity)
            onAdHidden()
            retryHandler.postDelayed({ requestLoad("verified reward close-callback recovery") }, 700L)
        } else if (!isShowing.get() && !rewardedAd.isReady &&
            age >= REWARDED_LOAD_RECOVERY_GRACE_MS
        ) {
            // onAdHidden may have fired correctly while MAX then got stuck
            // loading the next placement without completing its callback.
            Log.w("AdCoin.MaxRewarded", "REWARDED_NEXT_LOAD_STALLED: resetting stale load attempt and requesting another placement")
            rewardVerifiedAtElapsed = 0L
            loadAttemptInFlight = false
            retryHandler.removeCallbacks(loadCallbackWatchdog)
            cancelLoadRetry()
            requestLoad("verified reward next-placement recovery")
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
            if (sharedQaPauseRequested) {
                pauseForSharedQa()
                QaRewardedAdCoordinator.onHostControllerIdle()
                return@Runnable
            }
            // Ask MAX for a fresh placement through the same guarded loader,
            // so its missing-callback watchdog also remains active.
            requestLoad("DISPLAY_TIMEOUT")
        }
    }

    private companion object {
        const val LOG_TAG = "AdCoin.MaxRewarded.MediaScan"
        const val MAX_SCAN_ENTRIES = 2500
        const val MAX_SCAN_DEPTH = 10
        const val MIN_VIDEO_BYTES = 32L * 1024L
        const val DISPLAY_CALLBACK_TIMEOUT_MS = 20_000L
        const val LOAD_CALLBACK_TIMEOUT_MS = 25_000L
        const val MAX_LOAD_CALLBACK_TIMEOUTS_BEFORE_RECOVERY = 3
        const val STALE_DISPLAY_GRACE_MS = 5_000L
        const val REWARDED_CLOSE_CALLBACK_GRACE_MS = 15_000L
        const val REWARDED_LOAD_RECOVERY_GRACE_MS = 45_000L
    }

    private val loadCallbackWatchdog = Runnable {
        if (loadAttemptInFlight) {
            loadAttemptInFlight = false
            if (rewardedAd.isReady) {
                consecutiveLoadCallbackTimeouts = 0
                Log.w("AdCoin.MaxRewarded", "LOAD_CALLBACK_MISSING_BUT_READY: synchronizing ready state")
                reportReadyIfAvailable("load callback watchdog")
            } else {
                consecutiveLoadCallbackTimeouts++
                Log.w(
                    "AdCoin.MaxRewarded",
                    "LOAD_CALLBACK_TIMEOUT: MAX did not return a load callback " +
                        "consecutive=$consecutiveLoadCallbackTimeouts"
                )

                if (consecutiveLoadCallbackTimeouts >= MAX_LOAD_CALLBACK_TIMEOUTS_BEFORE_RECOVERY) {
                    val recovered = recoverSession(
                        "$consecutiveLoadCallbackTimeouts consecutive MAX load callback timeouts"
                    )
                    if (!recovered) {
                        scheduleLoadRetry("LOAD_CALLBACK_TIMEOUT recovery deferred")
                    }
                } else {
                    scheduleLoadRetry("LOAD_CALLBACK_TIMEOUT")
                }
            }
        }
    }

    private val loadRetryRunnable = Runnable {
        retryScheduled = false
        if (!rewardedAd.isReady) {
            Log.i("AdCoin.MaxRewarded", "Retrying ad load (attempt ${loadRetryAttempt + 1})")
            requestLoad("scheduled retry")
        }
    }

    init {
        rewardedAd.setListener(this)
        if (!reportReadyIfAvailable("controller initialization")) {
            requestLoad("initial")
        }
    }

    private fun requestLoad(reason: String) {
        if (sharedQaPauseRequested || sharedQaPaused) return
        if (reportReadyIfAvailable("requestLoad: $reason")) return
        if (loadAttemptInFlight) return
        loadAttemptInFlight = true
        retryHandler.removeCallbacks(loadCallbackWatchdog)
        try {
            Log.i("AdCoin.MaxRewarded", "Requesting MAX ad load; reason=$reason")
            rewardedAd.loadAd()
            retryHandler.postDelayed(loadCallbackWatchdog, LOAD_CALLBACK_TIMEOUT_MS)
        } catch (error: Exception) {
            loadAttemptInFlight = false
            Log.e("AdCoin.MaxRewarded", "MAX loadAd() threw; reason=$reason", error)
            scheduleLoadRetry("load exception: ${error.message}")
        }
    }

    fun load() {
        if (sharedQaPauseRequested || sharedQaPaused) return
        if (reportReadyIfAvailable("explicit load")) return
        if (!retryScheduled) requestLoad("explicit load")
    }

    /**
     * Reconcile local flags with the actual MAX Activity lifecycle. This is safe
     * for Freeform/multi-resume: a live MAX Activity is never cleared just because
     * MainActivity resumed alongside it.
     */
    fun refreshAvailability() {
        if (sharedQaPauseRequested || sharedQaPaused) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (reportReadyIfAvailable("availability refresh")) return
        if (isShowing.get() && !awaitingDisplayCallback) {
            val adActivityAlive = autoCloser?.hasTrackedAdActivity() ?: true
            val displayAge = now - lastDisplayedAtElapsed
            if (!adActivityAlive && lastDisplayedAtElapsed > 0L && displayAge >= STALE_DISPLAY_GRACE_MS) {
                Log.w("AdCoin.MaxRewarded", "STALE_SHOWING_RECOVERED: MAX Activity is gone; clearing local showing state")
                isShowing.set(false)
                lastDisplayedAtElapsed = 0L
                autoCloser?.stop()
                BackgroundViewingService.onAdHidden(activity)
                onAdHidden()
                scheduleVerifiedNextLoadRecovery()
                load()
            }
        }
        val rewardRecoveryGraceMs = if (isShowing.get()) {
            REWARDED_CLOSE_CALLBACK_GRACE_MS
        } else {
            REWARDED_LOAD_RECOVERY_GRACE_MS
        }
        if (rewardVerifiedAtElapsed > 0L &&
            now - rewardVerifiedAtElapsed >= rewardRecoveryGraceMs
        ) {
            retryHandler.removeCallbacks(rewardedCloseCallbackWatchdog)
            rewardedCloseCallbackWatchdog.run()
        }
        if (!rewardedAd.isReady && !retryScheduled && !loadAttemptInFlight &&
            !isShowing.get() && !awaitingDisplayCallback
        ) {
            requestLoad("availability refresh")
        }
    }

    private fun scheduleLoadRetry(reason: String) {
        if (rewardedAd.isReady || retryScheduled) return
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

    /**
     * Keep the server-confirmed reward watchdog alive after the ad closes.
     * MAX can deliver the reward confirmation before onAdHidden(); clearing
     * the timestamp in that order would leave a stalled next-placement load
     * with no recovery path.
     */
    private fun scheduleVerifiedNextLoadRecovery() {
        val verifiedAt = rewardVerifiedAtElapsed
        if (verifiedAt <= 0L) return
        if (rewardedAd.isReady) {
            rewardVerifiedAtElapsed = 0L
            retryHandler.removeCallbacks(rewardedCloseCallbackWatchdog)
            return
        }
        val age = android.os.SystemClock.elapsedRealtime() - verifiedAt
        val remaining = (REWARDED_LOAD_RECOVERY_GRACE_MS - age).coerceAtLeast(0L)
        retryHandler.removeCallbacks(rewardedCloseCallbackWatchdog)
        retryHandler.postDelayed(rewardedCloseCallbackWatchdog, remaining)
        Log.i("AdCoin.MaxRewarded", "Verified reward retained after ad close; next-load recovery in ${remaining}ms")
    }

    /**
     * Rebind the MAX listener and rebuild only this controller's transient session.
     * Never tear down a live fullscreen ad: that could lose a legitimate reward.
     */
    fun recoverSession(reason: String): Boolean {
        if (sharedQaPauseRequested || sharedQaPaused) return false
        // Be conservative: never reset controller state while a MAX Activity is
        // visible, while showAd() is waiting for its display callback, or while
        // the local state still says an ad is being shown.
        val adActivityAlive = autoCloser?.hasTrackedAdActivity() == true ||
            isShowing.get() ||
            awaitingDisplayCallback
        if (adActivityAlive) {
            Log.w("AdCoin.MaxRewarded", "SESSION_RECOVERY_SKIPPED live/opening MAX Activity; reason=$reason")
            return false
        }

        Log.w("AdCoin.MaxRewarded", "SESSION_RECOVERY_START reason=$reason")
        retryHandler.removeCallbacks(loadRetryRunnable)
        retryHandler.removeCallbacks(loadCallbackWatchdog)
        retryHandler.removeCallbacks(displayCallbackWatchdog)
        retryHandler.removeCallbacks(rewardedCloseCallbackWatchdog)
        retryScheduled = false
        loadRetryAttempt = 0
        consecutiveLoadCallbackTimeouts = 0
        loadAttemptInFlight = false
        awaitingDisplayCallback = false
        isShowing.set(false)
        lastDisplayedAtElapsed = 0L
        // Keep the server-confirmed reward marker until MAX successfully loads
        // the next placement. It is not a pending reward to be discarded.
        autoCloser?.stop()

        // MAX keeps a singleton per ad unit. Rebind its listener; do not call
        // initialize() again, destroy the SDK, or kill/restart this process.
        return try {
            rewardedAd.setListener(this)
            val ready = rewardedAd.isReady
            if (ready) {
                reportReadyIfAvailable("session recovery")
            } else {
                requestLoad("session recovery: $reason")
            }
            Log.i(
                "AdCoin.MaxRewarded",
                "SESSION_RECOVERY_REBOUND ready=$ready loadRequested=${!ready}"
            )
            true
        } catch (error: Exception) {
            Log.e("AdCoin.MaxRewarded", "SESSION_RECOVERY_FAILED reason=$reason", error)
            scheduleLoadRetry("session recovery exception")
            false
        }
    }

    /**
     * Temporarily relinquish the single MAX rewarded-ad instance to the QA
     * account queue. If a fullscreen ad is already opening/showing, defer the
     * hand-off until its hidden/display-failed callback.
     */
    fun pauseForSharedQa(): Boolean {
        sharedQaPauseRequested = true
        if (isShowing.get() || awaitingDisplayCallback || autoCloser?.hasTrackedAdActivity() == true) return false
        if (sharedQaPaused) return true
        retryHandler.removeCallbacks(loadRetryRunnable)
        retryHandler.removeCallbacks(loadCallbackWatchdog)
        retryHandler.removeCallbacks(displayCallbackWatchdog)
        retryHandler.removeCallbacks(rewardedCloseCallbackWatchdog)
        retryScheduled = false
        loadAttemptInFlight = false
        isShowing.set(false)
        awaitingDisplayCallback = false
        autoCloser?.stop()
        return try {
            rewardedAd.setListener(null)
            rewardedAd.destroy()
            sharedQaPaused = true
            Log.i("AdCoin.MaxRewarded", "MAX instance handed to shared QA coordinator")
            true
        } catch (error: Exception) {
            sharedQaPauseRequested = false
            Log.e("AdCoin.MaxRewarded", "Unable to hand MAX instance to QA", error)
            false
        }
    }

    /** Recreate the host ad object after all queued QA accounts have finished. */
    fun resumeAfterSharedQa(userId: String?) {
        if (!sharedQaPaused) return
        try {
            if (!userId.isNullOrBlank()) {
                com.applovin.sdk.AppLovinSdk.getInstance(activity.applicationContext)
                    .settings.userIdentifier = userId
            }
            rewardedAd = MaxRewardedAd.getInstance(adUnitId, activity)
            rewardedAd.setListener(this)
            sharedQaPaused = false
            sharedQaPauseRequested = false
            readyStateReported = false
            isShowing.set(false)
            awaitingDisplayCallback = false
            Log.i("AdCoin.MaxRewarded", "Host MAX instance restored after QA queue")
            requestLoad("resume after shared QA")
        } catch (error: Exception) {
            sharedQaPaused = false
            sharedQaPauseRequested = false
            Log.e("AdCoin.MaxRewarded", "Unable to restore host MAX instance", error)
            scheduleLoadRetry("resume after shared QA failed")
        }
    }

    fun isReady(): Boolean = !sharedQaPauseRequested && !sharedQaPaused && rewardedAd.isReady

    /**
     * Recover from a MAX fullscreen Activity that remained open without a
     * server-confirmed AdCoin reward. Finish only that ad Activity, then reload.
     */
    fun recoverAfterTimeout() {
        if (sharedQaPauseRequested || sharedQaPaused) {
            Log.i("AdCoin.MaxRewarded", "Ignoring host timeout recovery while shared QA owns MAX")
            return
        }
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

    /** Called only after the AdCoin backend confirms the reward for this impression. */
    fun markRewardVerified() {
        if (awaitingDisplayCallback || rewardedAd.isReady) return
        val delayMs = if (isShowing.get()) {
            REWARDED_CLOSE_CALLBACK_GRACE_MS
        } else {
            REWARDED_LOAD_RECOVERY_GRACE_MS
        }
        rewardVerifiedAtElapsed = android.os.SystemClock.elapsedRealtime()
        retryHandler.removeCallbacks(rewardedCloseCallbackWatchdog)
        retryHandler.postDelayed(rewardedCloseCallbackWatchdog, delayMs)
        Log.i("AdCoin.MaxRewarded", "Reward verified; recovery watchdog armed for " + delayMs + "ms")
    }

    fun showBlockReason(checkingReward: Boolean = false): String? = when {
        sharedQaPauseRequested || sharedQaPaused -> "QA_SHARED_SDK_IN_USE"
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
            readyStateReported = false
            rewardVerifiedAtElapsed = 0L
            retryHandler.removeCallbacks(rewardedCloseCallbackWatchdog)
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
        retryHandler.removeCallbacks(loadCallbackWatchdog)
        loadAttemptInFlight = false
        consecutiveLoadCallbackTimeouts = 0
        readyStateReported = true
        rewardVerifiedAtElapsed = 0L
        retryHandler.removeCallbacks(rewardedCloseCallbackWatchdog)
        Log.i("AdCoin.MaxRewarded", "Ad loaded")
        cancelLoadRetry()
        onAdLoaded()
    }

    override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
        retryHandler.removeCallbacks(loadCallbackWatchdog)
        loadAttemptInFlight = false
        consecutiveLoadCallbackTimeouts = 0
        readyStateReported = false
        Log.e("AdCoin.MaxRewarded", "Ad load failed: ${error.message}")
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
        rewardVerifiedAtElapsed = 0L
        lastDisplayedAtElapsed = android.os.SystemClock.elapsedRealtime()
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
        if (sharedQaPauseRequested) {
            pauseForSharedQa()
            QaRewardedAdCoordinator.onHostControllerIdle()
            return
        }
        scheduleLoadRetry("ad display failed: ${error.message}")
    }

    override fun onAdHidden(ad: MaxAd) {
        awaitingDisplayCallback = false
        retryHandler.removeCallbacks(displayCallbackWatchdog)
        isShowing.set(false)
        lastDisplayedAtElapsed = 0L
        autoCloser?.stop()
        Log.i("AdCoin.MaxRewarded", "Ad hidden; loading next placement")
        onAdHidden()
        if (sharedQaPauseRequested) {
            pauseForSharedQa()
            QaRewardedAdCoordinator.onHostControllerIdle()
            return
        }
        // Do not discard a reward confirmation that arrived before onAdHidden.
        // The next placement may now be stuck loading, so keep its watchdog armed.
        scheduleVerifiedNextLoadRecovery()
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

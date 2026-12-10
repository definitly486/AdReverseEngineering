package com.adcoin.client

import android.app.Activity
import android.util.Log
import com.applovin.mediation.MaxAd
import com.applovin.mediation.MaxError
import com.applovin.mediation.MaxReward
import com.applovin.mediation.MaxRewardedAdListener
import com.applovin.mediation.ads.MaxRewardedAd
import java.lang.ref.WeakReference

/**
 * MAX returns a shared rewarded-ad instance for a given ad-unit ID.
 * Keep one listener and serialize load/show ownership across QA windows.
 * A load requested by another window while an ad is showing is queued and
 * starts automatically after onAdHidden().
 */
internal object QaRewardedAdCoordinator : MaxRewardedAdListener {
    interface Callback {
        fun onLoaded()
        fun onLoadQueued(message: String)
        fun onLoadFailed(message: String)
        fun onDisplayed()
        fun onDisplayFailed(message: String)
        fun onHidden()
        fun onClicked()
        fun onRewardIgnored(label: String, amount: Int)
    }

    private class WindowState(
        val id: String,
        activity: Activity,
        var callback: Callback
    ) {
        var activity = WeakReference(activity)
        var loading = false
        var ready = false
        var showing = false
    }

    private val windows = mutableMapOf<String, WindowState>()
    private val pendingLoads = ArrayDeque<String>()
    private var sharedAd: MaxRewardedAd? = null
    private var activeLoadWindowId: String? = null
    private var readyWindowId: String? = null
    private var activeShowWindowId: String? = null

    fun requestLoad(activity: Activity, windowId: String, callback: Callback) {
        if (activity.isFinishing || activity.isDestroyed) return

        val unit = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID
        if (unit.isBlank()) {
            callback.onLoadFailed("APPLOVIN_REWARDED_AD_UNIT_ID не задан")
            return
        }

        var adToLoad: MaxRewardedAd? = null
        var queued = false
        var alreadyReady = false
        var setupError: String? = null

        synchronized(this) {
            val state = windows[windowId] ?: WindowState(windowId, activity, callback).also {
                windows[windowId] = it
            }
            state.activity = WeakReference(activity)
            state.callback = callback

            if (state.ready && readyWindowId == windowId && sharedAd?.isReady == true) {
                alreadyReady = true
                return@synchronized
            }
            if (state.loading && (activeLoadWindowId == windowId || pendingLoads.contains(windowId))) {
                queued = activeLoadWindowId != windowId
                return@synchronized
            }

            val ad = try {
                sharedAd ?: MaxRewardedAd.getInstance(unit, activity).also {
                    sharedAd = it
                    it.setListener(this)
                }
            } catch (error: Exception) {
                setupError = error.message ?: "MAX load setup failed"
                return@synchronized
            }

            when {
                activeShowWindowId != null || activeLoadWindowId != null || readyWindowId != null -> {
                    if (!pendingLoads.contains(windowId)) pendingLoads.addLast(windowId)
                    state.loading = true
                    queued = true
                }
                ad.isReady -> {
                    state.loading = false
                    state.ready = true
                    readyWindowId = windowId
                    alreadyReady = true
                }
                else -> {
                    state.loading = true
                    activeLoadWindowId = windowId
                    adToLoad = ad
                }
            }
        }

        setupError?.let {
            callback.onLoadFailed(it)
            Log.e(TAG, "QA_AD_INSTANCE_FAILED window=$windowId", RuntimeException(it))
            return
        }
        if (alreadyReady) {
            callback.onLoaded()
            return
        }
        if (queued) {
            callback.onLoadQueued("Реклама сейчас используется другим QA-окном. Запрос поставлен в очередь и начнёт загрузку автоматически после завершения показа.")
            Log.i(TAG, "QA_AD_LOAD_QUEUED window=$windowId activeShow=$activeShowWindowId activeLoad=$activeLoadWindowId ready=$readyWindowId")
            return
        }
        val ad = adToLoad ?: return
        Log.i(TAG, "QA_AD_LOAD_REQUEST window=$windowId unitHash=${unit.hashCode()}")
        try {
            ad.loadAd()
        } catch (error: Exception) {
            synchronized(this) {
                if (activeLoadWindowId == windowId) activeLoadWindowId = null
                windows[windowId]?.loading = false
            }
            callback.onLoadFailed(error.message ?: "MAX load request failed")
            Log.e(TAG, "QA_AD_LOAD_EXCEPTION window=$windowId", error)
            startPendingLoad()
        }
    }

    fun requestShow(windowId: String) {
        val state: WindowState
        val activity: Activity?
        val ad: MaxRewardedAd?
        val unavailableReason: String?

        synchronized(this) {
            state = windows[windowId] ?: run {
                Log.w(TAG, "QA_AD_SHOW_IGNORED window=$windowId reason=no_window_state")
                return
            }
            activity = state.activity.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
            ad = sharedAd
            unavailableReason = when {
                activity == null -> "Активность QA-окна уже закрыта."
                activeShowWindowId != null -> "Другая полноэкранная реклама ещё отображается. Дождитесь её закрытия."
                readyWindowId != windowId || !state.ready || ad?.isReady != true ->
                    "Реклама для этого окна ещё не готова. Нажмите «Загрузить» и дождитесь завершения загрузки."
                else -> null
            }
            if (unavailableReason == null) {
                readyWindowId = null
                state.ready = false
                state.showing = true
                activeShowWindowId = windowId
            }
        }

        if (unavailableReason != null) {
            Log.w(TAG, "QA_AD_SHOW_UNAVAILABLE window=$windowId reason=$unavailableReason")
            state.callback.onDisplayFailed(unavailableReason)
            return
        }

        Log.i(TAG, "QA_AD_SHOW_REQUEST window=$windowId")
        try {
            ad!!.showAd(activity!!)
        } catch (error: Exception) {
            synchronized(this) {
                if (activeShowWindowId == windowId) activeShowWindowId = null
                windows[windowId]?.showing = false
            }
            state.callback.onDisplayFailed(error.message ?: "MAX show request failed")
            Log.e(TAG, "QA_AD_SHOW_EXCEPTION window=$windowId", error)
            startPendingLoad()
        }
    }

    override fun onAdLoaded(ad: MaxAd) {
        val callback: Callback?
        val owner: String?
        synchronized(this) {
            owner = activeLoadWindowId
            activeLoadWindowId = null
            val state = owner?.let { windows[it] }
            state?.loading = false
            state?.ready = true
            readyWindowId = if (state != null) owner else null
            callback = state?.callback
        }
        Log.i(TAG, "QA_AD_LOADED window=$owner")
        if (callback != null) callback.onLoaded() else startPendingLoad()
    }

    override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
        val callback: Callback?
        val owner: String?
        synchronized(this) {
            owner = activeLoadWindowId
            activeLoadWindowId = null
            val state = owner?.let { windows[it] }
            state?.loading = false
            callback = state?.callback
        }
        Log.w(TAG, "QA_AD_LOAD_FAILED window=$owner code=${error.code}")
        callback?.onLoadFailed("${error.message} (code=${error.code})")
        startPendingLoad()
    }

    override fun onAdDisplayed(ad: MaxAd) {
        val callback: Callback?
        val owner: String?
        synchronized(this) {
            owner = activeShowWindowId
            callback = owner?.let { windows[it]?.callback }
        }
        Log.i(TAG, "QA_AD_DISPLAYED window=$owner")
        callback?.onDisplayed()
    }

    override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {
        val callback: Callback?
        val owner: String?
        synchronized(this) {
            owner = activeShowWindowId
            activeShowWindowId = null
            owner?.let { windows[it]?.showing = false }
            callback = owner?.let { windows[it]?.callback }
        }
        Log.w(TAG, "QA_AD_DISPLAY_FAILED window=$owner code=${error.code}")
        callback?.onDisplayFailed("${error.message} (code=${error.code})")
        startPendingLoad()
    }

    override fun onAdHidden(ad: MaxAd) {
        val callback: Callback?
        val owner: String?
        synchronized(this) {
            owner = activeShowWindowId
            activeShowWindowId = null
            owner?.let { windows[it]?.showing = false }
            callback = owner?.let { windows[it]?.callback }
        }
        Log.i(TAG, "QA_AD_HIDDEN window=$owner")
        callback?.onHidden()
        startPendingLoad()
    }

    override fun onAdClicked(ad: MaxAd) {
        val callback = synchronized(this) { activeShowWindowId?.let { windows[it]?.callback } }
        callback?.onClicked()
    }

    override fun onUserRewarded(ad: MaxAd, reward: MaxReward) {
        val owner = synchronized(this) { activeShowWindowId }
        val callback = synchronized(this) { owner?.let { windows[it]?.callback } }
        callback?.onRewardIgnored(reward.label, reward.amount)
        Log.i(TAG, "QA_REWARD_IGNORED window=$owner")
    }

    @Synchronized
    fun release(windowId: String) {
        windows.remove(windowId)
        pendingLoads.remove(windowId)
        if (readyWindowId == windowId) readyWindowId = null
        // Do not clear active load/show ownership here: MAX may still deliver
        // its terminal callback. That callback will advance the pending queue.
        Log.i(TAG, "QA_AD_WINDOW_RELEASE window=$windowId")
        if (activeLoadWindowId == null && activeShowWindowId == null && readyWindowId == null) {
            // An already-ready shared ad can be handed to the next live window.
            if (sharedAd?.isReady == true) {
                val nextId = pollNextLiveWindowLocked()
                if (nextId != null) {
                    readyWindowId = nextId
                    windows[nextId]?.apply { loading = false; ready = true }?.callback?.onLoaded()
                }
            }
        }
    }

    private fun startPendingLoad() {
        var adToLoad: MaxRewardedAd? = null
        var owner: String? = null
        var readyCallback: Callback? = null
        synchronized(this) {
            if (activeLoadWindowId != null || activeShowWindowId != null || readyWindowId != null) return
            val ad = sharedAd ?: return
            val nextId = pollNextLiveWindowLocked() ?: return
            val state = windows[nextId] ?: return
            if (ad.isReady) {
                state.loading = false
                state.ready = true
                readyWindowId = nextId
                readyCallback = state.callback
            } else {
                state.loading = true
                activeLoadWindowId = nextId
                owner = nextId
                adToLoad = ad
            }
        }
        if (readyCallback != null) {
            Log.i(TAG, "QA_AD_READY_ASSIGNED window=${readyWindowId}")
            readyCallback?.onLoaded()
            return
        }
        val ad = adToLoad ?: return
        Log.i(TAG, "QA_AD_LOAD_DEQUEUED window=$owner")
        try {
            ad.loadAd()
        } catch (error: Exception) {
            val callback: Callback?
            synchronized(this) {
                if (activeLoadWindowId == owner) activeLoadWindowId = null
                callback = owner?.let { windows[it]?.apply { loading = false }?.callback }
            }
            callback?.onLoadFailed(error.message ?: "MAX queued load failed")
            Log.e(TAG, "QA_AD_QUEUED_LOAD_EXCEPTION window=$owner", error)
            startPendingLoad()
        }
    }

    private fun pollNextLiveWindowLocked(): String? {
        while (pendingLoads.isNotEmpty()) {
            val id = pendingLoads.removeFirst()
            if (windows[id] != null) return id
        }
        return null
    }

    private const val TAG = "AdReverse.QaAdCoordinator"
}

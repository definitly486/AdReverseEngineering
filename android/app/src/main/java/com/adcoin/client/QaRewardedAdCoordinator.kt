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
 * One listener owns that instance; QA windows take turns loading and showing.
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
        fun onRewarded(label: String, amount: Int)
    }

    private class WindowState(activity: Activity, var callback: Callback) {
        var activity = WeakReference(activity)
        var loading = false
        var ready = false
    }

    private val windows = mutableMapOf<String, WindowState>()
    private val pendingLoads = ArrayDeque<String>()
    private var ad: MaxRewardedAd? = null
    private var loadingWindow: String? = null
    private var readyWindow: String? = null
    private var showingWindow: String? = null

    fun requestLoad(activity: Activity, windowId: String, callback: Callback) {
        if (activity.isFinishing || activity.isDestroyed) return
        val unit = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID
        if (unit.isBlank()) {
            callback.onLoadFailed("APPLOVIN_REWARDED_AD_UNIT_ID не задан")
            return
        }

        var toLoad: MaxRewardedAd? = null
        var notifyReady = false
        var notifyQueued = false
        var setupError: String? = null

        synchronized(this) {
            val state = windows[windowId] ?: WindowState(activity, callback).also { windows[windowId] = it }
            state.activity = WeakReference(activity)
            state.callback = callback

            if (readyWindow == windowId && ad?.isReady == true) {
                notifyReady = true
                return@synchronized
            }
            if (loadingWindow == windowId || pendingLoads.contains(windowId)) {
                notifyQueued = pendingLoads.contains(windowId)
                return@synchronized
            }

            val instance = try {
                ad ?: MaxRewardedAd.getInstance(unit, activity).also {
                    ad = it
                    it.setListener(this)
                }
            } catch (error: Exception) {
                setupError = error.message ?: "Не удалось создать MAX rewarded instance"
                return@synchronized
            }

            when {
                showingWindow != null || loadingWindow != null || readyWindow != null -> {
                    pendingLoads.addLast(windowId)
                    state.loading = true
                    notifyQueued = true
                }
                instance.isReady -> {
                    state.ready = true
                    readyWindow = windowId
                    notifyReady = true
                }
                else -> {
                    state.loading = true
                    loadingWindow = windowId
                    toLoad = instance
                }
            }
        }

        setupError?.let {
            callback.onLoadFailed(it)
            Log.e(TAG, "QA_AD_INSTANCE_FAILED window=$windowId", RuntimeException(it))
            return
        }
        if (notifyReady) {
            callback.onLoaded()
            return
        }
        if (notifyQueued) {
            callback.onLoadQueued("Другое QA-окно сейчас использует общий экземпляр MAX. Запрос поставлен в очередь и загрузится автоматически после завершения текущего показа/загрузки.")
            Log.i(TAG, "QA_AD_LOAD_QUEUED window=$windowId showing=$showingWindow loading=$loadingWindow ready=$readyWindow")
            return
        }
        val instance = toLoad ?: return
        Log.i(TAG, "QA_AD_LOAD_REQUEST window=$windowId unitHash=${unit.hashCode()}")
        try {
            instance.loadAd()
        } catch (error: Exception) {
            synchronized(this) {
                if (loadingWindow == windowId) loadingWindow = null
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
        val instance: MaxRewardedAd?
        val reason: String?
        synchronized(this) {
            state = windows[windowId] ?: return
            activity = state.activity.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
            instance = ad
            reason = when {
                activity == null -> "Активность QA-окна уже закрыта."
                showingWindow != null -> "Другая полноэкранная реклама ещё отображается. Дождитесь её закрытия."
                readyWindow != windowId || !state.ready || instance?.isReady != true ->
                    "Реклама для этого окна ещё не готова. Нажмите «Загрузить» и дождитесь завершения загрузки."
                else -> null
            }
            if (reason == null) {
                readyWindow = null
                state.ready = false
                showingWindow = windowId
            }
        }
        if (reason != null) {
            state.callback.onDisplayFailed(reason)
            return
        }
        Log.i(TAG, "QA_AD_SHOW_REQUEST window=$windowId")
        try {
            instance!!.showAd(activity!!)
        } catch (error: Exception) {
            synchronized(this) { if (showingWindow == windowId) showingWindow = null }
            state.callback.onDisplayFailed(error.message ?: "MAX show request failed")
            Log.e(TAG, "QA_AD_SHOW_EXCEPTION window=$windowId", error)
            startPendingLoad()
        }
    }

    override fun onAdLoaded(ad: MaxAd) {
        val owner: String?
        val callback: Callback?
        synchronized(this) {
            owner = loadingWindow
            loadingWindow = null
            val state = owner?.let { windows[it] }
            state?.loading = false
            state?.ready = true
            readyWindow = if (state != null) owner else null
            callback = state?.callback
        }
        Log.i(TAG, "QA_MAX_AD_LOADED_CONFIRMED window=$owner adUnit=${ad.adUnitId} network=${ad.networkName} creative=${ad.creativeId}")
        if (callback != null) callback.onLoaded() else startPendingLoad()
    }

    override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
        val owner: String?
        val callback: Callback?
        synchronized(this) {
            owner = loadingWindow
            loadingWindow = null
            val state = owner?.let { windows[it] }
            state?.loading = false
            callback = state?.callback
        }
        Log.w(TAG, "QA_AD_LOAD_FAILED window=$owner code=${error.code}")
        callback?.onLoadFailed("${error.message} (code=${error.code})")
        startPendingLoad()
    }

    override fun onAdDisplayed(ad: MaxAd) {
        val owner = synchronized(this) { showingWindow }
        Log.i(TAG, "QA_MAX_AD_SHOWN_CONFIRMED window=$owner adUnit=${ad.adUnitId} network=${ad.networkName} creative=${ad.creativeId}")
        val callback = synchronized(this) { showingWindow?.let { windows[it]?.callback } }
        callback?.onDisplayed()
    }

    override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {
        val owner: String?
        val callback: Callback?
        synchronized(this) {
            owner = showingWindow
            showingWindow = null
            callback = owner?.let { windows[it]?.callback }
        }
        Log.w(TAG, "QA_AD_DISPLAY_FAILED window=$owner code=${error.code}")
        callback?.onDisplayFailed("${error.message} (code=${error.code})")
        startPendingLoad()
    }

    override fun onAdHidden(ad: MaxAd) {
        val owner: String?
        val callback: Callback?
        synchronized(this) {
            owner = showingWindow
            showingWindow = null
            callback = owner?.let { windows[it]?.callback }
        }
        Log.i(TAG, "QA_AD_HIDDEN window=$owner")
        callback?.onHidden()
        startPendingLoad()
    }

    override fun onAdClicked(ad: MaxAd) {
        val callback = synchronized(this) { showingWindow?.let { windows[it]?.callback } }
        callback?.onClicked()
    }

    override fun onUserRewarded(ad: MaxAd, reward: MaxReward) {
        val owner = synchronized(this) { showingWindow }
        Log.i(TAG, "QA_MAX_REWARD_CALLBACK_CONFIRMED window=$owner adUnit=${ad.adUnitId} network=${ad.networkName} creative=${ad.creativeId} label=${reward.label} amount=${reward.amount}")
        val callback = synchronized(this) { showingWindow?.let { windows[it]?.callback } }
        callback?.onRewarded(reward.label, reward.amount)
    }

    fun release(windowId: String) {
        synchronized(this) {
            windows.remove(windowId)
            pendingLoads.remove(windowId)
            if (readyWindow == windowId) readyWindow = null
            // Keep active loading/showing IDs until MAX reports their terminal callback.
            Log.i(TAG, "QA_AD_WINDOW_RELEASE window=$windowId")
        }
        // If this window owned a ready ad, hand it to the next queued window.
        startPendingLoad()
    }

    private fun startPendingLoad() {
        var toLoad: MaxRewardedAd? = null
        var owner: String? = null
        var readyCallback: Callback? = null
        synchronized(this) {
            if (loadingWindow != null || showingWindow != null || readyWindow != null) return
            val instance = ad ?: return
            while (pendingLoads.isNotEmpty()) {
                val candidate = pendingLoads.removeFirst()
                val state = windows[candidate] ?: continue
                if (instance.isReady) {
                    state.loading = false
                    state.ready = true
                    readyWindow = candidate
                    readyCallback = state.callback
                } else {
                    state.loading = true
                    loadingWindow = candidate
                    owner = candidate
                    toLoad = instance
                }
                break
            }
        }
        if (readyCallback != null) {
            Log.i(TAG, "QA_AD_READY_ASSIGNED window=$readyWindow")
            readyCallback?.onLoaded()
            return
        }
        val instance = toLoad ?: return
        Log.i(TAG, "QA_AD_LOAD_DEQUEUED window=$owner")
        try {
            instance.loadAd()
        } catch (error: Exception) {
            val callback: Callback?
            synchronized(this) {
                if (loadingWindow == owner) loadingWindow = null
                callback = owner?.let { windows[it]?.apply { loading = false }?.callback }
            }
            callback?.onLoadFailed(error.message ?: "MAX queued load failed")
            Log.e(TAG, "QA_AD_QUEUED_LOAD_EXCEPTION window=$owner", error)
            startPendingLoad()
        }
    }

    private const val TAG = "AdReverse.QaAdCoordinator"
}

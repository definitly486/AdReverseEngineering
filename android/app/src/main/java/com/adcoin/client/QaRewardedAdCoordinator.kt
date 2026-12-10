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
 * Keeps QA rewarded-ad state per QA window.
 *
 * There is deliberately no process-wide load queue or owner: each window requests
 * and tracks its own rewarded ad. MAX may still reject a second fullscreen show
 * while another fullscreen ad is visible (for example, error -23).
 */
internal object QaRewardedAdCoordinator {
    interface Callback {
        fun onLoaded()
        fun onLoadFailed(message: String)
        fun onDisplayed()
        fun onDisplayFailed(message: String)
        fun onHidden()
        fun onClicked()
        fun onRewardIgnored(label: String, amount: Int)
    }

    private class WindowAd(
        val id: String,
        activity: Activity,
        val callback: Callback
    ) : MaxRewardedAdListener {
        val activity = WeakReference(activity)
        var ad: MaxRewardedAd? = null
        var loading = false
        var showing = false

        override fun onAdLoaded(ad: MaxAd) {
            synchronized(this@QaRewardedAdCoordinator) {
                if (windows[id] !== this) return
                loading = false
            }
            callback.onLoaded()
            Log.i(TAG, "QA_AD_LOADED window=$id")
        }

        override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
            synchronized(this@QaRewardedAdCoordinator) {
                if (windows[id] !== this) return
                loading = false
            }
            callback.onLoadFailed("${error.message} (code=${error.code})")
            Log.w(TAG, "QA_AD_LOAD_FAILED window=$id code=${error.code}")
        }

        override fun onAdDisplayed(ad: MaxAd) {
            synchronized(this@QaRewardedAdCoordinator) {
                if (windows[id] !== this) return
                showing = true
            }
            callback.onDisplayed()
            Log.i(TAG, "QA_AD_DISPLAYED window=$id")
        }

        override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {
            synchronized(this@QaRewardedAdCoordinator) {
                if (windows[id] !== this) return
                showing = false
            }
            callback.onDisplayFailed("${error.message} (code=${error.code})")
            Log.w(TAG, "QA_AD_DISPLAY_FAILED window=$id code=${error.code}")
        }

        override fun onAdHidden(ad: MaxAd) {
            synchronized(this@QaRewardedAdCoordinator) {
                if (windows[id] !== this) return
                showing = false
            }
            callback.onHidden()
            Log.i(TAG, "QA_AD_HIDDEN window=$id")
        }

        override fun onAdClicked(ad: MaxAd) {
            if (isActive()) callback.onClicked()
        }

        override fun onUserRewarded(ad: MaxAd, reward: MaxReward) {
            if (!isActive()) return
            callback.onRewardIgnored(reward.label, reward.amount)
            Log.i(TAG, "QA_REWARD_IGNORED window=$id")
        }

        private fun isActive(): Boolean =
            synchronized(this@QaRewardedAdCoordinator) { windows[id] === this }
    }

    private val windows = mutableMapOf<String, WindowAd>()

    @Synchronized
    fun requestLoad(activity: Activity, windowId: String, callback: Callback) {
        if (activity.isFinishing || activity.isDestroyed) return

        val unit = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID
        if (unit.isBlank()) {
            callback.onLoadFailed("APPLOVIN_REWARDED_AD_UNIT_ID не задан")
            return
        }

        val state = windows[windowId] ?: WindowAd(windowId, activity, callback).also {
            windows[windowId] = it
        }

        if (state.loading || state.showing) return
        val currentAd = try {
            state.ad ?: MaxRewardedAd.getInstance(unit, activity).also {
                state.ad = it
                it.setListener(state)
            }
        } catch (error: Exception) {
            callback.onLoadFailed(error.message ?: "MAX load setup failed")
            Log.e(TAG, "QA_AD_INSTANCE_FAILED window=$windowId", error)
            return
        }

        if (currentAd.isReady) {
            callback.onLoaded()
            return
        }

        state.loading = true
        Log.i(TAG, "QA_AD_LOAD_REQUEST window=$windowId unitHash=${unit.hashCode()}")
        try {
            currentAd.loadAd()
        } catch (error: Exception) {
            state.loading = false
            callback.onLoadFailed(error.message ?: "MAX load request failed")
            Log.e(TAG, "QA_AD_LOAD_EXCEPTION window=$windowId", error)
        }
    }

    fun requestShow(windowId: String) {
        val state: WindowAd
        val activity: Activity?
        val currentAd: MaxRewardedAd?
        val unavailableReason: String?

        synchronized(this) {
            state = windows[windowId] ?: run {
                Log.w(TAG, "QA_AD_SHOW_IGNORED window=$windowId reason=no_window_state")
                return
            }
            activity = state.activity.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
            currentAd = state.ad
            unavailableReason = when {
                activity == null -> "Активность QA-окна уже закрыта."
                currentAd == null -> "Для этого окна ещё не создан экземпляр rewarded-рекламы. Сначала нажмите «Загрузить»."
                state.showing -> "Это окно уже показывает рекламу."
                !currentAd.isReady -> "Реклама сейчас не готова. Вероятно, MAX использует тот же экземпляр ad unit в другом QA-окне, и его готовность уже занята текущим показом. Дождитесь закрытия рекламы в другом окне и загрузите рекламу повторно."
                else -> null
            }
            if (unavailableReason == null) state.showing = true
        }

        if (unavailableReason != null) {
            Log.w(TAG, "QA_AD_SHOW_UNAVAILABLE window=$windowId reason=$unavailableReason")
            state.callback.onDisplayFailed(unavailableReason)
            return
        }

        Log.i(TAG, "QA_AD_SHOW_REQUEST window=$windowId")
        try {
            currentAd!!.showAd(activity!!)
        } catch (error: Exception) {
            synchronized(this) {
                if (windows[windowId] === state) state.showing = false
            }
            state.callback.onDisplayFailed(error.message ?: "MAX show request failed")
            Log.e(TAG, "QA_AD_SHOW_EXCEPTION window=$windowId", error)
        }
    }

    @Synchronized
    fun release(windowId: String) {
        val state = windows.remove(windowId) ?: return
        state.loading = false
        state.showing = false
        state.activity.clear()
        Log.i(TAG, "QA_AD_WINDOW_RELEASE window=$windowId")
    }

    private const val TAG = "AdReverse.QaAdCoordinator"
}

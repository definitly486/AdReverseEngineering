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
 * Keeps ad state and callbacks isolated per QA window. If MAX returns the
 * same SDK object for two requests with the same ad-unit ID, fail explicitly
 * rather than replacing the first window's listener.
 */
internal object QaRewardedAdCoordinator {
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

    private class Session(activity: Activity, val callback: Callback) {
        val activity = WeakReference(activity)
        lateinit var ad: MaxRewardedAd
        lateinit var listener: MaxRewardedAdListener
        var loading = false
        var ready = false
        var showing = false
        var released = false
    }

    private val sessions = mutableMapOf<String, Session>()

    fun requestLoad(activity: Activity, windowId: String, callback: Callback) {
        if (activity.isFinishing || activity.isDestroyed) return
        val unit = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID
        if (unit.isBlank()) {
            callback.onLoadFailed("APPLOVIN_REWARDED_AD_UNIT_ID не задан")
            return
        }

        synchronized(this) {
            val current = sessions[windowId]
            if (current != null) {
                if (current.ready && current.ad.isReady) {
                    callback.onLoaded()
                    return
                }
                if (current.loading || current.showing) return
                sessions.remove(windowId)
                current.released = true
                runCatching { current.ad.setListener(null) }
            }
        }

        val session = Session(activity, callback)
        try {
            session.ad = MaxRewardedAd.getInstance(unit, activity)
        } catch (error: Exception) {
            callback.onLoadFailed(error.message ?: "Не удалось создать MAX rewarded instance")
            Log.e(TAG, "QA_AD_INSTANCE_FAILED window=$windowId", error)
            return
        }

        val duplicate = synchronized(this) {
            sessions.entries.firstOrNull { it.value.ad === session.ad }?.key
        }
        if (duplicate != null) {
            callback.onLoadFailed("MAX вернул общий rewarded instance для окон $duplicate и $windowId. Независимые callback на один объект невозможны.")
            Log.e(TAG, "QA_AD_INSTANCE_SHARED window=$windowId other=$duplicate instance=${System.identityHashCode(session.ad)}")
            return
        }

        session.listener = object : MaxRewardedAdListener {
            override fun onAdLoaded(ad: MaxAd) {
                val cb = synchronized(this@QaRewardedAdCoordinator) {
                    if (sessions[windowId] !== session || session.released) null
                    else { session.loading = false; session.ready = true; session.callback }
                }
                Log.i(TAG, "QA_MAX_AD_LOADED window=$windowId adUnit=${ad.adUnitId} network=${ad.networkName}")
                cb?.onLoaded()
            }

            override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
                val cb = synchronized(this@QaRewardedAdCoordinator) {
                    if (sessions[windowId] !== session || session.released) null
                    else { session.loading = false; session.ready = false; session.callback }
                }
                Log.w(TAG, "QA_AD_LOAD_FAILED window=$windowId code=${error.code}")
                cb?.onLoadFailed("${error.message} (code=${error.code})")
            }

            override fun onAdDisplayed(ad: MaxAd) {
                val cb = synchronized(this@QaRewardedAdCoordinator) {
                    if (sessions[windowId] !== session || session.released) null
                    else { session.showing = true; session.ready = false; session.callback }
                }
                Log.i(TAG, "QA_MAX_AD_SHOWN window=$windowId adUnit=${ad.adUnitId} network=${ad.networkName}")
                cb?.onDisplayed()
            }

            override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {
                val cb = synchronized(this@QaRewardedAdCoordinator) {
                    if (sessions[windowId] !== session || session.released) null
                    else { session.showing = false; session.ready = false; session.callback }
                }
                Log.w(TAG, "QA_AD_DISPLAY_FAILED window=$windowId code=${error.code}")
                cb?.onDisplayFailed("${error.message} (code=${error.code})")
            }

            override fun onAdHidden(ad: MaxAd) {
                val cb = synchronized(this@QaRewardedAdCoordinator) {
                    if (sessions[windowId] !== session || session.released) null
                    else { session.showing = false; session.ready = false; session.callback }
                }
                Log.i(TAG, "QA_AD_HIDDEN window=$windowId")
                cb?.onHidden()
            }

            override fun onAdClicked(ad: MaxAd) {
                callbackFor(windowId, session)?.onClicked()
            }

            override fun onUserRewarded(ad: MaxAd, reward: MaxReward) {
                Log.i(TAG, "QA_MAX_REWARD_CALLBACK window=$windowId label=${reward.label} amount=${reward.amount}")
                callbackFor(windowId, session)?.onRewarded(reward.label, reward.amount)
            }
        }

        synchronized(this) {
            val collision = sessions.entries.firstOrNull { it.value.ad === session.ad }?.key
            if (collision != null) {
                callback.onLoadFailed("MAX использует общий rewarded instance для окон $collision и $windowId.")
                Log.e(TAG, "QA_AD_INSTANCE_SHARED window=$windowId other=$collision")
                return
            }
            sessions[windowId] = session
            session.loading = true
            session.ad.setListener(session.listener)
        }

        Log.i(TAG, "QA_AD_LOAD_REQUEST window=$windowId instance=${System.identityHashCode(session.ad)} unitHash=${unit.hashCode()}")
        try {
            session.ad.loadAd()
        } catch (error: Exception) {
            synchronized(this) {
                if (sessions[windowId] === session) session.loading = false
            }
            callback.onLoadFailed(error.message ?: "MAX load request failed")
            Log.e(TAG, "QA_AD_LOAD_EXCEPTION window=$windowId", error)
        }
    }

    fun requestShow(windowId: String) {
        val session: Session
        val activity: Activity?
        val reason: String?
        synchronized(this) {
            session = sessions[windowId] ?: return
            activity = session.activity.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
            reason = when {
                activity == null -> "Активность QA-окна уже закрыта."
                session.showing -> "Реклама этого QA-окна уже отображается."
                !session.ready || !session.ad.isReady -> "Реклама для этого окна ещё не готова. Дождитесь завершения загрузки."
                else -> null
            }
            if (reason == null) { session.ready = false; session.showing = true }
        }
        if (reason != null) {
            session.callback.onDisplayFailed(reason)
            return
        }
        Log.i(TAG, "QA_AD_SHOW_REQUEST window=$windowId instance=${System.identityHashCode(session.ad)}")
        try {
            session.ad.showAd(activity!!)
        } catch (error: Exception) {
            synchronized(this) { if (sessions[windowId] === session) session.showing = false }
            session.callback.onDisplayFailed(error.message ?: "MAX show request failed")
            Log.e(TAG, "QA_AD_SHOW_EXCEPTION window=$windowId", error)
        }
    }

    fun release(windowId: String) {
        val session = synchronized(this) {
            sessions.remove(windowId)?.also {
                it.released = true
                it.loading = false
                it.ready = false
                it.showing = false
            }
        } ?: return
        // Avoid destroy(): MAX may still be unwinding its fullscreen Activity.
        runCatching { session.ad.setListener(null) }
        Log.i(TAG, "QA_AD_WINDOW_RELEASE window=$windowId")
    }

    private fun callbackFor(windowId: String, session: Session): Callback? =
        synchronized(this) {
            if (sessions[windowId] === session && !session.released) session.callback else null
        }

    private const val TAG = "AdReverse.QaAdCoordinator"
}

package com.adcoin.client

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.applovin.mediation.MaxAd
import com.applovin.mediation.MaxError
import com.applovin.mediation.MaxReward
import com.applovin.mediation.MaxRewardedAdListener
import com.applovin.mediation.ads.MaxRewardedAd
import com.applovin.sdk.AppLovinSdk
import java.lang.ref.WeakReference
import java.util.ArrayDeque

/**
 * One process-wide MAX rewarded object shared by all QA windows.
 *
 * MAX exposes one listener per rewarded-ad object, so QA sessions are serialized:
 * exactly one account owns the active load/show/reward callback sequence at a time.
 * The account userIdentifier is changed only immediately before that account's load.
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

    private class Session(
        activity: Activity,
        callback: Callback,
        val windowId: String,
        val userId: String?
    ) {
        val activity = WeakReference(activity)
        val callback = WeakReference(callback)
        var loading = false
        var ready = false
        var showing = false
        var hidden = false
        var released = false
    }

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessions = mutableMapOf<String, Session>()
    private val queue = ArrayDeque<Session>()
    private var active: Session? = null
    private var rewardedAd: MaxRewardedAd? = null
    private var hostController = WeakReference<MaxRewardedController>(null)
    private var hostContext: Context? = null
    private var hostUserId: String? = null
    private var hostPaused = false
    private var hostPausePending = false
    private var hiddenFinish: Runnable? = null

    private val listener = object : MaxRewardedAdListener {
        override fun onAdLoaded(ad: MaxAd) {
            val session = synchronized(lock) { active?.also { it.loading = false; it.ready = true } }
            Log.i(TAG, "QA_SHARED_MAX_LOADED window=${session?.windowId} instance=${System.identityHashCode(rewardedAd)}")
            if (session == null || !isSessionUsable(session)) {
                finishActive("loaded activity unavailable", destroyAd = true)
                return
            }
            session.callback.get()?.onLoaded()
        }

        override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
            val session = synchronized(lock) { active?.also { it.loading = false; it.ready = false } }
            Log.w(TAG, "QA_SHARED_MAX_LOAD_FAILED window=${session?.windowId} code=${error.code}")
            if (session != null && !session.released) session.callback.get()?.onLoadFailed("${error.message} (code=${error.code})")
            finishActive("load failed")
        }

        override fun onAdDisplayed(ad: MaxAd) {
            val session = synchronized(lock) { active?.also { it.showing = true; it.ready = false } }
            Log.i(TAG, "QA_SHARED_MAX_DISPLAYED window=${session?.windowId}")
            if (session != null && !session.released) session.callback.get()?.onDisplayed()
        }

        override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {
            val session = synchronized(lock) { active?.also { it.showing = false; it.ready = false } }
            Log.w(TAG, "QA_SHARED_MAX_DISPLAY_FAILED window=${session?.windowId} code=${error.code}")
            if (session != null && !session.released) session.callback.get()?.onDisplayFailed("${error.message} (code=${error.code})")
            finishActive("display failed")
        }

        override fun onAdHidden(ad: MaxAd) {
            val session = synchronized(lock) {
                active?.also { it.showing = false; it.ready = false; it.hidden = true }
            }
            Log.i(TAG, "QA_SHARED_MAX_HIDDEN window=${session?.windowId}")
            if (session != null && !session.released) session.callback.get()?.onHidden()

            // MAX normally delivers onUserRewarded before onAdHidden. Keep the
            // owner for a short grace interval so a slightly late reward callback
            // is still routed to the correct account.
            val finish = Runnable {
                if (synchronized(lock) { active === session }) finishActive("hidden")
            }
            synchronized(lock) {
                hiddenFinish?.let(mainHandler::removeCallbacks)
                hiddenFinish = finish
            }
            mainHandler.postDelayed(finish, REWARD_CALLBACK_GRACE_MS)
        }

        override fun onAdClicked(ad: MaxAd) {
            val session = synchronized(lock) { active }
            if (session != null && !session.released) session.callback.get()?.onClicked()
        }

        override fun onUserRewarded(ad: MaxAd, reward: MaxReward) {
            val session = synchronized(lock) { active }
            Log.i(TAG, "QA_SHARED_MAX_REWARD window=${session?.windowId} label=${reward.label} amount=${reward.amount}")
            if (session != null && !session.released) session.callback.get()?.onRewarded(reward.label, reward.amount)
        }
    }

    fun registerHostController(controller: MaxRewardedController, userId: String?, context: Context) {
        synchronized(lock) {
            hostController = WeakReference(controller)
            hostUserId = userId
            hostContext = context.applicationContext
        }
        Log.i(TAG, "QA_SHARED_HOST_REGISTERED userIdPresent=${!userId.isNullOrBlank()}")
    }

    fun setHostUserId(userId: String?, context: Context) {
        val shouldApply: Boolean
        synchronized(lock) {
            hostUserId = userId
            hostContext = context.applicationContext
            shouldApply = active == null && queue.isEmpty() && !hostPaused
        }
        if (shouldApply && !userId.isNullOrBlank()) {
            runCatching { AppLovinSdk.getInstance(context.applicationContext).settings.userIdentifier = userId }
                .onFailure { Log.w(TAG, "Unable to update host MAX user identifier", it) }
        }
    }

    fun requestLoad(activity: Activity, windowId: String, callback: Callback, userId: String?) {
        if (activity.isFinishing || activity.isDestroyed) return
        val unit = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID
        if (unit.isBlank()) {
            callback.onLoadFailed("APPLOVIN_REWARDED_AD_UNIT_ID не задан")
            return
        }

        val session = Session(activity, callback, windowId, userId)
        val queued: Boolean
        synchronized(lock) {
            if (sessions.containsKey(windowId)) return
            sessions[windowId] = session
            queued = active != null || queue.isNotEmpty() || hostPausePending
            queue.addLast(session)
        }
        if (queued) {
            callback.onLoadQueued("Другой QA-аккаунт уже использует единственный MAX rewarded instance.")
            Log.i(TAG, "QA_SHARED_MAX_QUEUED window=$windowId queueSize=${synchronized(lock) { queue.size }}")
        }
        pump()
    }

    /** Called after the host controller finishes an already-visible ad and yields MAX. */
    fun onHostControllerIdle() {
        synchronized(lock) {
            hostPaused = true
            hostPausePending = false
        }
        Log.i(TAG, "QA_SHARED_HOST_PAUSED")
        pump()
    }

    private fun pump() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { pump() }
            return
        }

        val next = synchronized(lock) {
            if (active != null) return
            queue.firstOrNull()
        }

        if (next == null) {
            finishQueueAndRestoreHost()
            return
        }

        val host = synchronized(lock) { hostController.get() }
        val alreadyPaused = synchronized(lock) { hostPaused }
        if (!alreadyPaused && host != null) {
            val paused = host.pauseForSharedQa()
            if (!paused) {
                synchronized(lock) { hostPausePending = true }
                Log.i(TAG, "QA_SHARED_WAITING_FOR_HOST_AD_TO_CLOSE")
                return
            }
            synchronized(lock) { hostPaused = true; hostPausePending = false }
        } else if (host == null) {
            synchronized(lock) { hostPaused = true }
        }

        val session = synchronized(lock) {
            if (active != null) return
            while (queue.isNotEmpty()) {
                val candidate = queue.removeFirst()
                if (isSessionUsable(candidate)) {
                    active = candidate
                    return@synchronized candidate
                }
                sessions.remove(candidate.windowId)
            }
            null
        }

        if (session == null) {
            finishQueueAndRestoreHost()
            return
        }

        val activity = session.activity.get() ?: run {
            finishActive("activity missing", destroyAd = true)
            return
        }

        try {
            val unit = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID
            val ad = synchronized(lock) {
                rewardedAd ?: MaxRewardedAd.getInstance(unit, activity).also { rewardedAd = it }
            }
            if (!session.userId.isNullOrBlank()) {
                AppLovinSdk.getInstance(activity.applicationContext).settings.userIdentifier = session.userId
            }
            ad.setListener(listener)
            synchronized(lock) { session.loading = true }
            Log.i(TAG, "QA_SHARED_MAX_LOAD_REQUEST window=${session.windowId} instance=${System.identityHashCode(ad)} userIdPresent=${!session.userId.isNullOrBlank()}")
            ad.loadAd()
        } catch (error: Exception) {
            session.callback.get()?.onLoadFailed(error.message ?: "MAX load request failed")
            Log.e(TAG, "QA_SHARED_MAX_LOAD_EXCEPTION window=${session.windowId}", error)
            finishActive("load exception")
        }
    }

    fun requestShow(windowId: String) {
        val session = synchronized(lock) { active?.takeIf { it.windowId == windowId } }
        if (session == null) {
            sessions[windowId]?.callback?.get()?.onDisplayFailed("Это окно ожидает своей очереди MAX.")
            return
        }
        val activity = session.activity.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
        val ad = synchronized(lock) { rewardedAd }
        val reason = when {
            activity == null -> "Активность QA-окна уже закрыта."
            ad == null || !ad.isReady -> "Общая MAX-реклама ещё не готова."
            session.showing -> "Реклама этого QA-окна уже отображается."
            else -> null
        }
        if (reason != null) {
            session.callback.get()?.onDisplayFailed(reason)
            if (activity == null) finishActive("activity missing", destroyAd = true)
            return
        }

        synchronized(lock) { session.ready = false; session.showing = true }
        try {
            Log.i(TAG, "QA_SHARED_MAX_SHOW_REQUEST window=$windowId instance=${System.identityHashCode(ad)}")
            ad!!.showAd(activity!!)
        } catch (error: Exception) {
            synchronized(lock) { session.showing = false }
            session.callback.get()?.onDisplayFailed(error.message ?: "MAX show request failed")
            finishActive("show exception")
        }
    }

    fun release(windowId: String) {
        var releasedActive = false
        synchronized(lock) {
            val found = sessions.remove(windowId) ?: return
            found.released = true
            queue.remove(found)
            // A destroyed QA Activity must not leave an active MAX session stuck.
            // Preserve the normal hidden/reward grace path when MAX reported hidden.
            if (active === found && !found.hidden) {
                active = null
                hiddenFinish?.let(mainHandler::removeCallbacks)
                hiddenFinish = null
                releasedActive = true
            }
        }
        if (releasedActive) {
            Log.i(TAG, "QA_SHARED_MAX_RELEASE_ACTIVE window=$windowId; next QA launch available after 1000ms")
            discardAd()
            mainHandler.postDelayed({ pump() }, QA_RELAUNCH_COOLDOWN_MS)
        } else {
            Log.i(TAG, "QA_SHARED_MAX_RELEASE window=$windowId")
            pump()
        }
    }

    private fun finishActive(reason: String, destroyAd: Boolean = false) {
        val finished = synchronized(lock) {
            val current = active ?: return
            active = null
            sessions.remove(current.windowId)
            hiddenFinish?.let(mainHandler::removeCallbacks)
            hiddenFinish = null
            current
        }
        Log.i(TAG, "QA_SHARED_MAX_SESSION_FINISHED window=${finished.windowId} reason=$reason")
        if (destroyAd) discardAd()
        pump()
    }

    private fun discardAd() {
        val ad = synchronized(lock) { rewardedAd.also { rewardedAd = null } }
        runCatching {
            ad?.setListener(null)
            ad?.destroy()
        }.onFailure { Log.w(TAG, "Unable to destroy shared QA rewarded object", it) }
    }

    private fun finishQueueAndRestoreHost() {
        val shouldRestore = synchronized(lock) {
            if (active != null || queue.isNotEmpty()) return
            val restore = hostPaused
            hostPaused = false
            hostPausePending = false
            restore
        }
        discardAd()
        if (shouldRestore) {
            val host = synchronized(lock) { hostController.get() }
            val userId = synchronized(lock) { hostUserId }
            host?.resumeAfterSharedQa(userId)
            Log.i(TAG, "QA_SHARED_MAX_QUEUE_EMPTY hostRestored=${host != null}")
        }
    }

    private fun isSessionUsable(session: Session): Boolean {
        val activity = session.activity.get()
        return !session.released && activity != null && !activity.isFinishing && !activity.isDestroyed
    }

    private const val REWARD_CALLBACK_GRACE_MS = 1_500L
    private const val QA_RELAUNCH_COOLDOWN_MS = 1_000L
    private const val TAG = "AdReverse.QaSharedMax"
}

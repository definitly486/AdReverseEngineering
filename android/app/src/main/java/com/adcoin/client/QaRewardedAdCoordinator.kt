package com.adcoin.client
import android.app.Activity
import android.util.Log
import com.applovin.mediation.MaxAd
import com.applovin.mediation.MaxError
import com.applovin.mediation.MaxReward
import com.applovin.mediation.MaxRewardedAdListener
import com.applovin.mediation.ads.MaxRewardedAd
import java.lang.ref.WeakReference

internal object QaRewardedAdCoordinator : MaxRewardedAdListener {
    interface Callback {
        fun onQueued(position: Int); fun onLoaded(); fun onLoadFailed(message: String)
        fun onDisplayed(); fun onDisplayFailed(message: String); fun onHidden()
        fun onClicked(); fun onRewardIgnored(label: String, amount: Int)
    }
    private data class Client(val id: String, val activity: WeakReference<Activity>, val callback: Callback)
    private val queue = ArrayDeque<Client>()
    private var owner: Client? = null
    private var ad: MaxRewardedAd? = null
    private var loading = false
    private var showing = false
    private var releaseAfterLoad = false
    private var releaseAfterHidden = false

    @Synchronized fun requestLoad(activity: Activity, windowId: String, callback: Callback) {
        if (owner?.id == windowId) { callback.onQueued(0); return }
        if (queue.any { it.id == windowId }) return
        val client = Client(windowId, WeakReference(activity), callback)
        if (owner == null) { owner = client; startLoadLocked() }
        else { queue.addLast(client); callback.onQueued(queue.size); Log.i(TAG, "QA_AD_QUEUED id=$windowId position=${queue.size}") }
    }
    @Synchronized fun requestShow(windowId: String) {
        val client = owner?.takeIf { it.id == windowId } ?: return
        val activity = client.activity.get() ?: run { releaseOwnerLocked(); return }
        val currentAd = ad ?: return
        if (!currentAd.isReady || showing) return
        showing = true; releaseAfterHidden = false
        Log.i(TAG, "QA_AD_SHOW_REQUEST owner=$windowId")
        currentAd.showAd(activity)
    }
    @Synchronized fun release(windowId: String) {
        queue.removeAll { it.id == windowId }
        if (owner?.id != windowId) return
        when {
            showing -> { releaseAfterHidden = true; owner?.activity?.clear() }
            loading -> { releaseAfterLoad = true; owner?.activity?.clear() }
            else -> releaseOwnerLocked()
        }
    }
    @Synchronized private fun startLoadLocked() {
        val client = owner ?: return
        val activity = client.activity.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) { releaseOwnerLocked(); return }
        val unit = BuildConfig.APPLOVIN_QA_REWARDED_AD_UNIT_ID
        if (unit.isBlank() || unit == BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID) {
            client.callback.onLoadFailed("QA ad unit не задан или совпадает с production ad unit")
            releaseOwnerLocked(); return
        }
        try {
            val instance = MaxRewardedAd.getInstance(unit, activity)
            ad = instance; instance.setListener(this)
            if (instance.isReady) client.callback.onLoaded() else {
                loading = true
                Log.i(TAG, "QA_AD_LOAD_REQUEST owner=${client.id} unitHash=${unit.hashCode()}")
                instance.loadAd()
            }
        } catch (error: Exception) {
            client.callback.onLoadFailed(error.message ?: "MAX load setup failed")
            releaseOwnerLocked()
        }
    }
    @Synchronized private fun releaseOwnerLocked() {
        owner = null; loading = false; showing = false
        releaseAfterLoad = false; releaseAfterHidden = false; ad = null
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            val activity = next.activity.get()
            if (activity == null || activity.isFinishing || activity.isDestroyed) continue
            owner = next; startLoadLocked(); return
        }
    }
    override fun onAdLoaded(ad: MaxAd) {
        val client = synchronized(this) { loading = false; if (releaseAfterLoad) { releaseOwnerLocked(); null } else owner } ?: return
        client.callback.onLoaded(); Log.i(TAG, "QA_AD_LOADED owner=${client.id}")
    }
    override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
        val client = synchronized(this) { loading = false; if (releaseAfterLoad) { releaseOwnerLocked(); null } else owner } ?: return
        client.callback.onLoadFailed("${error.message} (code=${error.code})")
        Log.w(TAG, "QA_AD_LOAD_FAILED owner=${client.id} code=${error.code}")
        synchronized(this) { releaseOwnerLocked() }
    }
    override fun onAdDisplayed(ad: MaxAd) {
        val client = synchronized(this) { if (releaseAfterHidden) null else owner } ?: return
        client.callback.onDisplayed(); Log.i(TAG, "QA_AD_DISPLAYED owner=${client.id}")
    }
    override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {
        val client = synchronized(this) { if (releaseAfterHidden) null else owner }
        client?.callback?.onDisplayFailed("${error.message} (code=${error.code})")
        Log.w(TAG, "QA_AD_DISPLAY_FAILED owner=${client?.id ?: "released"} code=${error.code}")
        synchronized(this) { releaseOwnerLocked() }
    }
    override fun onAdHidden(ad: MaxAd) {
        val client = synchronized(this) { if (releaseAfterHidden) null else owner }
        client?.callback?.onHidden()
        Log.i(TAG, "QA_AD_HIDDEN owner=${client?.id ?: "released"}")
        synchronized(this) { releaseOwnerLocked() }
    }
    override fun onAdClicked(ad: MaxAd) { synchronized(this) { owner }?.callback?.onClicked() }
    override fun onUserRewarded(ad: MaxAd, reward: MaxReward) {
        val client = synchronized(this) { owner } ?: return
        client.callback.onRewardIgnored(reward.label, reward.amount)
        Log.i(TAG, "QA_REWARD_IGNORED owner=${client.id}")
    }
    private const val TAG = "AdReverse.QaAdCoordinator"
}

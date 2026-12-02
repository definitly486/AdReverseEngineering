package com.adcoin.client

import android.app.Activity
import android.util.Log
import com.applovin.mediation.MaxReward

/**
 * Owns the secondary rewarded placement only.
 *
 * State transitions:
 * IDLE/FAILED -> LOADING -> READY -> SHOWING -> LOADING.
 * The primary rewarded controller is deliberately not referenced here.
 */
class SecondaryMaxAdSession(
    activity: Activity,
    adUnitId: String,
    private val balanceProvider: () -> Double?,
    private val onStateChanged: (State) -> Unit,
    private val onRewardGranted: (MaxReward, Double?) -> Unit,
    private val onAdDisplayed: () -> Unit
) {
    enum class State { IDLE, LOADING, READY, SHOWING }

    private var state = State.IDLE
    private var launchRequested = false
    private var balanceBefore: Double? = null

    private val controller = MaxRewardedController(
        activity = activity,
        adUnitId = adUnitId,
        onRewardGranted = { reward ->
            Log.i(TAG, "Secondary rewarded callback: ${reward.label} × ${reward.amount}")
            onRewardGranted(reward, balanceBefore)
        },
        onAdLoaded = {
            setState(State.READY)
            if (launchRequested) show()
        },
        onAdHidden = {
            launchRequested = false
            // MAX may already have another cached placement after dismissal.
            setState(if (controller.isReady()) State.READY else State.LOADING)
        },
        onAdDisplayed = {
            balanceBefore = balanceProvider()
            launchRequested = false
            setState(State.SHOWING)
            onAdDisplayed()
        },
        autoCloser = AdAutoCloser(activity.application)
    )

    init {
        if (controller.isReady()) setState(State.READY)
        else setState(State.LOADING)
        Log.i(TAG, "Secondary MAX session created; ready=${controller.isReady()}")
    }

    fun launchOrShow() {
        when (state) {
            State.SHOWING -> {
                Log.i(TAG, "Secondary ad is already showing; ignoring duplicate tap")
            }
            State.READY -> show()
            State.IDLE, State.LOADING, State.FAILED -> {
                launchRequested = true
                setState(State.LOADING)
                controller.load()
                if (controller.isReady()) show()
            }
        }
    }

    private fun show() {
        if (!controller.isReady()) {
            launchRequested = true
            setState(State.LOADING)
            controller.load()
            return
        }

        launchRequested = false
        if (controller.show()) {
            // Reserve the state immediately so a second tap cannot race the
            // asynchronous MAX onAdDisplayed callback.
            setState(State.SHOWING)
        } else {
            setState(if (controller.isReady()) State.READY else State.LOADING)
            Log.w(TAG, "Secondary MAX show() was rejected")
        }
    }

    private fun setState(next: State) {
        if (state == next) return
        state = next
        onStateChanged(next)
    }

    private companion object {
        const val TAG = "AdCoin.SecondaryMAX"
    }
}

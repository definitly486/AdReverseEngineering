package com.adcoin.client

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.ArrayDeque

data class ClientState(
    val email: String = "",
    val code: String = "",
    val codeSent: Boolean = false,
    val loading: Boolean = false,
    val message: String? = null,
    val tokenPresent: Boolean = false,
    val userId: String? = null,
    val balance: Double? = null,
    val dailyProgress: Int? = null,
    val dailyTarget: Int? = null,
    val dailyReward: Int? = null,
    val checkingReward: Boolean = false,
    // Infinite view mode
    val infiniteMode: Boolean = false,
    val videosCompleted: Int = 0,
    val screenMode: String = BackgroundViewingService.SCREEN_MODE_DIM,
    val rewardInFlight: Boolean = false,
    val adReady: Boolean = false,
    val adHidden: Boolean = false,
    val rewardVerifiedForAd: Boolean = false,
    val autoShowNext: Boolean = false,
    val retryPending: Boolean = false,
    val recoverStalledAd: Boolean = false,
    // Автоматическая проверка MAX разрешается после фактического старта первого видео.
    val hasPlaybackStarted: Boolean = false
)

class AdCoinViewModel(application: Application) : AndroidViewModel(application) {
    private companion object {
        const val INFINITE_REWARD_TIMEOUT_MS = 90 * 1000L
    }

    private val store = SecureSessionStore(application)
    private val api = AdCoinApi(store)
    private val backgroundPrefs = application.getSharedPreferences(
        BackgroundViewingService.PREFS_NAME, Application.MODE_PRIVATE
    )
    private val serverStatsPrefs = application.getSharedPreferences(
        "adreverse_server_stats", Application.MODE_PRIVATE
    )
    private var lastConfirmedRewardAt = backgroundPrefs.getLong(
        BackgroundViewingService.KEY_LAST_REWARD_AT, 0L
    )

    private fun persistServerStats(wallet: WalletSnapshot) {
        val editor = serverStatsPrefs.edit()
            .putLong("updated_at", System.currentTimeMillis())
        wallet.dailyProgress?.let { editor.putInt("daily_progress", it) }
        wallet.dailyTarget?.let { editor.putInt("daily_target", it) }
        editor.apply()
    }
    // Snapshot taken when MAX actually starts displaying an ad. A reward is
    // considered confirmed only when the AdCoin API reports a higher balance.
    private var balanceBeforeCurrentAd: Double? = null

    private data class PendingMaxReward(
        val label: String,
        val amount: Int,
        val balanceBeforeAd: Double?
    )

    // Two independent MAX instances may report rewards close together.
    // Queue checks so each server-side balance increase is verified in turn.
    private val pendingMaxRewards = ArrayDeque<PendingMaxReward>()
    private var rewardCheckActive = false

    private val _state = MutableStateFlow(
        ClientState(
            tokenPresent = !store.token().isNullOrBlank(),
            userId = store.userId(),
            infiniteMode = backgroundPrefs.getBoolean(BackgroundViewingService.KEY_INFINITE_MODE, false),
            videosCompleted = backgroundPrefs.getInt(BackgroundViewingService.KEY_VIDEOS_COMPLETED, 0),
            screenMode = backgroundPrefs.getString(
                BackgroundViewingService.KEY_SCREEN_MODE,
                BackgroundViewingService.SCREEN_MODE_DIM
            ) ?: BackgroundViewingService.SCREEN_MODE_DIM
        )
    )
    val state: StateFlow<ClientState> = _state.asStateFlow()

    init {
        if (_state.value.infiniteMode && _state.value.tokenPresent) {
            // Restore only the user-visible session. MAX ad playback itself is Activity-bound.
            if (lastConfirmedRewardAt <= 0L) {
                lastConfirmedRewardAt = System.currentTimeMillis()
                backgroundPrefs.edit()
                    .putLong(BackgroundViewingService.KEY_LAST_REWARD_AT, lastConfirmedRewardAt)
                    .apply()
            }
            BackgroundViewingService.start(application)
        }
        if (_state.value.tokenPresent) refreshWallet()

        // Stop a stalled infinite-view session even if MAX never sends its reward callback.
        viewModelScope.launch {
            while (true) {
                delay(1_000)
                if (!_state.value.infiniteMode) continue

                val elapsed = System.currentTimeMillis() - lastConfirmedRewardAt
                if (lastConfirmedRewardAt > 0L &&
                    elapsed >= INFINITE_REWARD_TIMEOUT_MS
                ) {
                    Log.w(
                        "AdCoin.Reward",
                        "No server-confirmed reward for ${elapsed}ms; closing MAX ad"
                    )
                    // Keep the infinite session alive. Ask MainActivity to finish the
                    // stale MAX Activity, reload the rewarded placement and retry.
                    lastConfirmedRewardAt = System.currentTimeMillis()
                    backgroundPrefs.edit()
                        .putLong(BackgroundViewingService.KEY_LAST_REWARD_AT, lastConfirmedRewardAt)
                        .apply()
                    _state.value = _state.value.copy(
                        adReady = false,
                        adHidden = false,
                        rewardVerifiedForAd = false,
                        rewardInFlight = false,
                        checkingReward = false,
                        autoShowNext = false,
                        retryPending = true,
                        recoverStalledAd = true,
                        message = "Таймер истёк: AdCoin не подтвердил начисление за 90 секунд. Закрываем рекламное окно…"
                    )

                    runCatching {
                        application.startActivity(
                            Intent(application, MainActivity::class.java).apply {
                                addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                                )
                            }
                        )
                    }.onFailure {
                        Log.e("AdCoin.Reward", "Unable to return to AdCoin main screen", it)
                    }
                    delay(450)
                }
            }
        }
    }

    fun setEmail(value: String) { _state.value = _state.value.copy(email = value, message = null) }
    fun setCode(value: String) { _state.value = _state.value.copy(code = value, message = null) }
    fun setMessage(value: String) { _state.value = _state.value.copy(message = value) }

    fun sendCode() {
        val email = _state.value.email.trim()
        if (!email.contains("@")) {
            _state.value = _state.value.copy(message = "Укажите корректный email")
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, message = null)
            runCatching { api.sendCode(email) }
                .onSuccess { result ->
                    if (result.optBoolean("status", false)) {
                        _state.value = _state.value.copy(codeSent = true, loading = false, message = "Код отправлен на почту")
                    } else {
                        _state.value = _state.value.copy(loading = false, message = "Сервер не подтвердил отправку кода")
                    }
                }
                .onFailure { _state.value = _state.value.copy(loading = false, message = it.message ?: "Ошибка сети") }
        }
    }

    fun login() {
        val current = _state.value
        if (current.code.isBlank()) {
            _state.value = current.copy(message = "Введите код из письма")
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, message = null)
            runCatching { api.validateCode(current.email.trim(), current.code.trim()) }
                .onSuccess { token ->
                    store.save(token, null)
                    _state.value = _state.value.copy(
                        loading = false,
                        tokenPresent = true,
                        codeSent = false,
                        code = "",
                        message = "Вход выполнен. Загружаем аккаунт."
                    )
                    refreshWallet()
                }
                .onFailure { _state.value = _state.value.copy(loading = false, message = it.message ?: "Ошибка авторизации") }
        }
    }

    fun refreshWallet() {
        if (store.token().isNullOrBlank()) return
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true)
            runCatching { api.wallet() }
                .onSuccess { wallet ->
                    store.updateUserId(wallet.userId)
                    persistServerStats(wallet)
                    _state.value = _state.value.copy(
                        loading = false,
                        userId = wallet.userId ?: store.userId(),
                        balance = wallet.balance,
                        dailyProgress = wallet.dailyProgress,
                        dailyTarget = wallet.dailyTarget,
                        dailyReward = wallet.dailyReward,
                        message = if (wallet.userId == null) {
                            "Баланс загружен. ID аккаунта для MAX не найден — показ рекламы отключён."
                        } else null
                    )
                }
                .onFailure { _state.value = _state.value.copy(loading = false, message = it.message ?: "Не удалось обновить баланс") }
        }
    }

    fun setScreenMode(mode: String) {
        if (mode != BackgroundViewingService.SCREEN_MODE_DIM &&
            mode != BackgroundViewingService.SCREEN_MODE_OFF
        ) return

        backgroundPrefs.edit()
            .putString(BackgroundViewingService.KEY_SCREEN_MODE, mode)
            .apply()
        _state.value = _state.value.copy(
            screenMode = mode,
            message = if (mode == BackgroundViewingService.SCREEN_MODE_DIM) {
                "Режим: тусклый экран. Дисплей останется включённым на пониженной яркости."
            } else {
                "Режим: экран может выключаться. Фоновая сессия сохраняется; показ MAX продолжится после разблокировки."
            }
        )
        // Apply the new mode immediately to the visible window, including MAX's ad Activity.
        ScreenPowerController.applyModeToResumedActivities(getApplication(), mode)
        if (_state.value.infiniteMode) {
            // The service keeps CPU work alive; Activity windows control the display.
            BackgroundViewingService.start(getApplication())
        }
    }

    /** Enable infinite mode and automatically start the first ad as soon as MAX is ready. */
    fun startInfiniteMode() {
        if (_state.value.userId.isNullOrBlank()) {
            _state.value = _state.value.copy(message = "Нет userId — бесконечный режим недоступен.")
            return
        }
        lastConfirmedRewardAt = System.currentTimeMillis()
        backgroundPrefs.edit()
            .putBoolean(BackgroundViewingService.KEY_INFINITE_MODE, true)
            .putInt(BackgroundViewingService.KEY_VIDEOS_COMPLETED, 0)
            .putLong(BackgroundViewingService.KEY_LAST_REWARD_AT, lastConfirmedRewardAt)
            .apply()
        BackgroundViewingService.start(getApplication())
        _state.value = _state.value.copy(
            infiniteMode = true,
            videosCompleted = 0,
            autoShowNext = true,
            retryPending = false,
            recoverStalledAd = false,
            adHidden = false,
            rewardVerifiedForAd = false,
            message = "Бесконечный просмотр включён. Ожидаем готовности MAX и запускаем «Смотреть рекламу» автоматически."
        )
    }

    /** Stop the cycle and cancel any further auto-prompts for the next video. */
    fun stopInfiniteMode(message: String = "Бесконечный просмотр остановлен.") {
        backgroundPrefs.edit().putBoolean(BackgroundViewingService.KEY_INFINITE_MODE, false).apply()
        BackgroundViewingService.stop(getApplication())
        _state.value = _state.value.copy(
            infiniteMode = false,
            autoShowNext = false,
            retryPending = false,
            recoverStalledAd = false,
            message = message
        )
    }

    /** MAX lifecycle callbacks coordinate the next impression. */
    fun onMaxAdLoaded() {
        val current = _state.value
        if (current.infiniteMode && current.retryPending) {
            _state.value = current.copy(
                adReady = true,
                retryPending = false,
                autoShowNext = true,
                message = "Рекламное окно перезапущено. Запускаем новый просмотр…"
            )
        } else {
            _state.value = current.copy(adReady = true)
            maybeScheduleNextAd()
        }
    }

    fun onMaxAdDisplayed() {
        balanceBeforeCurrentAd = _state.value.balance

        // A newly displayed MAX ad starts a fresh waiting period. The timer
        // continues from this impression until AdCoin confirms the next credit.
        if (_state.value.infiniteMode) {
            lastConfirmedRewardAt = System.currentTimeMillis()
            backgroundPrefs.edit()
                .putLong(BackgroundViewingService.KEY_LAST_REWARD_AT, lastConfirmedRewardAt)
                .apply()
            Log.i(
                "AdCoin.Reward",
                "New MAX ad displayed; reward timeout timer reset at $lastConfirmedRewardAt"
            )
        }

        _state.value = _state.value.copy(
            adReady = false, adHidden = false,
            rewardVerifiedForAd = false, autoShowNext = false,
            hasPlaybackStarted = true
        )
    }

    fun onMaxAdHidden() {
        _state.value = _state.value.copy(adHidden = true)
        maybeScheduleNextAd()
    }

    private fun maybeScheduleNextAd() {
        val s = _state.value
        if (s.infiniteMode && s.adHidden && s.adReady &&
            s.rewardVerifiedForAd && !s.rewardInFlight && !s.checkingReward &&
            !s.autoShowNext
        ) {
            _state.value = s.copy(
                autoShowNext = true,
                message = "Награда подтверждена, реклама закрыта. Запускаем следующее видео…"
            )
        }
    }

    fun consumeAutoShowRequest() {
        _state.value = _state.value.copy(autoShowNext = false)
    }

    fun onStalledAdRecoveryStarted() {
        _state.value = _state.value.copy(recoverStalledAd = false)
    }

    fun onRewarded(
        rewardLabel: String,
        rewardAmount: Int,
        balanceBeforeAd: Double? = null
    ) {
        val pending = PendingMaxReward(rewardLabel, rewardAmount, balanceBeforeAd)
        if (rewardCheckActive) {
            pendingMaxRewards.addLast(pending)
            Log.i(
                "AdCoin.Reward",
                "Queued concurrent MAX reward callback; pending=${pendingMaxRewards.size}"
            )
            return
        }
        processReward(pending.label, pending.amount, pending.balanceBeforeAd)
    }

    private fun processReward(
        rewardLabel: String,
        rewardAmount: Int,
        adBalanceBefore: Double?
    ) {
        rewardCheckActive = true
        val baseline = adBalanceBefore ?: balanceBeforeCurrentAd ?: _state.value.balance
        Log.i("AdCoin.Reward", "MAX reward callback: label=$rewardLabel amount=$rewardAmount baseline=$baseline")

        viewModelScope.launch {
            _state.value = _state.value.copy(
                rewardInFlight = true,
                checkingReward = true,
                message = "MAX подтвердил награду ($rewardLabel × $rewardAmount). Проверяем баланс AdCoin…"
            )

            var credited = false
            var lastRefreshSucceeded = false

            // Query immediately, then allow the AdCoin backend time to process
            // its MAX server-side reward callback. Never manufacture a balance.
            for (attempt in 0 until 12) {
                val result = runCatching { api.wallet() }.getOrNull()
                if (result != null) {
                    lastRefreshSucceeded = true
                    store.updateUserId(result.userId)
                    persistServerStats(result)
                    val next = result.balance
                    _state.value = _state.value.copy(
                        balance = next ?: _state.value.balance,
                        dailyProgress = result.dailyProgress ?: _state.value.dailyProgress,
                        dailyTarget = result.dailyTarget ?: _state.value.dailyTarget,
                        dailyReward = result.dailyReward ?: _state.value.dailyReward,
                        userId = result.userId ?: store.userId()
                    )

                    if (baseline != null && next != null && next > baseline + 0.0001) {
                        credited = true
                        Log.i("AdCoin.Reward", "AdCoin balance increased: $baseline -> $next")
                        break
                    }
                } else {
                    Log.w(
                        "AdCoin.Reward",
                        "AdCoin wallet refresh failed (attempt ${attempt + 1}/12); " +
                            "stopping balance polling so the ad button is not blocked by a network outage"
                    )
                    // A transport/API failure cannot become a credit confirmation.
                    // Stop immediately; MAX loading/retry is handled independently.
                    break
                }
                // Wait only when AdCoin is reachable but has not posted the reward yet.
                if (!credited && attempt < 11) delay(5_000)
            }

            if (credited) {
                lastConfirmedRewardAt = System.currentTimeMillis()
                backgroundPrefs.edit()
                    .putLong(BackgroundViewingService.KEY_LAST_REWARD_AT, lastConfirmedRewardAt)
                    .apply()
            }

            val wasInfinite = _state.value.infiniteMode
            val completed = _state.value.videosCompleted + if (credited) 1 else 0
            backgroundPrefs.edit().putInt(BackgroundViewingService.KEY_VIDEOS_COMPLETED, completed).apply()
            _state.value = _state.value.copy(
                checkingReward = false,
                rewardInFlight = false,
                videosCompleted = completed,
                rewardVerifiedForAd = credited,
                message = when {
                    credited && wasInfinite ->
                        "AdCoin подтвердил награду (#$completed). Ожидаем закрытия рекламы и готовности следующего ролика…"
                    credited ->
                        "AdCoin подтвердил начисление. Баланс обновлён."
                    baseline == null ->
                        "MAX сообщил о награде, баланс обновлён: ${if (lastRefreshSucceeded) "сервер не вернул исходный баланс для сравнения" else "сервер недоступен"}. Начисление не подтверждено."
                    !lastRefreshSucceeded ->
                        "MAX сообщил о награде, но API AdCoin недоступен. Не удалось проверить начисление."
                    wasInfinite ->
                        "MAX сообщил о награде, но баланс AdCoin не изменился. Следующий показ остановлен до подтверждения сервера."
                    else ->
                        "MAX сообщил о награде, но AdCoin пока не отразил её в балансе. Баланс можно обновить позже."
                }
            )
            maybeScheduleNextAd()

            rewardCheckActive = false
            if (pendingMaxRewards.isNotEmpty()) {
                val next = pendingMaxRewards.removeFirst()
                processReward(next.label, next.amount, next.balanceBeforeAd)
            }
        }
    }

    fun logout() {
        backgroundPrefs.edit()
            .putBoolean(BackgroundViewingService.KEY_INFINITE_MODE, false)
            .putInt(BackgroundViewingService.KEY_VIDEOS_COMPLETED, 0)
            .apply()
        BackgroundViewingService.stop(getApplication())
        store.clear()
        serverStatsPrefs.edit().clear().apply()
        _state.value = ClientState()
    }
}

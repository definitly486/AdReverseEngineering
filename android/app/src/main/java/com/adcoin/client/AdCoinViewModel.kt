package com.adcoin.client

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ClientState(
    val email: String = "",
    val code: String = "",
    val codeSent: Boolean = false,
    val loading: Boolean = false,
    val message: String? = null,
    val tokenPresent: Boolean = false,
    val savedAccounts: List<SavedAccount> = emptyList(),
    val activeAccountKey: String? = null,
    val accountManagerOpen: Boolean = false,
    val addingAccount: Boolean = false,
    val userId: String? = null,
    val balance: Double? = null,
    val dailyProgress: Int? = null,
    val dailyTarget: Int? = null,
    val dailyReward: Int? = null,
    val checkingReward: Boolean = false,
    // Infinite view mode
    val infiniteMode: Boolean = false,
    val videosCompleted: Int = 0,
    val rewardInFlight: Boolean = false,
    val adReady: Boolean = false,
    val adHidden: Boolean = false,
    val rewardVerifiedForAd: Boolean = false,
    val autoShowNext: Boolean = false,
    val retryPending: Boolean = false,
    val recoverStalledAd: Boolean = false,
    // Автоматическая проверка MAX разрешается после фактического старта первого видео.
    val hasPlaybackStarted: Boolean = false,
    val recoveringSession: Boolean = false,
    val sessionStatus: String? = "API AdCoin: ожидаю результат проверки соединения.",
    val sessionStatusError: Boolean = false
)

class AdCoinViewModel(application: Application) : AndroidViewModel(application) {
    private val store = SecureSessionStore(application)
    private val api = AdCoinApi(store)
    private val backgroundPrefs = application.getSharedPreferences(
        BackgroundViewingService.PREFS_NAME, Application.MODE_PRIVATE
    )
    private val serverStatsPrefs = application.getSharedPreferences(
        "adreverse_server_stats", Application.MODE_PRIVATE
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

    private val _state = MutableStateFlow(
        ClientState(
            tokenPresent = !store.token().isNullOrBlank(),
            userId = store.userId(),
            savedAccounts = store.accounts(),
            activeAccountKey = store.activeAccountKey(),
            infiniteMode = backgroundPrefs.getBoolean(BackgroundViewingService.KEY_INFINITE_MODE, false),
            videosCompleted = backgroundPrefs.getInt(BackgroundViewingService.KEY_VIDEOS_COMPLETED, 0),
        )
    )
    val state: StateFlow<ClientState> = _state.asStateFlow()

    init {
        if (_state.value.infiniteMode && _state.value.tokenPresent) {
            // Restore only the user-visible session. MAX ad playback itself is Activity-bound.
            BackgroundViewingService.start(application)
        }
        if (_state.value.tokenPresent) refreshWallet()
    }


    fun exportAccountsJson(): String = store.exportAccountsJson()

    fun importAccountsJson(json: String) {
        runCatching { store.importAccountsJson(json) }
            .onSuccess { count ->
                _state.value = _state.value.copy(
                    savedAccounts = store.accounts(),
                    activeAccountKey = store.activeAccountKey(),
                    tokenPresent = !store.token().isNullOrBlank(),
                    userId = store.userId(),
                    message = "Импортировано аккаунтов: $count"
                )
            }
            .onFailure { error ->
                _state.value = _state.value.copy(
                    message = "Не удалось импортировать аккаунты: ${error.message ?: "ошибка файла"}"
                )
            }
    }

    fun openAccountManager() { _state.value = _state.value.copy(accountManagerOpen = true) }
    fun closeAccountManager() { _state.value = _state.value.copy(accountManagerOpen = false) }
    fun beginAddAccount() { _state.value = _state.value.copy(accountManagerOpen = false, addingAccount = true, email = "", code = "", codeSent = false, message = null) }
    fun cancelAddAccount() { _state.value = _state.value.copy(addingAccount = false, code = "", codeSent = false, message = null) }
    fun switchAccount(key: String) {
        if (key == store.activeAccountKey()) { closeAccountManager(); return }
        if (!store.activateAccount(key)) return
        stopInfiniteMode("Аккаунт переключён. Бесконечный режим остановлен.")
        balanceBeforeCurrentAd = null
        _state.value = _state.value.copy(accountManagerOpen = false, addingAccount = false, tokenPresent = true,
            userId = store.userId(), balance = null, dailyProgress = null, dailyTarget = null, dailyReward = null,
            checkingReward = false, rewardInFlight = false, adReady = false, adHidden = false,
            rewardVerifiedForAd = false, autoShowNext = false, hasPlaybackStarted = false, infiniteMode = false,
            videosCompleted = 0, activeAccountKey = store.activeAccountKey(), savedAccounts = store.accounts(),
            message = "Аккаунт переключён. Обновляем данные…")
        refreshWallet()
    }
    fun removeSavedAccount(key: String) {
        val active = key == store.activeAccountKey()
        store.removeAccount(key)
        val list = store.accounts()
        if (active && list.isNotEmpty()) {
            store.activateAccount(list.first().key)
            _state.value = _state.value.copy(tokenPresent = true, userId = list.first().userId,
                activeAccountKey = list.first().key, savedAccounts = list, accountManagerOpen = false,
                balance = null, hasPlaybackStarted = false, message = "Выбран другой аккаунт. Обновляем данные…")
            refreshWallet()
        } else if (active) _state.value = ClientState(savedAccounts = emptyList())
        else _state.value = _state.value.copy(savedAccounts = list)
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
                    store.saveAccount(current.email.trim(), token)
                    _state.value = _state.value.copy(
                        loading = false,
                        tokenPresent = true,
                        codeSent = false,
                        code = "",
                        savedAccounts = store.accounts(),
                        activeAccountKey = store.activeAccountKey(),
                        accountManagerOpen = false,
                        addingAccount = false,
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
            _state.value = _state.value.copy(
                loading = true,
                sessionStatus = "API AdCoin: запрашиваю баланс и проверяю соединение…",
                sessionStatusError = false
            )
            runCatching { api.wallet() }
                .onSuccess { wallet ->
                    store.updateUserId(wallet.userId)
                    persistServerStats(wallet)
                    val refreshedAccounts = store.accounts()
                    _state.value = _state.value.copy(
                        loading = false,
                        userId = wallet.userId ?: store.userId(),
                        savedAccounts = refreshedAccounts,
                        activeAccountKey = store.activeAccountKey(),
                        balance = wallet.balance,
                        dailyProgress = wallet.dailyProgress,
                        dailyTarget = wallet.dailyTarget,
                        dailyReward = wallet.dailyReward,
                        message = if (wallet.userId == null) {
                            "Баланс загружен. ID аккаунта для MAX не найден — показ рекламы отключён."
                        } else null,
                        sessionStatus = "API AdCoin: соединение восстановлено, данные аккаунта обновлены.",
                        sessionStatusError = false
                    )
                }
                .onFailure {
                    val error = it.message ?: "Не удалось обновить баланс"
                    _state.value = _state.value.copy(
                        loading = false,
                        message = error,
                        sessionStatus = "API AdCoin: ошибка запроса — $error. Токен и сессия сохранены.",
                        sessionStatusError = true
                    )
                }
        }
    }

    /** Enable infinite mode and automatically start the first ad as soon as MAX is ready. */
    fun startInfiniteMode() {
        if (_state.value.userId.isNullOrBlank()) {
            _state.value = _state.value.copy(message = "Нет userId — бесконечный режим недоступен.")
            return
        }
        backgroundPrefs.edit()
            .putBoolean(BackgroundViewingService.KEY_INFINITE_MODE, true)
            .putInt(BackgroundViewingService.KEY_VIDEOS_COMPLETED, 0)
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

        // Arm the watchdog for every actual MAX impression, regardless of
        // infinite mode. The timer is not tied to reward confirmation.
        BackgroundViewingService.onAdDisplayed(getApplication())

        _state.value = _state.value.copy(
            adReady = false, adHidden = false,
            rewardVerifiedForAd = false, autoShowNext = false,
            hasPlaybackStarted = true
        )
    }

    fun onMaxAdHidden() {
        BackgroundViewingService.onAdHidden(getApplication())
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

    fun onRewarded(rewardLabel: String, rewardAmount: Int) {
        // MAX may emit the callback only once per impression; ignore duplicate
        // callbacks while the corresponding AdCoin balance check is running.
        if (_state.value.rewardInFlight) {
            setMessage("Награда MAX уже проверяется; повторное событие проигнорировано.")
            return
        }

        val baseline = balanceBeforeCurrentAd ?: _state.value.balance
        Log.i("AdCoin.Reward", "MAX reward callback: label=$rewardLabel amount=$rewardAmount baseline=$baseline")

        viewModelScope.launch {
            _state.value = _state.value.copy(
                rewardInFlight = true,
                checkingReward = true,
                message = "MAX подтвердил награду ($rewardLabel × $rewardAmount). Проверяем баланс AdCoin…",
                sessionStatus = "Проверка награды: запрашиваю баланс AdCoin, чтобы подтвердить начисление.",
                sessionStatusError = false
            )

            var credited = false
            var lastRefreshSucceeded = false
            var rewardCheckAttempt = 0
            var networkRetry = 0

            // A temporary API outage is not a failed reward check. During the
            // user-enabled infinite session, keep waiting until the API responds
            // or the user explicitly stops that session.
            while (rewardCheckAttempt < 12) {
                val walletResult = runCatching { api.wallet() }
                val result = walletResult.getOrNull()
                if (result == null) {
                    lastRefreshSucceeded = false
                    if (!_state.value.infiniteMode) {
                        Log.w("AdCoin.Reward", "AdCoin API unavailable outside infinite mode; ending this reward check")
                        break
                    }

                    networkRetry++
                    val retryDelay = minOf(60_000L, 5_000L * networkRetry)
                    val error = walletResult.exceptionOrNull()
                    Log.w(
                        "AdCoin.Reward",
                        "AdCoin API unavailable; keeping the session alive and retrying in ${retryDelay}ms",
                        error
                    )
                    _state.value = _state.value.copy(
                        message = "API AdCoin временно недоступно. Экран остаётся включённым, повторная проверка через ${retryDelay / 1000} сек.",
                        sessionStatus = "API AdCoin не отвечает при проверке награды. Следующая попытка через ${retryDelay / 1000} сек.; просмотр и сессия сохранены.",
                        sessionStatusError = true
                    )
                    delay(retryDelay)
                    continue
                }

                lastRefreshSucceeded = true
                networkRetry = 0
                rewardCheckAttempt++
                store.updateUserId(result.userId)
                persistServerStats(result)
                val next = result.balance
                _state.value = _state.value.copy(
                    balance = next ?: _state.value.balance,
                    dailyProgress = result.dailyProgress ?: _state.value.dailyProgress,
                    dailyTarget = result.dailyTarget ?: _state.value.dailyTarget,
                    dailyReward = result.dailyReward ?: _state.value.dailyReward,
                    userId = result.userId ?: store.userId(),
                    sessionStatus = "API AdCoin ответило. Проверяю, появилось ли начисление в балансе…",
                    sessionStatusError = false
                )

                if (baseline != null && next != null && next > baseline + 0.0001) {
                    credited = true
                    Log.i("AdCoin.Reward", "AdCoin balance increased: $baseline -> $next")
                    break
                }

                // Give the backend time to post the reward before the next check.
                if (!credited && rewardCheckAttempt < 12) delay(5_000L)
            }

            val wasInfinite = _state.value.infiniteMode
            val completed = _state.value.videosCompleted + if (credited) 1 else 0
            backgroundPrefs.edit().putInt(BackgroundViewingService.KEY_VIDEOS_COMPLETED, completed).apply()
            _state.value = _state.value.copy(
                checkingReward = false,
                rewardInFlight = false,
                videosCompleted = completed,
                rewardVerifiedForAd = credited,
                sessionStatus = when {
                    credited -> "Награда подтверждена сервером AdCoin. Баланс обновлён."
                    !lastRefreshSucceeded -> "Не удалось проверить награду: API AdCoin не отвечает. Сессия сохранена."
                    else -> "API AdCoin доступно, но начисление пока не появилось в балансе."
                },
                sessionStatusError = !credited,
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
        }
    }

    /**
     * Simulate leaving and re-entering the account without deleting credentials,
     * stopping the process, or resetting the user's viewing preferences.
     */
    fun recoverSession(reason: String) {
        if (_state.value.recoveringSession || !_state.value.tokenPresent) return

        Log.w("AdCoin.Session", "IN_PROCESS_RELOGIN_START reason=$reason")
        // API re-login must not reset MAX/UI playback state. The controller owns
        // adReady; its onAdLoaded callback is the only source that may enable the button.
        _state.value = _state.value.copy(
            recoveringSession = true,
            loading = false,
            message = "Восстанавливаем сессию AdCoin без перезапуска приложения…",
            sessionStatus = "Восстановление: переподключаюсь к API AdCoin. Приложение продолжает работать.",
            sessionStatusError = false
        )

        viewModelScope.launch {
            var lastError: Throwable? = null
            repeat(3) { attempt ->
                _state.value = _state.value.copy(
                    sessionStatus = "Восстановление API: попытка ${attempt + 1}/3 — запрашиваю данные аккаунта…",
                    sessionStatusError = false
                )
                val result = runCatching { api.wallet() }
                val wallet = result.getOrNull()
                if (wallet != null) {
                    store.updateUserId(wallet.userId)
                    persistServerStats(wallet)
                    _state.value = _state.value.copy(
                        recoveringSession = false,
                        loading = false,
                        tokenPresent = true,
                        userId = wallet.userId ?: store.userId(),
                        balance = wallet.balance ?: _state.value.balance,
                        dailyProgress = wallet.dailyProgress ?: _state.value.dailyProgress,
                        dailyTarget = wallet.dailyTarget ?: _state.value.dailyTarget,
                        dailyReward = wallet.dailyReward ?: _state.value.dailyReward,
                        message = "Сессия восстановлена. Проверяем готовность рекламы…",
                        sessionStatus = "Готово: API AdCoin отвечает, сессия восстановлена без перезапуска приложения.",
                        sessionStatusError = false
                    )
                    Log.i("AdCoin.Session", "IN_PROCESS_RELOGIN_OK attempt=${attempt + 1}")
                    return@launch
                }
                lastError = result.exceptionOrNull()
                Log.w("AdCoin.Session", "API recovery attempt ${attempt + 1}/3 failed", lastError)
                _state.value = _state.value.copy(
                    sessionStatus = "API AdCoin не ответило (попытка ${attempt + 1}/3): ${lastError?.message ?: "неизвестная ошибка"}. ${if (attempt < 2) "Повтор через 3 секунды…" else "Больше попыток не осталось."}",
                    sessionStatusError = true
                )
                if (attempt < 2) delay(3_000L)
            }

            _state.value = _state.value.copy(
                recoveringSession = false,
                loading = false,
                // Keep the saved token and account state; an API outage is not logout.
                tokenPresent = !store.token().isNullOrBlank(),
                message = "API AdCoin пока недоступно. Сессия сохранена; повторите восстановление позже. ${lastError?.message.orEmpty()}",
                sessionStatus = "Восстановление не удалось: API AdCoin недоступно после 3 попыток. Аккаунт не разлогинен, токен сохранён.",
                sessionStatusError = true
            )
            Log.e("AdCoin.Session", "IN_PROCESS_RELOGIN_API_UNAVAILABLE", lastError)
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

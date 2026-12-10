package com.adcoin.client

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.UUID

/**
 * Headless-style QA launcher: the only visible UI is a quiet loading/status
 * surface while MAX prepares the real rewarded ad. No manual load/show buttons.
 */
open class QaWindowActivity : Activity(), QaRewardedAdCoordinator.Callback {
    private val qaWindowId = UUID.randomUUID().toString().take(8)
    private var slot = -1
    private var accountLabel = "Не выбран"
    private var accountKeyTag = "none"
    private var accountKey = ""
    private val realRewardMode: Boolean get() = slot >= 0
    private val qaScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var rewardStore: SecureSessionStore? = null
    private var rewardApi: AdCoinApi? = null
    private var balanceBeforeAd: Double? = null
    private var rewardCheckStarted = false
    private var autoShowAfterLoad = false
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        slot = intent.getIntExtra(EXTRA_SLOT, -1)
        accountLabel = intent.getStringExtra(EXTRA_ACCOUNT_LABEL) ?: "Не выбран"
        accountKeyTag = intent.getStringExtra(EXTRA_ACCOUNT_TAG) ?: "none"
        accountKey = intent.getStringExtra(EXTRA_ACCOUNT_KEY).orEmpty()
        autoShowAfterLoad = intent.getBooleanExtra(EXTRA_AUTO_SHOW, false)

        if (realRewardMode && accountKey.isNotBlank()) {
            rewardStore = SecureSessionStore(applicationContext, accountKey)
            rewardApi = AdCoinApi(rewardStore!!)
        }

        status = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
            text = "Подготовка настоящей MAX-рекламы…"
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(status, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        setContentView(root)
        title = "MAX LIVE"

        val unit = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID
        if (!realRewardMode) {
            renderStatus("Не выбран аккаунт AdCoin. Закройте это окно и откройте QA для сохранённого аккаунта.")
        } else if (accountKey.isBlank()) {
            renderStatus("Не передан ключ выбранного аккаунта AdCoin. Показ остановлен.")
        } else if (unit.isBlank()) {
            renderStatus("APPLOVIN_REWARDED_AD_UNIT_ID не задан. Показ невозможен.")
        } else {
            renderStatus("Подключение к MAX. Настоящая rewarded-реклама запустится автоматически после загрузки.")
        }

        val processName = if (android.os.Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName() else "unknown"
        Log.i(TAG, "QA_WINDOW_CREATE id=$qaWindowId taskId=$taskId slot=$slot pid=${android.os.Process.myPid()} process=$processName accountTag=$accountKeyTag source=MAX_LIVE adUnitHash=${hash(unit)}")

        if (realRewardMode && accountKey.isNotBlank() && unit.isNotBlank() &&
            intent.getBooleanExtra(EXTRA_AUTO_LOAD, false)
        ) {
            status.post {
                if (!isFinishing && !isDestroyed) requestMaxAd()
            }
        }
    }

    private fun requestMaxAd() {
        renderStatus("Получаю исходный баланс аккаунта и подготавливаю MAX…")
        val sdkKey = BuildConfig.APPLOVIN_SDK_KEY
        if (sdkKey.isBlank()) {
            renderStatus("APPLOVIN_SDK_KEY не задан. Невозможно инициализировать MAX.")
            return
        }
        val api = rewardApi
        if (api == null) {
            renderStatus("Показ остановлен: отсутствует ключ выбранного аккаунта AdCoin.")
            return
        }

        // Resolve this window's account identity before initializing/loading MAX.
        // Do not write userId back to the shared encrypted preferences from
        // multiple QA processes; the shared coordinator applies it immediately before this account's queued load.
        qaScope.launch {
            val walletResult = runCatching { api.wallet() }
            val wallet = walletResult.getOrNull()
            if (wallet?.balance == null) {
                renderStatus("Не удалось получить исходный баланс AdCoin. Показ остановлен: ${walletResult.exceptionOrNull()?.message ?: "баланс отсутствует"}.")
                return@launch
            }
            balanceBeforeAd = wallet.balance
            if (wallet.userId.isNullOrBlank()) {
                renderStatus("У аккаунта AdCoin отсутствует user ID. Загрузка MAX остановлена, чтобы не использовать идентификатор другого аккаунта.")
                return@launch
            }
            MaxSdkInitializer.initialize(this@QaWindowActivity, sdkKey) { error ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (error != null) {
                        renderStatus("Ошибка инициализации MAX: ${error.message}")
                    } else {
                        Log.i(TAG, "QA_MAX_PROCESS_READY window=$qaWindowId pid=${android.os.Process.myPid()} accountUserIdPresent=${!wallet.userId.isNullOrBlank()}")
                        QaRewardedAdCoordinator.requestLoad(this@QaWindowActivity, qaWindowId, this@QaWindowActivity, wallet.userId)
                    }
                }
            }
        }
    }

    override fun onLoaded() {
        runOnUiThread {
            if (autoShowAfterLoad) {
                autoShowAfterLoad = false
                renderStatus("Реклама загружена, баланс зафиксирован. Открываю MAX-рекламу…")
                QaRewardedAdCoordinator.requestShow(qaWindowId)
            } else {
                renderStatus("MAX-реклама готова. Ожидаю команду на показ.")
            }
        }
    }

    override fun onLoadQueued(message: String) = runOnUiThread {
        renderStatus("Ожидаю завершения предыдущего MAX-показа. Следующая реклама запустится автоматически.")
        Log.i(TAG, "QA_AD_WAITING_IN_QUEUE id=$qaWindowId detail=$message")
    }

    override fun onLoadFailed(message: String) = runOnUiThread {
        renderStatus("Не удалось загрузить MAX-рекламу: $message")
    }

    override fun onDisplayed() = runOnUiThread {
        rewardCheckStarted = false
        renderStatus("MAX-реклама открыта. Ожидаю завершения просмотра и reward callback…")
    }

    override fun onDisplayFailed(message: String) = runOnUiThread {
        renderStatus("MAX не смог открыть рекламу: $message")
    }

    override fun onHidden() = runOnUiThread {
        renderStatus("Реклама закрыта. Проверяю результат начисления AdCoin…")
    }

    override fun onClicked() {
        Log.i(TAG, "QA_AD_CLICKED id=$qaWindowId")
    }

    override fun onRewarded(label: String, amount: Int) {
        Log.i(TAG, "QA_MAX_REWARD_CALLBACK window=$qaWindowId label=$label amount=$amount")
        if (rewardCheckStarted) return
        rewardCheckStarted = true
        qaScope.launch {
            val baseline = balanceBeforeAd
            val api = rewardApi
            if (baseline == null || api == null) {
                renderStatus("MAX сообщил о награде, но исходный баланс недоступен. Начисление не подтверждено.")
                return@launch
            }
            renderStatus("MAX сообщил о награде ($label × $amount). Проверяю баланс выбранного аккаунта…")
            var attempt = 0
            while (attempt < 12 && !isFinishing && !isDestroyed) {
                attempt++
                val result = runCatching { api.wallet() }
                val wallet = result.getOrNull()
                val current = wallet?.balance
                if (current != null) {
                    if (current > baseline + 0.0001) {
                        renderStatus("Награда подтверждена сервером AdCoin. Баланс: $baseline → $current. Аккаунт: $accountLabel.")
                        return@launch
                    }
                }
                if (attempt < 12) {
                    renderStatus("Ожидаю подтверждения награды AdCoin… Проверка $attempt/12.")
                    delay(5_000L)
                }
            }
            renderStatus("MAX сообщил о награде, но увеличение баланса AdCoin не подтверждено.")
        }
    }

    override fun onDestroy() {
        qaScope.cancel()
        QaRewardedAdCoordinator.release(qaWindowId)
        QaWindowSlots.release(this, slot)
        Log.i(TAG, "QA_WINDOW_DESTROY id=$qaWindowId taskId=$taskId finishing=$isFinishing slot=$slot")
        super.onDestroy()
    }

    private fun renderStatus(message: String) {
        if (!::status.isInitialized) return
        status.text = message
        Log.i(TAG, "QA_WINDOW_STATUS id=$qaWindowId slot=$slot message=$message")
    }

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .take(6).joinToString("") { "%02x".format(it) }

    companion object {
        const val EXTRA_SLOT = "qa_slot"
        const val EXTRA_ACCOUNT_LABEL = "qa_account_label"
        const val EXTRA_ACCOUNT_TAG = "qa_account_tag"
        const val EXTRA_ACCOUNT_KEY = "qa_account_key"
        const val EXTRA_AUTO_LOAD = "qa_auto_load"
        const val EXTRA_AUTO_SHOW = "qa_auto_show"
        private const val TAG = "AdReverse.MultiWindowQA"
    }
}


/** Each concrete QA Activity is pinned to its own Android process in the manifest. */
class QaProcess1Activity : QaWindowActivity()
class QaProcess2Activity : QaWindowActivity()
class QaProcess3Activity : QaWindowActivity()

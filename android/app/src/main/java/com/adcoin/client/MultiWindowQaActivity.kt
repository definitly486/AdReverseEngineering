package com.adcoin.client

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.AtomicFile
import java.io.File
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
 * Shared across the main app and all isolated :qaN processes.
 * AtomicFile ensures every QA process reads either the old or the new value.
 */
internal object QaAdTimeoutSettings {
    const val DEFAULT_TIMEOUT_SECONDS = 50
    private const val MIN_TIMEOUT_SECONDS = 1
    private const val MAX_TIMEOUT_SECONDS = 3_600
    private const val FILE_NAME = "qa_ad_display_timeout_seconds"

    private fun storage(context: android.content.Context) =
        AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))

    fun readTimeoutSeconds(context: android.content.Context): Int =
        runCatching {
            storage(context).openRead().bufferedReader().use { it.readText().trim().toInt() }
                .coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)
        }.getOrDefault(DEFAULT_TIMEOUT_SECONDS)

    fun writeTimeoutSeconds(context: android.content.Context, seconds: Int) {
        require(seconds in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS)
        val file = storage(context)
        var stream: java.io.FileOutputStream? = null
        try {
            stream = file.startWrite()
            stream.write(seconds.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            if (stream != null) file.failWrite(stream)
            throw error
        }
    }
}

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
    private var balanceFetchWakeLock: PowerManager.WakeLock? = null
    private var rewardCheckStarted = false
    private var autoShowAfterLoad = false
    private var autoRelaunchAfterClose = false
    private var autoRelaunchScheduled = false
    private lateinit var status: TextView
    private val qaWatchdogHandler = Handler(Looper.getMainLooper())
    private var qaAdDisplayedAt = 0L
    private val qaAdWatchdog = object : Runnable {
        override fun run() {
            if (qaAdDisplayedAt == 0L || isFinishing || isDestroyed) return
            val elapsed = SystemClock.elapsedRealtime() - qaAdDisplayedAt
            val timeoutMs = QaAdTimeoutSettings.readTimeoutSeconds(applicationContext) * 1_000L
            if (elapsed >= timeoutMs) {
                qaAdDisplayedAt = 0L
                val maxActivity = (application as? AdCoinApplication)?.currentMaxAdActivity
                if (maxActivity != null &&
                    maxActivity.javaClass.name.startsWith("com.applovin.adview.AppLovinFullscreen") &&
                    !maxActivity.isFinishing && !maxActivity.isDestroyed
                ) {
                    Log.e(TAG, "QA_AD_DISPLAY_TIMEOUT window=$qaWindowId elapsed=${elapsed}ms; removing complete MAX task activity=${maxActivity.javaClass.name} taskId=${maxActivity.taskId}")
                    // MAX uses its own taskAffinity, so finish() alone may leave
                    // the Freeform task in Recents. Remove the entire ad task.
                    maxActivity.finishAndRemoveTask()
                } else {
                    Log.e(TAG, "QA_AD_DISPLAY_TIMEOUT window=$qaWindowId elapsed=${elapsed}ms; no live MAX Activity reference in this QA process")
                }

                // Close this QA task and automatically open a fresh QA/MAX window
                // for the same account after the one-second cooldown.
                closeAndScheduleQaRelaunch("watchdog timeout")
                return
            }
            qaWatchdogHandler.postDelayed(this, QA_WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        slot = intent.getIntExtra(EXTRA_SLOT, -1)
        accountLabel = intent.getStringExtra(EXTRA_ACCOUNT_LABEL) ?: "Не выбран"
        accountKeyTag = intent.getStringExtra(EXTRA_ACCOUNT_TAG) ?: "none"
        accountKey = intent.getStringExtra(EXTRA_ACCOUNT_KEY).orEmpty()
        autoShowAfterLoad = intent.getBooleanExtra(EXTRA_AUTO_SHOW, false)
        autoRelaunchAfterClose = intent.getBooleanExtra(EXTRA_AUTO_RELAUNCH, false)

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

        // Keep the device awake until the server returns the initial balance.
        // The screen flag keeps this window visible; the partial wake lock keeps the CPU awake.
        beginBalanceFetchKeepAwake()

        // Resolve this window's account identity before initializing/loading MAX.
        // Do not write userId back to the shared encrypted preferences from
        // multiple QA processes; the shared coordinator applies it immediately before this account's queued load.
        qaScope.launch {
            val walletResult = runCatching { api.wallet() }
            releaseBalanceFetchKeepAwake("balance response received")
            val wallet = walletResult.getOrNull()
            if (wallet?.balance == null) {
                val error = walletResult.exceptionOrNull()
                renderStatus("Не удалось получить исходный баланс AdCoin. Показ остановлен: ${error?.message ?: "баланс отсутствует"}.")
                if (isNetworkConnectionError(error)) {
                    Log.w(TAG, "QA_BALANCE_NETWORK_ERROR_RESTART window=$qaWindowId accountTag=$accountKeyTag", error)
                    closeAndScheduleQaRelaunch(
                        reason = "AdCoin balance network connection failed",
                        force = true,
                        delayMs = QA_NETWORK_RELAUNCH_DELAY_MS
                    )
                }
                return@launch
            }
            balanceBeforeAd = wallet.balance
            // Prefer the ID returned by this account's API response. If the
            // response omits it, use only the ID already persisted under this
            // exact fixed account key; never read the globally active account.
            rewardStore?.updateUserId(wallet.userId)
            val resolvedUserId = wallet.userId?.takeIf { it.isNotBlank() }
                ?: rewardStore?.userId()?.takeIf { it.isNotBlank() }
            if (resolvedUserId.isNullOrBlank()) {
                Log.e(TAG, "QA_ACCOUNT_USER_ID_MISSING window=$qaWindowId accountTag=$accountKeyTag storedUserIdPresent=${!rewardStore?.userId().isNullOrBlank()}")
                renderStatus("У этого аккаунта AdCoin отсутствует user ID. Перезапускаю QA-окно через 5 секунд.")
                closeAndScheduleQaRelaunch(
                    reason = "AdCoin account user ID missing",
                    force = true,
                    delayMs = QA_NETWORK_RELAUNCH_DELAY_MS
                )
                return@launch
            }
            MaxSdkInitializer.initialize(this@QaWindowActivity, sdkKey) { error ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (error != null) {
                        renderStatus("Ошибка инициализации MAX: ${error.message}")
                    } else {
                        Log.i(TAG, "QA_MAX_PROCESS_READY window=$qaWindowId pid=${android.os.Process.myPid()} accountUserIdPresent=true source=${if (!wallet.userId.isNullOrBlank()) "api" else "stored-account"}")
                        QaRewardedAdCoordinator.requestLoad(this@QaWindowActivity, qaWindowId, this@QaWindowActivity, resolvedUserId)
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
        if (message.contains("code=204")) {
            Log.w(TAG, "QA_MAX_NO_FILL_RESTART window=$qaWindowId accountTag=$accountKeyTag")
            closeAndScheduleQaRelaunch("MAX no fill 204", force = true)
        }
    }

    override fun onDisplayed() = runOnUiThread {
        rewardCheckStarted = false
        qaWatchdogHandler.removeCallbacks(qaAdWatchdog)
        qaAdDisplayedAt = SystemClock.elapsedRealtime()
        val timeoutSeconds = QaAdTimeoutSettings.readTimeoutSeconds(applicationContext)
        Log.i(TAG, "QA_AD_DISPLAYED window=$qaWindowId; timeout=${timeoutSeconds}s watchdog armed")
        qaWatchdogHandler.postDelayed(qaAdWatchdog, QA_WATCHDOG_INTERVAL_MS)
        renderStatus("MAX-реклама открыта. Таймер принудительного закрытия: ${timeoutSeconds} секунд.")
    }

    override fun onDisplayFailed(message: String) = runOnUiThread {
        clearQaAdWatchdog("display failed")
        renderStatus("MAX не смог открыть рекламу: $message")
    }

    override fun onHidden() = runOnUiThread {
        clearQaAdWatchdog("MAX hidden")
        renderStatus("Реклама закрыта. Через 1 секунду открою следующее QA-окно…")
        if (autoRelaunchAfterClose) closeAndScheduleQaRelaunch("MAX hidden")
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
        clearQaAdWatchdog("QA window destroyed")
        releaseBalanceFetchKeepAwake("QA window destroyed")
        qaScope.cancel()
        QaRewardedAdCoordinator.release(qaWindowId)
        QaWindowSlots.release(this, slot)
        Log.i(TAG, "QA_WINDOW_DESTROY id=$qaWindowId taskId=$taskId finishing=$isFinishing slot=$slot")
        super.onDestroy()
    }

    private fun closeAndScheduleQaRelaunch(
        reason: String,
        force: Boolean = false,
        delayMs: Long = QA_AUTO_RELAUNCH_DELAY_MS
    ) {
        if (autoRelaunchScheduled || (!autoRelaunchAfterClose && !force) || !realRewardMode ||
            accountKey.isBlank() || isFinishing || isDestroyed
        ) return
        autoRelaunchScheduled = true
        clearQaAdWatchdog("auto relaunch: $reason")
        val savedLabel = accountLabel
        val savedTag = accountKeyTag
        val savedKey = accountKey
        Log.i(TAG, "QA_AUTO_RELAUNCH_SCHEDULED window=$qaWindowId delayMs=$delayMs reason=$reason")
        // Keep this Activity/process alive during the cooldown. If the task is
        // removed first, Android may kill :qaN and its Handler before the
        // callback can invoke the same launcher used by the account button.
        qaWatchdogHandler.postDelayed({
            if (!autoRelaunchScheduled || isFinishing || isDestroyed) return@postDelayed
            launchReplacementQaWindow(savedLabel, savedTag, savedKey)
        }, delayMs)
    }

    private fun launchReplacementQaWindow(label: String, tag: String, key: String) {
        // Use the exact same launcher as the account's "QA-окно" button.
        // Keeping an Activity context preserves the same task/window launch path.
        // Free the closing window's slot only after the one-second cooldown,
        // then invoke the exact same launcher as the account's QA-окно button.
        // Start the replacement before removing this task so the :qaN process
        // remains alive and the newly launched Activity can take over that slot.
        if (slot >= 0) {
            QaWindowSlots.release(this, slot)
            slot = -1
        }
        val launched = QaWindowLauncher.launch(
            context = this,
            accountLabel = label,
            accountTag = tag,
            accountKey = key,
            autoRelaunch = true
        )
        if (launched) {
            Log.i(TAG, "QA_AUTO_RELAUNCH_STARTED oldWindow=$qaWindowId accountTag=$tag")
            finishAndRemoveTask()
        } else {
            Log.w(TAG, "QA_AUTO_RELAUNCH_WAIT_NO_SLOT oldWindow=$qaWindowId")
            qaWatchdogHandler.postDelayed(
                { launchReplacementQaWindow(label, tag, key) },
                QA_SLOT_RETRY_DELAY_MS
            )
        }
    }
    private fun beginBalanceFetchKeepAwake() {
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching {
            val powerManager = getSystemService(PowerManager::class.java)
                ?: error("PowerManager недоступен")
            // PARTIAL_WAKE_LOCK keeps only the CPU awake. Use a screen wake lock
            // so the tablet display cannot turn off before the balance response.
            @Suppress("DEPRECATION")
            val screenWakeLockFlags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE
            balanceFetchWakeLock = powerManager.newWakeLock(
                screenWakeLockFlags,
                "AdReverse:QaBalanceFetch"
            ).apply {
                setReferenceCounted(false)
                acquire(BALANCE_FETCH_WAKELOCK_TIMEOUT_MS)
            }
            Log.i(TAG, "QA_BALANCE_FETCH_SCREEN_WAKELOCK_STARTED window=$qaWindowId held=${balanceFetchWakeLock?.isHeld}")
        }.onFailure {
            Log.w(TAG, "Не удалось заблокировать сон на время получения баланса", it)
        }
    }

    private fun releaseBalanceFetchKeepAwake(reason: String) {
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching {
            balanceFetchWakeLock?.takeIf { it.isHeld }?.release()
        }.onFailure {
            Log.w(TAG, "Не удалось освободить wake lock", it)
        }
        balanceFetchWakeLock = null
        Log.i(TAG, "QA_BALANCE_FETCH_KEEP_AWAKE_RELEASED window=$qaWindowId reason=$reason")
    }

    private fun isNetworkConnectionError(error: Throwable?): Boolean {
        if (error == null) return false
        return generateSequence(error) { it.cause }.any { cause ->
            val type = cause.javaClass.name
            val message = cause.message.orEmpty().lowercase()
            type.contains("IOException") ||
                type.contains("SocketTimeoutException") ||
                type.contains("UnknownHostException") ||
                message.contains("failed to connect") ||
                message.contains("timed out") ||
                message.contains("timeout") ||
                message.contains("unable to resolve host")
        }
    }

    private fun clearQaAdWatchdog(reason: String) {
        qaAdDisplayedAt = 0L
        qaWatchdogHandler.removeCallbacks(qaAdWatchdog)
        Log.i(TAG, "QA_AD_WATCHDOG_CLEARED window=$qaWindowId reason=$reason")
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
        const val EXTRA_AUTO_RELAUNCH = "qa_auto_relaunch"
        private const val TAG = "AdReverse.MultiWindowQA"
        private const val QA_WATCHDOG_INTERVAL_MS = 1_000L
        private const val QA_AUTO_RELAUNCH_DELAY_MS = 1_000L
        private const val QA_NETWORK_RELAUNCH_DELAY_MS = 5_000L
        private const val QA_SLOT_RETRY_DELAY_MS = 250L
        private const val BALANCE_FETCH_WAKELOCK_TIMEOUT_MS = 300_000L
    }
}


/** Each concrete QA Activity is pinned to its own Android process in the manifest. */
class QaProcess1Activity : QaWindowActivity()
class QaProcess2Activity : QaWindowActivity()
class QaProcess3Activity : QaWindowActivity()
class QaProcess4Activity : QaWindowActivity()
class QaProcess5Activity : QaWindowActivity()
class QaProcess6Activity : QaWindowActivity()
class QaProcess7Activity : QaWindowActivity()
class QaProcess8Activity : QaWindowActivity()
class QaProcess9Activity : QaWindowActivity()
class QaProcess10Activity : QaWindowActivity()
class QaProcess11Activity : QaWindowActivity()
class QaProcess12Activity : QaWindowActivity()
class QaProcess13Activity : QaWindowActivity()
class QaProcess14Activity : QaWindowActivity()
class QaProcess15Activity : QaWindowActivity()
class QaProcess16Activity : QaWindowActivity()
class QaProcess17Activity : QaWindowActivity()
class QaProcess18Activity : QaWindowActivity()
class QaProcess19Activity : QaWindowActivity()
class QaProcess20Activity : QaWindowActivity()
class QaProcess21Activity : QaWindowActivity()
class QaProcess22Activity : QaWindowActivity()
class QaProcess23Activity : QaWindowActivity()
class QaProcess24Activity : QaWindowActivity()
class QaProcess25Activity : QaWindowActivity()
class QaProcess26Activity : QaWindowActivity()
class QaProcess27Activity : QaWindowActivity()
class QaProcess28Activity : QaWindowActivity()
class QaProcess29Activity : QaWindowActivity()
class QaProcess30Activity : QaWindowActivity()
class QaProcess31Activity : QaWindowActivity()
class QaProcess32Activity : QaWindowActivity()
class QaProcess33Activity : QaWindowActivity()
class QaProcess34Activity : QaWindowActivity()
class QaProcess35Activity : QaWindowActivity()
class QaProcess36Activity : QaWindowActivity()
class QaProcess37Activity : QaWindowActivity()
class QaProcess38Activity : QaWindowActivity()
class QaProcess39Activity : QaWindowActivity()
class QaProcess40Activity : QaWindowActivity()

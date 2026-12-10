package com.adcoin.client
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.TextView
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.UUID

class MultiWindowQaActivity : Activity(), QaRewardedAdCoordinator.Callback {
    private val qaWindowId = UUID.randomUUID().toString().take(8)
    private var slot = -1
    private var accountLabel = "Не выбран"
    private var accountKeyTag = "none"
    private var accountKey = ""
    private val realRewardMode: Boolean get() = slot == 0
    private val qaScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var rewardStore: SecureSessionStore? = null
    private var rewardApi: AdCoinApi? = null
    private var balanceBeforeAd: Double? = null
    private var rewardCheckStarted = false
    private var googleTestAd: RewardedAd? = null
    private var googleTestLoadInProgress = false
    private lateinit var status: TextView
    private lateinit var loadButton: Button
    private lateinit var showButton: Button
    private var maxWindowMirror: MaxWindowMirror? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        slot = intent.getIntExtra(EXTRA_SLOT, -1)
        accountLabel = intent.getStringExtra(EXTRA_ACCOUNT_LABEL) ?: "Не выбран"
        accountKeyTag = intent.getStringExtra(EXTRA_ACCOUNT_TAG) ?: "none"
        accountKey = intent.getStringExtra(EXTRA_ACCOUNT_KEY).orEmpty()
        if (realRewardMode && accountKey.isNotBlank()) {
            rewardStore = SecureSessionStore(applicationContext, accountKey)
            rewardApi = AdCoinApi(rewardStore!!)
        }
        if (!realRewardMode) {
            setupMirrorWindow()
            return
        }
        status = TextView(this).apply { textSize = 13f; setTextColor(Color.WHITE); setPadding(12,12,12,12) }
        loadButton = Button(this).apply { text = if (realRewardMode) "Загрузить MAX LIVE" else "Загрузить тестовую рекламу"; setOnClickListener { requestTestAd() } }
        showButton = Button(this).apply { text = if (realRewardMode) "Показать MAX с наградой" else "Показать тестовую рекламу"; isEnabled = false; setOnClickListener { if (realRewardMode) QaRewardedAdCoordinator.requestShow(qaWindowId) else showGoogleTestAd() } }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(10,10,10,10); setBackgroundColor(Color.rgb(32,42,54))
            addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,0,1f))
            addView(loadButton); addView(showButton)
            addView(Button(this@MultiWindowQaActivity).apply { text = "Закрыть это QA-окно"; setOnClickListener { finish() } })
        }
        setContentView(root); title = "AdReverse QA $qaWindowId"
        val unit = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID
        if (realRewardMode && unit.isBlank()) {
            loadButton.isEnabled = false; renderStatus("APPLOVIN_REWARDED_AD_UNIT_ID не задан.")
        } else renderStatus(if (realRewardMode) "MAX LIVE: production ad unit; награда сверяется с балансом выбранного аккаунта AdCoin." else "GOOGLE TEST: отдельный Google Mobile Ads demo rewarded unit. Не зависит от MAX Test Mode и не начисляет AdCoin.")
        Log.i(TAG, "QA_WINDOW_CREATE id=$qaWindowId taskId=$taskId slot=$slot accountTag=$accountKeyTag source=${if (realRewardMode) "MAX_LIVE" else "GOOGLE_TEST"} adUnitHash=${if (realRewardMode) hash(unit) else "google-demo"}")
        if (intent.getBooleanExtra(EXTRA_AUTO_LOAD, false) && (!realRewardMode || unit.isNotBlank())) {
            // A replacement Freeform window should be ready to use without
            // requiring the user to press Load manually.
            loadButton.post {
                if (!isFinishing && !isDestroyed) requestTestAd()
            }
        }
    }
    private fun setupMirrorWindow() {
        status = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(10, 6, 10, 6)
            text = "Ожидаю окно MAX…"
        }
        val mirrorView = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(status, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(mirrorView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            addView(Button(this@MultiWindowQaActivity).apply {
                text = "Закрыть зеркало"
                setOnClickListener { finish() }
            })
        }
        setContentView(root)
        title = "MAX mirror · $qaWindowId"
        maxWindowMirror = MaxWindowMirror(this, mirrorView, status)
        renderMirrorStatus("Второе окно ожидает изображение текущего MAX-показа. Новая реклама не запрашивается; награда здесь отключена.")
        Log.i(TAG, "QA_WINDOW_MIRROR_CREATE id=$qaWindowId slot=$slot")
    }

    private fun renderMirrorStatus(message: String) {
        if (!::status.isInitialized) return
        status.text = "MAX MIRROR / NO REWARD\nWindow: $qaWindowId | Task: $taskId\n$message"
    }

    private fun requestTestAd() {
        loadButton.isEnabled = false
        showButton.isEnabled = false
        if (!realRewardMode) { requestGoogleTestAd(); return }
        renderStatus("Запрашиваю MAX LIVE-рекламу…")
        val sdkKey = BuildConfig.APPLOVIN_SDK_KEY
        if (sdkKey.isBlank()) { loadButton.isEnabled = true; renderStatus("APPLOVIN_SDK_KEY не задан."); return }
        MaxSdkInitializer.initialize(this, sdkKey) { error ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (error != null) { loadButton.isEnabled = true; renderStatus("Ошибка инициализации MAX: ${error.message}") }
                else QaRewardedAdCoordinator.requestLoad(this, qaWindowId, this)
            }
        }
    }

    /** Google demo inventory is independent of MAX Test Mode, allowing a test ad and MAX live ad in one process. */
    private fun requestGoogleTestAd() {
        if (googleTestLoadInProgress) return
        googleTestLoadInProgress = true
        googleTestAd = null
        renderStatus("Инициализирую Google Mobile Ads и загружаю официальное тестовое rewarded-объявление…")
        QaGoogleTestAdInitializer.initialize(applicationContext) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                RewardedAd.load(this, GOOGLE_TEST_REWARDED_AD_UNIT_ID, AdRequest.Builder().build(), object : RewardedAdLoadCallback() {
                    override fun onAdLoaded(ad: RewardedAd) {
                        googleTestLoadInProgress = false
                        googleTestAd = ad
                        val responseId = ad.responseInfo?.responseId ?: "unavailable"
                        val adapter = ad.responseInfo?.mediationAdapterClassName ?: "unavailable"
                        Log.i(TAG, "QA_GOOGLE_TEST_AD_LOADED_CONFIRMED window=$qaWindowId adUnit=$GOOGLE_TEST_REWARDED_AD_UNIT_ID responseId=$responseId adapter=$adapter")
                        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                            override fun onAdShowedFullScreenContent() {
                                Log.i(TAG, "QA_GOOGLE_TEST_AD_SHOWN_CONFIRMED window=$qaWindowId adUnit=$GOOGLE_TEST_REWARDED_AD_UNIT_ID responseId=$responseId adapter=$adapter")
                                renderStatus("Google SDK подтвердил фактический показ TEST-рекламы. Подложка/видео за окном не является рекламным источником.")
                            }
                            override fun onAdDismissedFullScreenContent() {
                                googleTestAd = null
                                showButton.isEnabled = false
                                loadButton.isEnabled = true
                                renderStatus("Google TEST-показ завершён. Награда не начислялась. Можно загрузить следующий тестовый показ.")
                            }
                            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                                googleTestAd = null
                                showButton.isEnabled = false
                                loadButton.isEnabled = true
                                renderStatus("Google TEST не удалось показать: ${error.message} (code=${error.code}). Загрузите объявление повторно.")
                            }
                        }
                        showButton.isEnabled = true
                        loadButton.isEnabled = false
                        renderStatus("Google TEST-реклама загружена. Нажмите «Показать тестовую рекламу». MAX LIVE-слот может работать независимо.")
                        Log.i(TAG, "QA_GOOGLE_TEST_AD_LOADED window=$qaWindowId")
                    }
                    override fun onAdFailedToLoad(error: LoadAdError) {
                        googleTestLoadInProgress = false
                        googleTestAd = null
                        loadButton.isEnabled = true
                        showButton.isEnabled = false
                        renderStatus("Google TEST-реклама не загрузилась: ${error.message} (code=${error.code}, domain=${error.domain}). Проверьте Google Play services и сеть.")
                        Log.w(TAG, "QA_GOOGLE_TEST_AD_LOAD_FAILED window=$qaWindowId code=${error.code} domain=${error.domain}: ${error.message}")
                    }
                })
            }
        }
    }

    private fun showGoogleTestAd() {
        val ad = googleTestAd
        if (ad == null) {
            showButton.isEnabled = false
            renderStatus("Тестовая реклама ещё не загружена. Нажмите «Загрузить тестовую рекламу».")
            return
        }
        showButton.isEnabled = false
        loadButton.isEnabled = false
        ad.show(this) {
            renderStatus("Google TEST reward callback получен и намеренно проигнорирован. Баланс AdCoin не меняется.")
            Log.i(TAG, "QA_GOOGLE_TEST_REWARD_IGNORED window=$qaWindowId")
        }
    }

    override fun onLoaded() {
        runOnUiThread {
            loadButton.isEnabled = false
            if (!realRewardMode) {
                showButton.isEnabled = true
                renderStatus("Реклама загружена из общего production ad unit. Reward callback будет проигнорирован; объявление не становится тестовым.")
            } else {
                showButton.isEnabled = false
                renderStatus("Реклама загружена. Получаю исходный баланс выбранного аккаунта перед показом…")
                captureRewardBaseline()
            }
        }
    }

    private fun captureRewardBaseline() {
        val api = rewardApi
        if (api == null) {
            renderStatus("Нельзя включить реальный показ: не передан ключ выбранного аккаунта.")
            loadButton.isEnabled = true
            return
        }
        qaScope.launch {
            val result = runCatching { api.wallet() }
            val wallet = result.getOrNull()
            if (wallet?.balance == null) {
                renderStatus("Не удалось получить исходный баланс AdCoin. Показ заблокирован, чтобы не перепутать аккаунт или подтвердить чужую награду: ${result.exceptionOrNull()?.message ?: "баланс отсутствует"}.")
                loadButton.isEnabled = true
                return@launch
            }
            balanceBeforeAd = wallet.balance
            rewardStore?.updateUserId(wallet.userId)
            showButton.isEnabled = true
            renderStatus("Исходный баланс выбранного аккаунта: ${wallet.balance}. Нажмите «Показать рекламу с наградой». После callback MAX проверю фактическое начисление через API.")
        }
    }
    override fun onLoadQueued(message: String) = runOnUiThread { loadButton.isEnabled = false; showButton.isEnabled = false; renderStatus(message) }
    override fun onLoadFailed(message: String) = runOnUiThread { loadButton.isEnabled = true; showButton.isEnabled = false; renderStatus("Ошибка загрузки: $message") }
    override fun onDisplayed() = runOnUiThread {
        rewardCheckStarted = false
        renderStatus(if (realRewardMode) "Настоящая реклама отображается. Ожидаю reward callback MAX…" else "Реклама из общего production ad unit отображается в окне $qaWindowId; reward callback будет проигнорирован.")
    }
    override fun onDisplayFailed(message: String) = runOnUiThread {
        loadButton.isEnabled = true
        showButton.isEnabled = false
        if (message.contains("Это окно уже показывает рекламу", ignoreCase = true)) {
            openNewQaWindow()
        } else {
            renderStatus(
                if (message.contains("code=-23") || message.contains("code = -23")) {
                    "MAX отклонил показ: другая полноэкранная реклама уже отображается (ошибка -23). Дождитесь её закрытия, затем загрузите рекламу повторно. Подробности: $message"
                } else {
                    "Ошибка показа: $message"
                }
            )
        }
    }

    /**
     * Open a fresh QA Activity in a separate task instead of reusing an Activity
     * whose ad state is already marked as showing.
     */
    private fun openNewQaWindow() {
        val newSlot = QaWindowSlots.reserve()
        if (newSlot == null) {
            renderStatus("Это окно уже занято показом рекламы. Нельзя создать ещё одно QA-окно: достигнут лимит ${QaWindowSlots.MAX_WINDOWS}.")
            return
        }

        try {
            val intent = android.content.Intent(this, MultiWindowQaActivity::class.java).apply {
                putExtra(EXTRA_SLOT, newSlot)
                putExtra(EXTRA_ACCOUNT_LABEL, accountLabel)
                putExtra(EXTRA_ACCOUNT_TAG, accountKeyTag)
                putExtra(EXTRA_ACCOUNT_KEY, accountKey)
                putExtra(EXTRA_AUTO_LOAD, true)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
            startActivity(intent)
            renderStatus("Создано новое Freeform QA-окно. Текущее окно не закрывается.")
            Log.i(TAG, "QA_WINDOW_REOPEN_FROM_SHOWING old=$qaWindowId newSlot=$newSlot")
        } catch (error: Exception) {
            QaWindowSlots.release(newSlot)
            Log.e(TAG, "Unable to open a fresh QA window", error)
            renderStatus("Не удалось создать новое QA-окно: ${error.message}")
        }
    }
    override fun onHidden() = runOnUiThread { loadButton.isEnabled = true; showButton.isEnabled = false; renderStatus("Показ завершён. Это окно может загрузить следующую рекламу.") }
    override fun onClicked() { Log.i(TAG, "QA_AD_CLICKED id=$qaWindowId") }
    override fun onRewarded(label: String, amount: Int) {
        Log.i(TAG, "QA_MAX_REWARD_CALLBACK window=$qaWindowId mode=${if (realRewardMode) "LIVE" else "NON_REWARD"} label=$label amount=$amount")
        if (!realRewardMode) {
            runOnUiThread { renderStatus("Тестовый reward callback ($label, $amount) получен и намеренно проигнорирован. Баланс не меняется.") }
            return
        }
        if (rewardCheckStarted) return
        rewardCheckStarted = true
        qaScope.launch {
            val baseline = balanceBeforeAd
            val api = rewardApi
            if (baseline == null || api == null) {
                renderStatus("MAX сообщил о награде, но исходный баланс недоступен. Начисление не подтверждено.")
                return@launch
            }
            renderStatus("MAX сообщил о награде ($label × $amount). Проверяю начисление на сервере AdCoin…")
            var attempt = 0
            while (attempt < 12 && !isFinishing && !isDestroyed) {
                attempt++
                val result = runCatching { api.wallet() }
                val wallet = result.getOrNull()
                val current = wallet?.balance
                if (current != null) {
                    rewardStore?.updateUserId(wallet.userId)
                    if (current > baseline + 0.0001) {
                        renderStatus("Награда подтверждена сервером AdCoin. Баланс: $baseline → $current. Аккаунт: $accountLabel.")
                        return@launch
                    }
                }
                if (attempt < 12) {
                    renderStatus("Награда MAX получена. Баланс AdCoin пока не изменился; повторная проверка $attempt/12…")
                    delay(5_000L)
                }
            }
            renderStatus("MAX сообщил о награде, но увеличение баланса AdCoin не подтверждено. Монеты вручную не начислялись.")
        }
    }
    override fun onResume() {
        super.onResume()
        if (realRewardMode) {
            if (::status.isInitialized) renderStatus("Окно активно. Источник: MAX LIVE. MAX fullscreen-показы сериализуются.")
        } else {
            maxWindowMirror?.start()
        }
    }

    override fun onPause() {
        maxWindowMirror?.stop()
        super.onPause()
    }
    override fun onDestroy() {
        qaScope.cancel()
        if (realRewardMode) QaRewardedAdCoordinator.release(qaWindowId)
        googleTestAd = null
        maxWindowMirror?.release()
        maxWindowMirror = null
        QaWindowSlots.release(slot)
        Log.i(TAG, "QA_WINDOW_DESTROY id=$qaWindowId taskId=$taskId finishing=$isFinishing slot=$slot")
        super.onDestroy()
    }
    private fun renderStatus(message: String) {
        if (!::status.isInitialized) return
        val bounds = android.graphics.Rect(); window.decorView.getWindowVisibleDisplayFrame(bounds)
        status.text = """
            MULTI-WINDOW QA / ${if (realRewardMode) "MAX LIVE + REAL REWARD" else "GOOGLE TEST AD"}
            Account: $accountLabel
            Account tag: $accountKeyTag
            Window: $qaWindowId
            Task: $taskId | Window slot: $slot
            Process: ${android.os.Process.myPid()}
            Multi-window: $isInMultiWindowMode
            Bounds: $bounds

            $message

            ${if (realRewardMode) "Slot 0: MAX production ad unit. Reward is verified against the selected account balance." else "Slot 1+: Google official TEST rewarded unit. Its test inventory is independent of MAX Test Mode."}
            MAX may reject concurrent fullscreen playback with error -23; do not show two fullscreen ads at the same time.
            ${if (realRewardMode) "Only this slot can verify real AdCoin rewards." else "Google test reward callbacks are ignored; no AdCoin balance changes."}
        """.trimIndent()
    }
    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
    companion object {
        const val EXTRA_SLOT = "qa_slot"
        const val EXTRA_ACCOUNT_LABEL = "qa_account_label"
        const val EXTRA_ACCOUNT_TAG = "qa_account_tag"
        const val EXTRA_ACCOUNT_KEY = "qa_account_key"
        const val EXTRA_AUTO_LOAD = "qa_auto_load"
        private const val TAG = "AdReverse.MultiWindowQA"
        private const val GOOGLE_TEST_REWARDED_AD_UNIT_ID = "ca-app-pub-3940256099942544/5224354917"
    }
}

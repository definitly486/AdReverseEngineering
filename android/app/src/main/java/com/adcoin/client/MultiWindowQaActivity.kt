package com.adcoin.client
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.security.MessageDigest
import java.util.UUID

class MultiWindowQaActivity : Activity(), QaRewardedAdCoordinator.Callback {
    private val qaWindowId = UUID.randomUUID().toString().take(8)
    private var slot = -1
    private var accountLabel = "Не выбран"
    private var accountKeyTag = "none"
    private lateinit var status: TextView
    private lateinit var loadButton: Button
    private lateinit var showButton: Button
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        slot = intent.getIntExtra(EXTRA_SLOT, -1)
        accountLabel = intent.getStringExtra(EXTRA_ACCOUNT_LABEL) ?: "Не выбран"
        accountKeyTag = intent.getStringExtra(EXTRA_ACCOUNT_TAG) ?: "none"
        status = TextView(this).apply { textSize = 13f; setTextColor(Color.WHITE); setPadding(12,12,12,12) }
        loadButton = Button(this).apply { text = "Загрузить тестовую рекламу"; setOnClickListener { requestTestAd() } }
        showButton = Button(this).apply { text = "Показать тестовую рекламу"; isEnabled = false; setOnClickListener { QaRewardedAdCoordinator.requestShow(qaWindowId) } }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(10,10,10,10); setBackgroundColor(Color.rgb(32,42,54))
            addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,0,1f))
            addView(loadButton); addView(showButton)
            addView(Button(this@MultiWindowQaActivity).apply { text = "Закрыть это QA-окно"; setOnClickListener { finish() } })
        }
        setContentView(root); title = "AdReverse QA $qaWindowId"
        val unit = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID
        if (unit.isBlank()) {
            loadButton.isEnabled = false; renderStatus("APPLOVIN_REWARDED_AD_UNIT_ID не задан.")
        } else renderStatus("Готово. QA-окна используют общий экземпляр MAX и по очереди загружают рекламу.")
        Log.i(TAG, "QA_WINDOW_CREATE id=$qaWindowId taskId=$taskId slot=$slot accountTag=$accountKeyTag adUnitHash=${hash(unit)}")
        if (intent.getBooleanExtra(EXTRA_AUTO_LOAD, false) && unit.isNotBlank()) {
            // A replacement Freeform window should be ready to use without
            // requiring the user to press Load manually.
            loadButton.post {
                if (!isFinishing && !isDestroyed) requestTestAd()
            }
        }
    }
    private fun requestTestAd() {
        loadButton.isEnabled = false; showButton.isEnabled = false
        renderStatus("Запрос загрузки отправлен. Если другое QA-окно сейчас показывает рекламу, загрузка начнётся автоматически после её закрытия.")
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
    override fun onLoaded() = runOnUiThread { loadButton.isEnabled = false; showButton.isEnabled = true; renderStatus("Тестовая реклама загружена для этого окна. Нажмите показ.") }
    override fun onLoadQueued(message: String) = runOnUiThread { loadButton.isEnabled = false; showButton.isEnabled = false; renderStatus(message) }
    override fun onLoadFailed(message: String) = runOnUiThread { loadButton.isEnabled = true; showButton.isEnabled = false; renderStatus("Ошибка загрузки: $message") }
    override fun onDisplayed() = runOnUiThread { renderStatus("Тестовая реклама отображается в окне $qaWindowId.") }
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
    override fun onRewardIgnored(label: String, amount: Int) = runOnUiThread { renderStatus("Тестовый reward callback ($label, $amount) получен и намеренно проигнорирован.") }
    override fun onResume() { super.onResume(); if (::status.isInitialized) renderStatus("Окно активно. QA-окна используют один экземпляр MAX: загрузка и показ выполняются последовательно.") }
    override fun onDestroy() {
        QaRewardedAdCoordinator.release(qaWindowId); QaWindowSlots.release(slot)
        Log.i(TAG, "QA_WINDOW_DESTROY id=$qaWindowId taskId=$taskId finishing=$isFinishing slot=$slot")
        super.onDestroy()
    }
    private fun renderStatus(message: String) {
        if (!::status.isInitialized) return
        val bounds = android.graphics.Rect(); window.decorView.getWindowVisibleDisplayFrame(bounds)
        status.text = """
            MULTI-WINDOW QA / TEST ADS
            Account: $accountLabel
            Account tag: $accountKeyTag
            Window: $qaWindowId
            Task: $taskId | Window slot: $slot
            Process: ${android.os.Process.myPid()}
            Multi-window: $isInMultiWindowMode
            Bounds: $bounds

            $message

            QA windows share one MAX rewarded-ad instance and serialize loading/showing.
            MAX may reject concurrent fullscreen playback with error -23.
            Test reward callbacks never update AdCoin balance or rewards.
        """.trimIndent()
    }
    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
    companion object {
        const val EXTRA_SLOT = "qa_slot"
        const val EXTRA_ACCOUNT_LABEL = "qa_account_label"
        const val EXTRA_ACCOUNT_TAG = "qa_account_tag"
        const val EXTRA_AUTO_LOAD = "qa_auto_load"
        private const val TAG = "AdReverse.MultiWindowQA"
    }
}

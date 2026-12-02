
package com.adcoin.client

import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import android.content.pm.PackageManager
import android.widget.Toast
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.applovin.sdk.AppLovinSdk
import com.applovin.sdk.AppLovinSdkInitializationConfiguration
import rikka.shizuku.Shizuku
import kotlinx.coroutines.delay

private const val TAG = "AdCoin"
private const val EXTRA_FREEFORM_RELAUNCH = "freeform_relaunch"
private const val SHIZUKU_REQUEST_CODE = 4107
private const val SHIZUKU_STATS_REQUEST_CODE = 4108
private const val SHIZUKU_LOGCAT_REQUEST_CODE = 4109
private const val SHIZUKU_TIMER_REQUEST_CODE = 4110
private const val SHIZUKU_ACCESSIBILITY_REQUEST_CODE = 4111

class MainActivity : ComponentActivity() {

    private val controllerState =
        mutableStateOf<MaxRewardedController?>(null)

    private val isActivityResumed = mutableStateOf(false)
    private val accessibilityServiceEnabled = mutableStateOf(false)
    private val showAccessibilityWarning = mutableStateOf(false)

    private var adCoinViewModel: AdCoinViewModel? = null
    private var autoFreeformLaunchAttempted = false

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_REQUEST_CODE ||
                requestCode == SHIZUKU_STATS_REQUEST_CODE ||
                requestCode == SHIZUKU_LOGCAT_REQUEST_CODE ||
                requestCode == SHIZUKU_TIMER_REQUEST_CODE ||
                requestCode == SHIZUKU_ACCESSIBILITY_REQUEST_CODE
            ) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    when (requestCode) {
                        SHIZUKU_REQUEST_CODE -> launchInFreeform()
                        SHIZUKU_STATS_REQUEST_CODE -> launchStatsInFreeform()
                        SHIZUKU_LOGCAT_REQUEST_CODE -> launchLogcatInFreeform()
                        SHIZUKU_TIMER_REQUEST_CODE -> launchTimerInFreeform()
                    SHIZUKU_ACCESSIBILITY_REQUEST_CODE -> enableAccessibilityViaShizuku()
                    }
                } else {
                    showToast("Разрешение Shizuku не предоставлено")
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        // Resolve the Activity-scoped ViewModel before MAX initialization so
        // SDK callbacks cannot race a Compose LaunchedEffect assignment.
        adCoinViewModel = androidx.lifecycle.ViewModelProvider(this)[AdCoinViewModel::class.java]

        setContent {
            val vm: AdCoinViewModel = viewModel()

            AdCoinApp(
                controller = controllerState.value,
                isActivityResumed = isActivityResumed.value,
                accessibilityServiceEnabled = accessibilityServiceEnabled.value,
                showAccessibilityWarning = showAccessibilityWarning.value,
                onOpenAccessibilitySettings = ::openAccessibilitySettings,
                onEnableAccessibilityViaShizuku = ::requestEnableAccessibilityViaShizuku,
                onDismissAccessibilityWarning = { showAccessibilityWarning.value = false },
                onOpenStatsWindow = ::requestStatsWindow,
                onOpenTimerWindow = ::requestTimerWindow,
                onOpenLogcatWindow = ::requestLogcatWindow,
                onRecoverStalledAd = {
                    controllerState.value?.recoverAfterTimeout()
                },
                vm = vm
            )
        }

        initializeAppLovin()
    }

    private fun initializeAppLovin() {
        try {
            val sdkKey = BuildConfig.APPLOVIN_SDK_KEY

            if (sdkKey.isBlank()) {
                Log.e(TAG, "APPLOVIN_SDK_KEY не задан")
                return
            }

            val initConfig =
                AppLovinSdkInitializationConfiguration
                    .builder(sdkKey)
                    .setMediationProvider("max")
                    .build()

            val sdk = AppLovinSdk.getInstance(this)
            val userId = adCoinViewModel?.state?.value?.userId
            if (!userId.isNullOrBlank()) {
                sdk.settings.userIdentifier = userId
                Log.i(TAG, "AppLovin userIdentifier установлен для аккаунта AdCoin")
            } else {
                Log.w(TAG, "AdCoin userId пока недоступен; AppLovin userIdentifier не установлен")
            }

            Log.i(TAG, "Инициализация AppLovin SDK")

            sdk.initialize(initConfig) {
                    Log.i(TAG, "AppLovin SDK инициализирован")

                    runOnUiThread {
                        createRewardedController()
                    }
                }

        } catch (e: Exception) {
            Log.e(TAG, "Ошибка инициализации AppLovin", e)
        }
    }

    private fun createRewardedController() {
        if (isFinishing || isDestroyed) return

        if (controllerState.value != null) return

        val adUnitId = BuildConfig.APPLOVIN_REWARDED_AD_UNIT_ID

        if (adUnitId.isBlank()) {
            Log.e(TAG, "APPLOVIN_REWARDED_AD_UNIT_ID не задан")
            return
        }

        try {
            val closer = AdAutoCloser(application)

            controllerState.value = MaxRewardedController(
                activity = this,
                adUnitId = adUnitId,

                onRewardGranted = {
                    Log.i(TAG, "MAX onUserRewarded callback received")
                    runOnUiThread {
                        adCoinViewModel?.onRewarded(it.label, it.amount)
                    }
                },

                onAdLoaded = {
                    runOnUiThread { adCoinViewModel?.onMaxAdLoaded() }
                },

                onAdHidden = {
                    Log.i(TAG, "Реклама закрыта")
                    runOnUiThread { adCoinViewModel?.onMaxAdHidden() }
                },

                onAdDisplayed = {
                    Log.i(TAG, "Реклама показана")
                    runOnUiThread { adCoinViewModel?.onMaxAdDisplayed() }
                },

                autoCloser = closer
            )

            Log.i(TAG, "Rewarded controller создан")

        } catch (e: Exception) {
            Log.e(TAG, "Ошибка создания контроллера", e)
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed.value = true

        val enabled = isAdCloseAccessibilityServiceEnabled()
        accessibilityServiceEnabled.value = enabled
        showAccessibilityWarning.value = !enabled
        Log.i(TAG, "AdCloseAccessibilityService enabled=$enabled")

        // The launcher starts Activities fullscreen by default. Automatically move
        // the first launch into Freeform; the marker prevents a relaunch loop.
        if (!autoFreeformLaunchAttempted &&
            !isInMultiWindowMode &&
            !intent.getBooleanExtra(EXTRA_FREEFORM_RELAUNCH, false)
        ) {
            autoFreeformLaunchAttempted = true
            window.decorView.post { requestFreeformLaunch() }
        }

    }

    private fun isAdCloseAccessibilityServiceEnabled(): Boolean {
    private fun requestFreeformLaunch() {
        if (!Shizuku.pingBinder()) {
            showToast("Shizuku не запущен. Запустите сервер Shizuku и повторите попытку.")
            return
        }

        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить разрешение Shizuku", e)
            showToast("Ошибка доступа Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }


        val expectedComponent = ComponentName(
            this,
            AdCloseAccessibilityService::class.java
        )
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        return enabledServices.split(':').any { flattenedComponent ->
            ComponentName.unflattenFromString(flattenedComponent) == expectedComponent
        }
    }

    private fun requestEnableAccessibilityViaShizuku() {
        if (isAdCloseAccessibilityServiceEnabled()) {
            accessibilityServiceEnabled.value = true
            showAccessibilityWarning.value = false
            showToast("Служба специальных возможностей уже включена")
            return
        }

        if (!Shizuku.pingBinder()) {
            showToast("Shizuku не запущен. Запустите сервер Shizuku и повторите попытку.")
            return
        }

        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> enableAccessibilityViaShizuku()
                else -> Shizuku.requestPermission(SHIZUKU_ACCESSIBILITY_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для включения Accessibility", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun enableAccessibilityViaShizuku() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }

                val target = ComponentName(this, AdCloseAccessibilityService::class.java).flattenToString()
                // Preserve every other accessibility service already enabled by the user.
                val command = """
                    TARGET='$target'
                    CURRENT=${'$'}(settings get secure enabled_accessibility_services)
                    case ":${'$'}CURRENT:" in
                        *":${'$'}TARGET:"*) ;;
                        *)
                            if [ -z "${'$'}CURRENT" ] || [ "${'$'}CURRENT" = "null" ]; then
                                UPDATED="${'$'}TARGET"
                            else
                                UPDATED="${'$'}CURRENT:${'$'}TARGET"
                            fi
                            settings put secure enabled_accessibility_services "${'$'}UPDATED" || exit 10
                            ;;
                    esac
                    settings put secure accessibility_enabled 1 || exit 11
                    CHECK=${'$'}(settings get secure enabled_accessibility_services)
                    case ":${'$'}CHECK:" in
                        *":${'$'}TARGET:"*) echo ACCESSIBILITY_COMPONENT_PRESENT ;;
                        *) echo ACCESSIBILITY_COMPONENT_MISSING; exit 12 ;;
                    esac
                    ENABLED=${'$'}(settings get secure accessibility_enabled)
                    [ "${'$'}ENABLED" = "1" ] || exit 13
                """.trimIndent()

                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Shizuku Accessibility enable exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) {
                        window.decorView.postDelayed({
                            val enabled = isAdCloseAccessibilityServiceEnabled()
                            accessibilityServiceEnabled.value = enabled
                            showAccessibilityWarning.value = !enabled
                            if (enabled) showToast("Специальные возможности AdReverse включены")
                            else showToast("Настройка записана, но Android не подключил службу. Включите её вручную в настройках.")
                        }, 1_000L)
                    } else {
                        showToast("Не удалось включить службу через Shizuku. Откройте настройки специальных возможностей.")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка включения Accessibility через Shizuku", e)
                runOnUiThread { showToast("Ошибка включения Accessibility: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось открыть настройки специальных возможностей", e)
            showToast("Не удалось открыть настройки специальных возможностей")
        }
    }

    private fun requestStatsWindow() {    private fun launchInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }

                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 --activity-reorder-to-front --ez freeform_relaunch true -n com.pavloffmedev.dcn/com.adcoin.client.MainActivity
                    sleep 1
                    SIZE=${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}{SIZE%x*}
                    HEIGHT=${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}{SIZE#*x}
                    LEFT=${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}((WIDTH / 2))
                    TASK_ID=${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}0, /#[0-9]+/)) {
                                taskId = substr(${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])MainActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}TASK_ID" ]; then
                        am task resize "${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}TASK_ID" "${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}LEFT,0,${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}WIDTH,${'
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
}HEIGHT"
                    else
                        echo "MAIN_TASK_NOT_FOUND"
                        exit 2
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()

                Log.i(TAG, "Shizuku Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) {
                        showToast("Запуск AdReverse в Freeform выполнен")
                    } else {
                        showToast("Не удалось запустить Freeform: $output")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска Freeform через Shizuku", e)
                runOnUiThread {
                    showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }


        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна статистики нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchStatsInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_STATS_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна статистики", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun requestTimerWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для отдельного окна таймера нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchTimerInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_TIMER_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для окна таймера", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "0,0,${'$'}RIGHT,${'$'}BOTTOM"
                    else
                        echo "Не удалось определить TASK_ID для TimerActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Timer Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна таймера", e)
                runOnUiThread {
                    showToast("Ошибка окна таймера: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun requestLogcatWindow() {
        if (!Shizuku.pingBinder()) {
            showToast("Для просмотра ADB логов нужен запущенный Shizuku")
            return
        }
        try {
            when (Shizuku.checkSelfPermission()) {
                PackageManager.PERMISSION_GRANTED -> launchLogcatInFreeform()
                else -> Shizuku.requestPermission(SHIZUKU_LOGCAT_REQUEST_CODE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось запросить Shizuku для ADB Logcat", e)
            showToast("Ошибка Shizuku: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Logcat Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна ADB Logcat", e)
                runOnUiThread {
                    showToast("Ошибка запуска ADB Logcat: ${e.message ?: "неизвестная ошибка"}")
                }
            }
        }.start()
    }

    private fun launchStatsInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match($0, /#[0-9]+/)) {
                                taskId = substr($0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,260"
                    else
                        echo "Не удалось определить TASK_ID для StatsActivity"
                        exit 1
                    fi
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Stats Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: $output")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        isActivityResumed.value = false
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        controllerState.value = null
        adCoinViewModel = null
        super.onDestroy()
    }
}

@Composable
private fun AdCoinApp(
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    accessibilityServiceEnabled: Boolean,
    showAccessibilityWarning: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onEnableAccessibilityViaShizuku: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    vm: AdCoinViewModel
) {
    val state by vm.state.collectAsState()

    if (showAccessibilityWarning && !accessibilityServiceEnabled) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityWarning,
            title = { Text("Требуется специальное разрешение") },
            text = {
                Text(
                    "Для автоматического закрытия рекламы необходимо включить " +
                        "службу специальных возможностей AdReverse. " +
                        "Без неё автоматическое нажатие кнопки закрытия работать не будет."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = onEnableAccessibilityViaShizuku) {
                        Text("Включить через Shizuku")
                    }
                    TextButton(onClick = onOpenAccessibilitySettings) {
                        Text("Открыть настройки вручную")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissAccessibilityWarning) {
                    Text("Позже")
                }
            }
        )
    }

    if (state.tokenPresent) {
            DashboardScreen(
                state = state,
                vm = vm,
                controller = controller,
                isActivityResumed = isActivityResumed,
                onOpenStatsWindow = onOpenStatsWindow,
                onOpenTimerWindow = onOpenTimerWindow,
                onOpenLogcatWindow = onOpenLogcatWindow
            )
    } else {
        LoginScreen(vm = vm)
    }

    LaunchedEffect(state.recoverStalledAd) {
        if (state.recoverStalledAd) {
            onRecoverStalledAd()
            vm.onStalledAdRecoveryStarted()
        }
    }

    // Проверяем фактическую доступность главной кнопки «Смотреть рекламу».
    // Не полагаемся только на state.adReady: MAX может уже быть готов,
    // тогда как событие обновления состояния ViewModel было пропущено.
    // show() атомарно блокирует повторные вызовы, пока MAX открывает/показывает рекламу.
    LaunchedEffect(
        controller,
        isActivityResumed,
        state.hasPlaybackStarted,
        state.tokenPresent,
        state.checkingReward,
        state.autoShowNext,
        state.infiniteMode
    ) {
        var lastLoggedBlockReason: String? = null
        while (true) {
            val activeController = controller
            val blockReason = when {
                state.checkingReward -> "REWARD_CHECKING"
                activeController == null || !activeController.isReady() -> "MAX_NOT_READY"
                activeController.isShowing() -> "AD_ALREADY_SHOWING"
                else -> null
            }
            if (state.hasPlaybackStarted && state.tokenPresent && isActivityResumed &&
                blockReason != lastLoggedBlockReason
            ) {
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                } else {
                    Log.i(TAG, "Watch ad button available")
                }
                lastLoggedBlockReason = blockReason
            }

            val watchButtonAvailable =
                state.hasPlaybackStarted &&
                state.tokenPresent &&
                !state.checkingReward &&
                isActivityResumed &&
                activeController != null &&
                activeController.isReady() &&
                !activeController.isShowing()

            if (!state.hasPlaybackStarted) {
                // На старте приложения ждём ручного запуска первого ролика.
                // onAdDisplayed активирует этот же цикл без изменения его логики.
            } else if (watchButtonAvailable) {
                if (activeController!!.isShowing()) {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()
                } else {
                    if (state.autoShowNext) vm.consumeAutoShowRequest()

                    Log.i(
                        TAG,
                        "Main screen Watch ad button is enabled (MAX ready); starting ad"
                    )
                    // Не переводим MainActivity в PiP перед показом рекламы:
                    // PiP перекрывает рекламное Activity и перехватывает касания.
                    val shown = activeController.show()
                    if (!shown) {
                        Log.w(
                            TAG,
                            "Automatic Watch ad attempt failed; will check readiness again"
                        )
                        if (state.infiniteMode) {
                            vm.setMessage("Не удалось запустить ролик. Повторно проверяем готовность MAX.")
                        }
                    }
                }
            }

            // Небольшой интервал: не нагружает систему и позволяет заметить,
            // что кнопка стала активной без нового события от ViewModel.
            delay(1_000L)
        }
    }
}

@Composable
private fun DashboardScreen(
    state: ClientState,
    vm: AdCoinViewModel,
    controller: MaxRewardedController?,
    isActivityResumed: Boolean,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                val activeController = controller ?: run {
                    Log.i(TAG, "Watch ad button blocked: MAX_NOT_READY")
                    return@Button
                }

                val blockReason = activeController.showBlockReason(state.checkingReward)
                if (blockReason != null) {
                    Log.i(TAG, "Watch ad button blocked: $blockReason")
                    return@Button
                }

                // Не открываем PiP поверх рекламного Activity MAX:
                // иначе касания по перекрытой области не попадут в рекламу.
                val shown = activeController.show()

                if (!shown) {
                    Log.w(TAG, "Watch ad button action failed; reason=MAX_NOT_READY")
                }
            },
            enabled = controller?.showBlockReason(state.checkingReward) == null &&
                isActivityResumed,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (controller == null) {
                    "Инициализация рекламы..."
                } else {
                    "Смотреть рекламу"
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenStatsWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно статистики")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenTimerWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Открыть окно таймера")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = onOpenLogcatWindow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Просмотр ADB логов")
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = {
                if (state.infiniteMode) {
                    vm.stopInfiniteMode()
                } else {
                    vm.startInfiniteMode()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (state.infiniteMode) {
                    "Остановить бесконечный просмотр"
                } else {
                    "Запустить бесконечный просмотр"
                }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        BuildInfo()
    }
}

@Composable
private fun BuildInfo() {
    val shortCommit = BuildConfig.BUILD_COMMIT.take(7)
    Text(
        text = "Сборка: ${BuildConfig.BUILD_TIME} · Ветка: ${BuildConfig.BUILD_BRANCH} · Коммит: $shortCommit",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
@Composable
private fun LoginScreen(vm: AdCoinViewModel) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = vm::setEmail,
            label = { Text("Email") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.loading && !state.codeSent
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (!state.codeSent) {
            Button(
                onClick = { vm.sendCode() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Отправить код")
            }
        } else {
            OutlinedTextField(
                value = state.code,
                onValueChange = vm::setCode,
                label = { Text("Код из письма") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { vm.login() },
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти")
            }
        }

        if (state.loading) {
            Spacer(modifier = Modifier.height(8.dp))

            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }

        if (!state.message.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            Text(
                state.message ?: "",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

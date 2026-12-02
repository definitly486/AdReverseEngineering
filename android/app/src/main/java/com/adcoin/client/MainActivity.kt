
package com.adcoin.client

import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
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
import kotlinx.coroutines.delay

private const val TAG = "AdCoin"
private const val EXTRA_FREEFORM_RELAUNCH = "freeform_relaunch"

class MainActivity : ComponentActivity() {

    private val controllerState =
        mutableStateOf<MaxRewardedController?>(null)

    private val isActivityResumed = mutableStateOf(false)
    private val accessibilityServiceEnabled = mutableStateOf(false)
    private val showAccessibilityWarning = mutableStateOf(false)

    private var adCoinViewModel: AdCoinViewModel? = null
    private var autoFreeformLaunchAttempted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
                onEnableAccessibilityViaRoot = ::requestEnableAccessibilityViaRoot,
                onDismissAccessibilityWarning = { showAccessibilityWarning.value = false },
                onLaunchFreeform = ::requestFreeformLaunch,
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

    private fun requestEnableAccessibilityViaRoot() {
        if (isAdCloseAccessibilityServiceEnabled()) {
            accessibilityServiceEnabled.value = true
            showAccessibilityWarning.value = false
            showToast("Служба специальных возможностей уже включена")
            return
        }

        if (!RootShell.isRootAvailable()) {
            showToast("Root (Magisk) недоступен. Выдайте su приложению или включите службу вручную.")
            return
        }

        enableAccessibilityViaRoot()
    }

    private fun enableAccessibilityViaRoot() {
        Thread {
            try {
                if (!RootShell.isRootAvailable()) {
                    runOnUiThread { showToast("Root отключён или разрешение отозвано") }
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

                val result = RootShell.exec(command)
                Log.i(TAG, "Root Accessibility enable exit=${result.exitCode} output=${result.output}")
                runOnUiThread {
                    if (result.success) {
                        window.decorView.postDelayed({
                            val enabled = isAdCloseAccessibilityServiceEnabled()
                            accessibilityServiceEnabled.value = enabled
                            showAccessibilityWarning.value = !enabled
                            if (enabled) showToast("Специальные возможности AdReverse включены (Magisk)")
                            else showToast("Настройка записана, но Android не подключил службу. Включите её вручную в настройках.")
                        }, 1_000L)
                    } else {
                        showToast("Не удалось включить службу через Magisk. Откройте настройки специальных возможностей.")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка включения Accessibility через Magisk", e)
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

    private fun requestFreeformLaunch() {
        if (!RootShell.isRootAvailable()) {
            showToast("Root (Magisk) недоступен. Выдайте su приложению.")
            return
        }
        launchInFreeform()
    }

    private fun requestStatsWindow() {
        if (!RootShell.isRootAvailable()) {
            showToast("Для отдельного окна статистики нужен Root (Magisk)")
            return
        }
        launchStatsInFreeform()
    }

    private fun requestTimerWindow() {
        if (!RootShell.isRootAvailable()) {
            showToast("Для отдельного окна таймера нужен Root (Magisk)")
            return
        }
        launchTimerInFreeform()
    }

    private fun launchTimerInFreeform() {
        Thread {
            try {
                if (!RootShell.isRootAvailable()) {
                    runOnUiThread { showToast("Root отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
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
                val result = RootShell.exec(command)
                Log.i(TAG, "Timer Freeform command exit=${result.exitCode} output=${result.output}")
                runOnUiThread {
                    if (result.success) showToast("Окно таймера открыто")
                    else showToast("Не удалось открыть таймер: ${result.output}")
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
        if (!RootShell.isRootAvailable()) {
            showToast("Для просмотра ADB логов нужен Root (Magisk)")
            return
        }
        launchLogcatInFreeform()
    }

    private fun launchLogcatInFreeform() {
        Thread {
            try {
                if (!RootShell.isRootAvailable()) {
                    runOnUiThread { showToast("Root отключён или разрешение отозвано") }
                    return@Thread
                }
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
                """.trimIndent()
                val result = RootShell.exec(command)
                Log.i(TAG, "Logcat Freeform command exit=${result.exitCode} output=${result.output}")
                runOnUiThread {
                    if (result.success) showToast("Окно ADB Logcat открыто")
                    else showToast("Не удалось открыть ADB Logcat: ${result.output}")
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
                if (!RootShell.isRootAvailable()) {
                    runOnUiThread { showToast("Root отключён или разрешение отозвано") }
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

                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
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
                val result = RootShell.exec(command)
                Log.i(TAG, "Stats Freeform command exit=${result.exitCode} output=${result.output}")
                runOnUiThread {
                    if (result.success) showToast("Окно статистики открыто")
                    else showToast("Не удалось открыть статистику: ${result.output}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска окна статистики", e)
                runOnUiThread { showToast("Ошибка окна статистики: ${e.message ?: "неизвестная ошибка"}") }
            }
        }.start()
    }

    private fun launchInFreeform() {
        Thread {
            try {
                if (!RootShell.isRootAvailable()) {
                    runOnUiThread { showToast("Root отключён или разрешение отозвано") }
                    return@Thread
                }

                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    am start --windowingMode 5 --activity-reorder-to-front --ez freeform_relaunch true -n com.pavloffmedev.dcn/com.adcoin.client.MainActivity
                    sleep 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    HEIGHT=${'$'}{SIZE#*x}
                    LEFT=${'$'}((WIDTH / 2))
                    TASK_ID=${'$'}(dumpsys activity activities | awk '
                        /Task(Record)?[{]/ {
                            taskId = ""
                            if (match(${'$'}0, /#[0-9]+/)) {
                                taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            }
                        }
                        /([/.])MainActivity([[:space:]}]|$)/ && taskId != "" {
                            print taskId
                            exit
                        }
                    ')
                    if [ -n "${'$'}TASK_ID" ]; then
                        am task resize "${'$'}TASK_ID" "${'$'}LEFT,0,${'$'}WIDTH,${'$'}HEIGHT"
                    else
                        echo "MAIN_TASK_NOT_FOUND"
                        exit 2
                    fi
                """.trimIndent()
                val result = RootShell.exec(command)

                Log.i(TAG, "Root Freeform command exit=${result.exitCode} output=${result.output}")
                runOnUiThread {
                    if (result.success) {
                        showToast("Запуск AdReverse в Freeform выполнен (Magisk)")
                    } else {
                        showToast("Не удалось запустить Freeform: ${result.output}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запуска Freeform через Magisk", e)
                runOnUiThread {
                    showToast("Ошибка Magisk: ${e.message ?: "неизвестная ошибка"}")
                }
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
    onEnableAccessibilityViaRoot: () -> Unit,
    onDismissAccessibilityWarning: () -> Unit,
    onLaunchFreeform: () -> Unit,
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
                    TextButton(onClick = onEnableAccessibilityViaRoot) {
                        Text("Включить через Magisk")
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
            onLaunchFreeform = onLaunchFreeform,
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
    onLaunchFreeform: () -> Unit,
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
            onClick = onLaunchFreeform,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Запустить в Freeform")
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

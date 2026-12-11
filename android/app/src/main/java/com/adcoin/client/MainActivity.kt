
package com.adcoin.client

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import android.os.Bundle
import android.content.pm.PackageManager
import android.widget.Toast
import android.util.Log
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.applovin.sdk.AppLovinSdk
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

    private val exportAccountsLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) {
                runCatching {
                    val json = adCoinViewModel?.exportAccountsJson()
                        ?: error("Данные аккаунтов недоступны")
                    contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(json) }
                        ?: error("Не удалось открыть файл для записи")
                }.onSuccess { showToast("Аккаунты экспортированы. Файл содержит токены доступа — храните его безопасно.") }
                 .onFailure { showToast("Ошибка экспорта: ${it.message}") }
            }
        }

    private val importAccountsLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: error("Не удалось прочитать файл")
                }.onSuccess { json -> adCoinViewModel?.importAccountsJson(json) }
                 .onFailure { showToast("Ошибка импорта: ${it.message}") }
            }
        }

    private fun exportAccounts() {
        exportAccountsLauncher.launch("adreverse-accounts.json")
    }

    private fun importAccounts() {
        importAccountsLauncher.launch(arrayOf("application/json", "text/*"))
    }

    private val currentProfileId: Int
        get() = android.os.Process.myUid() / 100000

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
        // Keep the display on whenever AdReverse is open, including periods with no ad.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Keep the display awake while QA/MAX windows are in front or MainActivity is backgrounded.
        BackgroundViewingService.start(this)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        // Resolve the Activity-scoped ViewModel before MAX initialization so
        // SDK callbacks cannot race a Compose LaunchedEffect assignment.
        adCoinViewModel = androidx.lifecycle.ViewModelProvider(this)[AdCoinViewModel::class.java]

        setContent {
            val vm: AdCoinViewModel = viewModel()
            val activeAdCoinUserId = vm.state.collectAsState().value.userId
            LaunchedEffect(activeAdCoinUserId) {
                QaRewardedAdCoordinator.setHostUserId(activeAdCoinUserId, this@MainActivity)
            }

            AdCoinApp(
                controller = controllerState.value,
                isActivityResumed = isActivityResumed.value,
                accessibilityServiceEnabled = accessibilityServiceEnabled.value,
                showAccessibilityWarning = showAccessibilityWarning.value,
                onOpenAccessibilitySettings = ::openAccessibilitySettings,
                onEnableAccessibilityViaShizuku = ::requestEnableAccessibilityViaShizuku,
                onDismissAccessibilityWarning = { showAccessibilityWarning.value = false },
                onLaunchFreeform = ::requestFreeformLaunch,
                onLaunchQaWindow = ::launchQaWindow,
                onImportAccounts = ::importAccounts,
                onExportAccounts = ::exportAccounts,
                onOpenStatsWindow = ::requestStatsWindow,
                onOpenTimerWindow = ::requestTimerWindow,
                onOpenLogcatWindow = ::requestLogcatWindow,
                onRecoverStalledAd = {
                    controllerState.value?.recoverAfterTimeout()
                },
                onRecoverSession = { reason ->
                    Log.w(TAG, "In-process session recovery requested: $reason")
                    controllerState.value?.recoverSession(reason)
                    adCoinViewModel?.recoverSession(reason)
                },
                vm = vm
            )
        }

        initializeAppLovin()
    }

    private fun initializeAppLovin() {
        try {
            val sdkKey = BuildConfig.APPLOVIN_SDK_KEY
            if (sdkKey.isBlank()) { Log.e(TAG, "APPLOVIN_SDK_KEY не задан"); return }
            val sdk = AppLovinSdk.getInstance(this)
            val userId = adCoinViewModel?.state?.value?.userId
            if (!userId.isNullOrBlank()) {
                sdk.settings.userIdentifier = userId
                Log.i(TAG, "AppLovin userIdentifier установлен для аккаунта AdCoin")
            } else Log.w(TAG, "AdCoin userId пока недоступен; AppLovin userIdentifier не установлен")
            Log.i(TAG, "Инициализация AppLovin SDK")
            MaxSdkInitializer.initialize(this, sdkKey) { error ->
                if (error != null) {
                    Log.e(TAG, "Ошибка инициализации AppLovin", error)
                    return@initialize
                }
                Log.i(TAG, "AppLovin SDK инициализирован")
                runOnUiThread { createRewardedController() }
            }
        } catch (e: Exception) { Log.e(TAG, "Ошибка инициализации AppLovin", e) }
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

            controllerState.value?.let { controller ->
                QaRewardedAdCoordinator.registerHostController(
                    controller,
                    adCoinViewModel?.state?.value?.userId,
                    applicationContext
                )
            }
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
        // Managed profiles share the parent's Accessibility state. The framework
        // resolves this query to the parent user and returns services actually bound.
        val manager = getSystemService(AccessibilityManager::class.java) ?: return false
        return manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any { serviceInfo ->
            val resolved = serviceInfo.resolveInfo?.serviceInfo ?: return@any false
            ComponentName(resolved.packageName, resolved.name) == expectedComponent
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
                    USER_ID=0
                    TARGET='$target'
                    CURRENT=${'$'}(settings --user "${'$'}USER_ID" get secure enabled_accessibility_services)
                    case ":${'$'}CURRENT:" in
                        *":${'$'}TARGET:"*) ;;
                        *)
                            if [ -z "${'$'}CURRENT" ] || [ "${'$'}CURRENT" = "null" ]; then
                                UPDATED="${'$'}TARGET"
                            else
                                UPDATED="${'$'}CURRENT:${'$'}TARGET"
                            fi
                            settings --user "${'$'}USER_ID" put secure enabled_accessibility_services "${'$'}UPDATED" || exit 10
                            ;;
                    esac
                    settings --user "${'$'}USER_ID" put secure accessibility_enabled 1 || exit 11
                    CHECK=${'$'}(settings --user "${'$'}USER_ID" get secure enabled_accessibility_services)
                    case ":${'$'}CHECK:" in
                        *":${'$'}TARGET:"*) echo ACCESSIBILITY_COMPONENT_PRESENT ;;
                        *) echo ACCESSIBILITY_COMPONENT_MISSING; exit 12 ;;
                    esac
                    ENABLED=${'$'}(settings --user "${'$'}USER_ID" get secure accessibility_enabled)
                    [ "${'$'}ENABLED" = "1" ] || exit 13
                """.trimIndent()

                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                Log.i(TAG, "Shizuku Accessibility enable parentUser=0 exit=$exitCode output=$output")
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

    private fun launchQaWindow(account: SavedAccount) {
        val launched = QaWindowLauncher.launch(
            context = this,
            accountLabel = account.email,
            accountTag = account.key.take(8),
            accountKey = account.key,
            autoRelaunch = true
        )
        if (launched) showToast("QA-окно для ${account.email} запущено")
        else showToast("Не удалось открыть QA-окно: нет свободного слота или запуск завершился ошибкой")
    }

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

    private fun requestStatsWindow() {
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
                    USER_ID=${currentProfileId}
                    SIZE=$(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    RIGHT=${'$'}((WIDTH / 2))
                    BOTTOM=190
                    am start --user "${'$'}USER_ID" --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.TimerActivity
                    sleep 1
                    TASK_ID=${'$'}(dumpsys activity activities | awk -v wantedUser="${'$'}USER_ID" '
                        /Task(Record)?[{]/ {
                            taskId = ""; taskUser = ""; recordUser = ""
                            if (match(${'$'}0, /#[0-9]+/)) taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            if (match(${'$'}0, /U=[0-9]+/)) taskUser = substr(${'$'}0, RSTART + 2, RLENGTH - 2)
                        }
                        /ActivityRecord[{]/ {
                            recordUser = ""
                            if (match(${'$'}0, /u[0-9]+/)) recordUser = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                        }
                        /([/.])TimerActivity([[:space:]}]|$)/ && taskId != "" {
                            owner = taskUser
                            if (owner == "") owner = recordUser
                            if (owner == wantedUser) { print taskId; exit }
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
                    USER_ID=${currentProfileId}
                    am start --user "${'$'}USER_ID" --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.LogcatActivity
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
                    USER_ID=${currentProfileId}
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    LEFT=${'$'}((WIDTH - 400))
                    if [ "${'$'}LEFT" -lt 0 ]; then LEFT=0; fi

                    am start --user "${'$'}USER_ID" --windowingMode 5 -f 0x10000000 -n com.pavloffmedev.dcn/com.adcoin.client.StatsActivity
                    sleep 1

                    TASK_ID=$(dumpsys activity activities | awk -v wantedUser="${'$'}USER_ID" '
                        /Task(Record)?[{]/ {
                            taskId = ""; taskUser = ""; recordUser = ""
                            if (match(${'$'}0, /#[0-9]+/)) taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            if (match(${'$'}0, /U=[0-9]+/)) taskUser = substr(${'$'}0, RSTART + 2, RLENGTH - 2)
                        }
                        /ActivityRecord[{]/ {
                            recordUser = ""
                            if (match(${'$'}0, /u[0-9]+/)) recordUser = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                        }
                        /([/.])StatsActivity([[:space:]}]|$)/ && taskId != "" {
                            owner = taskUser
                            if (owner == "") owner = recordUser
                            if (owner == wantedUser) { print taskId; exit }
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

    private fun launchInFreeform() {
        Thread {
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread { showToast("Shizuku отключён или разрешение отозвано") }
                    return@Thread
                }

                // Shizuku runs as shell (user 0 by default). Explicitly target
                // the Android profile that owns this MainActivity process.
                val androidUserId = currentProfileId
                val command = """
                    settings put global enable_freeform_support 1
                    settings put global force_resizable_activities 1
                    USER_ID=${androidUserId}
am start --user "${'$'}USER_ID" --windowingMode 5 --activity-reorder-to-front --ez freeform_relaunch true -n ${packageName}/com.adcoin.client.MainActivity
                    START_EXIT=${'$'}?
                    sleep 1
                    SIZE=${'$'}(wm size | tail -n 1 | sed 's/.*: //')
                    WIDTH=${'$'}{SIZE%x*}
                    HEIGHT=${'$'}{SIZE#*x}
                    LEFT=${'$'}((WIDTH / 2))
                    TASK_ID=${'$'}(dumpsys activity activities | awk -v wantedUser="${'$'}USER_ID" '
                        /Task(Record)?[{]/ {
                            taskId = ""; taskUser = ""; recordUser = ""
                            if (match(${'$'}0, /#[0-9]+/)) taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                            if (match(${'$'}0, /U=[0-9]+/)) taskUser = substr(${'$'}0, RSTART + 2, RLENGTH - 2)
                        }
                        /ActivityRecord[{]/ {
                            recordUser = ""
                            if (match(${'$'}0, /u[0-9]+/)) recordUser = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                        }
                        /([/.])MainActivity([[:space:]}]|$)/ && taskId != "" {
                            owner = taskUser
                            if (owner == "") owner = recordUser
                            if (owner == wantedUser) { print taskId; exit }
                        }
                    ')
                    if [ -z "${'$'}TASK_ID" ]; then
                        echo "MAIN_TASK_NOT_FOUND user=${'$'}USER_ID startExit=${'$'}START_EXIT"
                        exit 2
                    fi
                    am task resize "${'$'}TASK_ID" "${'$'}LEFT" 0 "${'$'}WIDTH" "${'$'}HEIGHT"
                    RESIZE_EXIT=${'$'}?
                    echo "MAIN_TASK_FREEFORM user=${'$'}USER_ID task=${'$'}TASK_ID bounds=${'$'}LEFT,0,${'$'}WIDTH,${'$'}HEIGHT startExit=${'$'}START_EXIT resizeExit=${'$'}RESIZE_EXIT"
                    [ "${'$'}START_EXIT" -eq 0 ] && [ "${'$'}RESIZE_EXIT" -eq 0 ]
                """.trimIndent()
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()

                Log.i(TAG, "Shizuku Freeform command exit=$exitCode output=$output")
                runOnUiThread {
                    if (exitCode == 0) {
                        showToast("Окно профиля $androidUserId открыто в Freeform")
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
    onLaunchFreeform: () -> Unit,
    onLaunchQaWindow: (SavedAccount) -> Unit,
    onImportAccounts: () -> Unit,
    onExportAccounts: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverStalledAd: () -> Unit,
    onRecoverSession: (String) -> Unit,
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


    if (state.addingAccount) {
        LoginScreen(vm = vm, onCancel = vm::cancelAddAccount)
    } else if (state.tokenPresent) {
        DashboardScreen(
            state = state,
            vm = vm,
            controller = controller,
            isActivityResumed = isActivityResumed,
            onLaunchFreeform = onLaunchFreeform,
            onLaunchQaWindow = onLaunchQaWindow,
            onImportAccounts = onImportAccounts,
            onExportAccounts = onExportAccounts,
            onOpenStatsWindow = onOpenStatsWindow,
            onOpenTimerWindow = onOpenTimerWindow,
            onOpenLogcatWindow = onOpenLogcatWindow,
            onRecoverSession = onRecoverSession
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

    // Arm controller recovery only after the AdCoin server has confirmed
    // this impression's reward; a normal, still-playing ad is never force-closed.
    LaunchedEffect(controller, state.rewardVerifiedForAd) {
        if (state.rewardVerifiedForAd) {
            controller?.markRewardVerified()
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
    onLaunchQaWindow: (SavedAccount) -> Unit,
    onImportAccounts: () -> Unit,
    onExportAccounts: () -> Unit,
    onOpenStatsWindow: () -> Unit,
    onOpenTimerWindow: () -> Unit,
    onOpenLogcatWindow: () -> Unit,
    onRecoverSession: (String) -> Unit
) {
    val context = LocalContext.current
    var qaTimeoutText by remember {
        mutableStateOf(QaAdTimeoutSettings.readTimeoutSeconds(context).toString())
    }
    var canShowAd by remember(controller, state.checkingReward, isActivityResumed) {
        mutableStateOf(false)
    }

    LaunchedEffect(controller, state.checkingReward, state.recoveringSession, state.loading, isActivityResumed) {
        var unavailableSince = 0L
        var apiLoadingSince = 0L
        var apiFailureSince = 0L
        var lastRecoveryAt = 0L

        while (true) {
            controller?.refreshAvailability()
            val blockReason = controller?.showBlockReason(state.checkingReward)
            canShowAd = blockReason == null && isActivityResumed

            val now = android.os.SystemClock.elapsedRealtime()
            val activeController = controller
            val safeToRecover = !state.checkingReward &&
                !state.recoveringSession &&
                activeController != null &&
                !activeController.isShowing()

            if (state.loading) {
                if (apiLoadingSince == 0L) apiLoadingSince = now
            } else {
                apiLoadingSince = 0L
            }

            val apiHung = apiLoadingSince > 0L && now - apiLoadingSince >= 60_000L
            val apiFailed = state.message?.let {
                it.contains("Не удалось обновить баланс", ignoreCase = true) ||
                    it.contains("Ошибка сети", ignoreCase = true) ||
                    it.contains("API AdCoin", ignoreCase = true)
            } == true
            if (apiFailed) {
                if (apiFailureSince == 0L) apiFailureSince = now
            } else {
                apiFailureSince = 0L
            }
            val apiFailureStalled = apiFailureSince > 0L && now - apiFailureSince >= 20_000L
            val buttonStuck = !canShowAd &&
                blockReason == "MAX_NOT_READY" &&
                activeController != null &&
                !state.loading

            if (buttonStuck) {
                if (unavailableSince == 0L) unavailableSince = now
            } else {
                unavailableSince = 0L
            }

            val maxHung = unavailableSince > 0L && now - unavailableSince >= 60_000L
            if (safeToRecover && now - lastRecoveryAt >= 180_000L && (apiHung || apiFailureStalled || maxHung)) {
                val reason = when {
                    apiHung -> "AdCoin API request stuck for 60 seconds"
                    apiFailureStalled -> "AdCoin API errors persisted for 20 seconds"
                    else -> "Watch ad button remained unavailable for 60 seconds"
                }
                lastRecoveryAt = now
                unavailableSince = now
                apiLoadingSince = 0L
                apiFailureSince = 0L
                Log.w("AdCoin.Session", "AUTO_RECOVERY_TRIGGER reason=$reason")
                onRecoverSession(reason)
            }

            delay(1_000L)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        OutlinedTextField(
            value = qaTimeoutText,
            onValueChange = { value ->
                if (value.length <= 4 && value.all { it.isDigit() }) {
                    qaTimeoutText = value
                    value.toIntOrNull()
                        ?.takeIf { it in 1..3_600 }
                        ?.let { QaAdTimeoutSettings.writeTimeoutSeconds(context, it) }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Закрывать QA-окно через (сек.)") },
            supportingText = {
                Text("Отсчёт начинается с начала показа рекламы. Допустимо от 1 до 3600 секунд; значение сохраняется автоматически.")
            },
            singleLine = true
        )
        Spacer(modifier = Modifier.height(8.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (state.sessionStatusError) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    }
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.loading || state.recoveringSession) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (state.recoveringSession) "Восстановление соединения"
                            else if (state.loading) "Связь с API AdCoin"
                            else if (state.sessionStatusError) "Проблема соединения"
                            else "Состояние API",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            state.sessionStatus ?: "Выполняется запрос к API AdCoin…",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))

        Text(
            "Баланс: ${state.balance ?: "Загрузка..."}",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            "Аккаунты (${state.savedAccounts.size})",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = {
                state.savedAccounts.take(QaWindowSlots.MAX_WINDOWS).forEach { account ->
                    onLaunchQaWindow(account)
                }
            },
            enabled = state.savedAccounts.size >= QaWindowSlots.MAX_WINDOWS,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Запустить все 40 QA-окон")
        }
        if (state.savedAccounts.size < QaWindowSlots.MAX_WINDOWS) {
            Text(
                "Для одновременного запуска сорока окон сохраните сорок аккаунтов.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        state.savedAccounts.forEach { account ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(account.email, style = MaterialTheme.typography.titleSmall)
                    account.userId?.let {
                        Text("ID: $it", style = MaterialTheme.typography.bodySmall)
                    }
                    if (account.key == state.activeAccountKey) {
                        Text("Активный аккаунт", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { onLaunchQaWindow(account) }) { Text("QA-окно") }
                        if (account.key != state.activeAccountKey) {
                            TextButton(onClick = { vm.switchAccount(account.key) }) { Text("Выбрать") }
                        }
                        TextButton(onClick = { vm.removeSavedAccount(account.key) }) { Text("Удалить") }
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
        }
        if (state.savedAccounts.isEmpty()) {
            Text("Нет сохранённых аккаунтов", modifier = Modifier.fillMaxWidth())
        }
        OutlinedButton(
            onClick = vm::beginAddAccount,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Добавить аккаунт") }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = onImportAccounts, modifier = Modifier.weight(1f)) {
                Text("Импорт")
            }
            OutlinedButton(
                onClick = onExportAccounts,
                enabled = state.savedAccounts.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) { Text("Экспорт") }
        }
        Text(
            "Экспорт содержит токены доступа. Не передавайте JSON-файл посторонним.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(12.dp))

        Text(
            "Просмотрено роликов: ${state.videosCompleted}",
            style = MaterialTheme.typography.bodyLarge
        )

        Spacer(modifier = Modifier.height(10.dp))

        Spacer(modifier = Modifier.height(10.dp))


        if (!state.message.isNullOrEmpty()) {
            Text(
                state.message ?: "",
                color = if (state.sessionStatusError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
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
            enabled = canShowAd,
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
private fun LoginScreen(vm: AdCoinViewModel, onCancel: (() -> Unit)? = null) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        if (onCancel != null) TextButton(onClick = onCancel) { Text("Назад") }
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

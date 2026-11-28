
package com.adcoin.client

import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.content.pm.PackageManager
import android.widget.Toast
import android.util.Log
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.viewmodel.compose.viewModel
import com.applovin.sdk.AppLovinSdk
import com.applovin.sdk.AppLovinSdkInitializationConfiguration
import rikka.shizuku.Shizuku
import java.io.File

private const val TAG = "AdCoin"
private const val SHIZUKU_REQUEST_CODE = 4107
private const val SHIZUKU_STATS_REQUEST_CODE = 4108

class MainActivity : ComponentActivity() {

    private val controllerState =
        mutableStateOf<MaxRewardedController?>(null)

    private val pipVideoFile = mutableStateOf<File?>(null)
    private val pipMode = mutableStateOf(false)
    private val isActivityResumed = mutableStateOf(false)
    private val accessibilityServiceEnabled = mutableStateOf(false)
    private val showAccessibilityWarning = mutableStateOf(false)

    private var adCoinViewModel: AdCoinViewModel? = null

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_REQUEST_CODE ||
                requestCode == SHIZUKU_STATS_REQUEST_CODE
            ) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    if (requestCode == SHIZUKU_REQUEST_CODE) launchInFreeform()
                    else launchStatsInFreeform()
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
                isInPip = pipMode.value,
                pipVideoFile = pipVideoFile.value,
                onEnterPip = ::enterAppPictureInPicture,
                onExitPip = ::exitAppPictureInPicture,
                controller = controllerState.value,
                isActivityResumed = isActivityResumed.value,
                accessibilityServiceEnabled = accessibilityServiceEnabled.value,
                showAccessibilityWarning = showAccessibilityWarning.value,
                onOpenAccessibilitySettings = ::openAccessibilitySettings,
                onDismissAccessibilityWarning = { showAccessibilityWarning.value = false },
                onLaunchFreeform = ::requestFreeformLaunch,
                onOpenStatsWindow = ::requestStatsWindow,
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

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось открыть настройки специальных возможностей", e)
            showToast("Не удалось открыть настройки специальных возможностей")
        }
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
                    SIZE=${'$'

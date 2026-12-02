package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapFactory
import android.os.Build
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Detects a sustained black frame inside the MAX ad window.
 * Screenshot sampling and confirmation state are isolated from the service.
 */
internal class MaxBlackContentDetector(
    private val service: AccessibilityService,
    private val handler: Handler,
    private val beginScreenshot: () -> Boolean,
    private val endScreenshot: () -> Unit,
    private val onBlackContent: (String) -> Unit
) {
    private var blackSince = 0L
    private var reported = false

    fun scan(roots: List<AccessibilityNodeInfo>, expectedPackage: String) {
        val root = roots.firstOrNull { it.packageName?.toString() == expectedPackage }
            ?: run {
                Log.d(TAG, "SCREENSHOT_SKIP source=black-content reason=no_matching_root package=" + expectedPackage + " roots=" + roots.size)
                return
            }
        val windowRect = Rect().also(root::getBoundsInScreen)
        if (windowRect.isEmpty) {
            Log.d(TAG, "SCREENSHOT_SKIP source=black-content reason=empty_window package=" + expectedPackage)
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            scanWithShizukuScreenshot(windowRect, expectedPackage)
            return
        }

        if (!beginScreenshot()) return

        val targetWindowId = root.windowId
        // Capture the MAX window layer directly on Android 14+ so a separate
        // FakeStandby accessibility overlay cannot make every frame look black.
        val captureMaxWindowOnly =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && targetWindowId >= 0

        runCatching {
            val callback = object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run { reset("bitmap_unavailable"); return }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    reset("software_bitmap_unavailable")
                                    return
                                }
                            try {
                                val bounds = if (captureMaxWindowOnly) {
                                    Rect(0, 0, bitmap.width, bitmap.height)
                                } else {
                                    Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(bitmap.width),
                                        windowRect.bottom.coerceAtMost(bitmap.height)
                                    )
                                }
                                if (bounds.width() < MIN_WINDOW_SIZE || bounds.height() < MIN_WINDOW_SIZE) {
                                    reset("window_out_of_screenshot")
                                    return
                                }

                                // Adapt the grid to the actual small Freeform window.
                                val columns = minOf(SAMPLE_SIZE, bounds.width()).coerceAtLeast(1)
                                val rows = minOf(SAMPLE_SIZE, bounds.height()).coerceAtLeast(1)
                                val total = columns * rows
                                var blackPixels = 0
                                for (gy in 0 until rows) {
                                    val y = bounds.top + ((gy + 0.5f) * bounds.height() / rows).toInt()
                                    for (gx in 0 until columns) {
                                        val x = bounds.left + ((gx + 0.5f) * bounds.width() / columns).toInt()
                                        val pixel = bitmap.getPixel(x, y)
                                        if (Color.red(pixel) <= CHANNEL_THRESHOLD &&
                                            Color.green(pixel) <= CHANNEL_THRESHOLD &&
                                            Color.blue(pixel) <= CHANNEL_THRESHOLD
                                        ) blackPixels++
                                    }
                                }

                                val ratio = blackPixels.toFloat() / total
                                Log.d(TAG, "SCREENSHOT_OK source=black-content bitmap=" + bitmap.width + "x" + bitmap.height + " window=$bounds sampled=" + columns + "x" + rows + " blackRatio=" + String.format(Locale.US, "%.3f", ratio))
                                val now = SystemClock.elapsedRealtime()
                                if (ratio >= BLACK_RATIO_THRESHOLD) {
                                    if (blackSince == 0L) blackSince = now
                                    val duration = now - blackSince
                                    if (!reported && duration >= CONFIRMATION_MS) {
                                        reported = true
                                        service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
                                            .putBoolean(KEY_DETECTED, true)
                                            .putFloat(KEY_RATIO, ratio)
                                            .putLong(KEY_DETECTED_AT, now)
                                            .apply()
                                        Log.w(TAG, "BLACK_MAX_CONTENT package=$expectedPackage ratio=${"%.3f".format(Locale.US, ratio)} durationMs=$duration window=$bounds")
                                        onBlackContent(expectedPackage)
                                    } else if (!reported) {
                                        Log.d(TAG, "BLACK_MAX_CANDIDATE ratio=${"%.3f".format(Locale.US, ratio)} durationMs=$duration/$CONFIRMATION_MS")
                                    }
                                } else {
                                    if (blackSince != 0L || reported) {
                                        Log.i(TAG, "BLACK_MAX_CLEARED ratio=${"%.3f".format(Locale.US, ratio)}")
                                    }
                                    blackSince = 0L
                                    reported = false
                                    service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
                                        .putBoolean(KEY_DETECTED, false)
                                        .putFloat(KEY_RATIO, ratio)
                                        .apply()
                                }
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endScreenshot()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        endScreenshot()
                        Log.w(TAG, "MAX black-content screenshot unavailable: code=$errorCode")
                    }
                }
            }
            if (captureMaxWindowOnly) {
                Log.d(TAG, "MAX black-content screenshot capture=window windowId=$targetWindowId")
                service.takeScreenshotOfWindow(
                    targetWindowId,
                    Executor { command -> handler.post(command) },
                    callback
                )
            } else {
                Log.d(TAG, "MAX black-content screenshot capture=display windowId=$targetWindowId")
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    Executor { command -> handler.post(command) },
                    callback
                )
            }
        }.onFailure {
            endScreenshot()
            Log.w(TAG, "MAX black-content scan could not start", it)
        }
    }

    /**
     * Android 10 compatibility path: takeScreenshot() was added in API 30.
     * Reuse the already-authorized Shizuku shell; no MediaProjection prompt is needed.
     */
    private fun scanWithShizukuScreenshot(windowRect: Rect, expectedPackage: String) {
        if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Android 10 black-content scan unavailable: Shizuku permission missing")
            return
        }
        if (!beginScreenshot()) return
        Thread({
            var transferred = false
            try {
                val process = Shizuku.newProcess(arrayOf("sh", "-c", "screencap -p"), null, null)
                val png = process.inputStream.use { it.readBytes() }
                val exitCode = process.waitFor()
                if (exitCode != 0 || png.isEmpty()) {
                    Log.w(TAG, "Android 10 screencap failed exit=$exitCode bytes=${png.size}")
                    return@Thread
                }
                val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
                if (bitmap == null) {
                    Log.w(TAG, "Android 10 screencap returned an unreadable image")
                    return@Thread
                }
                handler.post {
                    try { analyzeBitmap(bitmap, windowRect, expectedPackage) }
                    finally { bitmap.recycle(); endScreenshot() }
                }
                transferred = true
            } catch (error: Throwable) {
                Log.w(TAG, "Android 10 Shizuku screenshot failed", error)
            } finally {
                if (!transferred) endScreenshot()
            }
        }, "max-black-screenshot").start()
    }

    private fun analyzeBitmap(bitmap: Bitmap, windowRect: Rect, expectedPackage: String) {
        val bounds = Rect(windowRect.left.coerceAtLeast(0), windowRect.top.coerceAtLeast(0),
            windowRect.right.coerceAtMost(bitmap.width), windowRect.bottom.coerceAtMost(bitmap.height))
        if (bounds.width() < MIN_WINDOW_SIZE || bounds.height() < MIN_WINDOW_SIZE) {
            reset("window_out_of_screenshot")
            return
        }
        val columns = minOf(SAMPLE_SIZE, bounds.width()).coerceAtLeast(1)
        val rows = minOf(SAMPLE_SIZE, bounds.height()).coerceAtLeast(1)
        val total = columns * rows
        var blackPixels = 0
        for (gy in 0 until rows) {
            val y = bounds.top + ((gy + 0.5f) * bounds.height() / rows).toInt()
            for (gx in 0 until columns) {
                val x = bounds.left + ((gx + 0.5f) * bounds.width() / columns).toInt()
                val pixel = bitmap.getPixel(x, y)
                if (Color.red(pixel) <= CHANNEL_THRESHOLD && Color.green(pixel) <= CHANNEL_THRESHOLD && Color.blue(pixel) <= CHANNEL_THRESHOLD) blackPixels++
            }
        }
        val ratio = blackPixels.toFloat() / total
        Log.d(TAG, "SCREENSHOT_OK source=black-content-android10 bitmap=${bitmap.width}x${bitmap.height} window=$bounds sampled=${columns}x${rows} blackRatio=${String.format(Locale.US, "%.3f", ratio)}")
        val now = SystemClock.elapsedRealtime()
        if (ratio >= BLACK_RATIO_THRESHOLD) {
            if (blackSince == 0L) blackSince = now
            val duration = now - blackSince
            if (!reported && duration >= CONFIRMATION_MS) {
                reported = true
                service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit().putBoolean(KEY_DETECTED, true).putFloat(KEY_RATIO, ratio).putLong(KEY_DETECTED_AT, now).apply()
                Log.w(TAG, "BLACK_MAX_CONTENT package=$expectedPackage ratio=${String.format(Locale.US, "%.3f", ratio)} durationMs=$duration window=$bounds")
                onBlackContent(expectedPackage)
            } else if (!reported) Log.d(TAG, "BLACK_MAX_CANDIDATE ratio=$ratio durationMs=$duration/$CONFIRMATION_MS")
        } else {
            if (blackSince != 0L || reported) Log.i(TAG, "BLACK_MAX_CLEARED ratio=$ratio")
            blackSince = 0L
            reported = false
            service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit().putBoolean(KEY_DETECTED, false).putFloat(KEY_RATIO, ratio).apply()
        }
    }

    fun reset(reason: String) {
        if (blackSince == 0L && !reported) return
        blackSince = 0L
        reported = false
        service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
            .putBoolean(KEY_DETECTED, false)
            .apply()
        Log.d(TAG, "MAX black-content candidate reset: $reason")
    }

    companion object {
        const val KEY_DETECTED = "black_screen_detected"
        const val KEY_RATIO = "black_screen_ratio"
        const val KEY_DETECTED_AT = "black_screen_detected_at"
        private const val TAG = "AdCoin.MaxBlack"
        private const val SAMPLE_SIZE = 24
        private const val CHANNEL_THRESHOLD = 24
        private const val BLACK_RATIO_THRESHOLD = 0.60f
        private const val CONFIRMATION_MS = 3_000L
        private const val MIN_WINDOW_SIZE = 8
    }
}

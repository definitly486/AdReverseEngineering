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
    private val beginScreenshot: () -> Long?,
    private val endScreenshot: (Long) -> Unit,
    private val onBlackContent: (String) -> Unit
) {
    // scan() completes on the screenshot handler, while reset() can be called
    // from the main thread. Protect the confirmation state across both threads.
    private val stateLock = Any()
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

        val screenshotGeneration = beginScreenshot() ?: return

        runCatching {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                Executor { command -> handler.post(command) },
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run { reset("bitmap_unavailable"); return }
                            val bounds = Rect(
                                windowRect.left.coerceAtLeast(0),
                                windowRect.top.coerceAtLeast(0),
                                windowRect.right.coerceAtMost(hardwareBitmap.width),
                                windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                            )
                            if (bounds.width() < MIN_WINDOW_SIZE || bounds.height() < MIN_WINDOW_SIZE) {
                                hardwareBitmap.recycle()
                                reset("window_out_of_screenshot")
                                return
                            }

                            // Crop while the screenshot is still hardware-backed. Only the
                            // ad-window pixels are copied into an ARGB_8888 software bitmap.
                            val hardwareCrop = Bitmap.createBitmap(
                                hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                            )
                            val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    hardwareBitmap.recycle()
                                    reset("software_bitmap_unavailable")
                                    return
                                }
                            try {
                                analyzeBitmap(bitmap, Rect(0, 0, bitmap.width, bitmap.height), expectedPackage)
                            } finally {
                                bitmap.recycle()
                                if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endScreenshot(screenshotGeneration)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        endScreenshot(screenshotGeneration)
                        Log.w(TAG, "MAX black-content screenshot unavailable: code=$errorCode")
                    }
                }
            )
        }.onFailure {
            endScreenshot(screenshotGeneration)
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
        val screenshotGeneration = beginScreenshot() ?: return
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
                    finally { bitmap.recycle(); endScreenshot(screenshotGeneration) }
                }
                transferred = true
            } catch (error: Throwable) {
                Log.w(TAG, "Android 10 Shizuku screenshot failed", error)
            } finally {
                if (!transferred) endScreenshot(screenshotGeneration)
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
        var duration = 0L
        var stateSince = 0L
        var stateReported = false
        var cleared = false
        var shouldReport = false

        synchronized(stateLock) {
            if (ratio >= BLACK_RATIO_THRESHOLD) {
                if (blackSince == 0L) blackSince = now
                duration = now - blackSince
                if (!reported && duration >= CONFIRMATION_MS) {
                    reported = true
                    shouldReport = true
                }
            } else {
                cleared = blackSince != 0L || reported
                blackSince = 0L
                reported = false
            }
            stateSince = blackSince
            stateReported = reported
        }

        Log.d(
            TAG,
            "BLACK_MAX_STATE package=$expectedPackage ratio=${String.format(Locale.US, "%.3f", ratio)} " +
                "threshold=$BLACK_RATIO_THRESHOLD blackSince=$stateSince durationMs=$duration/$CONFIRMATION_MS " +
                "reported=$stateReported cleared=$cleared window=$bounds"
        )

        val prefs = service.getSharedPreferences(AdAutoCloser.PREFS, 0)
        if (ratio >= BLACK_RATIO_THRESHOLD) {
            if (shouldReport) {
                prefs.edit().putBoolean(KEY_DETECTED, true).putFloat(KEY_RATIO, ratio).putLong(KEY_DETECTED_AT, now).apply()
                Log.w(TAG, "BLACK_MAX_CONTENT package=$expectedPackage ratio=${String.format(Locale.US, "%.3f", ratio)} durationMs=$duration window=$bounds")
                Log.w(TAG, "BLACK_MAX_CALLBACK package=$expectedPackage reported=$stateReported durationMs=$duration")
                onBlackContent(expectedPackage)
            } else if (!stateReported) {
                Log.d(TAG, "BLACK_MAX_CANDIDATE package=$expectedPackage ratio=$ratio durationMs=$duration/$CONFIRMATION_MS")
            } else {
                Log.d(TAG, "BLACK_MAX_ALREADY_REPORTED package=$expectedPackage durationMs=$duration")
            }
        } else {
            if (cleared) Log.i(TAG, "BLACK_MAX_CLEARED package=$expectedPackage ratio=$ratio")
            prefs.edit().putBoolean(KEY_DETECTED, false).putFloat(KEY_RATIO, ratio).apply()
        }
    }

    fun reset(reason: String) {
        var previousSince = 0L
        var previousReported = false
        synchronized(stateLock) {
            previousSince = blackSince
            previousReported = reported
            blackSince = 0L
            reported = false
        }
        Log.d(
            TAG,
            "BLACK_MAX_RESET reason=$reason previousBlackSince=$previousSince " +
                "previousReported=$previousReported"
        )
        service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
            .putBoolean(KEY_DETECTED, false)
            .apply()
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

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
    private var blackSince = 0L
    private var reported = false
    private var missingRootSince = 0L

    fun scan(roots: List<AccessibilityNodeInfo>, expectedPackage: String, windowId: Int? = null) {
        val windowRect = roots
            .asSequence()
            .filter { it.packageName?.toString() == expectedPackage }
            .map { Rect().also(it::getBoundsInScreen) }
            .filterNot { it.isEmpty }
            .maxByOrNull { it.width().toLong() * it.height().toLong() }
            ?: run {
                Log.d(TAG, "SCREENSHOT_SKIP source=black-content reason=no_valid_matching_root package=$expectedPackage roots=${roots.size}")
                onWindowTemporarilyUnavailable()
                return
            }

        // A valid MAX root returned; stop the temporary-absence grace timer.
        missingRootSince = 0L
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            scanWithShizukuScreenshot(windowRect, expectedPackage)
            return
        }

        val screenshotRequestId = beginScreenshot() ?: return
        try {
            val screenshotExecutor = Executor { command -> handler.post(command) }
            val screenshotCallback = object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    try {
                        val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                            ?: run {
                                reset("bitmap_unavailable")
                                return
                            }
                        val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            ?: run {
                                hardwareBitmap.recycle()
                                reset("software_bitmap_unavailable")
                                return
                            }
                        try {
                            val bounds = if (Build.VERSION.SDK_INT >= 34 && windowId != null) {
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

                            val columns = minOf(SAMPLE_SIZE, bounds.width()).coerceAtLeast(1)
                            val rows = minOf(SAMPLE_SIZE, bounds.height()).coerceAtLeast(1)
                            val total = columns * rows
                            val blackThreshold = adaptiveBlackThreshold(bitmap, bounds, columns, rows)
                            var blackPixels = 0
                            for (gy in 0 until rows) {
                                val y = bounds.top + ((gy + 0.5f) * bounds.height() / rows).toInt()
                                for (gx in 0 until columns) {
                                    val x = bounds.left + ((gx + 0.5f) * bounds.width() / columns).toInt()
                                    val pixel = bitmap.getPixel(x, y)
                                    if (Color.red(pixel) <= blackThreshold &&
                                        Color.green(pixel) <= blackThreshold &&
                                        Color.blue(pixel) <= blackThreshold
                                    ) blackPixels++
                                }
                            }

                            val ratio = blackPixels.toFloat() / total
                            Log.d(TAG, "SCREENSHOT_OK source=black-content bitmap=${bitmap.width}x${bitmap.height} window=$bounds sampled=${columns}x${rows} blackRatio=${String.format(Locale.US, "%.3f", ratio)} blackThreshold=$blackThreshold")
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
                                    Log.w(TAG, "BLACK_MAX_CONTENT package=$expectedPackage ratio=${String.format(Locale.US, "%.3f", ratio)} durationMs=$duration window=$bounds")
                                    onBlackContent(expectedPackage)
                                } else if (!reported) {
                                    Log.d(TAG, "BLACK_MAX_CANDIDATE ratio=${String.format(Locale.US, "%.3f", ratio)} durationMs=$duration/$CONFIRMATION_MS")
                                }
                            } else {
                                if (blackSince != 0L || reported) {
                                    Log.i(TAG, "BLACK_MAX_CLEARED ratio=${String.format(Locale.US, "%.3f", ratio)}")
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
                        endScreenshot(screenshotRequestId)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    try {
                        reset("screenshot_failure_$errorCode")
                        Log.w(TAG, "MAX black-content screenshot unavailable: code=$errorCode")
                    } finally {
                        endScreenshot(screenshotRequestId)
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= 34 && windowId != null) {
                service.takeScreenshotOfWindow(windowId, screenshotExecutor, screenshotCallback)
            } else {
                service.takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor, screenshotCallback)
            }
        } catch (error: Throwable) {
            endScreenshot(screenshotRequestId)
            reset("screenshot_start_failure")
            Log.w(TAG, "MAX black-content scan could not start", error)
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
        val screenshotRequestId = beginScreenshot() ?: return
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
                    finally { bitmap.recycle(); endScreenshot(screenshotRequestId) }
                }
                transferred = true
            } catch (error: Throwable) {
                Log.w(TAG, "Android 10 Shizuku screenshot failed", error)
            } finally {
                if (!transferred) endScreenshot(screenshotRequestId)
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
        val blackThreshold = adaptiveBlackThreshold(bitmap, bounds, columns, rows)
        var blackPixels = 0
        for (gy in 0 until rows) {
            val y = bounds.top + ((gy + 0.5f) * bounds.height() / rows).toInt()
            for (gx in 0 until columns) {
                val x = bounds.left + ((gx + 0.5f) * bounds.width() / columns).toInt()
                val pixel = bitmap.getPixel(x, y)
                if (Color.red(pixel) <= blackThreshold && Color.green(pixel) <= blackThreshold && Color.blue(pixel) <= blackThreshold) blackPixels++
            }
        }
        val ratio = blackPixels.toFloat() / total
        Log.d(TAG, "SCREENSHOT_OK source=black-content-android10 bitmap=${bitmap.width}x${bitmap.height} window=$bounds sampled=${columns}x${rows} blackRatio=${String.format(Locale.US, "%.3f", ratio)} blackThreshold=$blackThreshold")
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

    /**
     * Estimate the visible frame brightness so detection remains reliable when
     * the display is dimmed. A fixed RGB cutoff mistakes dimmed video for black.
     * The percentile is measured only inside the MAX surface; genuine black
     * pixels remain near zero while ordinary dimmed content stays relative to
     * the frame's own brightness.
     */
    private fun adaptiveBlackThreshold(
        bitmap: Bitmap,
        bounds: Rect,
        columns: Int,
        rows: Int
    ): Int {
        val samples = ArrayList<Int>(columns * rows)
        for (gy in 0 until rows) {
            val y = bounds.top + ((gy + 0.5f) * bounds.height() / rows).toInt()
            for (gx in 0 until columns) {
                val x = bounds.left + ((gx + 0.5f) * bounds.width() / columns).toInt()
                val pixel = bitmap.getPixel(x, y)
                samples.add(maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)))
            }
        }
        samples.sort()
        val p90 = samples[((samples.size - 1) * 0.90f).toInt()]
        return (p90 * 0.12f).toInt().coerceIn(MIN_ADAPTIVE_THRESHOLD, MAX_ADAPTIVE_THRESHOLD)
    }

    /**
     * MAX can temporarily expose no accessibility root while replacing its
     * video Surface or changing Freeform focus. Preserve the confirmation timer
     * across short gaps, but discard stale candidates after a longer absence.
     */
    fun onWindowTemporarilyUnavailable() {
        val now = SystemClock.elapsedRealtime()
        if (missingRootSince == 0L) missingRootSince = now
        val missingFor = now - missingRootSince
        if (missingFor >= ROOT_MISSING_GRACE_MS) {
            reset("max_window_missing_${missingFor}ms")
            missingRootSince = now
        } else {
            Log.d(TAG, "BLACK_MAX_ROOT_TEMPORARILY_MISSING durationMs=$missingFor graceMs=$ROOT_MISSING_GRACE_MS")
        }
    }

    fun reset(reason: String) {
        missingRootSince = 0L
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
        private const val MIN_ADAPTIVE_THRESHOLD = 8
        private const val MAX_ADAPTIVE_THRESHOLD = 48
        private const val BLACK_RATIO_THRESHOLD = 0.60f
        private const val CONFIRMATION_MS = 3_000L
        private const val ROOT_MISSING_GRACE_MS = 6_000L
        private const val MIN_WINDOW_SIZE = 8
    }
}

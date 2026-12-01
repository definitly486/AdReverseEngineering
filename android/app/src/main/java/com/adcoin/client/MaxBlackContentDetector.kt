package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import rikka.shizuku.Shizuku
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Detects sustained black frames independently in every visible MAX Freeform window.
 *
 * A single system screenshot is shared by all window samples. This is important when
 * two rewarded ads are displayed at once: checking only roots.firstOrNull() silently
 * ignored a black second window whenever the first window kept playing video.
 */
internal class MaxBlackContentDetector(
    private val service: AccessibilityService,
    private val handler: Handler,
    private val beginScreenshot: () -> Boolean,
    private val endScreenshot: () -> Unit,
    private val onBlackContent: (String) -> Unit
) {
    private data class WindowState(
        var blackSince: Long = 0L,
        var reported: Boolean = false
    )

    // A state per screen rectangle prevents one ad window from resetting the other.
    private val windowStates = LinkedHashMap<String, WindowState>()

    fun scan(roots: List<AccessibilityNodeInfo>, expectedPackage: String) {
        val windowRects = roots.asSequence()
            .filter { it.packageName?.toString() == expectedPackage }
            .map { Rect().also(it::getBoundsInScreen) }
            .filter { !it.isEmpty }
            .distinctBy { rectKey(it) }
            .toList()

        if (windowRects.isEmpty()) {
            Log.d(TAG, "SCREENSHOT_SKIP source=black-content reason=no_matching_window package=$expectedPackage roots=${roots.size}")
            return
        }

        val activeWindowKeys = windowRects.map(::rectKey).toSet()
        val removedWindowState = windowStates.keys.retainAll(activeWindowKeys)
        if (removedWindowState && windowStates.values.none { it.reported }) {
            service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
                .putBoolean(KEY_DETECTED, false)
                .apply()
        }

        Log.d(TAG, "BLACK_SCAN_WINDOWS package=$expectedPackage count=${windowRects.size} bounds=${windowRects.joinToString()}")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            scanWithShizukuScreenshot(windowRects, expectedPackage)
            return
        }

        if (!beginScreenshot()) return

        runCatching {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                Executor { command -> handler.post(command) },
                object : AccessibilityService.TakeScreenshotCallback {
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
                                analyzeWindows(bitmap, windowRects, expectedPackage, "black-content")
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
            )
        }.onFailure {
            endScreenshot()
            Log.w(TAG, "MAX black-content scan could not start", it)
        }
    }

    /**
     * Android 10 compatibility path: takeScreenshot() was added in API 30.
     * Reuse the already-authorized Shizuku shell; no MediaProjection prompt is needed.
     */
    private fun scanWithShizukuScreenshot(windowRects: List<Rect>, expectedPackage: String) {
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
                    try {
                        analyzeWindows(bitmap, windowRects, expectedPackage, "black-content-android10")
                    } finally {
                        bitmap.recycle()
                        endScreenshot()
                    }
                }
                transferred = true
            } catch (error: Throwable) {
                Log.w(TAG, "Android 10 Shizuku screenshot failed", error)
            } finally {
                if (!transferred) endScreenshot()
            }
        }, "max-black-screenshot").start()
    }

    private fun analyzeWindows(
        bitmap: Bitmap,
        windowRects: List<Rect>,
        expectedPackage: String,
        source: String
    ) {
        val now = SystemClock.elapsedRealtime()
        var highestRatio = 0f

        for (windowRect in windowRects) {
            val bounds = Rect(
                windowRect.left.coerceAtLeast(0),
                windowRect.top.coerceAtLeast(0),
                windowRect.right.coerceAtMost(bitmap.width),
                windowRect.bottom.coerceAtMost(bitmap.height)
            )
            val key = rectKey(windowRect)
            if (bounds.width() < MIN_WINDOW_SIZE || bounds.height() < MIN_WINDOW_SIZE) {
                Log.d(TAG, "BLACK_SCAN_WINDOW_SKIP bounds=$windowRect clipped=$bounds reason=outside_screenshot")
                windowStates.remove(key)
                continue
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
                    if (Color.red(pixel) <= CHANNEL_THRESHOLD &&
                        Color.green(pixel) <= CHANNEL_THRESHOLD &&
                        Color.blue(pixel) <= CHANNEL_THRESHOLD
                    ) {
                        blackPixels++
                    }
                }
            }

            val ratio = blackPixels.toFloat() / total
            highestRatio = maxOf(highestRatio, ratio)
            val state = windowStates.getOrPut(key) { WindowState() }
            Log.d(
                TAG,
                "SCREENSHOT_OK source=$source bitmap=${bitmap.width}x${bitmap.height} " +
                    "window=$bounds sampled=${columns}x${rows} blackRatio=${String.format(Locale.US, "%.3f", ratio)}"
            )

            if (ratio >= BLACK_RATIO_THRESHOLD) {
                if (state.blackSince == 0L) state.blackSince = now
                val duration = now - state.blackSince
                if (!state.reported && duration >= CONFIRMATION_MS) {
                    state.reported = true
                    service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
                        .putBoolean(KEY_DETECTED, true)
                        .putFloat(KEY_RATIO, ratio)
                        .putLong(KEY_DETECTED_AT, now)
                        .apply()
                    Log.w(
                        TAG,
                        "BLACK_MAX_CONTENT package=$expectedPackage ratio=${String.format(Locale.US, "%.3f", ratio)} " +
                            "durationMs=$duration window=$bounds"
                    )
                    onBlackContent(expectedPackage)
                } else if (!state.reported) {
                    Log.d(TAG, "BLACK_MAX_CANDIDATE window=$bounds ratio=$ratio durationMs=$duration/$CONFIRMATION_MS")
                }
            } else {
                if (state.blackSince != 0L || state.reported) {
                    Log.i(TAG, "BLACK_MAX_CLEARED window=$bounds ratio=$ratio")
                }
                state.blackSince = 0L
                state.reported = false
                if (!windowStates.values.any { it.reported }) {
                    service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
                        .putBoolean(KEY_DETECTED, false)
                        .putFloat(KEY_RATIO, ratio)
                        .apply()
                }
            }
        }

        // Do not let an unrelated non-black MAX window clear a black-window alert.
        if (windowStates.values.any { it.reported }) {
            service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
                .putBoolean(KEY_DETECTED, true)
                .putFloat(KEY_RATIO, highestRatio)
                .apply()
        }
    }

    private fun rectKey(rect: Rect): String =
        "${rect.left},${rect.top},${rect.right},${rect.bottom}"

    fun reset(reason: String) {
        if (windowStates.values.none { it.blackSince != 0L || it.reported }) return
        windowStates.clear()
        service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
            .putBoolean(KEY_DETECTED, false)
            .apply()
        Log.d(TAG, "MAX black-content candidates reset: $reason")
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

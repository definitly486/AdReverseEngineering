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
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Detects a sustained black frame inside the MAX ad window.
 * Screenshot sampling and confirmation state are isolated from the service.
 */
internal class MaxBlackContentDetector(
    private val service: AccessibilityService,
    private val handler: Handler,
    private val beginScreenshot: () -> Long?,
    private val endScreenshot: (Long) -> Unit,
    private val onBlackContent: (String, Rect) -> Unit
) {
    private data class WindowState(var blackSince: Long = 0L, var reported: Boolean = false)
    // Each MAX window is sampled on its own worker. State remains keyed only by bounds.
    private val windowStates = ConcurrentHashMap<String, WindowState>()
    private val windowAnalysisExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "max-window-analysis").apply { isDaemon = true }
    }

    fun scan(roots: List<AccessibilityNodeInfo>, expectedPackage: String) {
        val windowRects = roots.asSequence()
            .filter { it.packageName?.toString() == expectedPackage }
            .map { Rect().also(it::getBoundsInScreen) }
            .filterNot { it.isEmpty }
            .distinctBy { it.flattenToString() }
            .toList()
        scanWindowRects(windowRects, expectedPackage)
    }

    fun scanWindowRects(windowRects: List<Rect>, expectedPackage: String) {
        val distinctRects = windowRects.filterNot { it.isEmpty }
            .distinctBy { it.flattenToString() }
        if (distinctRects.isEmpty()) {
            Log.d(TAG, "SCREENSHOT_SKIP source=black-content reason=no_matching_window_bounds package=" + expectedPackage + " windows=" + distinctRects.size)
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            scanWithShizukuScreenshot(distinctRects, expectedPackage)
            return
        }

        val screenshotRequestId = beginScreenshot() ?: return

        runCatching {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                Executor { command -> handler.post(command) },
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        // Keep the shared screenshot lease until every window crop
                        // has been analyzed. This prevents a second scan cycle from
                        // starting while the current pair of windows is still processing.
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run { reset("bitmap_unavailable"); return }
                            // One full-frame capture contains every visible MAX window.
                            // Analyze the independent crops concurrently, then release the
                            // shared hardware buffer only after both workers have finished.
                            val completed = CountDownLatch(distinctRects.size)
                            distinctRects.forEach { windowRect ->
                                try {
                                    windowAnalysisExecutor.execute {
                                        try {
                                            val bounds = Rect(
                                                windowRect.left.coerceAtLeast(0),
                                                windowRect.top.coerceAtLeast(0),
                                                windowRect.right.coerceAtMost(hardwareBitmap.width),
                                                windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                            )
                                            if (bounds.width() < MIN_WINDOW_SIZE || bounds.height() < MIN_WINDOW_SIZE) {
                                                resetWindow(windowRect, "window_out_of_screenshot")
                                                return@execute
                                            }
                                            val hardwareCrop = Bitmap.createBitmap(
                                                hardwareBitmap, bounds.left, bounds.top,
                                                bounds.width(), bounds.height()
                                            )
                                            val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                            if (bitmap == null) {
                                                if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                                resetWindow(windowRect, "software_bitmap_unavailable")
                                                return@execute
                                            }
                                            try {
                                                analyzeBitmap(
                                                    bitmap, Rect(0, 0, bitmap.width, bitmap.height),
                                                    expectedPackage, windowRect
                                                )
                                            } finally {
                                                bitmap.recycle()
                                                if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                            }
                                        } catch (error: Throwable) {
                                            Log.w(TAG, "MAX window analysis failed window=$windowRect", error)
                                        } finally {
                                            completed.countDown()
                                        }
                                    }
                                } catch (error: Throwable) {
                                    completed.countDown()
                                    Log.w(TAG, "MAX window analysis could not be queued window=$windowRect", error)
                                }
                            }
                            completed.await()
                            hardwareBitmap.recycle()
                        } finally {
                            buffer.close()
                            endScreenshot(screenshotRequestId)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        endScreenshot(screenshotRequestId)
                        Log.w(TAG, "MAX black-content screenshot unavailable: code=$errorCode")
                    }
                }
            )
        }.onFailure {
            endScreenshot(screenshotRequestId)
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
                val completed = CountDownLatch(windowRects.size)
                windowRects.forEach { windowRect ->
                    try {
                        windowAnalysisExecutor.execute {
                            try {
                                analyzeBitmap(bitmap, windowRect, expectedPackage, windowRect)
                            } catch (error: Throwable) {
                                Log.w(TAG, "MAX window analysis failed window=$windowRect", error)
                            } finally {
                                completed.countDown()
                            }
                        }
                    } catch (error: Throwable) {
                        completed.countDown()
                        Log.w(TAG, "MAX window analysis could not be queued window=$windowRect", error)
                    }
                }
                completed.await()
                bitmap.recycle()
                endScreenshot(screenshotRequestId)
                transferred = true
            } catch (error: Throwable) {
                Log.w(TAG, "Android 10 Shizuku screenshot failed", error)
            } finally {
                if (!transferred) endScreenshot(screenshotRequestId)
            }
        }, "max-black-screenshot").start()
    }

    private fun analyzeBitmap(bitmap: Bitmap, windowRect: Rect, expectedPackage: String, stateRect: Rect) {
        val bounds = Rect(windowRect.left.coerceAtLeast(0), windowRect.top.coerceAtLeast(0),
            windowRect.right.coerceAtMost(bitmap.width), windowRect.bottom.coerceAtMost(bitmap.height))
        if (bounds.width() < MIN_WINDOW_SIZE || bounds.height() < MIN_WINDOW_SIZE) {
            resetWindow(stateRect, "window_out_of_screenshot")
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
        val stateKey = stateRect.flattenToString()
        val state = windowStates.computeIfAbsent(stateKey) { WindowState() }
        var reportBlackContent = false
        var cleared = false
        var detected = false
        synchronized(state) {
            if (ratio >= BLACK_RATIO_THRESHOLD) {
                if (state.blackSince == 0L) state.blackSince = now
                val duration = now - state.blackSince
                if (!state.reported && duration >= CONFIRMATION_MS) {
                    state.reported = true
                    reportBlackContent = true
                } else if (!state.reported) {
                    Log.d(TAG, "BLACK_MAX_CANDIDATE ratio=$ratio durationMs=$duration/$CONFIRMATION_MS window=$stateRect")
                }
                detected = state.reported
            } else {
                cleared = state.blackSince != 0L || state.reported
                state.blackSince = 0L
                state.reported = false
            }
        }

        if (reportBlackContent) {
            service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
                .putBoolean(KEY_DETECTED, true)
                .putFloat(KEY_RATIO, ratio)
                .putLong(KEY_DETECTED_AT, now)
                .apply()
            Log.w(TAG, "BLACK_MAX_CONTENT package=$expectedPackage ratio=${String.format(Locale.US, "%.3f", ratio)} durationMs=${now - state.blackSince} window=$bounds")
            onBlackContent(expectedPackage, Rect(stateRect))
        } else if (cleared) {
            Log.i(TAG, "BLACK_MAX_CLEARED ratio=$ratio window=$stateRect")
            service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
                .putBoolean(KEY_DETECTED, windowStates.values.any { windowState -> synchronized(windowState) { windowState.reported } })
                .putFloat(KEY_RATIO, ratio)
                .apply()
        }
    }

    fun resetWindowAfterClose(rect: Rect) {
        resetWindow(rect, "task_closed")
    }

    private fun resetWindow(rect: Rect, reason: String) {
        windowStates.remove(rect.flattenToString()) ?: return
        val anyReported = windowStates.values.any { state -> synchronized(state) { state.reported } }
        service.getSharedPreferences(AdAutoCloser.PREFS, 0).edit()
            .putBoolean(KEY_DETECTED, anyReported)
            .apply()
        Log.d(TAG, "MAX black-content window reset: reason=$reason window=$rect")
    }

    fun reset(reason: String) {
        if (windowStates.isEmpty()) return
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

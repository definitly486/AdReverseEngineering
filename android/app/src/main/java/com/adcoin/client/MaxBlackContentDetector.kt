package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Detects sustained black content by capturing each MAX accessibility window
 * directly. No display-wide screenshots or coordinate crops are used.
 */
internal class MaxBlackContentDetector(
    private val service: AccessibilityService,
    private val handler: Handler,
    private val beginScreenshot: () -> Long?,
    private val endScreenshot: (Long) -> Unit,
    private val onBlackContent: (String, WindowCaptureTarget) -> Unit
) {
    data class WindowCaptureTarget(
        val accessibilityWindowId: Int,
        val bounds: Rect,
        val taskId: Int,
        val userId: Int
    )

    private data class WindowState(var blackSince: Long = 0L, var reported: Boolean = false)
    // The state key intentionally remains bounds-only (no Android userId).
    private val windowStates = ConcurrentHashMap<String, WindowState>()

    fun scanWindows(targets: List<WindowCaptureTarget>, expectedPackage: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Log.w(TAG, "WINDOW_SCREENSHOT_UNSUPPORTED sdk=${Build.VERSION.SDK_INT} required=34")
            return
        }
        val distinctTargets = targets
            .filter { !it.bounds.isEmpty }
            .distinctBy { "${it.accessibilityWindowId}:${it.bounds.flattenToString()}" }
        if (distinctTargets.isEmpty()) {
            Log.d(TAG, "WINDOW_SCREENSHOT_SKIP reason=no_accessibility_window package=$expectedPackage")
            return
        }

        val requestId = beginScreenshot() ?: return
        Log.i(TAG, "WINDOW_SCREENSHOT_QUEUE_START package=$expectedPackage count=${distinctTargets.size}")
        var finished = false
        lateinit var captureNext: (Int) -> Unit

        fun finish() {
            if (finished) return
            finished = true
            endScreenshot(requestId)
            Log.d(TAG, "WINDOW_SCREENSHOT_QUEUE_FINISHED package=$expectedPackage")
        }

        captureNext = { index ->
            if (finished) {
                Unit
            } else if (index >= distinctTargets.size) {
                finish()
            } else {
                val target = distinctTargets[index]
                try {
                    service.takeScreenshotOfWindow(
                        target.accessibilityWindowId,
                        java.util.concurrent.Executor { command -> handler.post(command) },
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                                val buffer = result.hardwareBuffer
                                try {
                                    val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                    if (hardwareBitmap == null) {
                                        Log.w(TAG, "WINDOW_SCREENSHOT_BITMAP_UNAVAILABLE windowId=${target.accessibilityWindowId} bounds=${target.bounds}")
                                    } else {
                                        try {
                                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                            if (bitmap == null) {
                                                Log.w(TAG, "WINDOW_SCREENSHOT_CONVERSION_FAILED windowId=${target.accessibilityWindowId}")
                                            } else {
                                                try {
                                                    analyzeBitmap(
                                                        bitmap,
                                                        Rect(0, 0, bitmap.width, bitmap.height),
                                                        expectedPackage,
                                                        target
                                                    )
                                                } finally {
                                                    bitmap.recycle()
                                                }
                                            }
                                        } finally {
                                            hardwareBitmap.recycle()
                                        }
                                    }
                                    Log.d(TAG, "WINDOW_SCREENSHOT_OK windowId=${target.accessibilityWindowId} bounds=${target.bounds}")
                                } catch (error: Throwable) {
                                    Log.w(TAG, "WINDOW_SCREENSHOT_ANALYSIS_FAILED windowId=${target.accessibilityWindowId}", error)
                                } finally {
                                    buffer.close()
                                    // Serialize capture requests. Android can reject
                                    // overlapping or too-frequent Accessibility screenshots.
                                    handler.postDelayed({ captureNext(index + 1) }, WINDOW_CAPTURE_INTERVAL_MS)
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                Log.w(TAG, "WINDOW_SCREENSHOT_FAILED windowId=${target.accessibilityWindowId} bounds=${target.bounds} code=$errorCode")
                                handler.postDelayed({ captureNext(index + 1) }, WINDOW_CAPTURE_INTERVAL_MS)
                            }
                        }
                    )
                } catch (error: Throwable) {
                    Log.w(TAG, "WINDOW_SCREENSHOT_START_FAILED windowId=${target.accessibilityWindowId}", error)
                    handler.postDelayed({ captureNext(index + 1) }, WINDOW_CAPTURE_INTERVAL_MS)
                }
            }
        }

        handler.post { captureNext(0) }
    }

    data class DisplayCaptureTarget(
        val target: WindowCaptureTarget,
        val screenshotBounds: Rect
    )

    /**
     * Analyze cropped regions from a single display screenshot. The original
     * task bounds remain the detector identity and close-validation metadata;
     * userId is never added to the detector state key.
     */
    fun scanDisplayScreenshot(
        bitmap: Bitmap,
        targets: List<DisplayCaptureTarget>,
        expectedPackage: String
    ) {
        targets.forEach { item ->
            val bounds = Rect(item.screenshotBounds)
            if (bounds.isEmpty || !Rect(0, 0, bitmap.width, bitmap.height).contains(bounds)) {
                Log.w(TAG, "PROFILE_DISPLAY_REGION_INVALID taskId=${item.target.taskId} userId=${item.target.userId} bounds=$bounds")
            } else {
                analyzeBitmap(bitmap, bounds, expectedPackage, item.target)
            }
        }
    }

    private fun analyzeBitmap(
        bitmap: Bitmap,
        windowRect: Rect,
        expectedPackage: String,
        target: WindowCaptureTarget
    ) {
        // Keep detector state keyed by screen bounds only. Task identity is
        // carried separately so a close request can still target the exact
        // profile task that owned the screenshot.
        val stateRect = target.bounds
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
        Log.d(TAG, "SCREENSHOT_OK source=black-content-window bitmap=${bitmap.width}x${bitmap.height} window=$bounds sampled=${columns}x${rows} blackRatio=${String.format(Locale.US, "%.3f", ratio)}")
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
            Log.w(
                TAG,
                "BLACK_MAX_CONTENT package=$expectedPackage taskId=${target.taskId} userId=${target.userId} " +
                    "windowId=${target.accessibilityWindowId} ratio=${String.format(Locale.US, "%.3f", ratio)} " +
                    "durationMs=${now - state.blackSince} window=$bounds"
            )
            onBlackContent(
                expectedPackage,
                WindowCaptureTarget(
                    target.accessibilityWindowId,
                    Rect(target.bounds),
                    target.taskId,
                    target.userId
                )
            )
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
        private const val WINDOW_CAPTURE_INTERVAL_MS = 1_000L
    }
}
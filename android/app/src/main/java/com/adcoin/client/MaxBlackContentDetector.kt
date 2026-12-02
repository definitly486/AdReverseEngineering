package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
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
    private var lastSuccessfulScanAt = 0L

    fun scan(roots: List<AccessibilityNodeInfo>, expectedPackage: String) {
        // Fullscreen MAX ads and Freeform MAX ads are handled identically.
        // Accessibility may expose a small overlay root before the Activity root,
        // so inspect every MAX root and sample the largest visible content area.
        val matchingRoots = roots.filter { it.packageName?.toString() == expectedPackage }
        val rootAndBounds = matchingRoots.mapNotNull { candidate ->
            val rect = Rect().also(candidate::getBoundsInScreen)
            if (rect.isEmpty) null else candidate to rect
        }
        val selected = rootAndBounds.maxByOrNull { (_, rect) ->
            rect.width().toLong() * rect.height().toLong()
        } ?: run {
            reset("no_matching_visible_root")
            Log.d(TAG, "SCREENSHOT_SKIP source=black-content reason=no_matching_visible_root package=" + expectedPackage + " roots=" + roots.size + " matching=" + matchingRoots.size)
            return
        }
        val windowRect = selected.second
        Log.d(TAG, "BLACK_SCAN_TARGET package=" + expectedPackage + " roots=" + matchingRoots.size + " selectedBounds=" + windowRect)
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
                                ?: run { reset("bitmap_unavailable"); return }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    reset("software_bitmap_unavailable")
                                    return
                                }
                            try {
                                val bounds = Rect(
                                    windowRect.left.coerceAtLeast(0),
                                    windowRect.top.coerceAtLeast(0),
                                    windowRect.right.coerceAtMost(bitmap.width),
                                    windowRect.bottom.coerceAtMost(bitmap.height)
                                )
                                if (bounds.width() < MIN_WINDOW_SIZE || bounds.height() < MIN_WINDOW_SIZE) {
                                    reset("window_out_of_screenshot")
                                    return
                                }

                                // A larger stratified grid is more reliable for mixed
                                // video frames, thin overlays and partially black surfaces.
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
                                val now = SystemClock.elapsedRealtime()
                                val scanGap = if (lastSuccessfulScanAt == 0L) 0L else now - lastSuccessfulScanAt
                                if (scanGap > MAX_SCAN_GAP_MS) {
                                    reset("successful_scan_gap_" + scanGap + "ms")
                                }
                                lastSuccessfulScanAt = now
                                Log.d(TAG, "SCREENSHOT_OK source=black-content bitmap=" + bitmap.width + "x" + bitmap.height + " window=$bounds sampled=" + columns + "x" + rows + " blackPixels=$blackPixels/$total blackRatio=" + String.format(Locale.US, "%.3f", ratio) + " scanGapMs=" + scanGap)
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
                            // Always release the shared screenshot gate, even if
                            // HardwareBuffer.close() itself throws.
                            try {
                                buffer.close()
                            } finally {
                                endScreenshot()
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        reset("screenshot_failure_" + errorCode)
                        lastSuccessfulScanAt = 0L
                        endScreenshot()
                        Log.w(TAG, "MAX black-content screenshot unavailable: code=$errorCode")
                    }
                }
            )
        }.onFailure {
            reset("screenshot_start_failure")
            lastSuccessfulScanAt = 0L
            endScreenshot()
            Log.w(TAG, "MAX black-content scan could not start", it)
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
        private const val SAMPLE_SIZE = 48
        private const val CHANNEL_THRESHOLD = 64
        private const val BLACK_RATIO_THRESHOLD = 0.60f
        // Require sustained black content, not a single transition frame.
        // If screenshots stop arriving, the next frame starts a fresh confirmation period.
        private const val CONFIRMATION_MS = 3_000L
        private const val MAX_SCAN_GAP_MS = 4_500L
        private const val MIN_WINDOW_SIZE = 8
    }
}

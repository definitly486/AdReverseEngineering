package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Detects a sustained black frame in the actual MAX application window.
 *
 * Android 14+ can capture the selected accessibility window directly. On
 * Android 12/13 we retain display capture and crop it to that window's bounds.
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

    fun scan(roots: List<AccessibilityNodeInfo>, expectedPackage: String) {
        // Do not assume the first root for a package is the ad window: MainActivity
        // and AppLovinFullscreenActivity share the same package name.
        val matchingWindows = runCatching {
            service.windows.mapNotNull { window ->
                val root = window.root ?: return@mapNotNull null
                if (root.packageName?.toString() != expectedPackage) return@mapNotNull null
                val bounds = Rect().also { window.getBoundsInScreen(it) }
                if (bounds.isEmpty) return@mapNotNull null
                Triple(window, root, bounds)
            }
        }.onFailure {
            Log.w(TAG, "BLACK_WINDOW_ENUMERATION_FAILED", it)
        }.getOrDefault(emptyList())

        val selected = matchingWindows.firstOrNull { it.first.isFocused }
            ?: matchingWindows.firstOrNull { it.first.isActive }
            ?: matchingWindows.firstOrNull()
            ?: run {
                Log.d(TAG, "SCREENSHOT_SKIP source=black-content reason=no_matching_window package=$expectedPackage roots=${roots.size}")
                return
            }

        val (window, root, windowRect) = selected
        val screenshotId = beginScreenshot() ?: return
        val windowId = window.id
        val useWindowCapture = Build.VERSION.SDK_INT >= 34

        Log.d(
            TAG,
            "BLACK_WINDOW_SELECTED package=$expectedPackage windowId=$windowId " +
                "type=${window.type} focused=${window.isFocused} active=${window.isActive} " +
                "title=${window.title} bounds=$windowRect capture=${if (useWindowCapture) "window" else "display"}"
        )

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
                        // takeScreenshotOfWindow returns a window-local bitmap.
                        // takeScreenshot returns display coordinates, so crop by bounds.
                        val bounds = if (useWindowCapture) {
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
                            Log.w(
                                TAG,
                                "BLACK_SCAN_INVALID_BOUNDS package=$expectedPackage windowId=$windowId " +
                                    "bitmap=${bitmap.width}x${bitmap.height} bounds=$bounds displayBounds=$windowRect"
                            )
                            reset("window_out_of_screenshot")
                            return
                        }

                        val columns = minOf(SAMPLE_SIZE, bounds.width()).coerceAtLeast(1)
                        val rows = minOf(SAMPLE_SIZE, bounds.height()).coerceAtLeast(1)
                        val total = columns * rows
                        var blackPixels = 0
                        var darkest = 255
                        var luminanceSum = 0L

                        for (gy in 0 until rows) {
                            val y = bounds.top + ((gy + 0.5f) * bounds.height() / rows).toInt()
                            for (gx in 0 until columns) {
                                val x = bounds.left + ((gx + 0.5f) * bounds.width() / columns).toInt()
                                val pixel = bitmap.getPixel(x, y)
                                val r = Color.red(pixel)
                                val g = Color.green(pixel)
                                val b = Color.blue(pixel)
                                if (r <= CHANNEL_THRESHOLD && g <= CHANNEL_THRESHOLD && b <= CHANNEL_THRESHOLD) {
                                    blackPixels++
                                }
                                val luminance = (r * 299 + g * 587 + b * 114) / 1000
                                if (luminance < darkest) darkest = luminance
                                luminanceSum += luminance
                            }
                        }

                        val ratio = blackPixels.toFloat() / total
                        val meanLuminance = luminanceSum.toFloat() / total
                        Log.d(
                            TAG,
                            "SCREENSHOT_OK source=black-content package=$expectedPackage windowId=$windowId " +
                                "capture=${if (useWindowCapture) "window" else "display"} " +
                                "bitmap=${bitmap.width}x${bitmap.height} sampled=${columns}x$rows " +
                                "blackPixels=$blackPixels/$total blackRatio=${String.format(Locale.US, "%.3f", ratio)} " +
                                "meanLuma=${String.format(Locale.US, "%.1f", meanLuminance)} darkest=$darkest"
                        )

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
                                Log.w(
                                    TAG,
                                    "BLACK_MAX_CONTENT package=$expectedPackage windowId=$windowId " +
                                        "ratio=${"%.3f".format(Locale.US, ratio)} durationMs=$duration bounds=$windowRect"
                                )
                                onBlackContent(expectedPackage)
                            } else if (!reported) {
                                Log.d(TAG, "BLACK_MAX_CANDIDATE windowId=$windowId ratio=${"%.3f".format(Locale.US, ratio)} durationMs=$duration/$CONFIRMATION_MS")
                            }
                        } else {
                            if (blackSince != 0L || reported) {
                                Log.i(TAG, "BLACK_MAX_CLEARED windowId=$windowId ratio=${"%.3f".format(Locale.US, ratio)}")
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
                    endScreenshot(screenshotId)
                }
            }

            override fun onFailure(errorCode: Int) {
                endScreenshot(screenshotId)
                Log.w(TAG, "MAX black-content screenshot unavailable: code=$errorCode windowId=$windowId capture=${if (useWindowCapture) "window" else "display"}")
            }
        }

        runCatching {
            if (useWindowCapture) {
                service.takeScreenshotOfWindow(
                    windowId,
                    Executor { command -> handler.post(command) },
                    callback
                )
            } else {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    Executor { command -> handler.post(command) },
                    callback
                )
            }
        }.onFailure {
            endScreenshot(screenshotId)
            Log.w(TAG, "MAX black-content scan could not start windowId=$windowId", it)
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

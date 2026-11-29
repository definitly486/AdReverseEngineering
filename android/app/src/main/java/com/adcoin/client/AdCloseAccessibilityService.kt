package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.ColorSpace
import android.graphics.Path
import android.os.Build
import android.accessibilityservice.GestureDescription
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.Executor
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Opt-in helper. Armed only while a MAX ad is displayed.
 *
 * Behaviour:
 * - Clicks whichever appears first: Google Play / Install or Close (X)
 * - After clicking Google Play immediately presses BACK (to avoid leaving the ad)
 * - After ~12 seconds of no success switches to aggressive mode
 *   (clicks small clickable control in the top-right corner)
 */
class AdCloseAccessibilityService : AccessibilityService() {

    private var lastTreeDumpAt = 0L
    private var armedAt = 0L
    private var lastVisualScanAt = 0L
    private var lastChooserDismissAt = 0L
    private var blackScreenSince = 0L
    private var blackScreenReported = false
    private var blackScreenArmedAt = 0L
    private var blackScanInProgress = false
    private var blackMonitorScheduled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val blackScreenMonitor = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
            if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
                blackMonitorScheduled = false
                blackScreenArmedAt = 0L
                if (blackScreenSince != 0L || blackScreenReported) {
                    resetBlackScreenCandidate("ad_watch_stopped")
                }
                return
            }
            val currentArmedAt = prefs.getLong(KEY_ARMED_AT, 0L)
            if (currentArmedAt != blackScreenArmedAt) {
                blackScreenArmedAt = currentArmedAt
                resetBlackScreenCandidate("new_ad_session")
            }

            // SCREEN_OFF mode intentionally turns the panel off. A black screenshot
            // in that state is not evidence that the MAX creative itself is broken.
            val powerManager = getSystemService(PowerManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                powerManager?.isInteractive == true
            ) {
                val expectedPackage = prefs.getString(AdAutoCloser.KEY_AD_PACKAGE, null)
                if (!expectedPackage.isNullOrBlank()) {
                    val roots = collectAdWindowRoots(expectedPackage)
                    if (roots.isEmpty()) {
                        if (blackScreenSince != 0L || blackScreenReported) {
                            resetBlackScreenCandidate("max_window_unavailable")
                        }
                    } else {
                        scanForBlackScreen(roots, expectedPackage)
                    }
                }
            } else if (blackScreenSince != 0L || blackScreenReported) {
                // Do not count time spent with the panel switched off toward the
                // five-second black-creative confirmation window.
                resetBlackScreenCandidate("display_not_interactive")
            }
            mainHandler.postDelayed(this, BLACK_SCAN_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
            armedAt = 0L
            mainHandler.removeCallbacks(blackScreenMonitor)
            blackMonitorScheduled = false
            if (blackScreenSince != 0L || blackScreenReported) {
                resetBlackScreenCandidate("ad_watch_stopped")
            }
            return
        }
        startBlackScreenMonitor()

        // Запоминаем момент, когда сервис был вооружён
        if (armedAt == 0L) {
            armedAt = prefs.getLong(KEY_ARMED_AT, 0L)
            if (armedAt == 0L) {
                armedAt = SystemClock.elapsedRealtime()
                prefs.edit().putLong(KEY_ARMED_AT, armedAt).apply()
            }
        }

        val now = SystemClock.elapsedRealtime()
        val last = prefs.getLong(AdAutoCloser.KEY_LAST_CLICK, 0L)
        if (now - last < CLICK_COOLDOWN_MS) return

        var expectedPackage = prefs.getString(AdAutoCloser.KEY_AD_PACKAGE, null)
        if (expectedPackage.isNullOrBlank()) {
            val eventPackage = event.packageName?.toString()
            if (!eventPackage.isNullOrBlank() &&
                eventPackage != packageName &&
                eventPackage != "com.android.systemui"
            ) {
                expectedPackage = eventPackage
                prefs.edit().putString(AdAutoCloser.KEY_AD_PACKAGE, expectedPackage).apply()
                Log.i(TAG, "locked ad package: $expectedPackage")
            }
        }

        val roots = ArrayList<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { root ->
            if (expectedPackage != null && root.packageName?.toString() == expectedPackage) {
                roots.add(root)
            }
        }
        runCatching {
            windows.forEach { window ->
                val candidate = window.root
                if (candidate != null &&
                    expectedPackage != null &&
                    candidate.packageName?.toString() == expectedPackage
                ) {
                    roots.add(candidate)
                }
            }
        }.onFailure { Log.w(TAG, "cannot enumerate windows", it) }

        if (expectedPackage == null) {
            Log.v(TAG, "armed; waiting to identify ad package")
            return
        }

        // Android's "Open with app" resolver belongs to the system package,
        // not the MAX ad package. Detect it in all visible accessibility windows.
        val chooserBounds = findOpenWithChooserBounds()
        if (chooserBounds != null) {
            // Dismiss Android's resolver directly instead of tapping behind it.
            // This avoids selecting an app or sending an accidental tap to the ad.
            if (now - lastChooserDismissAt >= CHOOSER_DISMISS_COOLDOWN_MS) {
                lastChooserDismissAt = now
                val dismissed = performGlobalAction(GLOBAL_ACTION_BACK)
                Log.i(TAG, "OPEN_WITH_CHOOSER detected bounds=$chooserBounds dismissBack=$dismissed")
                prefs.edit()
                    .putString(
                        AdAutoCloser.KEY_LAST_RESULT,
                        "type=OPEN_WITH_CHOOSER_DISMISSED back=$dismissed bounds=$chooserBounds"
                    )
                    .apply()
            }
            return
        }

        if (now - lastTreeDumpAt >= TREE_DUMP_INTERVAL_MS) {
            lastTreeDumpAt = now
            Log.i(TAG, "TREE_DIAG expected=$expectedPackage roots=${roots.size} aggressive=${now - armedAt > AGGRESSIVE_AFTER_MS}")
            roots.forEach { dumpTree(it) }
        }

        for (root in roots) {
            val result = findFirstTarget(root) ?: continue
            val (node, isGooglePlay) = result
            val rect = Rect().also(node::getBoundsInScreen)
            val label = describe(node)

            val clicked = clickNodeOrParent(node)
            Log.i(
                TAG,
                "clicked first available: type=${if (isGooglePlay) "GOOGLE_PLAY" else "CLOSE"} " +
                        "label=$label bounds=$rect success=$clicked"
            )

            prefs.edit()
                .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                .putString(
                    AdAutoCloser.KEY_LAST_RESULT,
                    "type=${if (isGooglePlay) "GP" else "X"} label=$label clicked=$clicked"
                )
                .apply()

            if (clicked) {
                if (isGooglePlay) {
                    // Не даём уйти в магазин
                    mainHandler.postDelayed({
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        Log.i(TAG, "pressed BACK after Google Play click")
                    }, 350)
                }
                return
            }
        }

        // Keep the existing Accessibility-node search above. If it cannot see
        // the graphic X, add a screenshot-based scan as a second independent path.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            now - lastVisualScanAt >= VISUAL_SCAN_INTERVAL_MS
        ) {
            lastVisualScanAt = now
            scanForGraphicCloseX(roots)
        }

        Log.v(TAG, "armed; no Accessibility target; visual X scan requested")
    }

    private fun startBlackScreenMonitor() {
        if (blackMonitorScheduled || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        blackMonitorScheduled = true
        mainHandler.post(blackScreenMonitor)
    }

    private fun collectAdWindowRoots(expectedPackage: String): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { root ->
            if (root.packageName?.toString() == expectedPackage) roots.add(root)
        }
        runCatching {
            windows.forEach { window ->
                val candidate = window.root
                if (candidate != null && candidate.packageName?.toString() == expectedPackage) {
                    roots.add(candidate)
                }
            }
        }.onFailure { Log.w(TAG, "cannot enumerate windows for black-screen scan", it) }
        return roots
    }

    /**
     * Samples the MAX window only (not the whole display). A screen is considered
     * black when at least 98% of a 32x32 sample grid has RGB channels <= 18.
     * The condition must remain true for five seconds before recovery is attempted.
     * Scans run independently of Accessibility event delivery while the display is interactive.
     */
    private fun scanForBlackScreen(
        roots: List<AccessibilityNodeInfo>,
        expectedPackage: String
    ) {
        if (blackScanInProgress || roots.isEmpty()) return
        val powerManager = getSystemService(PowerManager::class.java)
        if (powerManager?.isInteractive != true) {
            resetBlackScreenCandidate("display_not_interactive")
            return
        }
        val root = roots.firstOrNull() ?: return
        val windowRect = Rect().also(root::getBoundsInScreen)
        if (windowRect.isEmpty) return

        blackScanInProgress = true
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    resetBlackScreenCandidate("bitmap_unavailable")
                                    return
                                }
                            try {
                                val bounds = Rect(
                                    windowRect.left.coerceAtLeast(0),
                                    windowRect.top.coerceAtLeast(0),
                                    windowRect.right.coerceAtMost(bitmap.width),
                                    windowRect.bottom.coerceAtMost(bitmap.height)
                                )
                                if (bounds.width() < 32 || bounds.height() < 32) {
                                    resetBlackScreenCandidate("window_out_of_screenshot")
                                    return
                                }

                                val total = BLACK_SAMPLE_SIZE * BLACK_SAMPLE_SIZE
                                var black = 0
                                for (gy in 0 until BLACK_SAMPLE_SIZE) {
                                    val y = bounds.top +
                                        ((gy + 0.5f) * bounds.height() / BLACK_SAMPLE_SIZE).toInt()
                                    for (gx in 0 until BLACK_SAMPLE_SIZE) {
                                        val x = bounds.left +
                                            ((gx + 0.5f) * bounds.width() / BLACK_SAMPLE_SIZE).toInt()
                                        val pixel = bitmap.getPixel(x, y)
                                        if (Color.red(pixel) <= BLACK_CHANNEL_THRESHOLD &&
                                            Color.green(pixel) <= BLACK_CHANNEL_THRESHOLD &&
                                            Color.blue(pixel) <= BLACK_CHANNEL_THRESHOLD
                                        ) {
                                            black++
                                        }
                                    }
                                }

                                val ratio = black.toFloat() / total
                                val now = SystemClock.elapsedRealtime()
                                if (ratio >= BLACK_RATIO_THRESHOLD) {
                                    if (blackScreenSince == 0L) blackScreenSince = now
                                    val duration = now - blackScreenSince
                                    if (!blackScreenReported && duration >= BLACK_CONFIRMATION_MS) {
                                        blackScreenReported = true
                                        getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE).edit()
                                            .putBoolean(KEY_BLACK_SCREEN_DETECTED, true)
                                            .putFloat(KEY_BLACK_SCREEN_RATIO, ratio)
                                            .putLong(KEY_BLACK_SCREEN_DETECTED_AT, now)
                                            .apply()
                                        Toast.makeText(
                                            applicationContext,
                                            "Обнаружен чёрный экран рекламы",
                                            Toast.LENGTH_LONG
                                        ).show()
                                        Log.w(
                                            TAG,
                                            "BLACK_SCREEN_DETECTED package=$expectedPackage " +
                                                "ratio=${"%.3f".format(java.util.Locale.US, ratio)} " +
                                                "durationMs=$duration window=$bounds"
                                        )
                                        val recoveryScheduled = AdAutoCloser.forceCloseTrackedActivity(
                                            expectedPackage,
                                            "black_screen ratio=${"%.3f".format(java.util.Locale.US, ratio)}"
                                        )
                                        Log.w(TAG, "BLACK_SCREEN_RECOVERY scheduled=$recoveryScheduled")
                                    } else {
                                        Log.d(
                                            TAG,
                                            "BLACK_SCREEN_CANDIDATE ratio=${"%.3f".format(java.util.Locale.US, ratio)} " +
                                                "durationMs=$duration/$BLACK_CONFIRMATION_MS"
                                        )
                                    }
                                } else {
                                    if (blackScreenSince != 0L || blackScreenReported) {
                                        Log.i(
                                            TAG,
                                            "BLACK_SCREEN_CLEARED ratio=${"%.3f".format(java.util.Locale.US, ratio)}"
                                        )
                                    }
                                    blackScreenSince = 0L
                                    blackScreenReported = false
                                    getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE).edit()
                                        .putBoolean(KEY_BLACK_SCREEN_DETECTED, false)
                                        .putFloat(KEY_BLACK_SCREEN_RATIO, ratio)
                                        .apply()
                                }
                            } finally {
                                bitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            blackScanInProgress = false
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        blackScanInProgress = false
                        // A failed/blocked screenshot is unknown, never classify it as black.
                        Log.w(TAG, "black-screen screenshot unavailable: code=$errorCode")
                    }
                }
            )
        }.onFailure {
            blackScanInProgress = false
            Log.w(TAG, "black-screen scan could not start", it)
        }
    }

    private fun resetBlackScreenCandidate(reason: String) {
        blackScreenSince = 0L
        blackScreenReported = false
        getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_BLACK_SCREEN_DETECTED, false)
            .apply()
        Log.d(TAG, "black-screen candidate reset: $reason")
    }

    /**
     * Supplemental path for MAX creatives that draw the close X into a WebView
     * or Surface and expose no useful Accessibility node. The scan is relative
     * to each MAX window's screen bounds, so the window may be anywhere.
     */
    private fun scanForGraphicCloseX(roots: List<AccessibilityNodeInfo>) {
        if (roots.isEmpty()) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: return
                            try {
                                for (root in roots) {
                                    val windowRect = Rect().also(root::getBoundsInScreen)
                                    val center = findGraphicX(bitmap, windowRect) ?: continue
                                    Log.i(TAG, "VISUAL_X found center=$center window=$windowRect")
                                    dispatchTap(center.first.toFloat(), center.second.toFloat())
                                    return
                                }
                            } finally {
                                bitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "visual X screenshot failed: code=$errorCode")
                    }
                }
            )
        }.onFailure { Log.w(TAG, "visual X scan could not start", it) }
    }

    /**
     * Looks for two bright diagonal strokes forming an X in the upper-right
     * portion of the MAX content window. No fixed screen coordinates are used.
     */
    private fun findGraphicX(bitmap: Bitmap, window: Rect): Pair<Int, Int>? {
        val left = window.left.coerceAtLeast(0)
        val top = window.top.coerceAtLeast(0)
        val right = window.right.coerceAtMost(bitmap.width)
        val bottom = window.bottom.coerceAtMost(bitmap.height)
        val width = right - left
        val height = bottom - top
        if (width < 80 || height < 80) return null

        val minRadius = 7
        val maxRadius = (minOf(width, height) * 0.12f).toInt().coerceAtMost(34)
        if (maxRadius < minRadius) return null

        // Search the top-right area of this window, not the top-right of the display.
        val startX = left + (width * 0.55f).toInt()
        val endX = right - maxRadius - 2
        val startY = top + maxRadius + 2
        val endY = top + (height * 0.40f).toInt()
        if (endX <= startX || endY <= startY) return null

        for (radius in minRadius..maxRadius step 2) {
            val step = 3
            var cy = startY
            while (cy <= endY) {
                var cx = startX
                while (cx <= endX) {
                    if (matchesBrightX(bitmap, cx, cy, radius)) return cx to cy
                    cx += step
                }
                cy += step
            }
        }
        return null
    }

    private fun matchesBrightX(bitmap: Bitmap, cx: Int, cy: Int, radius: Int): Boolean {
        var diagA = 0
        var diagB = 0
        val samples = 7
        for (i in 0 until samples) {
            val t = (i - (samples - 1) / 2f) / ((samples - 1) / 2f) * 0.72f
            if (isBright(bitmap.getPixel(cx + (t * radius).toInt(), cy + (t * radius).toInt()))) diagA++
            if (isBright(bitmap.getPixel(cx + (t * radius).toInt(), cy - (t * radius).toInt()))) diagB++
        }
        if (diagA < 5 || diagB < 5) return false

        // Reject a solid bright square/circle: the four cardinal points around
        // a thin X should remain substantially darker than its diagonal strokes.
        val offset = (radius * 0.68f).toInt().coerceAtLeast(3)
        val darkPoints = listOf(
            bitmap.getPixel(cx - offset, cy),
            bitmap.getPixel(cx + offset, cy),
            bitmap.getPixel(cx, cy - offset),
            bitmap.getPixel(cx, cy + offset)
        ).count { !isBright(it) }
        return darkPoints >= 3
    }

    private fun isBright(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r > 155 && g > 155 && b > 155
    }

    private fun dispatchTap(x: Float, y: Float) {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 70L))
            .build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                val now = SystemClock.elapsedRealtime()
                getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE).edit()
                    .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                    .putString(AdAutoCloser.KEY_LAST_RESULT, "type=VISUAL_X x=$x y=$y dispatched=true")
                    .apply()
                Log.i(TAG, "visual X tap completed at ($x,$y)")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "visual X tap cancelled at ($x,$y)")
            }
        }, mainHandler)
        Log.i(TAG, "visual X tap dispatch accepted=$accepted at ($x,$y)")
    }

    /**
     * Finds Android's app resolver sheet by its heading. Search all windows
     * because the chooser is owned by Android, not by the MAX SDK package.
     */
    private fun findOpenWithChooserBounds(): Rect? {
        val rootsToInspect = ArrayList<AccessibilityNodeInfo>()
        rootInActiveWindow?.let(rootsToInspect::add)
        runCatching {
            windows.forEach { window -> window.root?.let(rootsToInspect::add) }
        }.onFailure { Log.w(TAG, "cannot inspect system chooser windows", it) }

        for (root in rootsToInspect) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                val label = listOfNotNull(
                    node.text?.toString(),
                    node.contentDescription?.toString()
                ).joinToString(" ").lowercase()
                val isOpenWithHeading =
                    label.contains("открыть с помощью приложения") ||
                    label.contains("открыть с помощью") ||
                    label.contains("open with")
                if (node.isVisibleToUser && isOpenWithHeading) {
                    return Rect().also(root::getBoundsInScreen).takeUnless { it.isEmpty }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let(queue::add)
                }
            }
        }
        return null
    }

    /**
     * Returns the center of the largest visible part of the ad window that is
     * not covered by the resolver sheet. This dismisses the chooser without
     * tapping either app option ("RuStore" / "Aurora Store").
     */
    private fun findVisibleAdWindowCenter(adWindow: Rect, dialog: Rect): Pair<Int, Int>? {
        if (adWindow.isEmpty) return null
        val visibleParts = ArrayList<Rect>()
        val overlap = Rect(adWindow)
        if (!overlap.intersect(dialog)) {
            return adWindow.centerX() to adWindow.centerY()
        }

        // The resolver typically covers a lower central section. Consider
        // all four uncovered strips and tap the center of the largest one.
        val candidates = listOf(
            Rect(adWindow.left, adWindow.top, adWindow.right, overlap.top),
            Rect(adWindow.left, overlap.bottom, adWindow.right, adWindow.bottom),
            Rect(adWindow.left, overlap.top, overlap.left, overlap.bottom),
            Rect(overlap.right, overlap.top, adWindow.right, overlap.bottom)
        )
        candidates.filterTo(visibleParts) { it.width() >= 24 && it.height() >= 24 }
        val best = visibleParts.maxByOrNull { it.width().toLong() * it.height().toLong() }
            ?: return null
        return best.centerX() to best.centerY()
    }

    private fun dumpTree(root: AccessibilityNodeInfo) {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var count = 0
        while (queue.isNotEmpty() && count < MAX_DIAGNOSTIC_NODES) {
            val (node, depth) = queue.removeFirst()
            val bounds = Rect().also(node::getBoundsInScreen)
            Log.i(
                TAG,
                "TREE_NODE depth=$depth text=${node.text} desc=${node.contentDescription} " +
                        "id=${node.viewIdResourceName} click=${node.isClickable} bounds=$bounds"
            )
            count++
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it to depth + 1) }
            }
        }
        Log.i(TAG, "TREE_DIAG_END nodes=$count")
    }

    /**
     * Возвращает первую найденную кнопку (без приоритета).
     * Pair(node, isGooglePlay)
     */
    private fun findFirstTarget(root: AccessibilityNodeInfo): Pair<AccessibilityNodeInfo, Boolean>? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        val now = SystemClock.elapsedRealtime()
        val aggressive = (now - armedAt) > AGGRESSIVE_AFTER_MS
        var fallbackTopRight: AccessibilityNodeInfo? = null

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()

            if (node.isVisibleToUser && node.isEnabled) {
                val label = describe(node)
                val clickable = node.isClickable || hasClickableParent(node)

                if (clickable) {
                    // Install is excluded from every click path, including aggressive X fallback.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
                        // Google Play remains clickable.
                        if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                            return node to true
                        }

                        // Explicit close text / glyph
                        val isClose = CLOSE_WORDS.any { label.contains(it) } || hasXGlyph(node)
                        if (isClose) {
                            return node to false
                        }

                        // Graphic X: top-right shape + small image
                        if (node.isClickable &&
                            matchesTopRightCloseShape(node, root) &&
                            (hasCloseImageChild(node, root) || looksLikeCloseControl(node, root))
                        ) {
                            return node to false
                        }

                        // Aggressive fallback
                        if (aggressive && node.isClickable && isSmallTopRight(node, root)) {
                            if (fallbackTopRight == null) {
                                fallbackTopRight = node
                            }
                        }
                    }
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        if (aggressive && fallbackTopRight != null) {
            Log.w(TAG, "aggressive mode: clicking small top-right control")
            return fallbackTopRight to false
        }

        return null
    }

    private fun hasCloseImageChild(
        parent: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo
    ): Boolean {
        val parentRect = Rect().also(parent::getBoundsInScreen)
        val rootRect = Rect().also(root::getBoundsInScreen)
        if (rootRect.isEmpty || parentRect.isEmpty) return false
        // Размер крестика масштабируется вместе с окном (включая Freeform).
        if (parentRect.width() !in 12..rootRect.width() ||
            parentRect.height() !in 12..rootRect.height() ||
            parentRect.width() > rootRect.width() * 0.38f ||
            parentRect.height() > rootRect.height() * 0.38f
        ) return false

        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        for (i in 0 until parent.childCount) {
            parent.getChild(i)?.let { queue.add(it to 1) }
        }

        while (queue.isNotEmpty()) {
            val (child, depth) = queue.removeFirst()
            val className = child.className?.toString().orEmpty()
            if (child.isVisibleToUser && className.contains("Image", ignoreCase = true)) {
                val imageRect = Rect().also(child::getBoundsInScreen)
                if (imageRect.width() in 5..parentRect.width() &&
                    imageRect.height() in 5..parentRect.height() &&
                    imageRect.width() <= rootRect.width() * 0.30f &&
                    imageRect.height() <= rootRect.height() * 0.30f &&
                    parentRect.contains(imageRect.centerX(), imageRect.centerY())
                ) {
                    return true
                }
            }
            if (depth < 3) {
                for (i in 0 until child.childCount) {
                    child.getChild(i)?.let { queue.add(it to depth + 1) }
                }
            }
        }
        return false
    }

    private fun matchesTopRightCloseShape(
        node: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo
    ): Boolean {
        val nodeRect = Rect().also(node::getBoundsInScreen)
        val rootRect = Rect().also(root::getBoundsInScreen)
        if (rootRect.isEmpty || nodeRect.isEmpty) return false

        val nearRight = nodeRect.right >= rootRect.right - (rootRect.width() * 0.28f)
        val nearTop = nodeRect.top <= rootRect.top + (rootRect.height() * 0.28f)
        val inTopRight = nodeRect.left >= rootRect.left + (rootRect.width() * 0.58f)
        val reasonablySmall = nodeRect.width() <= rootRect.width() * 0.42f &&
            nodeRect.height() <= rootRect.height() * 0.42f
        if (!reasonablySmall) return false
        return nearRight && nearTop && inTopRight
    }

    private fun isSmallTopRight(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo): Boolean {
        val nodeRect = Rect().also(node::getBoundsInScreen)
        val rootRect = Rect().also(root::getBoundsInScreen)
        if (rootRect.isEmpty || nodeRect.isEmpty) return false

        val w = nodeRect.width()
        val h = nodeRect.height()
        // Use relative limits: fixed px thresholds fail after Freeform resizing.
        if (w < 10 || h < 10 ||
            w > rootRect.width() * 0.42f || h > rootRect.height() * 0.42f
        ) return false

        val nearRight = nodeRect.right >= rootRect.right - (rootRect.width() * 0.32f)
        val nearTop = nodeRect.top <= rootRect.top + (rootRect.height() * 0.32f)
        return nearRight && nearTop
    }

    private fun isInstallLabel(label: String): Boolean = INSTALL_WORDS.any { word ->
        Regex("(^|\\W)${Regex.escape(word)}(\\W|$)", RegexOption.IGNORE_CASE)
            .containsMatchIn(label)
    }

    /** A fallback hint for close controls whose icon is not exposed as ImageView. */
    private fun looksLikeCloseControl(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo): Boolean {
        val rect = Rect().also(node::getBoundsInScreen)
        val rootRect = Rect().also(root::getBoundsInScreen)
        if (rootRect.isEmpty || rect.isEmpty) return false
        val cls = node.className?.toString().orEmpty().lowercase()
        val id = node.viewIdResourceName.orEmpty().lowercase()
        val imageOrButton = cls.contains("image") || cls.contains("button") ||
            id.contains("close") || id.contains("dismiss") || id.contains("skip")
        return imageOrButton && isSmallTopRight(node, root)
    }

    private fun hasXGlyph(node: AccessibilityNodeInfo): Boolean {
        val candidates = listOf(
            node.text?.toString(),
            node.contentDescription?.toString(),
            node.viewIdResourceName
        )
        return candidates.any { raw ->
            raw?.trim()?.lowercase() in X_GLYPHS
        }
    }

    private fun describe(node: AccessibilityNodeInfo): String =
        listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString(),
            node.viewIdResourceName,
            node.className?.toString()
        ).joinToString(" ").lowercase().replace('_', ' ')

    private fun hasClickableParent(node: AccessibilityNodeInfo): Boolean {
        var parent = node.parent
        repeat(5) {
            if (parent == null) return false
            if (parent.isClickable && parent.isEnabled) return true
            parent = parent.parent
        }
        return false
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable && node.isEnabled &&
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) {
            return true
        }

        var parent = node.parent
        repeat(5) {
            if (parent == null) return false
            if (parent.isClickable && parent.isEnabled &&
                parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) {
                return true
            }
            parent = parent.parent
        }
        return false
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackScreenMonitor)
        blackMonitorScheduled = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 2000L
        private const val BLACK_CONFIRMATION_MS = 5000L
        private const val BLACK_SAMPLE_SIZE = 32
        private const val BLACK_CHANNEL_THRESHOLD = 18
        private const val BLACK_RATIO_THRESHOLD = 0.98f
        private const val KEY_BLACK_SCREEN_DETECTED = "black_screen_detected"
        private const val KEY_BLACK_SCREEN_RATIO = "black_screen_ratio"
        private const val KEY_BLACK_SCREEN_DETECTED_AT = "black_screen_detected_at"
        private const val CHOOSER_DISMISS_COOLDOWN_MS = 1200L
        private const val MAX_DIAGNOSTIC_NODES = 80
        private const val AGGRESSIVE_AFTER_MS = 12_000L
        private const val KEY_ARMED_AT = "armed_at"

        private val INSTALL_WORDS = listOf(
            "install", "установить"
        )

        private val GOOGLE_PLAY_WORDS = listOf(
            "google play", "play store", ">> google play", "googleplay",
            "открыть в google play"
        )

        private val CLOSE_WORDS = listOf(
            "close", "dismiss", "закрыть", "закрыть рекламу",
            "skip", "пропустить", "закрыть окно"
        )

        private val X_GLYPHS = setOf("x", "×", "✕", "✖", "✗", "ｘ")
    }
}

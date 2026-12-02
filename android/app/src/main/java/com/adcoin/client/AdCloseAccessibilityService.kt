package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Path
import android.os.Build
import android.accessibilityservice.GestureDescription
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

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
    private var lastBlackScanAt = 0L
    private var lastScreenshotRequestAt = 0L
    @Volatile
    private var screenshotInFlight = false
    private val screenshotGate = Any()
    // Android 12 dispatches screenshot callbacks on this dedicated thread.
    // Keep it free of pixel analysis so a slow visual-X scan cannot queue up
    // the next takeScreenshot callback while the shared gate is held.
    private val screenshotCallbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "adcoin-screenshot-callback").apply { isDaemon = true }
    }
    private val visualAnalysisExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "adcoin-visual-analysis").apply { isDaemon = true }
    }
    private val blackContentDetector by lazy {
        MaxBlackContentDetector(this, mainHandler, { beginSharedScreenshot("black-content") }, ::endSharedScreenshot) { expectedPackage ->
        val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) return@MaxBlackContentDetector
        val now = SystemClock.elapsedRealtime()
        val lastClick = prefs.getLong(AdAutoCloser.KEY_LAST_CLICK, 0L)
        if (now - lastClick < CLICK_COOLDOWN_MS) return@MaxBlackContentDetector

        val closed = closeMaxTask(expectedPackage)
        prefs.edit()
            .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
            .putBoolean(MaxBlackContentDetector.KEY_DETECTED, true)
            .putLong(MaxBlackContentDetector.KEY_DETECTED_AT, now)
            .putString(AdAutoCloser.KEY_LAST_RESULT, "type=BLACK_MAX_CONTENT package=$expectedPackage taskClosed=$closed")
            .apply()
        Log.w(TAG, "MAX black content confirmed; closing only MAX task (fullscreen or Freeform) package=$expectedPackage success=$closed")
    } }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var blackScanScheduled = false

    // Accessibility events are not guaranteed to arrive while a fullscreen
    // MAX creative is displaying a static/black frame. Poll the visible MAX
    // window independently so the 3-second confirmation uses real samples.
    private val blackScanRunnable = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
            if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
                blackScanScheduled = false
                blackContentDetector.reset("ad_watch_stopped")
                return
            }

            val expectedPackage = prefs.getString(AdAutoCloser.KEY_AD_PACKAGE, null)
            if (!expectedPackage.isNullOrBlank()) {
                val scanRoots = ArrayList<AccessibilityNodeInfo>()
                rootInActiveWindow?.let { root ->
                    if (root.packageName?.toString() == expectedPackage) scanRoots.add(root)
                }
                runCatching {
                    windows.forEach { window ->
                        val candidate = window.root
                        if (candidate != null && candidate.packageName?.toString() == expectedPackage) {
                            scanRoots.add(candidate)
                        }
                    }
                }.onFailure { Log.w(TAG, "cannot enumerate MAX windows for black scan", it) }
                blackContentDetector.scan(scanRoots, expectedPackage)
            }

            mainHandler.postDelayed(this, BLACK_SCAN_INTERVAL_MS)
        }
    }

    private fun ensureBlackScanScheduled() {
        if (blackScanScheduled) return
        blackScanScheduled = true
        mainHandler.post(blackScanRunnable)
        Log.d(TAG, "BLACK_SCAN_POLLING_STARTED intervalMs=$BLACK_SCAN_INTERVAL_MS")
    }

    // Serialize both screenshot paths; Android rate-limits takeScreenshot().
    private fun beginSharedScreenshot(source: String): Boolean = synchronized(screenshotGate) {
        val now = SystemClock.elapsedRealtime()
        if (screenshotInFlight) {
            Log.d(TAG, "SCREENSHOT_SKIP source=$source reason=in_flight")
            return@synchronized false
        }
        val minInterval = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            ANDROID_12_SCREENSHOT_INTERVAL_MS
        } else {
            SCREENSHOT_MIN_INTERVAL_MS
        }
        val elapsed = now - lastScreenshotRequestAt
        if (elapsed < minInterval) {
            Log.d(TAG, "SCREENSHOT_SKIP source=${source} reason=rate_limited elapsedMs=${elapsed} minIntervalMs=${minInterval} sdk=${Build.VERSION.SDK_INT}")
            return@synchronized false
        }
        screenshotInFlight = true
        lastScreenshotRequestAt = now
        Log.d(TAG, "SCREENSHOT_REQUEST source=$source")
        true
    }

    private fun endSharedScreenshot() {
        synchronized(screenshotGate) {
            if (screenshotInFlight) {
                screenshotInFlight = false
                Log.d(TAG, "SCREENSHOT_RELEASE")
            } else {
                Log.w(TAG, "SCREENSHOT_RELEASE ignored: gate was already free")
            }
        }
    }

    override fun onDestroy() {
        screenshotCallbackExecutor.shutdownNow()
        visualAnalysisExecutor.shutdownNow()
        super.onDestroy()
    }

    /**
     * AccessibilityManager.appTasks only exposes tasks owned by this app,
     * while MAX's fullscreen Activity is hosted in the target application.
     * Use the Magisk-granted root shell and remove only the MAX task.
     */
    private fun closeMaxTask(expectedPackage: String): Boolean {
        if (!expectedPackage.matches(Regex("[A-Za-z0-9_.]+"))) {
            Log.w(TAG, "Refusing MAX task close: invalid package name")
            return false
        }

        // Android 12 on this device does not implement "am task remove".
        // Resolve MAX's own RootTask ID from am stack list and remove only that stack.
        val command = """
            echo MAX_CLOSE_DIAG_BEGIN
            id
            EXPECTED_PACKAGE='${expectedPackage}'
            STACK_OUTPUT=${'$'}(am stack list 2>&1)
            STACK_STATUS=${'$'}?
            if [ "${'$'}{STACK_STATUS}" -ne 0 ]; then
                echo "AM_STACK_LIST_FAILED exit=${'$'}{STACK_STATUS}"
                printf '%s\n' "${'$'}{STACK_OUTPUT}"
                exit 20
            fi

            STACK_ID=${'$'}(printf '%s\n' "${'$'}{STACK_OUTPUT}" | awk -v pkg="${'$'}{EXPECTED_PACKAGE}" '
                /^RootTask id=/ {
                    stackId = $2
                    sub(/^id=/, "", stackId)
                }
                /^[[:space:]]*taskId=/ && index($0, pkg) && index($0, "AppLovinFullscreen") {
                    print stackId
                    exit
                }
            ')

            if [ -z "${'$'}{STACK_ID}" ]; then
                echo "MAX_STACK_NOT_FOUND package=${'$'}{EXPECTED_PACKAGE}"
                printf '%s\n' "${'$'}{STACK_OUTPUT}" | grep -F -e "${'$'}{EXPECTED_PACKAGE}" -e "AppLovinFullscreen" || true
                exit 3
            fi

            echo "MAX_STACK_MATCHED stackId=${'$'}{STACK_ID} package=${'$'}{EXPECTED_PACKAGE}"
            am stack remove "${'$'}{STACK_ID}"
            REMOVE_STATUS=${'$'}?
            echo "MAX_STACK_REMOVE_EXIT=${'$'}{REMOVE_STATUS} stackId=${'$'}{STACK_ID}"
            exit "${'$'}{REMOVE_STATUS}"
        """.trimIndent()
        return runCatching {
            val process = RootShell.start(command)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX stack removal exit=$exitCode taskOutput=$output package=$expectedPackage")
            exitCode == 0
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX RootTask package=$expectedPackage", it)
        }.getOrDefault(false)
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
            mainHandler.removeCallbacks(blackScanRunnable)
            blackScanScheduled = false
            blackContentDetector.reset("ad_watch_stopped")
            return
        }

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

        // Keep black-content sampling alive even when the ad emits no
        // AccessibilityEvents (common for a static fullscreen SurfaceView).
        ensureBlackScanScheduled()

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
        if (now - lastVisualScanAt >= VISUAL_SCAN_INTERVAL_MS) {
            lastVisualScanAt = now
            scanForGraphicCloseX(roots)
        }

        Log.v(TAG, "armed; no Accessibility target; visual X scan requested")
    }

    /**
     * Supplemental path for MAX creatives that draw the close X into a WebView
     * or Surface and expose no useful Accessibility node. The scan is relative
     * to each MAX window's screen bounds, so the window may be anywhere.
     */
    private fun scanForGraphicCloseX(roots: List<AccessibilityNodeInfo>) {
        if (roots.isEmpty()) {
            Log.d(TAG, "SCREENSHOT_SKIP source=visual-x reason=no_accessibility_roots")
            return
        }
        // Snapshot bounds on the service thread; AccessibilityNodeInfo must not
        // be traversed from the screenshot worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        if (windowRects.isEmpty()) {
            Log.d(TAG, "SCREENSHOT_SKIP source=visual-x reason=empty_window_bounds")
            return
        }
        if (!beginSharedScreenshot("visual-x")) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command ->
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                        screenshotCallbackExecutor.execute(command)
                    } else {
                        mainHandler.post(command)
                    }
                },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        var screenshotReleased = false
                        fun releaseScreenshot() {
                            if (screenshotReleased) return
                            screenshotReleased = true
                            try {
                                buffer.close()
                            } finally {
                                endSharedScreenshot()
                            }
                        }

                        var hardwareBitmap: Bitmap? = null
                        try {
                            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                            if (hardwareBitmap == null) {
                                Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                return
                            }
                            val copiedBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            if (copiedBitmap == null) {
                                Log.w(TAG, "visual X screenshot could not create software bitmap")
                                return
                            }

                            // The callback thread only copies the frame and releases
                            // the screenshot gate. All pixel analysis runs elsewhere.
                            releaseScreenshot()
                            Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=" + copiedBitmap.width + "x" + copiedBitmap.height + " windows=" + windowRects.size)

                            try {
                                visualAnalysisExecutor.execute {
                                    try {
                                        var scannedWindows = 0
                                        for (windowRect in windowRects) {
                                            scannedWindows++
                                            val center = findGraphicX(copiedBitmap, windowRect)
                                            if (center == null) {
                                                Log.d(TAG, "VISUAL_X_NOT_FOUND window=$windowRect bitmap=" + copiedBitmap.width + "x" + copiedBitmap.height)
                                                continue
                                            }
                                            Log.i(TAG, "VISUAL_X_FOUND center=$center window=$windowRect")
                                            mainHandler.post {
                                                dispatchTap(center.first.toFloat(), center.second.toFloat())
                                            }
                                            break
                                        }
                                        Log.d(TAG, "VISUAL_X_SCAN_COMPLETE scannedWindows=$scannedWindows")
                                    } catch (error: Throwable) {
                                        Log.e(TAG, "VISUAL_X_ANALYSIS_FAILED", error)
                                    } finally {
                                        copiedBitmap.recycle()
                                    }
                                }
                            } catch (error: Throwable) {
                                copiedBitmap.recycle()
                                throw error
                            }
                        } catch (error: Throwable) {
                            Log.e(TAG, "VISUAL_X_CALLBACK_FAILED", error)
                        } finally {
                            hardwareBitmap?.recycle()
                            // Covers every early return and exception before the
                            // normal release point above.
                            releaseScreenshot()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        endSharedScreenshot()
                        Log.w(TAG, "SCREENSHOT_FAILED source=visual-x code=$errorCode")
                    }
                }
            )
        }.onFailure {
            endSharedScreenshot()
            Log.w(TAG, "SCREENSHOT_START_FAILED source=visual-x", it)
        }
    }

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

        // Search only the upper-right portion of this window, not the display.
        val startX = left + (width * 0.55f).toInt()
        val endX = right - maxRadius - 2
        val startY = top + maxRadius + 2
        val endY = top + (height * 0.40f).toInt()
        if (endX <= startX || endY <= startY) return null

        var bestPoint: Pair<Int, Int>? = null
        var bestScore = 0
        for (radius in minRadius..maxRadius step 2) {
            var cy = startY
            while (cy <= endY) {
                var cx = startX
                while (cx <= endX) {
                    val score = scoreBrightX(bitmap, cx, cy, radius)
                    if (score > bestScore) {
                        bestScore = score
                        bestPoint = cx to cy
                    }
                    cx += 3
                }
                cy += 3
            }
        }

        if (bestPoint != null) {
            Log.d(TAG, "VISUAL_X_BEST candidate=$bestPoint score=$bestScore window=$window")
        }
        return bestPoint
    }

    /** Returns zero for a poor match; higher scores indicate two clear strokes. */
    private fun scoreBrightX(bitmap: Bitmap, cx: Int, cy: Int, radius: Int): Int {
        var diagA = 0
        var diagB = 0
        var brightnessA = 0
        var brightnessB = 0
        val samples = 9
        for (i in 0 until samples) {
            val t = (i - (samples - 1) / 2f) / ((samples - 1) / 2f) * 0.78f
            val x = cx + (t * radius).toInt()
            val yDown = cy + (t * radius).toInt()
            val yUp = cy - (t * radius).toInt()
            val pixelA = brightestNearby(bitmap, x, yDown)
            val pixelB = brightestNearby(bitmap, x, yUp)
            if (isBright(pixelA)) {
                diagA++
                brightnessA += Color.red(pixelA) + Color.green(pixelA) + Color.blue(pixelA)
            }
            if (isBright(pixelB)) {
                diagB++
                brightnessB += Color.red(pixelB) + Color.green(pixelB) + Color.blue(pixelB)
            }
        }

        // Both diagonals must be present. A single bright line is not a close X.
        if (diagA < 6 || diagB < 6) return 0

        // A thin X has darker space beside its strokes; reject bright blobs/icons.
        val offset = (radius * 0.68f).toInt().coerceAtLeast(3)
        val darkPoints = listOf(
            bitmap.getPixel(cx - offset, cy),
            bitmap.getPixel(cx + offset, cy),
            bitmap.getPixel(cx, cy - offset),
            bitmap.getPixel(cx, cy + offset)
        ).count { !isBright(it) }
        if (darkPoints < 3) return 0

        // Prefer continuous, brighter diagonals and a clean X-shaped center.
        return (diagA + diagB) * 10 + darkPoints * 4 +
            (brightnessA + brightnessB) / (samples * 6)
    }

    /** Tolerates anti-aliased edges and small coordinate offsets in the screenshot. */
    private fun brightestNearby(bitmap: Bitmap, x: Int, y: Int): Int {
        var best = bitmap.getPixel(x, y)
        var bestBrightness = Color.red(best) + Color.green(best) + Color.blue(best)
        for (dy in -1..1) {
            for (dx in -1..1) {
                val sx = x + dx
                val sy = y + dy
                if (sx !in 0 until bitmap.width || sy !in 0 until bitmap.height) continue
                val pixel = bitmap.getPixel(sx, sy)
                val brightness = Color.red(pixel) + Color.green(pixel) + Color.blue(pixel)
                if (brightness > bestBrightness) {
                    best = pixel
                    bestBrightness = brightness
                }
            }
        }
        return best
    }

    private fun isBright(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // White close glyphs can be anti-aliased or slightly tinted by the ad overlay.
        return r > 145 && g > 145 && b > 145 && minOf(r, g, b) > 135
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
                "TREE_NODE depth=$depth package=${node.packageName} text=${node.text} desc=${node.contentDescription} " +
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

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 2000L
        // Android 12+ uses the native Accessibility screenshot API.
        // The old 10s throttle let black-content scans starve visual-X scans.
        private const val ANDROID_12_SCREENSHOT_INTERVAL_MS = 1200L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 10_000L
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

package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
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
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import rikka.shizuku.Shizuku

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
    private var screenshotInFlight = false
    private val blackContentDetector by lazy {
        MaxBlackContentDetector(this, mainHandler, { beginSharedScreenshot("black-content") }, ::endSharedScreenshot) { expectedPackage ->
        val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) return@MaxBlackContentDetector
        val now = SystemClock.elapsedRealtime()
        val lastClick = prefs.getLong(AdAutoCloser.KEY_LAST_CLICK, 0L)
        if (now - lastClick < CLICK_COOLDOWN_MS) return@MaxBlackContentDetector

        val closed = closeMaxFreeformTask(expectedPackage)
        prefs.edit()
            .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
            .putBoolean(MaxBlackContentDetector.KEY_DETECTED, true)
            .putLong(MaxBlackContentDetector.KEY_DETECTED_AT, now)
            .putString(AdAutoCloser.KEY_LAST_RESULT, "type=BLACK_MAX_CONTENT package=$expectedPackage taskClosed=$closed")
            .apply()
        Log.w(TAG, "MAX black content confirmed; closing only MAX Freeform task package=$expectedPackage success=$closed")
    } }
    private val mainHandler = Handler(Looper.getMainLooper())

    // Serialize both screenshot paths; Android rate-limits takeScreenshot().
    private fun beginSharedScreenshot(source: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (screenshotInFlight) {
            Log.d(TAG, "SCREENSHOT_SKIP source=$source reason=in_flight")
            return false
        }
        val elapsed = now - lastScreenshotRequestAt
        if (elapsed < SCREENSHOT_MIN_INTERVAL_MS) {
            Log.d(TAG, "SCREENSHOT_SKIP source=$source reason=rate_limited elapsedMs=$elapsed minIntervalMs=$SCREENSHOT_MIN_INTERVAL_MS")
            return false
        }
        screenshotInFlight = true
        lastScreenshotRequestAt = now
        Log.d(TAG, "SCREENSHOT_REQUEST source=$source")
        return true
    }

    private fun endSharedScreenshot() {
        screenshotInFlight = false
    }

    /**
     * AccessibilityManager.appTasks only exposes tasks owned by this app,
     * while MAX's fullscreen Activity is hosted in the target application.
     * Use the already-authorized Shizuku shell and remove only the MAX task.
     */
    private fun closeMaxFreeformTask(expectedPackage: String): Boolean {
        if (!expectedPackage.matches(Regex("[A-Za-z0-9_.]+"))) {
            Log.w(TAG, "Refusing MAX task close: invalid package name")
            return false
        }
        if (!Shizuku.pingBinder()) {
            Log.w(TAG, "Cannot close MAX task: Shizuku binder unavailable")
            return false
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Cannot close MAX task: Shizuku permission missing")
            return false
        }

        // Merge stderr into stdout so shell, dumpsys and am errors are visible in logcat.
        // Match the ActivityRecord line while retaining the task ID from its Task{... #ID} header.
        val command = """
            exec 2>&1
            echo MAX_CLOSE_DIAG_BEGIN
            id
            EXPECTED_PACKAGE='${expectedPackage}'
            DUMP_OUTPUT=${'$'}(dumpsys activity activities 2>&1)
            DUMP_STATUS=${'$'}?
            if [ "${'$'}{DUMP_STATUS}" -ne 0 ]; then
                echo "DUMPSYS_FAILED exit=${'$'}{DUMP_STATUS}"
                echo "${'$'}{DUMP_OUTPUT}"
                exit 20
            fi
            TASK_ID=${'$'}(printf '%s\n' "${'$'}{DUMP_OUTPUT}" | awk -v pkg="${'$'}{EXPECTED_PACKAGE}" '
                /Task[{]/ {
                    taskId = ""
                    if (match(${'$'}0, /#[0-9]+/)) {
                        taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                    }
                }
                taskId != "" && index(${'$'}0, pkg) && /AppLovinFullscreen(Activity|ImmersiveActivity)/ {
                    print taskId
                    exit
                }
            ')
            if [ -z "${'$'}{TASK_ID}" ]; then
                echo "MAX_TASK_NOT_FOUND package=${'$'}{EXPECTED_PACKAGE}"
                printf '%s\n' "${'$'}{DUMP_OUTPUT}" | grep -E -C 3 "Task\\{| ${'$'}{EXPECTED_PACKAGE}|AppLovinFullscreen" | head -n 100
                exit 3
            fi
            echo "MAX_TASK_MATCHED taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
            am stack remove "${'$'}{TASK_ID}"
            AM_STATUS=${'$'}?
            echo "MAX_TASK_REMOVE_EXIT=${'$'}{AM_STATUS} taskId=${'$'}{TASK_ID}"
            exit "${'$'}{AM_STATUS}"
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage")
            exitCode == 0
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage", it)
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

        // Check the actual MAX window independently from close-button detection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS
        ) {
            lastBlackScanAt = now
            blackContentDetector.scan(roots, expectedPackage)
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
        if (!beginSharedScreenshot("visual-x")) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    Log.w(TAG, "visual X screenshot could not create software bitmap")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=" + bitmap.width + "x" + bitmap.height + " roots=" + roots.size)
                                var scannedWindows = 0
                                for (root in roots) {
                                    val windowRect = Rect().also(root::getBoundsInScreen)
                                    scannedWindows++
                                    val center = findGraphicX(bitmap, windowRect)
                                    if (center == null) {
                                        Log.d(TAG, "VISUAL_X_NOT_FOUND window=$windowRect bitmap=" + bitmap.width + "x" + bitmap.height)
                                        continue
                                    }
                                    Log.i(TAG, "VISUAL_X_FOUND center=$center window=$windowRect")
                                    dispatchTap(center.first.toFloat(), center.second.toFloat())
                                    return
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endSharedScreenshot()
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
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1200L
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
}{TASK_ID}"
            AM_STATUS=${'$'}?
            echo "MAX_TASK_REMOVE_EXIT=${'$'}{AM_STATUS} taskId=${'$'}{TASK_ID}"
            exit "${'$'}{AM_STATUS}"
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage")
            exitCode == 0
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage", it)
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

        // Check the actual MAX window independently from close-button detection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS
        ) {
            lastBlackScanAt = now
            blackContentDetector.scan(roots, expectedPackage)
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
        if (!beginSharedScreenshot("visual-x")) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    Log.w(TAG, "visual X screenshot could not create software bitmap")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=" + bitmap.width + "x" + bitmap.height + " roots=" + roots.size)
                                var scannedWindows = 0
                                for (root in roots) {
                                    val windowRect = Rect().also(root::getBoundsInScreen)
                                    scannedWindows++
                                    val center = findGraphicX(bitmap, windowRect)
                                    if (center == null) {
                                        Log.d(TAG, "VISUAL_X_NOT_FOUND window=$windowRect bitmap=" + bitmap.width + "x" + bitmap.height)
                                        continue
                                    }
                                    Log.i(TAG, "VISUAL_X_FOUND center=$center window=$windowRect")
                                    dispatchTap(center.first.toFloat(), center.second.toFloat())
                                    return
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endSharedScreenshot()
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
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1200L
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
}{TASK_ID}"
            AM_STATUS=${'$'}?
            echo "MAX_TASK_REMOVE_EXIT=${'$'}{AM_STATUS} taskId=${'$'}{TASK_ID}"
            exit "${'$'}{AM_STATUS}"
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage")
            exitCode == 0
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage", it)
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

        // Check the actual MAX window independently from close-button detection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS
        ) {
            lastBlackScanAt = now
            blackContentDetector.scan(roots, expectedPackage)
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
        if (!beginSharedScreenshot("visual-x")) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    Log.w(TAG, "visual X screenshot could not create software bitmap")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=" + bitmap.width + "x" + bitmap.height + " roots=" + roots.size)
                                var scannedWindows = 0
                                for (root in roots) {
                                    val windowRect = Rect().also(root::getBoundsInScreen)
                                    scannedWindows++
                                    val center = findGraphicX(bitmap, windowRect)
                                    if (center == null) {
                                        Log.d(TAG, "VISUAL_X_NOT_FOUND window=$windowRect bitmap=" + bitmap.width + "x" + bitmap.height)
                                        continue
                                    }
                                    Log.i(TAG, "VISUAL_X_FOUND center=$center window=$windowRect")
                                    dispatchTap(center.first.toFloat(), center.second.toFloat())
                                    return
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endSharedScreenshot()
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
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1200L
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
}{TASK_ID}"
            AM_STATUS=${'$'}?
            echo "MAX_TASK_REMOVE_EXIT=${'$'}{AM_STATUS} taskId=${'$'}{TASK_ID}"
            exit "${'$'}{AM_STATUS}"
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage")
            exitCode == 0
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage", it)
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

        // Check the actual MAX window independently from close-button detection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS
        ) {
            lastBlackScanAt = now
            blackContentDetector.scan(roots, expectedPackage)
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
        if (!beginSharedScreenshot("visual-x")) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    Log.w(TAG, "visual X screenshot could not create software bitmap")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=" + bitmap.width + "x" + bitmap.height + " roots=" + roots.size)
                                var scannedWindows = 0
                                for (root in roots) {
                                    val windowRect = Rect().also(root::getBoundsInScreen)
                                    scannedWindows++
                                    val center = findGraphicX(bitmap, windowRect)
                                    if (center == null) {
                                        Log.d(TAG, "VISUAL_X_NOT_FOUND window=$windowRect bitmap=" + bitmap.width + "x" + bitmap.height)
                                        continue
                                    }
                                    Log.i(TAG, "VISUAL_X_FOUND center=$center window=$windowRect")
                                    dispatchTap(center.first.toFloat(), center.second.toFloat())
                                    return
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endSharedScreenshot()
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
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1200L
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
}{TASK_ID}"
            AM_STATUS=${'$'}?
            echo "MAX_TASK_REMOVE_EXIT=${'$'}{AM_STATUS} taskId=${'$'}{TASK_ID}"
            exit "${'$'}{AM_STATUS}"
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage")
            exitCode == 0
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage", it)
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

        // Check the actual MAX window independently from close-button detection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS
        ) {
            lastBlackScanAt = now
            blackContentDetector.scan(roots, expectedPackage)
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
        if (!beginSharedScreenshot("visual-x")) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    Log.w(TAG, "visual X screenshot could not create software bitmap")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=" + bitmap.width + "x" + bitmap.height + " roots=" + roots.size)
                                var scannedWindows = 0
                                for (root in roots) {
                                    val windowRect = Rect().also(root::getBoundsInScreen)
                                    scannedWindows++
                                    val center = findGraphicX(bitmap, windowRect)
                                    if (center == null) {
                                        Log.d(TAG, "VISUAL_X_NOT_FOUND window=$windowRect bitmap=" + bitmap.width + "x" + bitmap.height)
                                        continue
                                    }
                                    Log.i(TAG, "VISUAL_X_FOUND center=$center window=$windowRect")
                                    dispatchTap(center.first.toFloat(), center.second.toFloat())
                                    return
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endSharedScreenshot()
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
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1200L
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
}{TASK_ID}"
            AM_STATUS=${'$'}?
            echo "MAX_TASK_REMOVE_EXIT=${'$'}{AM_STATUS} taskId=${'$'}{TASK_ID}"
            exit "${'$'}{AM_STATUS}"
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage")
            exitCode == 0
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage", it)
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

        // Check the actual MAX window independently from close-button detection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS
        ) {
            lastBlackScanAt = now
            blackContentDetector.scan(roots, expectedPackage)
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
        if (!beginSharedScreenshot("visual-x")) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    Log.w(TAG, "visual X screenshot could not create software bitmap")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=" + bitmap.width + "x" + bitmap.height + " roots=" + roots.size)
                                var scannedWindows = 0
                                for (root in roots) {
                                    val windowRect = Rect().also(root::getBoundsInScreen)
                                    scannedWindows++
                                    val center = findGraphicX(bitmap, windowRect)
                                    if (center == null) {
                                        Log.d(TAG, "VISUAL_X_NOT_FOUND window=$windowRect bitmap=" + bitmap.width + "x" + bitmap.height)
                                        continue
                                    }
                                    Log.i(TAG, "VISUAL_X_FOUND center=$center window=$windowRect")
                                    dispatchTap(center.first.toFloat(), center.second.toFloat())
                                    return
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endSharedScreenshot()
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
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1200L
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
}{TASK_ID}"
            AM_STATUS=${'$'}?
            echo "MAX_TASK_REMOVE_EXIT=${'$'}{AM_STATUS} taskId=${'$'}{TASK_ID}"
            exit "${'$'}{AM_STATUS}"
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage")
            exitCode == 0
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage", it)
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

        // Check the actual MAX window independently from close-button detection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS
        ) {
            lastBlackScanAt = now
            blackContentDetector.scan(roots, expectedPackage)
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
        if (!beginSharedScreenshot("visual-x")) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    Log.w(TAG, "visual X screenshot could not create software bitmap")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=" + bitmap.width + "x" + bitmap.height + " roots=" + roots.size)
                                var scannedWindows = 0
                                for (root in roots) {
                                    val windowRect = Rect().also(root::getBoundsInScreen)
                                    scannedWindows++
                                    val center = findGraphicX(bitmap, windowRect)
                                    if (center == null) {
                                        Log.d(TAG, "VISUAL_X_NOT_FOUND window=$windowRect bitmap=" + bitmap.width + "x" + bitmap.height)
                                        continue
                                    }
                                    Log.i(TAG, "VISUAL_X_FOUND center=$center window=$windowRect")
                                    dispatchTap(center.first.toFloat(), center.second.toFloat())
                                    return
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endSharedScreenshot()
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
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1200L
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
}{TASK_ID}"
            AM_STATUS=${'$'}?
            echo "MAX_TASK_REMOVE_EXIT=${'$'}{AM_STATUS} taskId=${'$'}{TASK_ID}"
            exit "${'$'}{AM_STATUS}"
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage")
            exitCode == 0
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage", it)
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

        // Check the actual MAX window independently from close-button detection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS
        ) {
            lastBlackScanAt = now
            blackContentDetector.scan(roots, expectedPackage)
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
        if (!beginSharedScreenshot("visual-x")) return
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> mainHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    hardwareBitmap.recycle()
                                    Log.w(TAG, "visual X screenshot could not create software bitmap")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=" + bitmap.width + "x" + bitmap.height + " roots=" + roots.size)
                                var scannedWindows = 0
                                for (root in roots) {
                                    val windowRect = Rect().also(root::getBoundsInScreen)
                                    scannedWindows++
                                    val center = findGraphicX(bitmap, windowRect)
                                    if (center == null) {
                                        Log.d(TAG, "VISUAL_X_NOT_FOUND window=$windowRect bitmap=" + bitmap.width + "x" + bitmap.height)
                                        continue
                                    }
                                    Log.i(TAG, "VISUAL_X_FOUND center=$center window=$windowRect")
                                    dispatchTap(center.first.toFloat(), center.second.toFloat())
                                    return
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endSharedScreenshot()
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
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1200L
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

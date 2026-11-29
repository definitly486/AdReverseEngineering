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
import android.os.SystemClock
import java.util.concurrent.Executor
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.graphics.PixelFormat
import android.widget.TextView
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
    private var lastWindowDiagAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var centerTapRunnable: Runnable? = null
    private var centerTapOverlay: TextView? = null
    private var tapMarkerOverlay: TextView? = null
    private var centerTapWindowManager: WindowManager? = null
    private var nextCenterTapAt = 0L
    private var lastKnownAdBounds = Rect()
    private var lastKnownAdPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
            armedAt = 0L
            stopCenterTapTimer()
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

        // If a separate accessibility window appears over the MAX ad window,
        // tap the center of the ad window (not the center of the popup).
        if (roots.isNotEmpty()) {
            val adWindow = findAdWindowBounds(expectedPackage) ?: Rect().also(roots.first()::getBoundsInScreen)
            if (!adWindow.isEmpty) {
                lastKnownAdBounds = Rect(adWindow)
                lastKnownAdPackage = expectedPackage
                startCenterTapTimer()
            }
            val overlayBounds = findOverlayWindowBounds(expectedPackage, adWindow)
            if (overlayBounds != null && !adWindow.isEmpty) {
                val tapPoint = findUncoveredAdTapPoint(expectedPackage, adWindow)
                if (tapPoint != null) {
                    val (tapX, tapY) = tapPoint
                    Log.i(TAG, "AD_OVERLAY_WINDOW detected bounds=$overlayBounds adWindow=$adWindow safeTap=($tapX,$tapY)")
                    dispatchTap(tapX.toFloat(), tapY.toFloat(), "AD_OVERLAY_SAFE_POINT")
                } else {
                    Log.w(TAG, "AD_OVERLAY_BLOCKS_AD: no uncovered point inside ad window=$adWindow overlay=$overlayBounds")
                }
                return
            }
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
     * Shows a small on-screen countdown and taps the current ad window center
     * every ten seconds while the ad observer remains armed.
     */
    private fun startCenterTapTimer() {
        if (centerTapRunnable != null) return
        nextCenterTapAt = SystemClock.elapsedRealtime() + CENTER_TAP_INTERVAL_MS
        val ticker = object : Runnable {
            override fun run() {
                val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
                if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
                    stopCenterTapTimer()
                    return
                }

                val adPackage = prefs.getString(AdAutoCloser.KEY_AD_PACKAGE, null)
                    ?: lastKnownAdPackage
                val bounds = findAdWindowBounds(adPackage)
                if (bounds != null && !bounds.isEmpty) {
                    lastKnownAdBounds = Rect(bounds)
                    lastKnownAdPackage = adPackage
                    val remaining = (nextCenterTapAt - SystemClock.elapsedRealtime())
                        .coerceAtLeast(0L)
                    val tapPoint = if (remaining == 0L) {
                        findUncoveredAdTapPoint(adPackage, bounds)
                    } else null
                    updateCenterTapOverlay(
                        if (remaining == 0L && tapPoint == null) null else remaining,
                        blocked = remaining == 0L && tapPoint == null
                    )
                    if (remaining == 0L && tapPoint != null) {
                        val (x, y) = tapPoint
                        Log.i(TAG, "PERIODIC_CENTER_TAP bounds=$bounds safePoint=($x,$y)")
                        dispatchTap(x.toFloat(), y.toFloat(), "PERIODIC_CENTER")
                        nextCenterTapAt = SystemClock.elapsedRealtime() + CENTER_TAP_INTERVAL_MS
                    }
                } else {
                    updateCenterTapOverlay(null)
                }
                mainHandler.postDelayed(this, CENTER_TICK_MS)
            }
        }
        centerTapRunnable = ticker
        mainHandler.post(ticker)
    }

    private fun findAdWindowBounds(adPackage: String?): Rect? {
        if (adPackage.isNullOrBlank()) return null
        return runCatching {
            windows.asSequence().mapNotNull { window ->
                val root = window.root ?: return@mapNotNull null
                if (root.packageName?.toString() != adPackage) return@mapNotNull null
                val bounds = Rect()
                window.getBoundsInScreen(bounds)
                if (bounds.isEmpty) null else bounds
            }.maxByOrNull { it.width().toLong() * it.height().toLong() }
        }.onFailure { Log.w(TAG, "cannot refresh ad window bounds", it) }.getOrNull()
    }

    /**
     * Finds the point inside the ad window closest to its center that is not
     * covered by another accessibility window. A gesture cannot be routed
     * through a system chooser, so never report a tap at a covered coordinate.
     */
    private fun findUncoveredAdTapPoint(adPackage: String?, adBounds: Rect): Pair<Int, Int>? {
        if (adPackage.isNullOrBlank() || adBounds.isEmpty) return null

        val blockers = runCatching {
            windows.mapNotNull { window ->
                val rootPackage = window.root?.packageName?.toString()
                if (rootPackage == adPackage || rootPackage == packageName) return@mapNotNull null
                val bounds = Rect()
                window.getBoundsInScreen(bounds)
                if (bounds.isEmpty || !bounds.intersect(adBounds)) null else bounds
            }
        }.onFailure { Log.w(TAG, "cannot inspect blocking windows", it) }.getOrDefault(emptyList())

        val centerX = adBounds.centerX()
        val centerY = adBounds.centerY()
        fun isFree(x: Int, y: Int): Boolean =
            x in adBounds.left + 2..adBounds.right - 2 &&
                y in adBounds.top + 2..adBounds.bottom - 2 &&
                blockers.none { it.contains(x, y) }

        if (isFree(centerX, centerY)) return centerX to centerY

        // Search inward from the center. The nearest available grid point wins.
        val insetX = (adBounds.width() * 0.08f).toInt().coerceAtLeast(8)
        val insetY = (adBounds.height() * 0.08f).toInt().coerceAtLeast(8)
        val left = adBounds.left + insetX
        val right = adBounds.right - insetX
        val top = adBounds.top + insetY
        val bottom = adBounds.bottom - insetY
        if (left >= right || top >= bottom) return null

        var best: Pair<Int, Int>? = null
        var bestDistance = Long.MAX_VALUE
        for (row in 0..12) {
            val y = top + (bottom - top) * row / 12
            for (column in 0..12) {
                val x = left + (right - left) * column / 12
                if (!isFree(x, y)) continue
                val dx = (x - centerX).toLong()
                val dy = (y - centerY).toLong()
                val distance = dx * dx + dy * dy
                if (distance < bestDistance) {
                    bestDistance = distance
                    best = x to y
                }
            }
        }
        Log.i(TAG, "AD_SAFE_TAP_POINT center=($centerX,$centerY) result=$best blockers=${blockers.size}")
        return best
    }

    private fun updateCenterTapOverlay(remainingMs: Long?, blocked: Boolean = false) {
        val label = when {
            blocked -> "Системное окно перекрывает рекламу"
            remainingMs == null -> "Реклама: окно не найдено"
            else -> "Тап по центру через ${((remainingMs + 999L) / 1000L).toInt()} с"
        }
        runOnMain {
            val manager = centerTapWindowManager
                ?: getSystemService(WINDOW_SERVICE) as WindowManager
            centerTapWindowManager = manager
            val view = centerTapOverlay ?: TextView(this).apply {
                textSize = 12f
                setTextColor(Color.WHITE)
                setPadding(12, 8, 12, 8)
                setBackgroundColor(0xCC202124.toInt())
                elevation = 8f
                centerTapOverlay = this
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    x = 12
                    y = 72
                }
                runCatching { manager.addView(this, params) }
                    .onFailure { Log.w(TAG, "cannot show center-tap countdown overlay", it); centerTapOverlay = null }
            }
            view?.text = label
        }
    }

    /** Briefly draws a visible target exactly where the gesture completed. */
    private fun showTapMarker(x: Int, y: Int) {
        runOnMain {
            val manager = centerTapWindowManager
                ?: getSystemService(WINDOW_SERVICE) as WindowManager
            centerTapWindowManager = manager

            val marker = tapMarkerOverlay ?: TextView(this).apply {
                text = "⊙"
                textSize = 42f
                setTextColor(Color.YELLOW)
                setShadowLayer(8f, 0f, 0f, Color.BLACK)
                gravity = Gravity.CENTER
                tapMarkerOverlay = this
            }
            val density = resources.displayMetrics.density
            val size = (48f * density).toInt()
            val params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                this.x = x - size / 2
                this.y = y - size / 2
            }

            runCatching {
                if (marker.parent == null) manager.addView(marker, params)
                else manager.updateViewLayout(marker, params)
            }.onFailure { Log.w(TAG, "cannot display tap marker", it) }

            mainHandler.removeCallbacks(removeTapMarkerRunnable)
            mainHandler.postDelayed(removeTapMarkerRunnable, TAP_MARKER_DURATION_MS)
        }
    }

    private val removeTapMarkerRunnable = Runnable {
        val marker = tapMarkerOverlay
        if (marker != null) {
            runCatching { centerTapWindowManager?.removeView(marker) }
                .onFailure { Log.w(TAG, "cannot remove tap marker", it) }
            tapMarkerOverlay = null
        }
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else mainHandler.post(action)
    }

    private fun stopCenterTapTimer() {
        centerTapRunnable?.let(mainHandler::removeCallbacks)
        centerTapRunnable = null
        mainHandler.removeCallbacks(removeTapMarkerRunnable)
        runOnMain {
            val marker = tapMarkerOverlay
            if (marker != null) {
                runCatching { centerTapWindowManager?.removeView(marker) }
                    .onFailure { Log.w(TAG, "cannot remove tap marker", it) }
            }
            tapMarkerOverlay = null
            val view = centerTapOverlay
            if (view != null) {
                runCatching { centerTapWindowManager?.removeView(view) }
                    .onFailure { Log.w(TAG, "cannot remove center-tap overlay", it) }
            }
            centerTapOverlay = null
            centerTapWindowManager = null
        }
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

    private fun dispatchTap(x: Float, y: Float, reason: String = "VISUAL_X") {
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
                    .putString(AdAutoCloser.KEY_LAST_RESULT, "type=$reason x=$x y=$y dispatched=true")
                    .apply()
                showTapMarker(x.toInt(), y.toInt())
                Log.i(TAG, "$reason tap completed at ($x,$y)")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "$reason tap cancelled at ($x,$y)")
            }
        }, mainHandler)
        Log.i(TAG, "$reason tap dispatch accepted=$accepted at ($x,$y)")
    }

    /**
     * Finds a separate visible accessibility window overlapping the MAX ad.
     * System bars and tiny transient windows are ignored by size thresholds.
     */
    private fun findOverlayWindowBounds(
        adPackage: String?,
        adWindow: Rect
    ): Rect? {
        if (adPackage.isNullOrBlank() || adWindow.isEmpty) return null
        val adArea = adWindow.width().toLong() * adWindow.height().toLong()
        if (adArea <= 0L) return null

        return runCatching {
            windows.asSequence()
                .mapNotNull { window ->
                    val root = window.root
                    val rootPackage = root?.packageName?.toString()
                    val bounds = Rect()
                    // Use the actual window frame, not the accessibility root's
                    // content bounds: dialogs often expose a smaller/empty root.
                    window.getBoundsInScreen(bounds)

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastWindowDiagAt >= 1500L) {
                        Log.i(
                            TAG,
                            "WINDOW_DIAG type=${window.type} active=${window.isActive} " +
                                "focused=${window.isFocused} package=$rootPackage " +
                                "visible=${root?.isVisibleToUser} bounds=$bounds"
                        )
                        lastWindowDiagAt = now
                    }

                    if (rootPackage == adPackage || rootPackage == packageName) {
                        return@mapNotNull null
                    }
                    if (bounds.isEmpty) return@mapNotNull null

                    val intersection = Rect(bounds)
                    if (!intersection.intersect(adWindow)) return@mapNotNull null

                    val overlayArea = intersection.width().toLong() * intersection.height().toLong()
                    val widthRatio = intersection.width().toFloat() / adWindow.width().coerceAtLeast(1)
                    val heightRatio = intersection.height().toFloat() / adWindow.height().coerceAtLeast(1)
                    // Be permissive: system chooser/dialog windows can be relatively small.
                    if (overlayArea < adArea * 0.01 ||
                        overlayArea > adArea * 0.98 ||
                        widthRatio < 0.12f ||
                        heightRatio < 0.06f
                    ) return@mapNotNull null

                    Log.i(
                        TAG,
                        "OVERLAY_CANDIDATE package=$rootPackage type=${window.type} " +
                            "window=$bounds intersection=$intersection ad=$adWindow"
                    )
                    intersection
                }
                .maxByOrNull { it.width().toLong() * it.height().toLong() }
        }.onFailure {
            Log.w(TAG, "cannot inspect overlay windows", it)
        }.getOrNull()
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
        stopCenterTapTimer()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val MAX_DIAGNOSTIC_NODES = 80
        private const val AGGRESSIVE_AFTER_MS = 12_000L
        private const val CENTER_TAP_INTERVAL_MS = 30_000L
        private const val CENTER_TICK_MS = 250L
        private const val TAP_MARKER_DURATION_MS = 900L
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

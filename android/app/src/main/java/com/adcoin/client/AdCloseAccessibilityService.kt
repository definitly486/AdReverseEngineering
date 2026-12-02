package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
    private var lastScreenshotRequestAt = 0L
    private var screenshotInFlight = false
    private var screenshotRequestSequence = 0L
    private var activeScreenshotRequest = 0L
    private var screenshotWatchdog: Runnable? = null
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
    private var blackScanScheduled = false

    /**
     * Keep black-frame detection alive even when MAX emits no accessibility
     * events during video playback. Accessibility events are not a reliable
     * clock: many creatives become visually black without changing the node tree.
     */
    private val blackScanRunnable = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
            if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
                blackScanScheduled = false
                blackContentDetector.reset("ad_watch_stopped")
                return
            }

            var expectedPackage = prefs.getString(AdAutoCloser.KEY_AD_PACKAGE, null)
            val candidates = ArrayList<AccessibilityNodeInfo>()
            runCatching {
                rootInActiveWindow?.let(candidates::add)
                windows.forEach { window -> window.root?.let(candidates::add) }
            }.onFailure { Log.w(TAG, "black scan: cannot enumerate windows", it) }

            if (expectedPackage.isNullOrBlank()) {
                expectedPackage = candidates.asSequence()
                    .mapNotNull { it.packageName?.toString() }
                    .firstOrNull {
                        it != packageName && it != "com.android.systemui" &&
                            it != "com.android.permissioncontroller"
                    }
                if (!expectedPackage.isNullOrBlank()) {
                    prefs.edit().putString(AdAutoCloser.KEY_AD_PACKAGE, expectedPackage).apply()
                    Log.i(TAG, "black scan locked MAX package=$expectedPackage")
                }
            }

            if (!expectedPackage.isNullOrBlank()) {
                val maxRoots = candidates.filter {
                    it.packageName?.toString() == expectedPackage
                }
                if (maxRoots.isNotEmpty()) {
                    blackContentDetector.scan(maxRoots, expectedPackage!!, findMaxWindowId(expectedPackage!!))
                } else {
                    // Accessibility roots can disappear briefly while MAX swaps
                    // Surface/WebView content. Do not erase a black-frame candidate
                    // on a single missing poll; the detector expires it after a grace period.
                    blackContentDetector.onWindowTemporarilyUnavailable()
                    Log.d(TAG, "BLACK_SCAN_WAIT package=$expectedPackage roots=${candidates.size}")
                }
            } else {
                Log.d(TAG, "BLACK_SCAN_WAIT reason=max_package_unknown roots=${candidates.size}")
            }

            mainHandler.postDelayed(this, BLACK_SCAN_INTERVAL_MS)
        }
    }

    private fun ensureBlackScanScheduled() {
        if (blackScanScheduled) return
        blackScanScheduled = true
        mainHandler.post(blackScanRunnable)
    }

    /** Resolve the actual MAX accessibility window ID for API 34 window screenshots. */
    private fun findMaxWindowId(expectedPackage: String): Int? {
        return runCatching {
            // Accessibility windows are exposed in z-order (frontmost first).
            // The largest MAX root can be a background control window; use the
            // first visible MAX window so screenshots target the actual ad surface.
            windows.firstNotNullOfOrNull { window ->
                val root = window.root ?: return@firstNotNullOfOrNull null
                if (root.packageName?.toString() != expectedPackage) return@firstNotNullOfOrNull null
                val bounds = Rect().also(root::getBoundsInScreen)
                if (bounds.isEmpty) null else window.id
            }
        }.onFailure { Log.w(TAG, "cannot resolve MAX accessibility window ID", it) }
            .getOrNull()
    }


    // Serialize both screenshot paths; Android rate-limits takeScreenshot().
    private fun beginSharedScreenshot(source: String): Long? {
        val now = SystemClock.elapsedRealtime()
        if (screenshotInFlight) {
            Log.d(TAG, "SCREENSHOT_SKIP source=$source reason=in_flight request=$activeScreenshotRequest")
            return null
        }
        val elapsed = now - lastScreenshotRequestAt
        if (elapsed < SCREENSHOT_MIN_INTERVAL_MS) {
            Log.d(TAG, "SCREENSHOT_SKIP source=$source reason=rate_limited elapsedMs=$elapsed minIntervalMs=$SCREENSHOT_MIN_INTERVAL_MS")
            return null
        }
        val requestId = ++screenshotRequestSequence
        screenshotInFlight = true
        activeScreenshotRequest = requestId
        lastScreenshotRequestAt = now
        val watchdog = Runnable {
            if (screenshotInFlight && activeScreenshotRequest == requestId) {
                screenshotInFlight = false
                activeScreenshotRequest = 0L
                screenshotWatchdog = null
                Log.w(TAG, "SCREENSHOT_WATCHDOG_TIMEOUT source=$source request=$requestId timeoutMs=$SCREENSHOT_CALLBACK_TIMEOUT_MS; unlocking detector")
                blackContentDetector.reset("screenshot_callback_timeout")
            }
        }
        screenshotWatchdog = watchdog
        mainHandler.postDelayed(watchdog, SCREENSHOT_CALLBACK_TIMEOUT_MS)
        Log.d(TAG, "SCREENSHOT_REQUEST source=$source request=$requestId")
        return requestId
    }

    private fun endSharedScreenshot(requestId: Long) {
        if (!screenshotInFlight || activeScreenshotRequest != requestId) {
            Log.d(TAG, "SCREENSHOT_LATE_CALLBACK_IGNORED request=$requestId active=$activeScreenshotRequest")
            return
        }
        screenshotWatchdog?.let(mainHandler::removeCallbacks)
        screenshotWatchdog = null
        screenshotInFlight = false
        activeScreenshotRequest = 0L
        Log.d(TAG, "SCREENSHOT_RELEASE request=$requestId")
    }

    private fun resetSharedScreenshotState(reason: String) {
        screenshotWatchdog?.let(mainHandler::removeCallbacks)
        screenshotWatchdog = null
        screenshotInFlight = false
        activeScreenshotRequest = 0L
        Log.w(TAG, "SCREENSHOT_STATE_RESET reason=$reason")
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
        // Match the ActivityRecord line while retaining the task ID from its Task{... #ID} or TaskRecord{... #ID} header.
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
                /Task(Record)?[{]/ {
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
        resetSharedScreenshotState("service_connected")
        blackContentDetector.reset("service_connected")
        val active = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
            .getBoolean(AdAutoCloser.KEY_ACTIVE, false)
        if (active) {
            blackScanScheduled = false
            mainHandler.removeCallbacks(blackScanRunnable)
            ensureBlackScanScheduled()
        }
        Log.i(TAG, "accessibility service connected; adWatchActive=$active")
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

        // Start polling immediately, before any click cooldown or package lookup
        // can return from this accessibility event.
        ensureBlackScanScheduled()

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

        // Schedule an independent poll: MAX may stop emitting accessibility events
        // while a video is playing or when its surface turns black.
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Keep Android 11+ on the native Accessibility screenshot API.
                scanForGraphicCloseX(roots)
            } else {
                // Android 10 has no AccessibilityService.takeScreenshot().
                scanForGraphicCloseXAndroid10(roots)
            }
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
        val screenshotRequestId = beginSharedScreenshot("visual-x") ?: return
        // Resolve root, window ID and bounds from the SAME AccessibilityWindowInfo.
        // Mixing rootInActiveWindow with a separately selected window ID can make
        // us scan the wrong MAX Freeform window when two ad windows are open.
        val expectedPackage = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
            .getString(AdAutoCloser.KEY_AD_PACKAGE, null)
        val matchingWindow = runCatching {
            windows.firstNotNullOfOrNull { window ->
                val root = window.root ?: return@firstNotNullOfOrNull null
                if (expectedPackage != null && root.packageName?.toString() != expectedPackage) {
                    return@firstNotNullOfOrNull null
                }
                val bounds = Rect().also(root::getBoundsInScreen)
                if (bounds.isEmpty) null else Triple(root, window.id, bounds)
            }
        }.getOrNull()
        val fallbackRoot = roots.firstOrNull { root ->
            (expectedPackage == null || root.packageName?.toString() == expectedPackage) &&
                !Rect().also(root::getBoundsInScreen).isEmpty
        }
        val targetRoot = matchingWindow?.first ?: fallbackRoot
            ?: run { endSharedScreenshot(screenshotRequestId); return }
        val targetPackage = targetRoot.packageName?.toString()
        val targetWindowId = matchingWindow?.second
        val targetWindowRect = matchingWindow?.third ?: Rect().also(targetRoot::getBoundsInScreen)
        runCatching {
            val screenshotExecutor = Executor { command -> mainHandler.post(command) }
            val screenshotCallback = object : TakeScreenshotCallback {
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
                                val croppedToWindow = Build.VERSION.SDK_INT >= 34 && targetWindowId != null
                                val searchRect = if (croppedToWindow) {
                                    Rect(0, 0, bitmap.width, bitmap.height)
                                } else {
                                    Rect(
                                        targetWindowRect.left.coerceAtLeast(0),
                                        targetWindowRect.top.coerceAtLeast(0),
                                        targetWindowRect.right.coerceAtMost(bitmap.width),
                                        targetWindowRect.bottom.coerceAtMost(bitmap.height)
                                    )
                                }
                                val center = findGraphicX(bitmap, searchRect)
                                if (center == null) {
                                    Log.d(TAG, "VISUAL_X_NOT_FOUND window=$searchRect bitmap=" + bitmap.width + "x" + bitmap.height + " windowScoped=$croppedToWindow")
                                } else {
                                    val screenX = center.first + if (croppedToWindow) targetWindowRect.left else 0
                                    val screenY = center.second + if (croppedToWindow) targetWindowRect.top else 0
                                    Log.i(TAG, "VISUAL_X_FOUND center=$center screen=(" + screenX + "," + screenY + ") window=$targetWindowRect windowScoped=$croppedToWindow")
                                    dispatchTap(screenX.toFloat(), screenY.toFloat())
                                }
                            } finally {
                                bitmap.recycle()
                                hardwareBitmap.recycle()
                            }
                        } finally {
                            buffer.close()
                            endSharedScreenshot(screenshotRequestId)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        endSharedScreenshot(screenshotRequestId)
                        Log.w(TAG, "SCREENSHOT_FAILED source=visual-x code=$errorCode")
                    }
                }
            if (Build.VERSION.SDK_INT >= 34 && targetWindowId != null) {
                takeScreenshotOfWindow(targetWindowId, screenshotExecutor, screenshotCallback)
            } else {
                takeScreenshot(android.view.Display.DEFAULT_DISPLAY, screenshotExecutor, screenshotCallback)
            }
        }.onFailure {
            endSharedScreenshot(screenshotRequestId)
            Log.w(TAG, "SCREENSHOT_START_FAILED source=visual-x", it)
        }
    }

    /**
     * Android 10 fallback for visual close-X detection.
     *
     * API 29 does not provide AccessibilityService.takeScreenshot(), so use
     * the Shizuku authorization already required by this app to run screencap.
     * The same image matcher and coordinate tap path are shared with Android 11+.
     */
    private fun scanForGraphicCloseXAndroid10(roots: List<AccessibilityNodeInfo>) {
        if (roots.isEmpty()) {
            Log.d(TAG, "SCREENSHOT_SKIP source=visual-x-android10 reason=no_accessibility_roots")
            return
        }
        if (!Shizuku.pingBinder() ||
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "SCREENSHOT_SKIP source=visual-x-android10 reason=shizuku_permission_missing")
            return
        }
        val screenshotRequestId = beginSharedScreenshot("visual-x-android10") ?: return

        // Copy window bounds before leaving the service callback thread.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        Thread({
            var bitmap: Bitmap? = null
            try {
                val process = Shizuku.newProcess(arrayOf("sh", "-c", "screencap -p"), null, null)
                val png = process.inputStream.use { it.readBytes() }
                val exitCode = process.waitFor()
                if (exitCode != 0 || png.isEmpty()) {
                    Log.w(TAG, "SCREENSHOT_FAILED source=visual-x-android10 exit=$exitCode bytes=${png.size}")
                    return@Thread
                }

                bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
                val captured = bitmap
                if (captured == null) {
                    Log.w(TAG, "SCREENSHOT_FAILED source=visual-x-android10 reason=decode_failed bytes=${png.size}")
                    return@Thread
                }

                Log.d(TAG, "SCREENSHOT_OK source=visual-x-android10 bitmap=${captured.width}x${captured.height} roots=${windowRects.size}")
                for (windowRect in windowRects) {
                    val center = findGraphicX(captured, windowRect)
                    if (center != null) {
                        Log.i(TAG, "VISUAL_X_FOUND source=android10 center=$center window=$windowRect")
                        mainHandler.post {
                            dispatchTap(center.first.toFloat(), center.second.toFloat())
                        }
                        return@Thread
                    }
                    Log.d(TAG, "VISUAL_X_NOT_FOUND source=android10 window=$windowRect bitmap=${captured.width}x${captured.height}")
                }
                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE source=android10 result=not_found scannedWindows=${windowRects.size}")
            } catch (error: Throwable) {
                Log.w(TAG, "SCREENSHOT_FAILED source=visual-x-android10", error)
            } finally {
                bitmap?.recycle()
                mainHandler.post { endSharedScreenshot(screenshotRequestId) }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
     */
    /**
     * Finds small white close glyphs drawn directly over MAX's video surface.
     * The glyphs in MAX creatives are often much smaller/thinner than Android
     * close buttons, so this matcher tolerates anti-aliasing and variable stroke
     * widths. Search the right side of the ad content, not the Freeform titlebar.
     */
    private fun findGraphicX(bitmap: Bitmap, window: Rect): Pair<Int, Int>? {
        val left = window.left.coerceIn(0, bitmap.width)
        val top = window.top.coerceIn(0, bitmap.height)
        val right = window.right.coerceIn(0, bitmap.width)
        val bottom = window.bottom.coerceIn(0, bitmap.height)
        val width = right - left
        val height = bottom - top
        if (width < 60 || height < 60) {
            Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small rect=$window bitmap=${bitmap.width}x${bitmap.height}")
            return null
        }

        // Screenshot shows MAX close glyphs near the right edge, below the
        // Freeform toolbar. Include the whole creative height because MAX moves
        // its close affordance between creatives.
        val minRadius = 5
        val maxRadius = minOf(25, (minOf(width, height) * 0.075f).toInt().coerceAtLeast(minRadius))
        val startX = left + (width * 0.62f).toInt()
        val endX = right - maxRadius - 1
        val startY = top + (height * 0.10f).toInt()
        val endY = bottom - maxRadius - 1
        if (endX <= startX || endY <= startY) return null

        var bestPoint: Pair<Int, Int>? = null
        var bestScore = 0
        for (radius in minRadius..maxRadius step 1) {
            var cy = startY + radius
            while (cy <= endY) {
                var cx = startX + radius
                while (cx <= endX) {
                    val score = scoreBrightX(bitmap, cx, cy, radius)
                    if (score > bestScore) {
                        bestScore = score
                        bestPoint = cx to cy
                    }
                    cx += 2
                }
                cy += 2
            }
        }

        Log.d(TAG, "VISUAL_X_SCAN rect=$window region=[$startX,$startY..$endX,$endY] best=${bestPoint ?: "none"} score=$bestScore")
        // Require a real two-stroke shape; this avoids clicking isolated bright
        // text, logos, and status indicators.
        return bestPoint?.takeIf { bestScore >= 105 }
    }

    /** Scores two intersecting bright diagonals with dark space around the glyph. */
    private fun scoreBrightX(bitmap: Bitmap, cx: Int, cy: Int, radius: Int): Int {
        var diagA = 0
        var diagB = 0
        var brightnessA = 0
        var brightnessB = 0
        val samples = 11
        for (i in 0 until samples) {
            val t = (i - (samples - 1) / 2f) / ((samples - 1) / 2f) * 0.88f
            val x = cx + (t * radius).toInt()
            val yDown = cy + (t * radius).toInt()
            val yUp = cy - (t * radius).toInt()
            val pixelA = brightestNearby(bitmap, x, yDown)
            val pixelB = brightestNearby(bitmap, x, yUp)
            if (isBright(pixelA)) {
                diagA++
                brightnessA += (Color.red(pixelA) + Color.green(pixelA) + Color.blue(pixelA)) / 3
            }
            if (isBright(pixelB)) {
                diagB++
                brightnessB += (Color.red(pixelB) + Color.green(pixelB) + Color.blue(pixelB)) / 3
            }
        }
        if (diagA < 7 || diagB < 7) return 0

        val offset = (radius * 0.72f).toInt().coerceAtLeast(3)
        val darkPoints = listOf(
            bitmap.getPixel((cx - offset).coerceIn(0, bitmap.width - 1), cy),
            bitmap.getPixel((cx + offset).coerceIn(0, bitmap.width - 1), cy),
            bitmap.getPixel(cx, (cy - offset).coerceIn(0, bitmap.height - 1)),
            bitmap.getPixel(cx, (cy + offset).coerceIn(0, bitmap.height - 1))
        ).count { !isBright(it) }
        if (darkPoints < 3) return 0

        return (diagA + diagB) * 7 + darkPoints * 5 +
            (brightnessA + brightnessB) / (samples * 3)
    }

    /** 5x5 neighbourhood handles thin anti-aliased strokes and fractional scaling. */
    private fun brightestNearby(bitmap: Bitmap, x: Int, y: Int): Int {
        var best = Color.BLACK
        var bestBrightness = -1
        for (dy in -2..2) {
            for (dx in -2..2) {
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
        // Slightly lower threshold for white glyphs after Surface screenshot scaling.
        return r > 125 && g > 125 && b > 125 && minOf(r, g, b) > 115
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

    override fun onInterrupt() {
        resetSharedScreenshotState("service_interrupted")
        blackContentDetector.reset("service_interrupted")
        val active = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
            .getBoolean(AdAutoCloser.KEY_ACTIVE, false)
        if (active) ensureBlackScanScheduled()
        Log.w(TAG, "accessibility service interrupted; adWatchActive=$active")
    }

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        // Black-content sampling runs every 1.5s; keep decorative-X screenshots less frequent.
        private const val VISUAL_SCAN_INTERVAL_MS = 5000L
        private const val BLACK_SCAN_INTERVAL_MS = 1500L
        // Keep screenshot requests serialized, but do not let one detector starve the other for 10 seconds.
        // Android 11+ limits screenshot frequency; 1.2s leaves a small safety margin.
        private const val SCREENSHOT_MIN_INTERVAL_MS = 1_200L
        private const val SCREENSHOT_CALLBACK_TIMEOUT_MS = 8_000L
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

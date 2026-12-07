package com.adcoin.client

import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Path
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.accessibilityservice.GestureDescription
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    // Android starts one service instance per Android user/profile. Never pin this to user 0.
    private val serviceUserId: Int
        get() = UserHandle.getUserId(Process.myUid())

    private var lastTreeDumpAt = 0L
    private var armedAt = 0L
    private var lastVisualScanAt = 0L
    private var lastChooserDismissAt = 0L
    private var lastBlackScanAt = 0L
    private var lastScreenshotRequestAt = 0L
    @Volatile private var screenshotInFlight = false
    // Screenshot callbacks and full-frame bitmap conversion must never run on the UI thread.
    private val screenshotThread = HandlerThread("adcoin-screenshot").apply { start() }
    private val screenshotHandler = Handler(screenshotThread.looper)
    private val blackContentDetector by lazy {
        MaxBlackContentDetector(this, screenshotHandler, { beginSharedScreenshot("black-content") }, ::endSharedScreenshot) { expectedPackage ->
        val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
            Log.w(TAG, "MAX_CLOSE_ABORT reason=watch_inactive package=$expectedPackage")
            return@MaxBlackContentDetector
        }

        // Do not apply CLICK_COOLDOWN_MS here. A normal X click may have just
        // updated KEY_LAST_CLICK, but black-content task removal is independent
        // and must still run. The old guard discarded this callback and the
        // detector's reported latch prevented another attempt.
        Log.i(TAG, "MAX_CLOSE_REQUEST package=$expectedPackage userId=$serviceUserId")
        mainHandler.post {
            if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
                Log.w(TAG, "MAX_CLOSE_ABORT reason=watch_inactive_before_system_close package=$expectedPackage")
                return@post
            }
            val systemCloseClicked = clickSystemWindowCloseButton(expectedPackage)
            if (systemCloseClicked) {
                val now = SystemClock.elapsedRealtime()
                prefs.edit()
                    .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                    .putBoolean(MaxBlackContentDetector.KEY_DETECTED, true)
                    .putLong(MaxBlackContentDetector.KEY_DETECTED_AT, now)
                    .putString(AdAutoCloser.KEY_LAST_RESULT, "type=BLACK_MAX_CONTENT package=$expectedPackage systemWindowClose=true")
                    .apply()
                Log.w(TAG, "MAX black content dismissed with system window close button package=$expectedPackage")
            } else {
                Log.w(TAG, "SYSTEM_WINDOW_CLOSE_NOT_FOUND package=$expectedPackage; trying task-removal fallback")
                Thread({
                    val closed = if (prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) closeMaxFreeformTask(expectedPackage) else false
                    val now = SystemClock.elapsedRealtime()
                    prefs.edit()
                        .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                        .putBoolean(MaxBlackContentDetector.KEY_DETECTED, true)
                        .putLong(MaxBlackContentDetector.KEY_DETECTED_AT, now)
                        .putString(AdAutoCloser.KEY_LAST_RESULT, "type=BLACK_MAX_CONTENT package=$expectedPackage taskClosed=$closed")
                        .apply()
                    Log.w(TAG, "MAX black content task-removal fallback package=$expectedPackage success=$closed")
                }, "max-task-close-fallback").start()
            }
        }
    } }
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var blackWatchdogScheduled = false
    private val blackWatchdog = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
            if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
                blackWatchdogScheduled = false
                blackContentDetector.reset("watchdog_inactive")
                Log.i(TAG, "BLACK_WATCHDOG_STOP reason=watch_inactive")
                return
            }

            val expectedPackage = prefs.getString(AdAutoCloser.KEY_AD_PACKAGE, null)
            if (!expectedPackage.isNullOrBlank()) {
                val roots = ArrayList<AccessibilityNodeInfo>()
                runCatching {
                    rootInActiveWindow?.let { root ->
                        if (root.packageName?.toString() == expectedPackage) roots.add(root)
                    }
                    windows.forEach { window ->
                        val candidate = window.root
                        if (candidate != null && candidate.packageName?.toString() == expectedPackage) {
                            roots.add(candidate)
                        }
                    }
                }.onFailure { Log.w(TAG, "BLACK_WATCHDOG_WINDOWS_FAILED package=$expectedPackage", it) }

                if (roots.isNotEmpty()) {
                    Log.d(TAG, "BLACK_WATCHDOG_SCAN package=$expectedPackage roots=${roots.size} userId=$serviceUserId")
                    blackContentDetector.scan(roots, expectedPackage)
                } else {
                    Log.d(TAG, "BLACK_WATCHDOG_WAIT package=$expectedPackage reason=no_visible_root userId=$serviceUserId")
                }
            }
            mainHandler.postDelayed(this, BLACK_WATCHDOG_INTERVAL_MS)
        }
    }

    private fun startBlackWatchdog() {
        if (blackWatchdogScheduled) return
        blackWatchdogScheduled = true
        Log.i(TAG, "BLACK_WATCHDOG_START userId=$serviceUserId intervalMs=$BLACK_WATCHDOG_INTERVAL_MS")
        mainHandler.post(blackWatchdog)
    }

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
     * Click the Android freeform-window caption close button, not the ad's
     * own creative close icon. The system caption belongs to another
     * accessibility window and sits immediately above the MAX content bounds.
     */
    private fun clickSystemWindowCloseButton(expectedPackage: String): Boolean {
        val maxRoot = runCatching {
            windows.asSequence().mapNotNull { it.root }
                .firstOrNull { it.packageName?.toString() == expectedPackage }
        }.onFailure { Log.w(TAG, "SYSTEM_WINDOW_CLOSE_SCAN_FAILED reason=max_window_lookup package=$expectedPackage", it) }
            .getOrNull() ?: return false
        val maxBounds = Rect().also(maxRoot::getBoundsInScreen)
        if (maxBounds.isEmpty) return false
        val candidates = runCatching {
            windows.asSequence()
                .mapNotNull { window ->
                    val root = window.root ?: return@mapNotNull null
                    if (root.packageName?.toString() == expectedPackage) null else root
                }.toList()
        }.onFailure { Log.w(TAG, "SYSTEM_WINDOW_CLOSE_SCAN_FAILED reason=window_enumeration package=$expectedPackage", it) }
            .getOrDefault(emptyList())
        for (root in candidates) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                val label = listOfNotNull(node.text?.toString(), node.contentDescription?.toString(), node.viewIdResourceName)
                    .joinToString(" ").lowercase()
                val closeLabel = label.contains("close") || label.contains("закрыть") ||
                    label.contains("close_window") || label.contains("closewindow") ||
                    label.trim() in setOf("x", "×", "✕", "✖")
                val bounds = Rect().also(node::getBoundsInScreen)
                val inCaptionArea = !bounds.isEmpty &&
                    bounds.bottom <= maxBounds.top + SYSTEM_CAPTION_SEARCH_HEIGHT_PX &&
                    bounds.centerX() >= maxBounds.right - SYSTEM_CAPTION_RIGHT_AREA_PX &&
                    bounds.centerX() <= maxBounds.right + SYSTEM_CAPTION_RIGHT_AREA_PX
                if (node.isVisibleToUser && node.isEnabled && closeLabel && inCaptionArea) {
                    val clicked = clickNodeOrParent(node)
                    Log.i(TAG, "SYSTEM_WINDOW_CLOSE_CANDIDATE label=$label bounds=$bounds maxBounds=$maxBounds clicked=$clicked")
                    if (clicked) return true
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
        }
        // The caption close control is not exposed as an accessibility node on
        // some Android builds. In that case tap its standard position in the
        // system caption bar: right side, just above the app content bounds.
        val density = resources.displayMetrics.density
        val tapX = maxBounds.right - 24f * density
        val tapY = maxBounds.top - 16f * density
        val display = resources.displayMetrics
        if (tapX >= 0f && tapY >= 0f &&
            tapX < display.widthPixels && tapY < display.heightPixels
        ) {
            val path = Path().apply {
                moveTo(tapX, tapY)
                lineTo(tapX + 1f, tapY + 1f)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
                .build()
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    val now = SystemClock.elapsedRealtime()
                    getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE).edit()
                        .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                        .putString(
                            AdAutoCloser.KEY_LAST_RESULT,
                            "type=BLACK_MAX_CONTENT systemWindowCloseTap=x:${tapX.toInt()},y:${tapY.toInt()} dispatched=true"
                        )
                        .apply()
                    Log.i(TAG, "SYSTEM_WINDOW_CLOSE_TAP_COMPLETED package=$expectedPackage x=${tapX.toInt()} y=${tapY.toInt()} maxBounds=$maxBounds")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Log.w(TAG, "SYSTEM_WINDOW_CLOSE_TAP_CANCELLED package=$expectedPackage x=${tapX.toInt()} y=${tapY.toInt()} maxBounds=$maxBounds")
                }
            }, mainHandler)
            Log.i(TAG, "SYSTEM_WINDOW_CLOSE_TAP_DISPATCH package=$expectedPackage accepted=$accepted x=${tapX.toInt()} y=${tapY.toInt()} maxBounds=$maxBounds")
            if (accepted) return true
        } else {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_TAP_OUT_OF_BOUNDS package=$expectedPackage x=$tapX y=$tapY display=${display.widthPixels}x${display.heightPixels} maxBounds=$maxBounds")
        }
        Log.d(TAG, "SYSTEM_WINDOW_CLOSE_NOT_FOUND package=$expectedPackage maxBounds=$maxBounds systemWindows=${candidates.size}")
        return false
    }
    /**
     * AccessibilityManager.appTasks only exposes tasks owned by this app,
     * while MAX's fullscreen Activity is hosted in the target application.
     * Use the already-authorized Shizuku shell and remove only the MAX task.
     */
    private fun closeMaxFreeformTask(expectedPackage: String): Boolean {
        // Scope MAX task lookup to the Android user that owns this app process.
        val expectedUserId = serviceUserId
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
            EXPECTED_USER_ID='${expectedUserId}'
            echo "MAX_CLOSE_SCOPE package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            DUMP_OUTPUT=${'$'}(dumpsys activity activities 2>&1)
            DUMP_STATUS=${'$'}?
            if [ "${'$'}{DUMP_STATUS}" -ne 0 ]; then
                echo "DUMPSYS_FAILED exit=${'$'}{DUMP_STATUS}"
                echo "${'$'}{DUMP_OUTPUT}"
                exit 20
            fi
            TASK_ID=${'$'}(printf '%s\n' "${'$'}{DUMP_OUTPUT}" | awk -v pkg="${'$'}{EXPECTED_PACKAGE}" -v uid="${'$'}{EXPECTED_USER_ID}" '
                /Task(Record)?[{]/ {
                    taskId = ""
                    taskUser = ""
                    if (match(${'$'}0, /#[0-9]+/)) {
                        taskId = substr(${'$'}0, RSTART + 1, RLENGTH - 1)
                    }
                    if (match(${'$'}0, /U=[0-9]+/)) {
                        taskUser = substr(${'$'}0, RSTART + 2, RLENGTH - 2)
                    }
                }
                taskId != "" && taskUser == uid && index(${'$'}0, pkg) && /AppLovinFullscreen(Activity|ImmersiveActivity)/ && match(${'$'}0, "u" uid "[[:space:]]") {
                    print taskId
                    exit
                }
            ')
            if [ -z "${'$'}{TASK_ID}" ]; then
                echo "MAX_TASK_NOT_FOUND package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
                printf '%s\n' "${'$'}{DUMP_OUTPUT}" | grep -E -C 3 "Task\\{| ${'$'}{EXPECTED_PACKAGE}|AppLovinFullscreen" | head -n 100
                exit 3
            fi
            echo "MAX_TASK_MATCHED taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            # Remove only the task whose ActivityRecord matched this package and MAX fullscreen Activity.
            am stack remove "${'$'}{TASK_ID}"
            AM_STATUS=${'$'}?
            echo "MAX_TASK_REMOVE_EXIT=${'$'}{AM_STATUS} taskId=${'$'}{TASK_ID}"
            if [ "${'$'}{AM_STATUS}" -ne 0 ]; then
                exit "${'$'}{AM_STATUS}"
            fi
            sleep 0.5
            VERIFY_OUTPUT=${'$'}(dumpsys activity activities 2>&1)
            VERIFY_STATUS=${'$'}?
            if [ "${'$'}{VERIFY_STATUS}" -ne 0 ]; then
                echo "MAX_VERIFY_FAILED exit=${'$'}{VERIFY_STATUS}"
                exit 5
            fi
            STILL_PRESENT=${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
        }.getOrDefault(false)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "ACCESSIBILITY_BOUND userId=$serviceUserId uid=${Process.myUid()} package=$packageName")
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}(printf '%s\\n' "${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{VERIFY_OUTPUT}" | awk -v id="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{TASK_ID}" -v pkg="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_PACKAGE}" -v uid="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_USER_ID}" '
                /Task(Record)?[{]/ {
                    taskId = ""
                    taskUser = ""
                    if (match($0, /#[0-9]+/)) taskId = substr($0, RSTART + 1, RLENGTH - 1)
                    if (match($0, /U=[0-9]+/)) taskUser = substr($0, RSTART + 2, RLENGTH - 2)
                }
                taskId == id && taskUser == uid && index($0, pkg) && /AppLovinFullscreen(Activity|ImmersiveActivity)/ && match($0, "u" uid "[[:space:]]") { found = 1 }
                END { if (found) print "yes" }
            ')
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{TASK_ID} package=${'
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}(printf '%s\\n' "${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{VERIFY_OUTPUT}" | awk -v id="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{TASK_ID}" -v pkg="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_PACKAGE}" -v uid="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_USER_ID}" '
                /Task(Record)?[{]/ {
                    taskId = ""
                    taskUser = ""
                    if (match($0, /#[0-9]+/)) taskId = substr($0, RSTART + 1, RLENGTH - 1)
                    if (match($0, /U=[0-9]+/)) taskUser = substr($0, RSTART + 2, RLENGTH - 2)
                }
                taskId == id && taskUser == uid && index($0, pkg) && /AppLovinFullscreen(Activity|ImmersiveActivity)/ && match($0, "u" uid "[[:space:]]") { found = 1 }
                END { if (found) print "yes" }
            ')
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_PACKAGE} userId=${'
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}(printf '%s\\n' "${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{VERIFY_OUTPUT}" | awk -v id="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{TASK_ID}" -v pkg="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_PACKAGE}" -v uid="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_USER_ID}" '
                /Task(Record)?[{]/ {
                    taskId = ""
                    taskUser = ""
                    if (match($0, /#[0-9]+/)) taskId = substr($0, RSTART + 1, RLENGTH - 1)
                    if (match($0, /U=[0-9]+/)) taskUser = substr($0, RSTART + 2, RLENGTH - 2)
                }
                taskId == id && taskUser == uid && index($0, pkg) && /AppLovinFullscreen(Activity|ImmersiveActivity)/ && match($0, "u" uid "[[:space:]]") { found = 1 }
                END { if (found) print "yes" }
            ')
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_USER_ID}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}(printf '%s\\n' "${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{VERIFY_OUTPUT}" | awk -v id="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{TASK_ID}" -v pkg="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_PACKAGE}" -v uid="${'
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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
}{EXPECTED_USER_ID}" '
                /Task(Record)?[{]/ {
                    taskId = ""
                    taskUser = ""
                    if (match($0, /#[0-9]+/)) taskId = substr($0, RSTART + 1, RLENGTH - 1)
                    if (match($0, /U=[0-9]+/)) taskUser = substr($0, RSTART + 2, RLENGTH - 2)
                }
                taskId == id && taskUser == uid && index($0, pkg) && /AppLovinFullscreen(Activity|ImmersiveActivity)/ && match($0, "u" uid "[[:space:]]") { found = 1 }
                END { if (found) print "yes" }
            ')
            if [ "${'$'}{STILL_PRESENT}" = "yes" ]; then
                echo "MAX_TASK_STILL_PRESENT taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE}"
                exit 4
            fi
            echo "MAX_TASK_GONE taskId=${'$'}{TASK_ID} package=${'$'}{EXPECTED_PACKAGE} userId=${'$'}{EXPECTED_USER_ID}"
            exit 0
        """.trimIndent()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX task removal exit=$exitCode taskOutput=$output package=$expectedPackage userId=$expectedUserId")
            if (exitCode == 0) {
                true
            } else {
                Log.w(TAG, "MAX_TASK_REMOVE_FAILED exit=$exitCode package=$expectedPackage userId=$expectedUserId output=$output")
                false
            }
        }.onFailure {
            Log.e(TAG, "Failed to remove MAX Freeform task package=$expectedPackage userId=$expectedUserId", it)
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

        val eventClass = event.className?.toString().orEmpty()
        if (eventClass.contains("AppLovinFullscreen", ignoreCase = true) ||
            roots.isNotEmpty()
        ) {
            startBlackWatchdog()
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
        if (now - lastBlackScanAt >= BLACK_SCAN_INTERVAL_MS) {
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
        if (!beginSharedScreenshot("visual-x")) return
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?: run {
                                    Log.w(TAG, "SCREENSHOT_BITMAP_UNAVAILABLE source=visual-x")
                                    return
                                }
                            try {
                                Log.d(TAG, "SCREENSHOT_OK source=visual-x bitmap=${hardwareBitmap.width}x${hardwareBitmap.height} windows=${windowRects.size}")
                                var scannedWindows = 0
                                for (windowRect in windowRects) {
                                    scannedWindows++
                                    val bounds = Rect(
                                        windowRect.left.coerceAtLeast(0),
                                        windowRect.top.coerceAtLeast(0),
                                        windowRect.right.coerceAtMost(hardwareBitmap.width),
                                        windowRect.bottom.coerceAtMost(hardwareBitmap.height)
                                    )
                                    if (bounds.width() < 80 || bounds.height() < 80) {
                                        Log.d(TAG, "VISUAL_X_SKIP reason=window_too_small bounds=$bounds")
                                        continue
                                    }

                                    // Convert only this ad window to a software bitmap.
                                    val hardwareCrop = Bitmap.createBitmap(
                                        hardwareBitmap, bounds.left, bounds.top, bounds.width(), bounds.height()
                                    )
                                    val bitmap = hardwareCrop.copy(Bitmap.Config.ARGB_8888, false)
                                    if (bitmap == null) {
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                        Log.w(TAG, "visual X window crop conversion failed bounds=$bounds")
                                        continue
                                    }
                                    try {
                                        val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                        if (localCenter == null) {
                                            Log.d(TAG, "VISUAL_X_NOT_FOUND window=$bounds crop=${bitmap.width}x${bitmap.height}")
                                            continue
                                        }
                                        val center = (localCenter.first + bounds.left) to (localCenter.second + bounds.top)
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds")
                                        dispatchTap(center.first.toFloat(), center.second.toFloat())
                                        return
                                    } finally {
                                        bitmap.recycle()
                                        if (hardwareCrop !== hardwareBitmap) hardwareCrop.recycle()
                                    }
                                }
                                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=$scannedWindows")
                            } finally {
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
        if (!beginSharedScreenshot("visual-x-android10")) return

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
                mainHandler.post { endSharedScreenshot() }
            }
        }, "adcoin-visual-x-android10").start()
    }

    /**
     * Finds the strongest two-diagonal X candidate in the upper-right part
     * of the MAX content window. It deliberately scans all candidates instead
     * of tapping the first bright pattern (which can be part of the creative).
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y) }
            return
        }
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
                    // Google Play must be checked before the generic Install exclusion:
                    // CTA labels often combine both, e.g. "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target.
                    val isInstall = isInstallLabel(label)
                    if (isInstall) {
                        Log.v(TAG, "skipping Install CTA: $label")
                    } else {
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val CLICK_COOLDOWN_MS = 800L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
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

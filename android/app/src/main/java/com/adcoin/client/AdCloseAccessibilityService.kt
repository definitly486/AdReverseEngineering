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
 * - Detects the creative's close X inside the MAX ad window.
 * - Never clicks the creative's X; its detection triggers the Android
 *   Freeform system-window close button for that same ad window.
 * - Google Play / Install controls are never treated as close targets.
 */
class AdCloseAccessibilityService : AccessibilityService() {

    private var lastTreeDumpAt = 0L
    private var armedAt = 0L
    @Volatile private var observedAdPackage: String? = null
    private var lastVisualScanAt = 0L
    private var lastChooserDismissAt = 0L
    private var lastBlackScanAt = 0L
    private var lastScreenshotRequestAt = 0L
    @Volatile private var screenshotInFlight = false
    private val screenshotLock = Any()
    private var nextScreenshotRequestId = 0L
    private var activeScreenshotRequestId: Long? = null
    private var screenshotTimeout: Runnable? = null
    private data class MaxTaskWindow(val taskId: Int, val userId: Int, val bounds: Rect, val packageName: String)
    @Volatile private var visibleMaxTaskWindows: List<MaxTaskWindow> = emptyList()
    // Screenshot callbacks and full-frame bitmap conversion must never run on the UI thread.
    private val screenshotThread = HandlerThread("adcoin-screenshot").apply { start() }
    private val screenshotHandler = Handler(screenshotThread.looper)
    private val blackContentDetector by lazy {
        MaxBlackContentDetector(this, screenshotHandler, { beginSharedScreenshot("black-content") }, { requestId -> endSharedScreenshot(requestId) }) { expectedPackage, detectedWindow, detectionTimestamp ->
        val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
        if (!ProfileAdWatchState.isActive(this)) {
            Log.w(TAG, "MAX_CLOSE_ABORT reason=watch_inactive package=$expectedPackage")
            return@MaxBlackContentDetector
        }

        Log.i(TAG, "MAX_CLOSE_DETECTED package=$expectedPackage detectedWindow=$detectedWindow; delaying close by ${BLACK_CONTENT_CLOSE_DELAY_MS}ms")
        mainHandler.post { scheduleBlackContentClose(expectedPackage, detectedWindow, detectionTimestamp) }
    } }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingBlackCloses = LinkedHashMap<String, Runnable>()

    /**
     * Give the black screen 20 seconds to recover before dismissing the MAX window.
     * The detector's timestamp acts as a lease: if the screen clears and is detected
     * again, or the watch is stopped, this pending close must not affect that window.
     */
    private fun scheduleBlackContentClose(expectedPackage: String, detectedWindow: Rect, detectionTimestamp: Long) {
        val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
        val pendingKey = "$expectedPackage:${detectedWindow.flattenToString()}"
        if (!blackContentDetector.isWindowStillReported(detectedWindow, detectionTimestamp)) {
            Log.i(TAG, "MAX_CLOSE_DELAY_ABORT reason=detection_no_longer_active package=$expectedPackage")
            return
        }

        pendingBlackCloses.remove(pendingKey)?.let(mainHandler::removeCallbacks)
        val closeRunnable = Runnable {
            pendingBlackCloses.remove(pendingKey)
            val stillSameDetection = blackContentDetector.isWindowStillReported(detectedWindow, detectionTimestamp)
            if (!ProfileAdWatchState.isActive(this) || !stillSameDetection) {
                Log.i(
                    TAG,
                    "MAX_CLOSE_DELAY_CANCELLED package=$expectedPackage active=${ProfileAdWatchState.isActive(this)} " +
                        "sameDetection=$stillSameDetection"
                )
                return@Runnable
            }

            Log.i(TAG, "MAX_CLOSE_DELAY_ELAPSED package=$expectedPackage; attempting close")
            val systemCloseClicked = clickSystemWindowCloseButton(expectedPackage, detectedWindow)
            if (systemCloseClicked) {
                val now = SystemClock.elapsedRealtime()
                prefs.edit()
                    .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                    .putString(
                        AdAutoCloser.KEY_LAST_RESULT,
                        "type=BLACK_MAX_CONTENT package=$expectedPackage window=$detectedWindow systemWindowClose=true delayedMs=$BLACK_CONTENT_CLOSE_DELAY_MS"
                    )
                    .apply()
                Log.w(TAG, "MAX black content dismissed after delay with system window close button package=$expectedPackage")
            } else {
                Log.w(TAG, "SYSTEM_WINDOW_CLOSE_NOT_FOUND package=$expectedPackage; trying task-removal fallback")
                Thread({
                    val targetTask = visibleMaxTaskWindows.firstOrNull {
                        it.packageName == expectedPackage && it.bounds == detectedWindow
                    }
                    val stillSameDetectionBeforeFallback =
                        ProfileAdWatchState.isActive(this) &&
                        blackContentDetector.isWindowStillReported(detectedWindow, detectionTimestamp)
                    val closed = if (stillSameDetectionBeforeFallback && targetTask != null) {
                        closeMaxFreeformTask(expectedPackage, targetTask.taskId, targetTask.userId, targetTask.bounds)
                    } else {
                        false
                    }
                    val now = SystemClock.elapsedRealtime()
                    prefs.edit()
                        .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                        .putString(
                            AdAutoCloser.KEY_LAST_RESULT,
                            "type=BLACK_MAX_CONTENT package=$expectedPackage window=$detectedWindow taskClosed=$closed delayedMs=$BLACK_CONTENT_CLOSE_DELAY_MS"
                        )
                        .apply()
                    Log.w(TAG, "MAX black content task-removal fallback after delay package=$expectedPackage success=$closed")
                }, "max-task-close-fallback").start()
            }
        }
        pendingBlackCloses[pendingKey] = closeRunnable
        mainHandler.postDelayed(closeRunnable, BLACK_CONTENT_CLOSE_DELAY_MS)
        Log.i(TAG, "MAX_CLOSE_SCHEDULED package=$expectedPackage delayMs=$BLACK_CONTENT_CLOSE_DELAY_MS detectionAt=$detectionTimestamp")
    }

    @Volatile private var blackWatchdogScheduled = false
    private val blackWatchdog = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
            if (!ProfileAdWatchState.isActive(this@AdCloseAccessibilityService)) {
                blackWatchdogScheduled = false
                blackContentDetector.reset("watchdog_inactive")
                Log.i(TAG, "BLACK_WATCHDOG_STOP reason=watch_inactive")
                return
            }

            val expectedPackage = ProfileAdWatchState.adPackage(this@AdCloseAccessibilityService) ?: observedAdPackage
            if (!expectedPackage.isNullOrBlank()) {
                val roots = ArrayList<AccessibilityNodeInfo>()
                runCatching {
                    rootInActiveWindow?.let { root ->
                        if (root.packageName?.toString() == expectedPackage) roots.add(root)
                    }
                    windows.forEach { window ->
                        val candidate = window.root
                        if (candidate != null && candidate.packageName?.toString() == expectedPackage) roots.add(candidate)
                    }
                }.onFailure { Log.w(TAG, "BLACK_WATCHDOG_WINDOWS_FAILED package=$expectedPackage", it) }
                Thread({
                    val tasks = queryVisibleMaxTaskWindows(expectedPackage)
                    visibleMaxTaskWindows = tasks
                    if (tasks.isNotEmpty()) {
                        Log.i(TAG, "MAX_TASK_WINDOWS_REFRESHED count=${tasks.size} tasks=${tasks.joinToString { "taskId=${it.taskId}/user=${it.userId}/bounds=${it.bounds}" }}")
                        // Scan every visible MAX task, including tasks without an Accessibility root.
                        blackContentDetector.scanWindowRects(tasks.map { Rect(it.bounds) }, expectedPackage)
                    } else if (roots.isNotEmpty()) {
                        Log.w(TAG, "MAX_TASK_WINDOWS_EMPTY; falling back to Accessibility roots package=$expectedPackage")
                        blackContentDetector.scan(roots, expectedPackage)
                    } else {
                        Log.d(TAG, "BLACK_WATCHDOG_WAIT package=$expectedPackage reason=no_task_or_accessibility_window")
                    }
                }, "max-task-window-scan").start()
            }
            mainHandler.postDelayed(this, BLACK_WATCHDOG_INTERVAL_MS)
        }
    }

    private fun startBlackWatchdog() {
        if (blackWatchdogScheduled) return
        blackWatchdogScheduled = true
        Log.i(TAG, "BLACK_WATCHDOG_START intervalMs=$BLACK_WATCHDOG_INTERVAL_MS")
        mainHandler.post(blackWatchdog)
    }

    // Serialize both screenshot paths with request-scoped leases. A late callback
    // must never release the gate owned by a newer screenshot request.
    private fun beginSharedScreenshot(source: String): Long? = synchronized(screenshotLock) {
        val now = SystemClock.elapsedRealtime()
        if (activeScreenshotRequestId != null) {
            Log.d(TAG, "SCREENSHOT_SKIP source=$source reason=in_flight requestId=$activeScreenshotRequestId")
            return@synchronized null
        }
        val elapsed = now - lastScreenshotRequestAt
        if (elapsed < SCREENSHOT_MIN_INTERVAL_MS) {
            Log.d(TAG, "SCREENSHOT_SKIP source=$source reason=rate_limited elapsedMs=$elapsed minIntervalMs=$SCREENSHOT_MIN_INTERVAL_MS")
            return@synchronized null
        }
        val requestId = ++nextScreenshotRequestId
        activeScreenshotRequestId = requestId
        screenshotInFlight = true
        lastScreenshotRequestAt = now
        val timeout = Runnable {
            synchronized(screenshotLock) {
                if (activeScreenshotRequestId == requestId) {
                    activeScreenshotRequestId = null
                    screenshotInFlight = false
                    screenshotTimeout = null
                    Log.w(TAG, "SCREENSHOT_TIMEOUT requestId=$requestId source=$source timeoutMs=$SCREENSHOT_TIMEOUT_MS")
                }
            }
        }
        screenshotTimeout = timeout
        screenshotHandler.postDelayed(timeout, SCREENSHOT_TIMEOUT_MS)
        Log.d(TAG, "SCREENSHOT_REQUEST source=$source requestId=$requestId")
        requestId
    }

    private fun endSharedScreenshot(requestId: Long) {
        synchronized(screenshotLock) {
            if (activeScreenshotRequestId != requestId) {
                Log.d(TAG, "SCREENSHOT_RELEASE_IGNORED requestId=$requestId activeRequestId=$activeScreenshotRequestId")
                return
            }
            screenshotTimeout?.let(screenshotHandler::removeCallbacks)
            screenshotTimeout = null
            activeScreenshotRequestId = null
            screenshotInFlight = false
            Log.d(TAG, "SCREENSHOT_RELEASE requestId=$requestId")
        }
    }

    /**
     * Click the Android freeform-window caption close button, not the ad's
     * own creative close icon. The system caption belongs to another
     * accessibility window and sits immediately above the MAX content bounds.
     */
    private fun clickSystemWindowCloseButton(expectedPackage: String, targetBounds: Rect): Boolean {
        val maxRoot = runCatching {
            windows.asSequence().mapNotNull { it.root }
                .firstOrNull {
                    if (it.packageName?.toString() != expectedPackage) return@firstOrNull false
                    Rect().also(it::getBoundsInScreen) == targetBounds
                }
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
    private fun queryVisibleMaxTaskWindows(expectedPackage: String): List<MaxTaskWindow> {
        if (!expectedPackage.matches(Regex("[A-Za-z0-9_.]+")) || !Shizuku.pingBinder() ||
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
        ) return emptyList()
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", "dumpsys activity activities"), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode != 0) return@runCatching emptyList()
            val blocks = Regex("(?=\\s*\\*?\\s*(?:Task|TaskRecord)\\{)").split(output)
            blocks.mapNotNull { block ->
                if (!block.contains(expectedPackage) || !block.contains("visible=true") || !Regex("AppLovinFullscreen(Activity|ImmersiveActivity)").containsMatchIn(block)) return@mapNotNull null
                val taskId = Regex("#(\\d+)").find(block)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                val userId = Regex("\\bU=(\\d+)").find(block)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                val b = Regex("bounds=\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]").find(block) ?: return@mapNotNull null
                val bounds = Rect(b.groupValues[1].toInt(), b.groupValues[2].toInt(), b.groupValues[3].toInt(), b.groupValues[4].toInt())
                val display = resources.displayMetrics
                val isFullDisplayTask = bounds.left <= 0 && bounds.top <= 0 &&
                    bounds.right >= display.widthPixels && bounds.bottom >= display.heightPixels
                if (bounds.isEmpty || isFullDisplayTask) {
                    if (isFullDisplayTask) {
                        Log.w(TAG, "MAX_TASK_REJECTED reason=full_display_task taskId=$taskId userId=$userId bounds=$bounds")
                    }
                    null
                } else {
                    MaxTaskWindow(taskId, userId, bounds, expectedPackage)
                }
            }.distinctBy { it.taskId }
        }.onFailure { Log.w(TAG, "MAX_TASK_WINDOWS_QUERY_FAILED package=$expectedPackage", it) }.getOrDefault(emptyList())
    }

    private fun closeMaxFreeformTask(
        expectedPackage: String,
        targetTaskId: Int,
        targetUserId: Int,
        expectedBounds: Rect
    ): Boolean {
        // Re-query immediately before removal and verify the complete task identity.
        val current = queryVisibleMaxTaskWindows(expectedPackage).firstOrNull {
            it.taskId == targetTaskId && it.userId == targetUserId &&
                it.packageName == expectedPackage && it.bounds == expectedBounds
        }
        if (current == null) {
            Log.w(
                TAG,
                "MAX_TASK_IDENTITY_MISMATCH taskId=$targetTaskId userId=$targetUserId " +
                    "package=$expectedPackage expectedBounds=$expectedBounds"
            )
            return false
        }
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", "am stack remove $targetTaskId"), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "MAX_TASK_REMOVE_EXIT=$exitCode taskId=$targetTaskId userId=$targetUserId output=$output")
            exitCode == 0
        }.onFailure { Log.e(TAG, "MAX_TASK_REMOVE_FAILED taskId=$targetTaskId userId=$targetUserId", it) }.getOrDefault(false)
    }
    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "accessibility service connected userId=${(android.os.Process.myUid() / 100000)} uid=${android.os.Process.myUid()}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
        if (!ProfileAdWatchState.isActive(this)) {
            armedAt = 0L
            observedAdPackage = null
            blackContentDetector.reset("ad_watch_stopped")
            return
        }

        // Запоминаем момент, когда сервис был вооружён
        if (armedAt == 0L) {
            armedAt = ProfileAdWatchState.armedAt(this)
            if (armedAt == 0L) {
                armedAt = SystemClock.elapsedRealtime()
            }
            Log.i(
                TAG,
                "PROFILE_BRIDGE_ARMED serviceUserId=${(android.os.Process.myUid() / 100000)} " +
                    "armedAt=$armedAt adPackage=${ProfileAdWatchState.adPackage(this)}"
            )
        }

        val now = SystemClock.elapsedRealtime()
        val last = prefs.getLong(AdAutoCloser.KEY_LAST_CLICK, 0L)
        if (now - last < CLICK_COOLDOWN_MS) return

        var expectedPackage = ProfileAdWatchState.adPackage(this) ?: observedAdPackage
        if (expectedPackage.isNullOrBlank()) {
            val eventPackage = event.packageName?.toString()
            if (!eventPackage.isNullOrBlank() &&
                eventPackage != packageName &&
                eventPackage != "com.android.systemui"
            ) {
                expectedPackage = eventPackage
                observedAdPackage = eventPackage
                Log.i(TAG, "using ad package from accessibility event: $expectedPackage")
            }
        }

        // The visual matcher must only receive roots owned by the active MAX ad package.
        // Deduplicate roots by their screen bounds (rootInActiveWindow can also be in windows).
        val rootsByBounds = LinkedHashMap<String, AccessibilityNodeInfo>()
        if (!expectedPackage.isNullOrBlank()) {
            rootInActiveWindow?.let { root ->
                if (root.packageName?.toString() == expectedPackage) {
                    val bounds = Rect().also(root::getBoundsInScreen)
                    if (!bounds.isEmpty) rootsByBounds.putIfAbsent(bounds.flattenToString(), root)
                }
            }
            runCatching {
                windows.forEach { window ->
                    val candidate = window.root ?: return@forEach
                    if (candidate.packageName?.toString() != expectedPackage) return@forEach
                    val bounds = Rect().also(candidate::getBoundsInScreen)
                    if (!bounds.isEmpty) rootsByBounds.putIfAbsent(bounds.flattenToString(), candidate)
                }
            }.onFailure { Log.w(TAG, "cannot enumerate MAX windows package=$expectedPackage", it) }
        }
        val roots = rootsByBounds.values.toList()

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

        // Preserve the existing Google Play CTA handling. A detected creative
        // close control is different: use it only as a signal to close the
        // Android Freeform window, never click the creative's own X.
        var creativeCloseDetected = false
        for (root in roots) {
            val result = findFirstTarget(root) ?: continue
            val (node, isGooglePlay) = result
            val rect = Rect().also(node::getBoundsInScreen)
            val label = describe(node)

            if (isGooglePlay) {
                val clicked = clickNodeOrParent(node)
                Log.i(TAG, "clicked first available: type=GOOGLE_PLAY label=$label bounds=$rect success=$clicked")
                prefs.edit()
                    .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                    .putString(AdAutoCloser.KEY_LAST_RESULT, "type=GP label=$label clicked=$clicked")
                    .apply()
                if (clicked) {
                    mainHandler.postDelayed({
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        Log.i(TAG, "pressed BACK after Google Play click")
                    }, 350)
                    return
                }
            } else {
                val adBounds = Rect().also(root::getBoundsInScreen)
                if (!adBounds.isEmpty) {
                    Log.i(TAG, "CREATIVE_CLOSE_X_FOUND package=$expectedPackage window=$adBounds; requesting system Freeform close")
                    val closed = clickSystemWindowCloseButton(expectedPackage, adBounds)
                    Log.i(TAG, "CREATIVE_CLOSE_X_SYSTEM_CLOSE package=$expectedPackage window=$adBounds dispatched=$closed")
                    creativeCloseDetected = true
                    if (closed) {
                        prefs.edit()
                            .putLong(AdAutoCloser.KEY_LAST_CLICK, SystemClock.elapsedRealtime())
                            .putString(AdAutoCloser.KEY_LAST_RESULT, "type=CREATIVE_X_SYSTEM_WINDOW_CLOSE package=$expectedPackage window=$adBounds")
                            .apply()
                    }
                    break
                }
            }
        }
        if (!creativeCloseDetected && now - lastVisualScanAt >= VISUAL_SCAN_INTERVAL_MS) {
            lastVisualScanAt = now
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                scanForGraphicCloseX(roots)
            } else {
                scanForGraphicCloseXAndroid10(roots)
            }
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

        Log.v(TAG, "armed; creative close-X detection is enabled and routes to system Freeform close")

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
        // AccessibilityNodeInfo is obtained on the service thread; pass immutable bounds to the worker.
        val windowRects = roots.map { Rect().also(it::getBoundsInScreen) }.filterNot { it.isEmpty }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                Executor { command -> screenshotHandler.post(command) },
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        // The screenshot API has completed. Release the capture gate now;
                        // pixel analysis below can be expensive and must not block other scans.
                        endSharedScreenshot(screenshotRequestId)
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
                                        if (!bounds.contains(center.first, center.second)) {
                                            Log.w(TAG, "VISUAL_X_REJECT reason=center_outside_window center=$center window=$bounds")
                                            continue
                                        }
                                        Log.i(TAG, "VISUAL_X_FOUND center=$center window=$bounds; requesting system Freeform close")
                                        mainHandler.post {
                                            val closed = clickSystemWindowCloseButton(
                                                ProfileAdWatchState.adPackage(this@AdCloseAccessibilityService) ?: observedAdPackage ?: return@post,
                                                bounds
                                            )
                                            Log.i(TAG, "VISUAL_X_SYSTEM_CLOSE window=$bounds dispatched=$closed")
                                            if (closed) {
                                                getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE).edit()
                                                    .putLong(AdAutoCloser.KEY_LAST_CLICK, SystemClock.elapsedRealtime())
                                                    .putString(AdAutoCloser.KEY_LAST_RESULT, "type=VISUAL_X_SYSTEM_WINDOW_CLOSE window=$bounds")
                                                    .apply()
                                            }
                                        }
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
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        endSharedScreenshot(screenshotRequestId)
                        Log.w(TAG, "SCREENSHOT_FAILED source=visual-x code=$errorCode")
                    }
                }
            )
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

        // Keep only distinct, non-empty bounds whose root belongs to the expected MAX package.
        val expectedPackage = ProfileAdWatchState.adPackage(this) ?: observedAdPackage
        val windowRects = roots.asSequence()
            .filter { it.packageName?.toString() == expectedPackage }
            .map { Rect().also(it::getBoundsInScreen) }
            .filterNot { it.isEmpty }
            .distinctBy { it.flattenToString() }
            .toList()
        if (windowRects.isEmpty()) {
            endSharedScreenshot(screenshotRequestId)
            Log.d(TAG, "SCREENSHOT_SKIP source=visual-x-android10 reason=no_max_package_windows package=$expectedPackage")
            return
        }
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
                        Log.i(TAG, "VISUAL_X_FOUND source=android10 center=$center window=$windowRect; requesting system Freeform close")
                        mainHandler.post {
                            val packageToClose = ProfileAdWatchState.adPackage(this@AdCloseAccessibilityService) ?: observedAdPackage
                            if (!packageToClose.isNullOrBlank()) {
                                val closed = clickSystemWindowCloseButton(packageToClose, windowRect)
                                Log.i(TAG, "VISUAL_X_SYSTEM_CLOSE source=android10 window=$windowRect dispatched=$closed")
                                if (closed) {
                                    getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE).edit()
                                        .putLong(AdAutoCloser.KEY_LAST_CLICK, SystemClock.elapsedRealtime())
                                        .putString(AdAutoCloser.KEY_LAST_RESULT, "type=VISUAL_X_ANDROID10_SYSTEM_WINDOW_CLOSE window=$windowRect")
                                        .apply()
                                }
                            }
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
    private fun findGraphicX(bitmap: Bitmap, window: Rect): Pair<Int, Int>? {
        val left = window.left.coerceAtLeast(0)
        val top = window.top.coerceAtLeast(0)
        val right = window.right.coerceAtMost(bitmap.width)
        val bottom = window.bottom.coerceAtMost(bitmap.height)
        val width = right - left
        val height = bottom - top
        if (width < 80 || height < 80) return null

        val minRadius = 7
        val maxRadius = (minOf(width, height) * 0.14f).toInt().coerceAtMost(48)
        if (maxRadius < minRadius) return null

        // Search only the upper-right portion of this MAX window, not the display.
        val startX = left + (width * 0.50f).toInt()
        val endX = right - maxRadius - 2
        val startY = top + maxRadius + 2
        val endY = top + (height * 0.46f).toInt()
        if (endX <= startX || endY <= startY) return null

        // Coarse radius pass cuts expensive pixel scoring calls.
        // Refine around the strongest coarse candidate at the original resolution.
        // scoreBrightX and all close-X acceptance criteria remain unchanged.
        var bestPoint: Pair<Int, Int>? = null
        var bestRadius = minRadius
        var bestScore = 0
        for (radius in minRadius..maxRadius step 3) {
            var cy = startY
            while (cy <= endY) {
                var cx = startX
                while (cx <= endX) {
                    val score = scoreBrightX(bitmap, cx, cy, radius)
                    if (score > bestScore) {
                        bestScore = score
                        bestPoint = cx to cy
                        bestRadius = radius
                    }
                    cx += 2
                }
                cy += 2
            }
        }

        val coarsePoint = bestPoint ?: return null
        val refineMinRadius = (bestRadius - 3).coerceAtLeast(minRadius)
        val refineMaxRadius = (bestRadius + 3).coerceAtMost(maxRadius)
        val refineStartX = (coarsePoint.first - 4).coerceAtLeast(startX)
        val refineEndX = (coarsePoint.first + 4).coerceAtMost(endX)
        val refineStartY = (coarsePoint.second - 4).coerceAtLeast(startY)
        val refineEndY = (coarsePoint.second + 4).coerceAtMost(endY)
        for (radius in refineMinRadius..refineMaxRadius step 2) {
            var cy = refineStartY
            while (cy <= refineEndY) {
                var cx = refineStartX
                while (cx <= refineEndX) {
                    val score = scoreBrightX(bitmap, cx, cy, radius)
                    if (score > bestScore) {
                        bestScore = score
                        bestPoint = cx to cy
                    }
                    cx += 1
                }
                cy += 1
            }
        }

        val minimumAcceptedScore = MIN_VISUAL_X_SCORE
        if (bestPoint == null || bestScore < minimumAcceptedScore) {
            Log.d(TAG, "VISUAL_X_REJECT reason=weak_match candidate=$bestPoint score=$bestScore minScore=$minimumAcceptedScore window=$window")
            return null
        }
        Log.d(TAG, "VISUAL_X_BEST candidate=$bestPoint score=$bestScore minScore=$minimumAcceptedScore coarseRadius=$bestRadius window=$window")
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
        if (diagA < 7 || diagB < 7) return 0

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
        return r > 125 && g > 125 && b > 125 && minOf(r, g, b) > 112 && (r + g + b) / 3 > 158
    }

    private fun dispatchTap(x: Float, y: Float, targetWindow: Rect) {
        val safeWindow = Rect(targetWindow)
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { dispatchTap(x, y, safeWindow) }
            return
        }
        val display = resources.displayMetrics
        if (safeWindow.isEmpty || x < safeWindow.left || x >= safeWindow.right ||
            y < safeWindow.top || y >= safeWindow.bottom ||
            x < 0f || y < 0f || x >= display.widthPixels || y >= display.heightPixels
        ) {
            Log.w(TAG, "VISUAL_X_TAP_REJECT reason=coordinate_out_of_bounds x=$x y=$y window=$safeWindow display=" + display.widthPixels + "x" + display.heightPixels)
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
     * Finds the first actionable MAX creative target.
     * Google Play CTAs retain their previous click-and-BACK behavior.
     * Creative close controls are detection-only and trigger system Freeform close.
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
                    // Preserve the previous Google Play CTA behavior, including
                    // combined labels such as "Install on Google Play".
                    if (GOOGLE_PLAY_WORDS.any { label.contains(it) }) {
                        return node to true
                    }

                    // A standalone Install CTA is not a close target, as before.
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

                        // Aggressive fallback is intentionally strict. A generic small control
                        // in the corner is not enough evidence that it is a close button.
                        if (aggressive && node.isClickable && isSafeAggressiveCloseCandidate(node, root)) {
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

    private fun isSafeAggressiveCloseCandidate(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo): Boolean {
        val rect = Rect().also(node::getBoundsInScreen)
        val rootRect = Rect().also(root::getBoundsInScreen)
        if (rootRect.isEmpty || rect.isEmpty) return false
        if (rect.width() < 10 || rect.height() < 10 ||
            rect.width() > rootRect.width() * 0.24f ||
            rect.height() > rootRect.height() * 0.24f
        ) return false
        val inTightTopRight =
            rect.left >= rootRect.left + rootRect.width() * 0.76f &&
            rect.top <= rootRect.top + rootRect.height() * 0.20f
        if (!inTightTopRight) return false

        val className = node.className?.toString().orEmpty().lowercase()
        val resourceId = node.viewIdResourceName.orEmpty().lowercase()
        val semanticCloseHint = listOf("close", "dismiss", "skip", "cancel", "exit")
            .any { resourceId.contains(it) || className.contains(it) }
        val imageButtonWithGlyph = className.contains("imagebutton") &&
            hasCloseImageChild(node, root)
        return semanticCloseHint || imageButtonWithGlyph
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
        pendingBlackCloses.values.forEach(mainHandler::removeCallbacks)
        pendingBlackCloses.clear()
        mainHandler.removeCallbacks(blackWatchdog)
        blackWatchdogScheduled = false
        synchronized(screenshotLock) {
            screenshotTimeout?.let(screenshotHandler::removeCallbacks)
            screenshotTimeout = null
            activeScreenshotRequestId = null
            screenshotInFlight = false
        }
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
        private const val BLACK_CONTENT_CLOSE_DELAY_MS = 20_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_TIMEOUT_MS = 15_000L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
        private const val CHOOSER_DISMISS_COOLDOWN_MS = 1200L
        private const val MAX_DIAGNOSTIC_NODES = 80
        private const val AGGRESSIVE_AFTER_MS = 12_000L
        private const val MIN_VISUAL_X_SCORE = 250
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

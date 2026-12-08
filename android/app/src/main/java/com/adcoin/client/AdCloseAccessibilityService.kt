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
import java.util.concurrent.ConcurrentHashMap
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
    @Volatile private var observedAdPackage: String? = null
    private var lastVisualScanAt = 0L
    private var lastChooserDismissAt = 0L
    private var lastScreenshotRequestAt = 0L
    @Volatile private var screenshotInFlight = false
    private val screenshotLock = Any()
    private var nextScreenshotRequestId = 0L
    private var activeScreenshotRequestId: Long? = null
    private var screenshotTimeout: Runnable? = null
    private data class MaxTaskWindow(val taskId: Int, val userId: Int, val bounds: Rect, val packageName: String)
    private data class MaxAccessibilityWindow(val id: Int, val bounds: Rect, val packageName: String?, val type: Int, val rootUnavailable: Boolean)
    private data class MaxWindowCaptureTarget(
        val taskId: Int,
        val userId: Int,
        val accessibilityWindowId: Int,
        val bounds: Rect
    )
    @Volatile private var visibleMaxTaskWindows: List<MaxTaskWindow> = emptyList()
    private val blackWindowCloseInFlight = ConcurrentHashMap.newKeySet<String>()
    private val profileDisplayCaptureInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    // Screenshot callbacks and full-frame bitmap conversion must never run on the UI thread.
    private val screenshotThread = HandlerThread("adcoin-screenshot").apply { start() }
    private val screenshotHandler = Handler(screenshotThread.looper)
    private val blackContentDetector: MaxBlackContentDetector by lazy {
        MaxBlackContentDetector(this, screenshotHandler, { beginSharedScreenshot("black-content") }, { requestId -> endSharedScreenshot(requestId) }) { expectedPackage, detectedTarget ->
        if (!ProfileAdWatchState.isActive(this)) {
            Log.w(TAG, "MAX_CLOSE_ABORT reason=watch_inactive package=$expectedPackage")
            return@MaxBlackContentDetector
        }

        // Close each detected MAX task on its own worker. Do not route these
        // requests through the main-thread caption-click path: a gesture for
        // one freeform window can delay the close request for the other.
        val targetBounds = Rect(detectedTarget.bounds)
        val closeKey = targetBounds.flattenToString()
        if (!blackWindowCloseInFlight.add(closeKey)) {
            Log.d(TAG, "MAX_CLOSE_SKIP reason=already_in_flight package=$expectedPackage bounds=$targetBounds")
            return@MaxBlackContentDetector
        }
        Log.i(
            TAG,
            "MAX_CLOSE_REQUEST package=$expectedPackage taskId=${detectedTarget.taskId} " +
                "userId=${detectedTarget.userId} windowId=${detectedTarget.accessibilityWindowId} bounds=$targetBounds"
        )
        Thread({
            try {
                if (!ProfileAdWatchState.isActive(this)) {
                    Log.w(TAG, "MAX_CLOSE_ABORT reason=watch_inactive_before_task_remove package=$expectedPackage bounds=$targetBounds")
                    return@Thread
                }

                // Preserve the task identity selected when this exact window
                // was mapped. Bounds alone are not a stable identity: Android
                // can move the two profile ads between freeform rectangles.
                // userId remains metadata for exact task validation/removal,
                // never part of the detector or in-flight state key.
                val targetTask = queryVisibleMaxTaskWindows(expectedPackage)
                    .firstOrNull {
                        it.taskId == detectedTarget.taskId &&
                            it.userId == detectedTarget.userId &&
                            it.packageName == expectedPackage &&
                            it.bounds == targetBounds
                    }
                val closed = targetTask != null &&
                    ProfileAdWatchState.isActive(this) &&
                    closeMaxFreeformTask(
                        expectedPackage,
                        detectedTarget.taskId,
                        detectedTarget.userId,
                        targetBounds
                    )

                if (closed) {
                    // MAX can immediately create a replacement task with the same
                    // screen bounds. Clear the old per-bounds "already reported"
                    // state so the replacement window is checked and can be closed.
                    blackContentDetector.resetWindowAfterClose(targetBounds)
                    Log.i(TAG, "MAX_BLACK_STATE_RESET_AFTER_CLOSE package=$expectedPackage bounds=$targetBounds")
                }

                val now = SystemClock.elapsedRealtime()
                getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE).edit()
                    .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                    .putBoolean(MaxBlackContentDetector.KEY_DETECTED, true)
                    .putLong(MaxBlackContentDetector.KEY_DETECTED_AT, now)
                    .putString(
                        AdAutoCloser.KEY_LAST_RESULT,
                        "type=BLACK_MAX_CONTENT package=$expectedPackage taskId=${detectedTarget.taskId} " +
                            "userId=${detectedTarget.userId} window=$targetBounds taskClosed=$closed"
                    )
                    .apply()
                Log.w(
                    TAG,
                    "MAX black content task removal package=$expectedPackage bounds=$targetBounds " +
                        "taskId=${detectedTarget.taskId} userId=${detectedTarget.userId} " +
                        "taskFound=${targetTask != null} success=$closed"
                )
            } finally {
                blackWindowCloseInFlight.remove(closeKey)
            }
        }, "max-black-close-${targetBounds.left}-${targetBounds.top}").start()
    } }
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var blackWatchdogScheduled = false
    @Volatile private var maxWindowScanGeneration = 0L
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
                val scanGeneration = ++maxWindowScanGeneration
                // Query privileged task state first, then snapshot AccessibilityWindowInfo
                // on the service thread. Taking the accessibility snapshot before the
                // task query made the two lists describe different moments; during
                // window transitions this intermittently left one profile unmapped.
                Thread({
                    val tasks = queryVisibleMaxTaskWindows(expectedPackage)
                    visibleMaxTaskWindows = tasks
                    mainHandler.post {
                        if (!blackWatchdogScheduled || !ProfileAdWatchState.isActive(this@AdCloseAccessibilityService)) {
                            Log.d(TAG, "MAX_WINDOW_CAPTURE_SKIP reason=watchdog_inactive_after_task_query")
                            return@post
                        }
                        if (scanGeneration != maxWindowScanGeneration) {
                            Log.d(TAG, "MAX_WINDOW_CAPTURE_SKIP reason=stale_task_snapshot generation=$scanGeneration current=$maxWindowScanGeneration")
                            return@post
                        }

                        if (tasks.isNotEmpty()) {
                            Log.i(TAG, "MAX_TASK_WINDOWS_REFRESHED count=${tasks.size} tasks=${tasks.joinToString { "taskId=${it.taskId}/user=${it.userId}/bounds=${it.bounds}" }}")
                            captureMaxAccessibilityWindows(
                                tasks,
                                expectedPackage,
                                attempt = 0,
                                scanGeneration = scanGeneration
                            )
                        } else {
                            Log.d(TAG, "BLACK_WATCHDOG_WAIT package=$expectedPackage reason=no_visible_max_task")
                        }
                    }
                }, "max-task-window-scan").start()
            }
            mainHandler.postDelayed(this, BLACK_WATCHDOG_INTERVAL_MS)
        }
    }

    /**
     * AccessibilityService.windows can briefly expose only one of two visible
     * MAX windows while Android is updating freeform/profile window state.
     * Retry the snapshot on the main thread before giving up on an unmatched
     * task. Keep the strict bounds/package matching; never guess another window.
     */
    private fun captureMaxAccessibilityWindows(
        tasks: List<MaxTaskWindow>,
        expectedPackage: String,
        attempt: Int,
        scanGeneration: Long,
        accumulatedTargets: MutableMap<String, MaxWindowCaptureTarget> = LinkedHashMap()
    ) {
        if (scanGeneration != maxWindowScanGeneration) {
            Log.d(TAG, "MAX_WINDOW_CAPTURE_SKIP reason=stale_scan_generation generation=$scanGeneration current=$maxWindowScanGeneration")
            return
        }
        val accessibilityWindows = runCatching {
            val allWindows = windows
            val snapshots = allWindows.mapNotNull { window ->
                val bounds = Rect().also(window::getBoundsInScreen)
                val root = runCatching { window.root }.getOrNull()
                val packageName = root?.packageName?.toString()
                Log.i(
                    TAG,
                    "MAX_ACCESSIBILITY_WINDOW windowId=${window.id} type=${window.type} " +
                        "active=${window.isActive} focused=${window.isFocused} " +
                        "package=${packageName ?: "null"} rootAvailable=${root != null} bounds=$bounds"
                )
                if (bounds.isEmpty || (packageName != expectedPackage && root != null)) null
                else MaxAccessibilityWindow(
                    window.id,
                    bounds,
                    packageName,
                    window.type,
                    rootUnavailable = root == null
                )
            }
            Log.i(
                TAG,
                "MAX_ACCESSIBILITY_WINDOWS_SNAPSHOT expectedPackage=$expectedPackage " +
                    "attempt=${attempt + 1} total=${allWindows.size} matching=${snapshots.size}"
            )
            snapshots
        }.onFailure {
            Log.w(TAG, "BLACK_WATCHDOG_WINDOWS_FAILED package=$expectedPackage attempt=${attempt + 1}", it)
        }.getOrDefault(emptyList())

        // Resolve each snapshot only against the task list queried for that
        // same attempt. Preserve successful task-to-window matches across
        // alternating snapshots, but never remap an old window ID to a task
        // whose profile/task identity or bounds changed in a later query.
        val currentTargets = resolveMaxWindowCaptureTargets(tasks, accessibilityWindows)
        currentTargets.forEach { target ->
            accumulatedTargets["${target.taskId}:${target.userId}"] = target
        }
        val targets = tasks.mapNotNull { task ->
            accumulatedTargets["${task.taskId}:${task.userId}"]
                ?.takeIf { it.bounds == task.bounds }
        }
        val missingCount = tasks.size - targets.size
        if (missingCount > 0 && attempt < MAX_ACCESSIBILITY_WINDOW_RETRIES) {
            Log.w(
                TAG,
                "MAX_WINDOW_CAPTURE_RETRY package=$expectedPackage attempt=${attempt + 1} " +
                    "mapped=${targets.size} missing=$missingCount delayMs=$ACCESSIBILITY_WINDOW_RETRY_DELAY_MS"
            )
            // Refresh privileged task identities too. The two MAX tasks can
            // change taskId/profile ownership or freeform bounds while Android
            // is publishing AccessibilityWindowInfo updates.
            mainHandler.postDelayed({
                if (!blackWatchdogScheduled || !ProfileAdWatchState.isActive(this)) {
                    Log.d(TAG, "MAX_WINDOW_CAPTURE_RETRY_CANCELLED reason=watchdog_inactive")
                    return@postDelayed
                }
                if (scanGeneration != maxWindowScanGeneration) {
                    Log.d(TAG, "MAX_WINDOW_CAPTURE_RETRY_CANCELLED reason=stale_generation generation=$scanGeneration current=$maxWindowScanGeneration")
                    return@postDelayed
                }
                Thread({
                    val refreshedTasks = queryVisibleMaxTaskWindows(expectedPackage)
                    mainHandler.post {
                        if (!blackWatchdogScheduled || !ProfileAdWatchState.isActive(this)) {
                            Log.d(TAG, "MAX_WINDOW_CAPTURE_RETRY_CANCELLED reason=watchdog_inactive_after_task_query")
                        } else if (scanGeneration != maxWindowScanGeneration) {
                            Log.d(TAG, "MAX_WINDOW_CAPTURE_RETRY_CANCELLED reason=stale_generation_after_task_query generation=$scanGeneration current=$maxWindowScanGeneration")
                        } else if (refreshedTasks.isEmpty()) {
                            Log.w(TAG, "MAX_WINDOW_CAPTURE_RETRY_STOP reason=no_visible_max_task attempt=${attempt + 2}")
                        } else {
                            visibleMaxTaskWindows = refreshedTasks
                            Log.i(
                                TAG,
                                "MAX_TASK_WINDOWS_REFRESHED_RETRY attempt=${attempt + 2} count=${refreshedTasks.size} " +
                                    "tasks=${refreshedTasks.joinToString { "taskId=${it.taskId}/user=${it.userId}/bounds=${it.bounds}" }}"
                            )
                            captureMaxAccessibilityWindows(
                                refreshedTasks,
                                expectedPackage,
                                attempt + 1,
                                scanGeneration,
                                accumulatedTargets
                            )
                        }
                    }
                }, "max-task-window-retry").start()
            }, ACCESSIBILITY_WINDOW_RETRY_DELAY_MS)
            return
        }

        val mappedTaskKeys = targets.map { "${it.taskId}:${it.userId}" }.toSet()
        val unmappedTasks = tasks.filter { "${it.taskId}:${it.userId}" !in mappedTaskKeys }
        if (targets.isNotEmpty()) {
            Log.i(
                TAG,
                "MAX_WINDOW_CAPTURE_BATCH package=$expectedPackage tasks=${tasks.size} " +
                    "mapped=${targets.size} unmapped=${unmappedTasks.size} snapshots=${attempt + 1}"
            )
            blackContentDetector.scanWindows(
                targets.map {
                    MaxBlackContentDetector.WindowCaptureTarget(
                        it.accessibilityWindowId,
                        Rect(it.bounds),
                        it.taskId,
                        it.userId
                    )
                },
                expectedPackage
            )
        }
        if (unmappedTasks.isNotEmpty()) {
            captureUnmappedMaxTasks(unmappedTasks, expectedPackage)
        }
    }

    /**
     * AccessibilityService.windows is scoped to one Android user. For a real
     * MAX task owned by another profile, capture the composed display through
     * the already-authorized Shizuku shell and analyze only that task's bounds.
     * This is a fallback, not a guessed Accessibility-window association.
     */
    private fun captureUnmappedMaxTasks(tasks: List<MaxTaskWindow>, expectedPackage: String) {
        if (tasks.isEmpty()) return
        if (!profileDisplayCaptureInFlight.compareAndSet(false, true)) {
            Log.d(TAG, "MAX_PROFILE_SCREENSHOT_SKIP reason=in_flight tasks=${tasks.size}")
            return
        }
        Thread({
            try {
                val command = "screencap -p"
                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                val png = process.inputStream.use { it.readBytes() }
                val exitCode = process.waitFor()
                if (exitCode != 0 || png.isEmpty()) {
                    Log.w(TAG, "MAX_PROFILE_SCREENSHOT_FAILED exit=$exitCode bytes=${png.size}")
                    return@Thread
                }
                val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
                if (bitmap == null) {
                    Log.w(TAG, "MAX_PROFILE_SCREENSHOT_DECODE_FAILED bytes=${png.size}")
                    return@Thread
                }
                try {
                    val display = resources.displayMetrics
                    val scaleX = bitmap.width.toFloat() / display.widthPixels.coerceAtLeast(1)
                    val scaleY = bitmap.height.toFloat() / display.heightPixels.coerceAtLeast(1)
                    val targets = tasks.mapNotNull { task ->
                        val scaled = Rect(
                            (task.bounds.left * scaleX).toInt(),
                            (task.bounds.top * scaleY).toInt(),
                            (task.bounds.right * scaleX).toInt(),
                            (task.bounds.bottom * scaleY).toInt()
                        )
                        if (scaled.isEmpty || !Rect(0, 0, bitmap.width, bitmap.height).contains(scaled)) {
                            Log.w(TAG, "MAX_PROFILE_SCREENSHOT_TARGET_INVALID taskId=${task.taskId} userId=${task.userId} bounds=${task.bounds} screenshot=${bitmap.width}x${bitmap.height}")
                            null
                        } else {
                            MaxBlackContentDetector.WindowCaptureTarget(
                                -1, Rect(task.bounds), task.taskId, task.userId
                            ) to scaled
                        }
                    }
                    Log.i(TAG, "MAX_PROFILE_SCREENSHOT_OK package=$expectedPackage tasks=${targets.size} bitmap=${bitmap.width}x${bitmap.height}")
                    blackContentDetector.scanDisplayScreenshot(
                        bitmap,
                        targets.map { (target, scaledBounds) ->
                            MaxBlackContentDetector.DisplayCaptureTarget(target, scaledBounds)
                        },
                        expectedPackage
                    )
                } finally {
                    bitmap.recycle()
                }
            } catch (error: Throwable) {
                Log.e(TAG, "MAX_PROFILE_SCREENSHOT_ERROR package=$expectedPackage", error)
            } finally {
                profileDisplayCaptureInFlight.set(false)
            }
        }, "max-profile-display-screenshot").start()
    }

    private fun resolveMaxWindowCaptureTargets(
        tasks: List<MaxTaskWindow>,
        accessibilityWindows: List<MaxAccessibilityWindow>
    ): List<MaxWindowCaptureTarget> {
        val usedWindowIds = HashSet<Int>()
        return tasks.mapNotNull { task ->
            val taskArea = task.bounds.width().toLong() * task.bounds.height().toLong()
            val match = accessibilityWindows.asSequence()
                .filter {
                    it.id !in usedWindowIds &&
                        (it.packageName == task.packageName ||
                            (it.rootUnavailable && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION))
                }
                .mapNotNull { candidate ->
                    val intersection = Rect(task.bounds)
                    if (!intersection.intersect(candidate.bounds)) return@mapNotNull null
                    val intersectionArea = intersection.width().toLong() * intersection.height().toLong()
                    val candidateArea = candidate.bounds.width().toLong() * candidate.bounds.height().toLong()
                    if (taskArea <= 0L || candidateArea <= 0L) return@mapNotNull null
                    val taskCoverage = intersectionArea.toFloat() / taskArea
                    val windowCoverage = intersectionArea.toFloat() / candidateArea
                    if (taskCoverage < 0.85f || windowCoverage < 0.85f) return@mapNotNull null
                    Triple(candidate, minOf(taskCoverage, windowCoverage), intersectionArea)
                }
                .maxByOrNull { it.second }
            if (match == null) {
                Log.w(TAG, "MAX_WINDOW_CAPTURE_UNMAPPED taskId=${task.taskId} userId=${task.userId} bounds=${task.bounds}")
                null
            } else {
                usedWindowIds.add(match.first.id)
                Log.i(TAG, "MAX_WINDOW_CAPTURE_MAPPED taskId=${task.taskId} userId=${task.userId} windowId=${match.first.id} " +
                    "package=${match.first.packageName ?: "unknown"} rootUnavailable=${match.first.rootUnavailable} " +
                    "taskBounds=${task.bounds} windowBounds=${match.first.bounds}")
                MaxWindowCaptureTarget(
                    task.taskId,
                    task.userId,
                    match.first.id,
                    Rect(match.first.bounds)
                )
            }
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
        val serviceUserId = android.os.Process.myUid() / 100000
        if (!expectedPackage.matches(Regex("[A-Za-z0-9_.]+"))) {
            Log.w(TAG, "MAX_TASK_WINDOWS_QUERY_SKIP reason=invalid_package serviceUserId=$serviceUserId")
            return emptyList()
        }
        if (!Shizuku.pingBinder()) {
            Log.w(TAG, "MAX_TASK_WINDOWS_QUERY_SKIP reason=shizuku_unavailable serviceUserId=$serviceUserId")
            return emptyList()
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "MAX_TASK_WINDOWS_QUERY_SKIP reason=shizuku_permission_missing serviceUserId=$serviceUserId")
            return emptyList()
        }
        return runCatching {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", "dumpsys activity activities"), null, null)
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode != 0) return@runCatching emptyList()
            val blocks = Regex("(?=\\s*\\*?\\s*(?:Task|TaskRecord)\\{)").split(output)
            val discoveredTasks = blocks.mapNotNull { block ->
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

            // The privileged task list is device-wide. Accessibility windows are
            // user-scoped, so a task from another profile may have no matching
            // AccessibilityWindowInfo in this service. Keep every real MAX task:
            // local windows use takeScreenshotOfWindow(), while unmatched profile
            // tasks are checked against their exact screen rectangle using a
            // Shizuku screencap fallback below.
            val serviceUserId = android.os.Process.myUid() / 100000
            val localCount = discoveredTasks.count { it.userId == serviceUserId }
            val foreignCount = discoveredTasks.size - localCount
            Log.i(
                TAG,
                "MAX_TASK_WINDOWS_PROFILE_SCOPE serviceUserId=$serviceUserId " +
                    "discovered=${discoveredTasks.size} local=$localCount " +
                    "foreignFallback=$foreignCount"
            )
            discoveredTasks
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
        val serviceUserId = android.os.Process.myUid() / 100000
        val activeStates = ProfileAdWatchState.activeStates(this)
        Log.i(
            TAG,
            "ACCESSIBILITY_PROFILE_INSTANCE_CONNECTED serviceUserId=$serviceUserId " +
                "uid=${android.os.Process.myUid()} activeProfiles=${activeStates.joinToString { it.userId.toString() }}"
        )
        // A profile service may bind after its ad is already on screen. Start
        // its own watchdog immediately instead of waiting for another window
        // event that might not arrive.
        if (activeStates.isNotEmpty()) {
            observedAdPackage = activeStates.firstNotNullOfOrNull { it.adPackage }
            startBlackWatchdog()
        }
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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Log.w(TAG, "VISUAL_X_WINDOW_CAPTURE_UNSUPPORTED sdk=${Build.VERSION.SDK_INT} required=34")
            return
        }
        val expectedPackage = ProfileAdWatchState.adPackage(this) ?: observedAdPackage
        if (expectedPackage.isNullOrBlank()) return

        val targets = runCatching {
            windows.mapNotNull { window ->
                val root = window.root ?: return@mapNotNull null
                if (root.packageName?.toString() != expectedPackage) return@mapNotNull null
                val bounds = Rect().also(window::getBoundsInScreen)
                if (bounds.isEmpty) null else MaxAccessibilityWindow(window.id, bounds, expectedPackage, window.type, rootUnavailable = false)
            }.distinctBy { it.id }
        }.onFailure { Log.w(TAG, "VISUAL_X_WINDOW_ENUMERATION_FAILED package=$expectedPackage", it) }
            .getOrDefault(emptyList())

        if (targets.isEmpty()) {
            Log.d(TAG, "SCREENSHOT_SKIP source=visual-x reason=no_matching_accessibility_window package=$expectedPackage")
            return
        }
        val requestId = beginSharedScreenshot("visual-x") ?: return
        Log.i(TAG, "VISUAL_X_WINDOW_QUEUE_START package=$expectedPackage count=${targets.size}")
        var finished = false
        lateinit var captureNext: (Int) -> Unit

        fun finish() {
            if (finished) return
            finished = true
            endSharedScreenshot(requestId)
        }

        captureNext = { index ->
            if (finished) {
                Unit
            } else if (index >= targets.size) {
                Log.d(TAG, "VISUAL_X_SCAN_COMPLETE result=not_found scannedWindows=${targets.size}")
                finish()
            } else {
                val target = targets[index]
                try {
                    takeScreenshotOfWindow(
                        target.id,
                        Executor { command -> screenshotHandler.post(command) },
                        object : TakeScreenshotCallback {
                            override fun onSuccess(result: ScreenshotResult) {
                                val buffer = result.hardwareBuffer
                                var found = false
                                try {
                                    val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                    if (hardwareBitmap != null) {
                                        try {
                                            val bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                            if (bitmap != null) {
                                                try {
                                                    val localCenter = findGraphicX(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
                                                    if (localCenter != null) {
                                                        val centerX = localCenter.first + target.bounds.left
                                                        val centerY = localCenter.second + target.bounds.top
                                                        Log.i(TAG, "VISUAL_X_FOUND center=$centerX,$centerY windowId=${target.id} bounds=${target.bounds}")
                                                        dispatchTap(centerX.toFloat(), centerY.toFloat())
                                                        found = true
                                                    } else {
                                                        Log.d(TAG, "VISUAL_X_NOT_FOUND windowId=${target.id} bounds=${target.bounds}")
                                                    }
                                                } finally {
                                                    bitmap.recycle()
                                                }
                                            } else {
                                                Log.w(TAG, "VISUAL_X_BITMAP_CONVERSION_FAILED windowId=${target.id}")
                                            }
                                        } finally {
                                            hardwareBitmap.recycle()
                                        }
                                    } else {
                                        Log.w(TAG, "VISUAL_X_HARDWARE_BITMAP_UNAVAILABLE windowId=${target.id}")
                                    }
                                } catch (error: Throwable) {
                                    Log.w(TAG, "VISUAL_X_ANALYSIS_FAILED windowId=${target.id}", error)
                                } finally {
                                    buffer.close()
                                }
                                if (found) finish()
                                else screenshotHandler.postDelayed({ captureNext(index + 1) }, 1_000L)
                            }

                            override fun onFailure(errorCode: Int) {
                                Log.w(TAG, "VISUAL_X_WINDOW_SCREENSHOT_FAILED windowId=${target.id} code=$errorCode")
                                screenshotHandler.postDelayed({ captureNext(index + 1) }, 1_000L)
                            }
                        }
                    )
                } catch (error: Throwable) {
                    Log.w(TAG, "VISUAL_X_WINDOW_SCREENSHOT_START_FAILED windowId=${target.id}", error)
                    screenshotHandler.postDelayed({ captureNext(index + 1) }, 1_000L)
                }
            }
        }
        screenshotHandler.post { captureNext(0) }
    }

    /** Display-wide screencap is intentionally disabled on Android 10-13. */
    private fun scanForGraphicCloseXAndroid10(roots: List<AccessibilityNodeInfo>) {
        Log.w(TAG, "VISUAL_X_WINDOW_CAPTURE_UNSUPPORTED sdk=${Build.VERSION.SDK_INT} required=34")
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

        // Search only the upper-right portion of this MAX window, not the display.
        val startX = left + (width * 0.55f).toInt()
        val endX = right - maxRadius - 2
        val startY = top + maxRadius + 2
        val endY = top + (height * 0.40f).toInt()
        if (endX <= startX || endY <= startY) return null

        // Coarse radius pass cuts expensive pixel scoring calls.
        // Refine around the strongest coarse candidate at the original resolution.
        // scoreBrightX and all close-X acceptance criteria remain unchanged.
        var bestPoint: Pair<Int, Int>? = null
        var bestRadius = minRadius
        var bestScore = 0
        for (radius in minRadius..maxRadius step 4) {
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
                    cx += 3
                }
                cy += 3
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

        Log.d(TAG, "VISUAL_X_BEST candidate=$bestPoint score=$bestScore coarseRadius=$bestRadius window=$window")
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
        private const val MAX_ACCESSIBILITY_WINDOW_RETRIES = 3
        private const val ACCESSIBILITY_WINDOW_RETRY_DELAY_MS = 200L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_TIMEOUT_MS = 15_000L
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

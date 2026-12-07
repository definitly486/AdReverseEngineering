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
import android.view.accessibility.AccessibilityWindowInfo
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
    private var lastAccessibilityCloseAt = 0L
    private var lastAccessibilityCloseSignature: String? = null
    private var lastChooserDismissAt = 0L
    private var lastBlackScanAt = 0L
    private var lastScreenshotRequestAt = 0L
    private var lastAccessibilityWindowDiagAt = 0L
    private val screenshotLock = Any()
    private var screenshotGeneration = 0L
    private var activeScreenshotGeneration = 0L
    // AccessibilityWindowInfo.id captured only from AppLovinFullscreenActivity events.
    @Volatile private var maxActivityWindowId: Int = UNKNOWN_ACCESSIBILITY_WINDOW_ID
    // Screenshot callbacks and full-frame bitmap conversion must never run on the UI thread.
    private val screenshotThread = HandlerThread("adcoin-screenshot").apply { start() }
    private val screenshotHandler = Handler(screenshotThread.looper)
    // Resolver-tree traversal can block in AccessibilityNodeInfo.getChild().
    // Keep it isolated from the service main looper on its own single worker.
    private val chooserScanThread = HandlerThread("adcoin-chooser-scan").apply { start() }
    private val chooserScanHandler = Handler(chooserScanThread.looper)
    @Volatile private var chooserScanInFlight = false
    private var lastChooserScanRequestedAt = 0L
    @Volatile private var chooserScanGeneration = 0L
    private val blackContentDetector by lazy {
        MaxBlackContentDetector(this, screenshotHandler, { beginSharedScreenshot("black-content") }, ::endSharedScreenshot) { expectedPackage ->
        val prefs = getSharedPreferences(AdAutoCloser.PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
            Log.w(TAG, "MAX_CLOSE_ABORT reason=watch_inactive package=$expectedPackage")
            return@MaxBlackContentDetector
        }

        // Do not apply CLICK_COOLDOWN_MS here. A normal ad-X click may have just
        // updated KEY_LAST_CLICK, but the system-caption close action is separate.
        Log.i(TAG, "MAX_CLOSE_REQUEST package=$expectedPackage")
        mainHandler.post {
            if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
                Log.w(TAG, "MAX_CLOSE_ABORT reason=watch_inactive_before_system_close package=$expectedPackage")
                return@post
            }
            // Close the MAX freeform window only through Android's own caption
            // close control. Never remove an Activity task/stack as a fallback.
            var attempt = 0
            var acceptedAny = false
            val finishCloseAttempt = {
                val now = SystemClock.elapsedRealtime()
                prefs.edit()
                    .putLong(AdAutoCloser.KEY_LAST_CLICK, now)
                    .putBoolean(MaxBlackContentDetector.KEY_DETECTED, true)
                    .putLong(MaxBlackContentDetector.KEY_DETECTED_AT, now)
                    .putString(
                        AdAutoCloser.KEY_LAST_RESULT,
                        "type=BLACK_MAX_CONTENT package=$expectedPackage systemWindowCloseAccepted=$acceptedAny attempts=$attempt"
                    )
                    .apply()
                Log.w(TAG, "MAX black content system-window close finished package=$expectedPackage accepted=$acceptedAny attempts=$attempt")
            }
            val retryClose = object : Runnable {
                override fun run() {
                    if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
                        Log.w(TAG, "SYSTEM_WINDOW_CLOSE_ABORT reason=watch_inactive package=$expectedPackage")
                        finishCloseAttempt()
                        return
                    }
                    val stillVisible = isMaxAccessibilityWindowVisible(expectedPackage)
                    if (!stillVisible) {
                        Log.i(TAG, "SYSTEM_WINDOW_CLOSE_VERIFIED package=$expectedPackage attempts=$attempt")
                        finishCloseAttempt()
                        return
                    }
                    if (attempt >= SYSTEM_WINDOW_CLOSE_MAX_ATTEMPTS) {
                        Log.w(TAG, "SYSTEM_WINDOW_CLOSE_UNVERIFIED package=$expectedPackage accepted=$acceptedAny attempts=$attempt")
                        finishCloseAttempt()
                        return
                    }
                    attempt++
                    val accepted = clickSystemWindowCloseButton(expectedPackage)
                    acceptedAny = acceptedAny || accepted
                    Log.i(TAG, "SYSTEM_WINDOW_CLOSE_ATTEMPT package=$expectedPackage attempt=$attempt accepted=$accepted stillVisible=$stillVisible")
                    mainHandler.postDelayed(this, SYSTEM_WINDOW_CLOSE_RETRY_DELAY_MS)
                }
            }
            retryClose.run()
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
                val targetWindowId = maxActivityWindowId
                val targetWindow = findMaxActivityWindow(expectedPackage)
                val root = targetWindow?.root
                if (targetWindowId != UNKNOWN_ACCESSIBILITY_WINDOW_ID && root != null) {
                    Log.d(TAG, "BLACK_WATCHDOG_SCAN package=$expectedPackage windowId=$targetWindowId layer=${targetWindow.layer}")
                    blackContentDetector.scan(listOf(root), expectedPackage)
                } else {
                    Log.d(TAG, "BLACK_WATCHDOG_WAIT package=$expectedPackage reason=max_window_not_identified windowId=$targetWindowId")
                    logAccessibilityWindows("watchdog_wait", targetWindowId)
                }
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

    // Serialize both screenshot paths; Android rate-limits takeScreenshot().
    private fun beginSharedScreenshot(source: String): Long? {
        val now = SystemClock.elapsedRealtime()
        val generation = synchronized(screenshotLock) {
            if (activeScreenshotGeneration != 0L) {
                Log.d(TAG, "SCREENSHOT_SKIP source=$source reason=in_flight generation=$activeScreenshotGeneration")
                return null
            }
            val elapsed = now - lastScreenshotRequestAt
            if (elapsed < SCREENSHOT_MIN_INTERVAL_MS) {
                Log.d(TAG, "SCREENSHOT_SKIP source=$source reason=rate_limited elapsedMs=$elapsed minIntervalMs=$SCREENSHOT_MIN_INTERVAL_MS")
                return null
            }
            (++screenshotGeneration).also {
                activeScreenshotGeneration = it
                lastScreenshotRequestAt = now
            }
        }
        mainHandler.postDelayed({
            val expired = synchronized(screenshotLock) {
                if (activeScreenshotGeneration == generation) {
                    activeScreenshotGeneration = 0L
                    true
                } else false
            }
            if (expired) Log.w(TAG, "SCREENSHOT_TIMEOUT generation=$generation source=$source timeoutMs=$SCREENSHOT_TIMEOUT_MS")
        }, SCREENSHOT_TIMEOUT_MS)
        Log.d(TAG, "SCREENSHOT_REQUEST source=$source generation=$generation")
        return generation
    }

    private fun endSharedScreenshot(generation: Long) {
        val released = synchronized(screenshotLock) {
            if (activeScreenshotGeneration == generation) {
                activeScreenshotGeneration = 0L
                true
            } else false
        }
        if (released) Log.d(TAG, "SCREENSHOT_RELEASE generation=$generation")
        else Log.d(TAG, "SCREENSHOT_LATE_CALLBACK generation=$generation active=$activeScreenshotGeneration")
    }

    private fun findMaxActivityWindow(expectedPackage: String): AccessibilityWindowInfo? {
        val previousId = maxActivityWindowId
        return runCatching {
            val candidates = windows.mapNotNull { window ->
                val root = window.root ?: return@mapNotNull null
                if (root.packageName?.toString() != expectedPackage) return@mapNotNull null
                val bounds = Rect().also(root::getBoundsInScreen)
                Triple(window, root, bounds)
            }

            // Prefer the exact ID learned from an AppLovinFullscreenActivity event.
            val exact = candidates.firstOrNull { it.first.id == previousId }
            val titleMatches = candidates.filter { candidate ->
                val title = candidate.first.title?.toString().orEmpty()
                title.contains(MAX_ACTIVITY_CLASS, ignoreCase = true) ||
                    title.contains("AppLovin", ignoreCase = true)
            }
            val focusedMatches = candidates.filter { (window, _, bounds) ->
                window.isActive && window.isFocused && !bounds.isEmpty
            }
            // Freeform can recycle/reorder window IDs during transitions.
            // A stale tracked ID must not outrank the sole currently focused app window.
            val preferFocused = focusedMatches.size == 1 &&
                (exact == null || !exact.first.isActive || !exact.first.isFocused)
            val selectionReason = when {
                preferFocused -> "unique_active_focused"
                exact != null -> "tracked_id"
                titleMatches.size == 1 -> "title_match"
                focusedMatches.size == 1 -> "unique_active_focused"
                else -> "unresolved"
            }
            val selected = when {
                preferFocused -> focusedMatches.single()
                exact != null -> exact
                titleMatches.size == 1 -> titleMatches.single()
                focusedMatches.size == 1 -> focusedMatches.single()
                else -> null
            } ?: run {
                Log.w(
                    TAG,
                    "MAX_WINDOW_UNRESOLVED package=$expectedPackage previousId=$previousId " +
                        "packageWindows=${candidates.size} titleMatches=${titleMatches.size} " +
                        "activeFocusedMatches=${focusedMatches.size}"
                )
                return@runCatching null
            }

            val window = selected.first
            if (window.id != previousId) {
                maxActivityWindowId = window.id
                Log.w(
                    TAG,
                    "MAX_WINDOW_REBOUND package=$expectedPackage oldId=$previousId newId=${window.id} " +
                        "reason=$selectionReason " +
                        "title=${window.title} layer=${window.layer} bounds=${selected.third}"
                )
            }
            window
        }.onFailure {
            Log.w(TAG, "MAX_WINDOW_LOOKUP_FAILED package=$expectedPackage previousId=$previousId", it)
        }.getOrNull()
    }

    private fun logAccessibilityWindows(reason: String, targetWindowId: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAccessibilityWindowDiagAt < ACCESSIBILITY_WINDOW_DIAG_INTERVAL_MS) return
        lastAccessibilityWindowDiagAt = now

        runCatching {
            val currentWindows = windows
            Log.w(TAG, "ACCESSIBILITY_WINDOWS_BEGIN reason=$reason targetWindowId=$targetWindowId count=${currentWindows.size}")
            currentWindows.forEach { window ->
                val root = runCatching { window.root }.getOrNull()
                val bounds = Rect()
                if (root != null) runCatching { root.getBoundsInScreen(bounds) }
                Log.w(
                    TAG,
                    "ACCESSIBILITY_WINDOW reason=$reason id=${window.id} target=${window.id == targetWindowId} " +
                        "type=${window.type} layer=${window.layer} active=${window.isActive} focused=${window.isFocused} " +
                        "title=${window.title} package=${root?.packageName} class=${root?.className} bounds=$bounds"
                )
            }
            Log.w(TAG, "ACCESSIBILITY_WINDOWS_END reason=$reason targetWindowId=$targetWindowId")
        }.onFailure {
            Log.w(TAG, "ACCESSIBILITY_WINDOWS_FAILED reason=$reason targetWindowId=$targetWindowId", it)
        }
    }

    private fun isMaxAccessibilityWindowVisible(expectedPackage: String): Boolean {
        val targetId = maxActivityWindowId
        if (targetId == UNKNOWN_ACCESSIBILITY_WINDOW_ID) {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_VERIFY_BLOCKED reason=max_window_id_unknown package=$expectedPackage")
            // Unknown is not proof that MAX disappeared. Keep the retry flow
            // unverified rather than falsely reporting a successful close.
            return true
        }
        return runCatching { findMaxActivityWindow(expectedPackage) != null }
            .onFailure {
                Log.w(TAG, "SYSTEM_WINDOW_CLOSE_VERIFY_FAILED package=$expectedPackage windowId=$targetId", it)
            }.getOrDefault(true)
    }

    /**
     * Click the Android freeform-window caption close button, not the ad's
     * own creative close icon. The system caption belongs to another
     * accessibility window and sits immediately above the MAX content bounds.
     */
    private fun clickSystemWindowCloseButton(expectedPackage: String): Boolean {
        // Bind the search to the exact MAX accessibility window. System caption
        // controls belonging to other app windows (including MainActivity) are excluded.
        val targetWindowId = maxActivityWindowId
        if (targetWindowId == UNKNOWN_ACCESSIBILITY_WINDOW_ID) {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_BLOCKED reason=max_window_id_unknown package=$expectedPackage")
            return false
        }
        val maxWindow = findMaxActivityWindow(expectedPackage)
        if (maxWindow == null) {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_BLOCKED reason=tracked_max_window_missing package=$expectedPackage windowId=$targetWindowId")
            return false
        }
        val maxRoot = maxWindow.root ?: return false
        val maxBounds = Rect().also(maxRoot::getBoundsInScreen)
        if (maxBounds.isEmpty) return false
        val maxLayer = maxWindow.layer
        val density = resources.displayMetrics.density
        val captionLeft = maxBounds.right - (72f * density).toInt()
        val captionRight = maxBounds.right + (32f * density).toInt()
        val captionTop = maxBounds.top - (24f * density).toInt()
        val captionBottom = maxBounds.top + (72f * density).toInt()
        val anotherAppAboveCaption = runCatching {
            windows.any { window ->
                if (window.id == maxWindow.id || window.layer <= maxLayer) {
                    false
                } else {
                    val root = window.root
                    val pkg = root?.packageName?.toString()
                    val bounds = Rect().also(window::getBoundsInScreen)
                    pkg != null && pkg != "com.android.systemui" &&
                        bounds.right >= captionLeft && bounds.left <= captionRight &&
                        bounds.bottom >= captionTop && bounds.top <= captionBottom
                }
            }
        }.onFailure {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_SCAN_FAILED reason=caption_overlap_check package=$expectedPackage", it)
        }.getOrDefault(true)
        if (anotherAppAboveCaption) {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_BLOCKED reason=another_app_above_max_caption package=$expectedPackage maxBounds=$maxBounds maxLayer=$maxLayer")
            return false
        }
        val candidates = runCatching {
            windows.mapNotNull { window ->
                if (window.id == maxWindow.id || window.layer <= maxLayer) return@mapNotNull null
                val root = window.root ?: return@mapNotNull null
                if (root.packageName?.toString() == expectedPackage) return@mapNotNull null
                val windowBounds = Rect().also(window::getBoundsInScreen)
                if (windowBounds.isEmpty ||
                    windowBounds.right < captionLeft ||
                    windowBounds.left > captionRight ||
                    windowBounds.bottom < captionTop ||
                    windowBounds.top > captionBottom
                ) return@mapNotNull null
                root
            }
        }.onFailure {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_SCAN_FAILED reason=window_enumeration package=$expectedPackage", it)
        }.getOrDefault(emptyList())
        Log.d(
            TAG,
            "SYSTEM_WINDOW_CLOSE_SCOPE package=$expectedPackage maxBounds=$maxBounds maxLayer=$maxLayer candidates=${candidates.size} caption=[$captionLeft,$captionTop-$captionRight,$captionBottom]"
        )
        for (root in candidates) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                val label = listOfNotNull(
                    node.text?.toString(),
                    node.contentDescription?.toString(),
                    node.viewIdResourceName
                ).joinToString(" ").lowercase()
                val closeLabel = label.contains("close") ||
                    label.contains("закрыть") ||
                    label.contains("close_window") ||
                    label.contains("closewindow") ||
                    label.trim() in setOf("x", "×", "✕", "✖")
                val bounds = Rect().also(node::getBoundsInScreen)
                val belongsToMaxCaption = !bounds.isEmpty &&
                    bounds.centerX() in captionLeft..captionRight &&
                    bounds.centerY() in captionTop..captionBottom
                if (node.isVisibleToUser && node.isEnabled && closeLabel && belongsToMaxCaption) {
                    val clicked = clickNodeOrParent(node)
                    Log.i(
                        TAG,
                        "SYSTEM_WINDOW_CLOSE_CANDIDATE package=$expectedPackage label=$label bounds=$bounds maxBounds=$maxBounds maxLayer=$maxLayer clicked=$clicked"
                    )
                    if (clicked) return true
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let(queue::add)
                }
            }
        }

        // If SystemUI does not expose a caption node, tap only the known MAX
        // caption position. Never tap if another app window overlays this point.
        val tapX = maxBounds.right - 55f * density
        val tapY = maxBounds.top + 55f * density
        val display = resources.displayMetrics
        val anotherAppAboveMax = runCatching {
            windows.any { window ->
                if (window.id == maxWindow.id || window.layer <= maxLayer) {
                    false
                } else {
                    val root = window.root
                    val pkg = root?.packageName?.toString()
                    val bounds = Rect().also(window::getBoundsInScreen)
                    pkg != null && pkg != "com.android.systemui" &&
                        bounds.contains(tapX.toInt(), tapY.toInt())
                }
            }
        }.onFailure {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_SCAN_FAILED reason=overlap_check package=$expectedPackage", it)
        }.getOrDefault(true)
        if (anotherAppAboveMax) {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_TAP_BLOCKED reason=another_app_above_max package=$expectedPackage x=${tapX.toInt()} y=${tapY.toInt()} maxLayer=$maxLayer")
            return false
        }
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
                            "type=BLACK_MAX_CONTENT systemWindowCloseTap=x:${tapX.toInt()},y=${tapY.toInt()} dispatched=true"
                        )
                        .apply()
                    Log.i(TAG, "SYSTEM_WINDOW_CLOSE_TAP_COMPLETED package=$expectedPackage x=${tapX.toInt()} y=${tapY.toInt()} maxBounds=$maxBounds maxLayer=$maxLayer")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Log.w(TAG, "SYSTEM_WINDOW_CLOSE_TAP_CANCELLED package=$expectedPackage x=${tapX.toInt()} y=${tapY.toInt()} maxBounds=$maxBounds")
                }
            }, mainHandler)
            Log.i(TAG, "SYSTEM_WINDOW_CLOSE_TAP_DISPATCH package=$expectedPackage accepted=$accepted x=${tapX.toInt()} y=${tapY.toInt()} maxBounds=$maxBounds maxLayer=$maxLayer")
            if (accepted) return true
        } else {
            Log.w(TAG, "SYSTEM_WINDOW_CLOSE_TAP_OUT_OF_BOUNDS package=$expectedPackage x=$tapX y=$tapY display=${display.widthPixels}x${display.heightPixels} maxBounds=$maxBounds")
        }
        Log.d(TAG, "SYSTEM_WINDOW_CLOSE_NOT_FOUND package=$expectedPackage maxBounds=$maxBounds maxLayer=$maxLayer scopedSystemWindows=${candidates.size}")
        return false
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
            maxActivityWindowId = UNKNOWN_ACCESSIBILITY_WINDOW_ID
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

        val eventClass = event.className?.toString().orEmpty()
        val eventPackage = event.packageName?.toString()
        if (eventPackage == "com.pavloffmedev.dcn" &&
            eventClass == MAX_ACTIVITY_CLASS &&
            event.windowId != UNKNOWN_ACCESSIBILITY_WINDOW_ID
        ) {
            maxActivityWindowId = event.windowId
            Log.i(TAG, "MAX_ACCESSIBILITY_WINDOW_TRACKED windowId=${event.windowId} eventType=${event.eventType} package=$eventPackage class=$eventClass")
            logAccessibilityWindows("max_event", event.windowId)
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
        if (expectedPackage != null) {
            val targetWindowId = maxActivityWindowId
            val targetWindow = findMaxActivityWindow(expectedPackage)
            targetWindow?.root?.let(roots::add)
            if (roots.isEmpty()) {
                Log.d(TAG, "AD_WINDOW_WAIT package=$expectedPackage reason=max_activity_window_not_identified windowId=$targetWindowId eventClass=$eventClass")
            }
        }

        if (expectedPackage == null) {
            Log.v(TAG, "armed; waiting to identify ad package")
            return
        }

        if (eventClass == MAX_ACTIVITY_CLASS || roots.isNotEmpty()) {
            startBlackWatchdog()
        }

        // Resolver inspection runs off the main looper: getChild() may wait
        // synchronously for a remote Accessibility provider.
        scheduleOpenWithChooserScan(prefs, now)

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
            val adWindowBounds = Rect().also(root::getBoundsInScreen)
            if (adWindowBounds.isEmpty) {
                Log.d(TAG, "AD_BUTTON_SCAN_SKIP reason=empty_ad_window_bounds")
                continue
            }
            val result = findFirstTarget(root, adWindowBounds) ?: continue
            val (node, isGooglePlay) = result
            val rect = Rect().also(node::getBoundsInScreen)
            val label = describe(node)
            val closeSignature = rect.flattenToString() + "|" + label
            if (!isGooglePlay &&
                closeSignature == lastAccessibilityCloseSignature &&
                now - lastAccessibilityCloseAt < ACCESSIBILITY_CLOSE_REPEAT_GUARD_MS
            ) {
                Log.d(TAG, "AD_CLOSE_REPEAT_SUPPRESSED label=$label bounds=$rect ageMs=" + (now - lastAccessibilityCloseAt))
                continue
            }

            val clicked = clickNodeOrParent(node, adWindowBounds)
            if (clicked && !isGooglePlay) {
                lastAccessibilityCloseSignature = closeSignature
                lastAccessibilityCloseAt = now
            }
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
        val screenshotGeneration = beginSharedScreenshot("visual-x") ?: return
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
                            endSharedScreenshot(screenshotGeneration)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        endSharedScreenshot(screenshotGeneration)
                        Log.w(TAG, "SCREENSHOT_FAILED source=visual-x code=$errorCode")
                    }
                }
            )
        }.onFailure {
            endSharedScreenshot(screenshotGeneration)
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
        val screenshotGeneration = beginSharedScreenshot("visual-x-android10") ?: return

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
                mainHandler.post { endSharedScreenshot(screenshotGeneration) }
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
     * Schedule resolver detection away from the service main looper. Only one
     * scan may run at a time: if a remote provider stalls in getChild(), it
     * can occupy this worker but cannot freeze onAccessibilityEvent().
     */
    private fun scheduleOpenWithChooserScan(
        prefs: android.content.SharedPreferences,
        now: Long
    ) {
        if (chooserScanInFlight ||
            now - lastChooserScanRequestedAt < CHOOSER_SCAN_INTERVAL_MS
        ) return

        chooserScanInFlight = true
        lastChooserScanRequestedAt = now
        val generation = ++chooserScanGeneration
        Log.d(TAG, "OPEN_WITH_CHOOSER_SCAN_START generation=$generation")

        chooserScanHandler.post {
            val bounds = runCatching { findOpenWithChooserBounds() }
                .onFailure {
                    Log.w(TAG, "OPEN_WITH_CHOOSER_SCAN_FAILED generation=$generation", it)
                }.getOrNull()

            mainHandler.post {
                chooserScanInFlight = false
                if (generation != chooserScanGeneration) return@post
                if (!prefs.getBoolean(AdAutoCloser.KEY_ACTIVE, false)) {
                    Log.d(TAG, "OPEN_WITH_CHOOSER_SCAN_IGNORED reason=watch_inactive generation=$generation")
                    return@post
                }
                if (bounds == null) {
                    Log.d(TAG, "OPEN_WITH_CHOOSER_SCAN_END generation=$generation found=false")
                    return@post
                }

                // Dismiss Android's resolver directly instead of tapping behind it.
                // This avoids selecting an app or sending an accidental tap to the ad.
                val dismissNow = SystemClock.elapsedRealtime()
                if (dismissNow - lastChooserDismissAt >= CHOOSER_DISMISS_COOLDOWN_MS) {
                    lastChooserDismissAt = dismissNow
                    val dismissed = performGlobalAction(GLOBAL_ACTION_BACK)
                    Log.i(TAG, "OPEN_WITH_CHOOSER detected bounds=$bounds dismissBack=$dismissed")
                    prefs.edit()
                        .putString(
                            AdAutoCloser.KEY_LAST_RESULT,
                            "type=OPEN_WITH_CHOOSER_DISMISSED back=$dismissed bounds=$bounds"
                        )
                        .apply()
                }
                Log.d(TAG, "OPEN_WITH_CHOOSER_SCAN_END generation=$generation found=true")
            }
        }
    }

    /**
     * Finds Android's app resolver sheet by its heading. Search all visible
     * windows, with strict bounds on traversal work. All calls to Accessibility
     * nodes in this method happen on chooserScanThread, never on the main looper.
     */
    private fun findOpenWithChooserBounds(): Rect? {
        val rootsToInspect = ArrayList<AccessibilityNodeInfo>(8)
        runCatching {
            rootInActiveWindow?.let(rootsToInspect::add)
            windows.forEach { window ->
                if (rootsToInspect.size < CHOOSER_SCAN_MAX_ROOTS) {
                    window.root?.let(rootsToInspect::add)
                }
            }
        }.onFailure {
            Log.w(TAG, "cannot enumerate system chooser windows", it)
        }

        val deadline = SystemClock.elapsedRealtime() + CHOOSER_SCAN_BUDGET_MS
        var visited = 0
        for (root in rootsToInspect) {
            val rootBounds = Rect().also(root::getBoundsInScreen)
            val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            queue.add(root to 0)

            while (queue.isNotEmpty()) {
                if (visited >= CHOOSER_SCAN_MAX_NODES ||
                    SystemClock.elapsedRealtime() >= deadline
                ) {
                    Log.w(
                        TAG,
                        "OPEN_WITH_CHOOSER_SCAN_LIMIT visited=$visited roots=${rootsToInspect.size} " +
                            "maxNodes=$CHOOSER_SCAN_MAX_NODES budgetMs=$CHOOSER_SCAN_BUDGET_MS"
                    )
                    return null
                }

                val (node, depth) = queue.removeFirst()
                visited++
                val label = listOfNotNull(
                    node.text?.toString(),
                    node.contentDescription?.toString()
                ).joinToString(" ").lowercase()
                val isOpenWithHeading =
                    label.contains("открыть с помощью приложения") ||
                    label.contains("открыть с помощью") ||
                    label.contains("open with")
                if (node.isVisibleToUser && isOpenWithHeading) {
                    return rootBounds.takeUnless { it.isEmpty }
                }

                if (depth < CHOOSER_SCAN_MAX_DEPTH) {
                    val childCount = node.childCount
                    for (i in 0 until childCount) {
                        if (visited + queue.size >= CHOOSER_SCAN_MAX_NODES ||
                            SystemClock.elapsedRealtime() >= deadline
                        ) break
                        node.getChild(i)?.let { queue.add(it to depth + 1) }
                    }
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
    private fun findFirstTarget(
        root: AccessibilityNodeInfo,
        adWindowBounds: Rect
    ): Pair<AccessibilityNodeInfo, Boolean>? {
        if (adWindowBounds.isEmpty) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        val now = SystemClock.elapsedRealtime()
        val aggressive = (now - armedAt) > AGGRESSIVE_AFTER_MS
        var fallbackTopRight: AccessibilityNodeInfo? = null

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()

            val nodeBounds = Rect().also(node::getBoundsInScreen)
            val nodeCenterInsideAd = !nodeBounds.isEmpty &&
                adWindowBounds.contains(nodeBounds.centerX(), nodeBounds.centerY())

            // Some SDKs expose a decor/root hierarchy whose nodes extend beyond
            // the actual ad surface. Never consider a candidate outside this ad window.
            if (node.isVisibleToUser && node.isEnabled && nodeCenterInsideAd) {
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

    private fun clickNodeOrParent(
        node: AccessibilityNodeInfo,
        allowedBounds: Rect? = null
    ): Boolean {
        fun isInsideAllowedWindow(candidate: AccessibilityNodeInfo): Boolean {
            if (allowedBounds == null) return true
            val bounds = Rect().also(candidate::getBoundsInScreen)
            return !bounds.isEmpty &&
                allowedBounds.contains(bounds.centerX(), bounds.centerY())
        }

        if (node.isClickable && node.isEnabled && isInsideAllowedWindow(node) &&
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) {
            return true
        }

        var parent = node.parent
        repeat(5) {
            if (parent == null) return false
            if (parent.isClickable && parent.isEnabled && isInsideAllowedWindow(parent) &&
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
        chooserScanGeneration++
        chooserScanThread.quitSafely()
        screenshotThread.quitSafely()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "AdCoin.AccessClose"
        private const val MAX_ACTIVITY_CLASS = "com.applovin.adview.AppLovinFullscreenActivity"
        private const val UNKNOWN_ACCESSIBILITY_WINDOW_ID = -1
        private const val CLICK_COOLDOWN_MS = 800L
        private const val ACCESSIBILITY_CLOSE_REPEAT_GUARD_MS = 5_000L
        private const val TREE_DUMP_INTERVAL_MS = 2000L
        private const val VISUAL_SCAN_INTERVAL_MS = 1200L
        private const val BLACK_SCAN_INTERVAL_MS = 5_000L
        private const val BLACK_WATCHDOG_INTERVAL_MS = 5_000L
        private const val ACCESSIBILITY_WINDOW_DIAG_INTERVAL_MS = 2_000L
        private const val SCREENSHOT_MIN_INTERVAL_MS = 5_000L
        private const val SCREENSHOT_TIMEOUT_MS = 15_000L
        private const val SYSTEM_WINDOW_CLOSE_MAX_ATTEMPTS = 3
        private const val SYSTEM_WINDOW_CLOSE_RETRY_DELAY_MS = 900L
        private const val SYSTEM_CAPTION_SEARCH_HEIGHT_PX = 120
        private const val SYSTEM_CAPTION_RIGHT_AREA_PX = 180
        private const val CHOOSER_DISMISS_COOLDOWN_MS = 1200L
        private const val CHOOSER_SCAN_INTERVAL_MS = 1500L
        private const val CHOOSER_SCAN_BUDGET_MS = 650L
        private const val CHOOSER_SCAN_MAX_NODES = 180
        private const val CHOOSER_SCAN_MAX_DEPTH = 14
        private const val CHOOSER_SCAN_MAX_ROOTS = 8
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


package com.example.overlaylab

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Accessibility state machine for native views and WebView/virtual-DOM screens.
 *
 * TYPE_VIEW_SCROLLED is intentionally ignored so scrolling does not hide the overlay.
 * Screens that expose no useful accessibility nodes cannot be classified reliably.
 */
class TriggerAccessibilityService : AccessibilityService() {

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        private const val ANDROID = "android"

        private const val SCAN_INTERVAL_MS = 80L
        private const val TRAILING_SCAN_DELAY_MS = 80L
        private const val MAX_SCAN_WALL_TIME_MS = 30L
        private const val HIDE_GRACE_MS = 1_000L
        private const val RECENT_INTERACTION_MS = 1_500L
        private const val MAX_SCAN_NODES = 500
        private const val MAX_SCAN_DEPTH = 30
        private const val MAX_LOG_LINES = 400
        private const val IME_REFRESH_MS = 5_000L

        // After entering the app or tapping something, re-check the screen a few times
        // because WebViews publish their tabs/headings to accessibility late.
        private val FOLLOW_UP_DELAYS_MS = longArrayOf(100L, 300L, 700L, 1_500L)

        // The trigger must be missing from a fully-read screen for this long before hiding.
        private const val ABSENT_CONFIRM_MS = 300L
        private const val ABSENT_CONFIRM_TRUNCATED_MS = 1_000L

        // Returning to the app this soon after leaving it (Home / Recents) while the
        // overlay was up brings the overlay straight back.
        private const val RESTORE_WINDOW_MS = 5 * 60_000L
        private const val MIN_TREE_NODES = 8

        private val BACK_LABELS =
            listOf("navigate up", "go back", "back", "close", "previous", "return")

        // Labels that are just an arrow character (exact match only, so a dropdown's
        // "arrow down" / "expand" icon is never mistaken for a back button).
        private val ARROW_GLYPHS = setOf("←", "‹", "<", "〈", "❮", "⟵", "«")

        /**
         * The running accessibility service, or null. OverlayService uses it to create the
         * overlay as an accessibility overlay window, which Android treats as trusted:
         * fully opaque and still touch-through.
         */
        @Volatile
        var instance: TriggerAccessibilityService? = null

        private val logLines = ArrayList<String>()
        private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

        @Synchronized
        fun dumpDebugLog(): String = logLines.joinToString("\n")

        @Synchronized
        fun clearDebugLog() {
            logLines.clear()
        }

        @Synchronized
        private fun appendLog(line: String) {
            if (logLines.size >= MAX_LOG_LINES) logLines.removeAt(0)
            logLines.add(clock.format(Date()) + " " + line)
        }
    }

    private data class WindowState(
        var triggerPresent: Boolean = false,
        var triggerSelected: Boolean = false,
        var otherSelected: Boolean = false,
        var triggerHeading: Boolean = false,
        var otherHeading: Boolean = false,
        var focusedTrigger: Boolean = false,
        var nodeCount: Int = 0,
        // True when the walk stopped early (node/time/depth/child limits), so "not found"
        // can not be trusted as "not on screen".
        var truncated: Boolean = false
    )

    private val handler = Handler(Looper.getMainLooper())
    private val prefs: SharedPreferences by lazy { OverlayPrefs.of(this) }

    private var pendingShow: Runnable? = null
    private var pendingPackage: String? = null
    private var trailingScan: Runnable? = null
    private val followUps = ArrayList<Runnable>()
    private var absentSince = 0L

    // True once a scan has positively seen the trigger screen (selected tab / title)
    // since the overlay was shown, i.e. this app exposes that signal to accessibility.
    private var triggerSignalSeen = false

    private var restorePackage: String? = null
    private var restoreAt = 0L

    private var activeTargetPackage: String? = null
    private var overlayShownAt = 0L

    private var lastScanAt = 0L
    private var lastInteractionAt = 0L
    private var lastContentMatchAt = 0L
    private var lastObservedRootPackage: String? = null

    private var homePackage: String? = null
    private var inputMethodPackages: Set<String> = emptySet()
    private var imeRefreshedAt = 0L

    // SharedPreferences keeps listeners in a weak set, so this must stay referenced.
    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == OverlayPrefs.KEY_IMAGE_VERSION ||
                key == OverlayPrefs.KEY_WIDTH_DP ||
                key == OverlayPrefs.KEY_HEIGHT_DP
            ) {
                OverlayBitmapCache.preloadForAutoTrigger(this)
            }
        }

    /** Window manager used to add the trusted accessibility overlay window. */
    fun overlayWindowManager(): WindowManager =
        getSystemService(WINDOW_SERVICE) as WindowManager

    private fun autoTriggerEnabled(): Boolean =
        prefs.getBoolean(OverlayPrefs.KEY_AUTO_TRIGGER, false)

    private fun triggerText(): String =
        prefs.getString(
            OverlayPrefs.KEY_TRIGGER_BUTTON_TEXT,
            OverlayPrefs.DEFAULT_TRIGGER_BUTTON_TEXT
        )?.trim().orEmpty()

    private fun targetFilter(): String =
        prefs.getString(OverlayPrefs.KEY_TARGET_PACKAGE_FILTER, "")?.trim().orEmpty()

    private fun hideOnNavigation(): Boolean =
        prefs.getBoolean(
            OverlayPrefs.KEY_AUTO_HIDE_NAV_CHANGE,
            OverlayPrefs.DEFAULT_AUTO_HIDE_NAV_CHANGE
        )

    private fun hideOnAppExit(): Boolean =
        prefs.getBoolean(
            OverlayPrefs.KEY_AUTO_HIDE_APP_EXIT,
            OverlayPrefs.DEFAULT_AUTO_HIDE_APP_EXIT
        )

    private fun debugEnabled(): Boolean =
        prefs.getBoolean(OverlayPrefs.KEY_DEBUG_LOG, false)

    private inline fun log(message: () -> String) {
        if (debugEnabled()) appendLog(message())
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        homePackage = runCatching {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
        }.getOrNull()

        refreshInputMethods()

        instance = this
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)

        // Decode the image now so the overlay can appear the instant a trigger fires.
        OverlayBitmapCache.preloadForAutoTrigger(this)

        log { "SERVICE connected home=$homePackage" }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        cancelPendingShow()
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefsListener) }
        // The system removes this service's overlay window with it; stop the service
        // that was holding the view so no stale notification is left behind.
        if (instance === this && OverlayService.isRunning && activeTargetPackage != null) {
            stopService(Intent(this, OverlayService::class.java))
        }
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return

        val pkg = event.packageName?.toString()

        // Ignore our own overlay before checking the root window. It must never
        // be mistaken for the app that the user has exited.
        if (pkg == packageName) return

        // Keyboard windows are also excluded from exit detection.
        if (pkg != null && isKeyboardPackage(pkg)) return

        // Exit detection deliberately runs before SystemUI/home exclusions.
        // Home and Recents are the events that must stop an active triggered overlay.
        handleExitSignals(event, pkg)

        if (pkg == null || isIgnoredNonExitPackage(pkg)) return

        if (!autoTriggerEnabled()) {
            cancelPendingShow()
            return
        }

        val needle = triggerText()
        if (needle.isBlank()) {
            cancelPendingShow()
            return
        }

        if (!matchesTargetFilter(pkg)) return

        // A scheduled SHOW has priority over the WebView event stream. In particular,
        // content-change/focus storms must not keep doing accessibility tree work.
        if (pendingPackage != null && (
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED
            )
        ) {
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                handleClick(event, pkg, needle)
            }

            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED -> {
                lastInteractionAt = SystemClock.uptimeMillis()
                scanActiveWindowThrottled(pkg, needle)
            }

            AccessibilityEvent.TYPE_VIEW_SELECTED -> {
                lastInteractionAt = SystemClock.uptimeMillis()
                handleSelection(event, pkg, needle)
                scanActiveWindowThrottled(pkg, needle)
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                scanActiveWindowThrottled(pkg, needle)
            }

            // Scrolling is never treated as a navigation event.
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> Unit
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.action == KeyEvent.ACTION_UP &&
            trackedTargetPackage() != null &&
            hideOnAppExit()
        ) {
            log { "HIDE reason=BACK pkg=${trackedTargetPackage()}" }
            stopTriggeredOverlay("BACK")
        }
        return false
    }

    /**
     * The currently active target is authoritative for show/hide state.
     * OverlayService.triggeredBy is used only as a recovery hint for app-exit
     * detection if the accessibility service has been recreated.
     */
    private fun trackedTargetPackage(): String? =
        activeTargetPackage
            ?: OverlayService.triggeredBy?.takeIf { OverlayService.isRunning }

    private fun ownerPackage(): String? =
        pendingPackage ?: activeTargetPackage

    private fun pastHideGrace(): Boolean =
        overlayShownAt == 0L ||
            SystemClock.uptimeMillis() - overlayShownAt > HIDE_GRACE_MS

    private fun refreshInputMethods() {
        imeRefreshedAt = SystemClock.uptimeMillis()
        inputMethodPackages = runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.map { it.packageName }.toSet()
        }.getOrDefault(inputMethodPackages)
    }

    private fun isKeyboardPackage(pkg: String): Boolean {
        if (pkg in inputMethodPackages) return true

        // Re-query the IME list at most every few seconds. Doing the binder call on every
        // accessibility event slowed down handling of the actual trigger tap.
        if (SystemClock.uptimeMillis() - imeRefreshedAt > IME_REFRESH_MS) {
            refreshInputMethods()
        }
        return pkg in inputMethodPackages
    }

    private fun isIgnoredNonExitPackage(pkg: String): Boolean =
        pkg == SYSTEM_UI ||
            pkg == ANDROID ||
            pkg == homePackage ||
            pkg == packageName

    private fun matchesTargetFilter(pkg: String): Boolean {
        val filter = targetFilter()
        return filter.isBlank() ||
            pkg.contains(filter, ignoreCase = true) ||
            pkg.startsWith(filter, ignoreCase = true)
    }

    /**
     * Handles app exits before SystemUI and launcher packages are filtered out.
     * This intentionally does not apply the 1-second navigation grace period:
     * leaving the app is an immediate hide condition.
     */
    private fun handleExitSignals(event: AccessibilityEvent, eventPackage: String?) {
        val target = trackedTargetPackage() ?: return
        if (!hideOnAppExit()) return

        val isWindowEvent =
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (eventPackage == homePackage && homePackage != null) {
                log { "HIDE reason=HOME_EXIT from=$target" }
                stopTriggeredOverlay("HOME_EXIT")
                return
            }

            if (eventPackage == SYSTEM_UI && isRecentsWindow(event)) {
                log { "HIDE reason=RECENTS_EXIT class=${event.className}" }
                stopTriggeredOverlay("RECENTS_EXIT")
                return
            }

            // A different real application becoming the foreground window means
            // the target app has been exited or replaced.
            if (eventPackage != null &&
                eventPackage != target &&
                eventPackage != packageName &&
                eventPackage != SYSTEM_UI &&
                eventPackage != ANDROID &&
                eventPackage != homePackage &&
                !isKeyboardPackage(eventPackage)
            ) {
                log {
                    "HIDE reason=APP_EXIT from=$target to=$eventPackage " +
                        "class=${event.className}"
                }
                stopTriggeredOverlay("APP_EXIT")
                return
            }
        }

        if (!isWindowEvent) return

        val root = rootInActiveWindow ?: return
        val rootPackage: String?
        val rootClass: String
        try {
            rootPackage = root.packageName?.toString()
            rootClass = root.className?.toString().orEmpty()
        } finally {
            root.recycle()
        }

        if (rootPackage.isNullOrBlank() ||
            rootPackage == target ||
            rootPackage == packageName ||
            rootPackage == ANDROID ||
            isKeyboardPackage(rootPackage)
        ) {
            return
        }

        if (rootPackage == homePackage && homePackage != null) {
            log { "HIDE reason=HOME_EXIT root=$rootPackage" }
            stopTriggeredOverlay("HOME_EXIT")
            return
        }

        if (rootPackage == SYSTEM_UI) {
            if (isRecentsWindow(event) || isRecentsClass(rootClass)) {
                log {
                    "HIDE reason=RECENTS_EXIT root=$rootPackage " +
                        "class=${event.className} rootClass=$rootClass"
                }
                stopTriggeredOverlay("RECENTS_EXIT")
            }
            // Do not mistake the notification shade, volume UI or transient
            // SystemUI surfaces for leaving the target application.
            return
        }

        log { "HIDE reason=ROOT_PKG_EXIT from=$target to=$rootPackage" }
        stopTriggeredOverlay("ROOT_PKG_EXIT")
    }

    private fun isRecentsWindow(event: AccessibilityEvent): Boolean {
        val eventClass = event.className?.toString().orEmpty()
        val lower = eventClass.lowercase(Locale.ROOT)

        if (lower.contains("notificationshade") ||
            lower.contains("notification_shade") ||
            lower.contains("volume") ||
            lower.contains("toast")
        ) {
            return false
        }

        return event.isFullScreen || isRecentsClass(eventClass)
    }

    private fun isRecentsClass(className: String): Boolean {
        val lower = className.lowercase(Locale.ROOT)
        return lower.contains("recents") ||
            lower.contains("launcher") ||
            lower.contains("overview") ||
            lower.contains("taskstack")
    }

    private fun handleClick(
        event: AccessibilityEvent,
        pkg: String,
        needle: String
    ) {
        lastInteractionAt = SystemClock.uptimeMillis()

        val labels = collectEventLabels(event)
        val isTrigger = labels.any { labelMatches(it, needle) }
        log { "CLICK pkg=$pkg labels=$labels trigger=$isTrigger" }

        val owner = ownerPackage()
        if (isTrigger) {
            if (owner == null || (activeTargetPackage == null && OverlayService.isRunning)) {
                scheduleShow(pkg)
            } else if (owner == pkg) {
                lastContentMatchAt = SystemClock.uptimeMillis()
                log { "CONTENT_MATCH source=CLICK pkg=$pkg" }
            }
            return
        }

        if (owner == pkg && hideOnNavigation() && pastHideGrace()) {
            val isBackArrow = labels.any { label ->
                label.length <= 30 && BACK_LABELS.any { label.contains(it, ignoreCase = true) }
            } || isIconBackArrowClick(event, labels)

            if (isBackArrow || isBoundedInteractiveClick(event)) {
                stopTriggeredOverlay(if (isBackArrow) "BACK_ARROW" else "NON_TRIGGER_CLICK")
            } else {
                return
            }

            // Going back may land on the trigger screen itself (e.g. from an item page
            // back to Sides), so look again shortly and bring the overlay back if so.
            if (isBackArrow) {
                lastInteractionAt = SystemClock.uptimeMillis()
                scheduleFollowUpScans(pkg, needle)
            }
            return
        }

        // Overlay not showing: whatever was tapped (menu button, bottom bar...) may have
        // opened the trigger screen, so re-check a few times while it loads.
        if (owner == null) {
            scheduleFollowUpScans(pkg, needle)
        }
    }

    private fun handleSelection(
        event: AccessibilityEvent,
        pkg: String,
        needle: String
    ) {
        val labels = collectEventLabels(event)
        val trigger = labels.any { labelMatches(it, needle) }

        val source = event.source
        val selected = try {
            source != null &&
                (source.isSelected || source.isChecked || source.isFocused)
        } finally {
            source?.recycle()
        }

        log {
            "SELECTED pkg=$pkg labels=$labels " +
                "selected=$selected trigger=$trigger"
        }

        // TYPE_VIEW_SELECTED itself is explicit evidence of selection. WebViews can
        // emit it before the source node's selected property is updated.
        if (trigger) {
            lastContentMatchAt = SystemClock.uptimeMillis()
            if (ownerPackage() == null ||
                (activeTargetPackage == null && OverlayService.isRunning)
            ) {
                scheduleShow(pkg)
            } else if (ownerPackage() == pkg) {
                log { "CONTENT_MATCH source=SELECTED pkg=$pkg" }
            }
        } else if (ownerPackage() == pkg &&
            selected &&
            hideOnNavigation() &&
            pastHideGrace()
        ) {
            stopTriggeredOverlay("OTHER_SELECTION")
        }
    }

    private fun collectEventLabels(event: AccessibilityEvent): Set<String> {
        val labels = LinkedHashSet<String>()

        event.text?.forEach { addLabel(labels, it) }
        addLabel(labels, event.contentDescription)

        val source = event.source ?: return labels
        try {
            addLabel(labels, source.text)
            addLabel(labels, source.contentDescription)

            for (i in 0 until minOf(source.childCount, 8)) {
                val child = source.getChild(i) ?: continue
                try {
                    addLabel(labels, child.text)
                    addLabel(labels, child.contentDescription)
                } finally {
                    child.recycle()
                }
            }
        } finally {
            source.recycle()
        }

        return labels
    }

    private fun addLabel(into: MutableSet<String>, value: CharSequence?) {
        value?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(into::add)
    }

    private fun labelMatches(label: String, needle: String): Boolean =
        label.contains(needle, ignoreCase = true) &&
            label.length <= (needle.length + 48).coerceAtLeast(64)

    /**
     * A back button that is only an arrow icon has no text and no description, so it can
     * not be recognised by a label. Recognise it by being a label-less tap on a small
     * control in the top-left corner (the toolbar back position). Anything with a word
     * label, and anything elsewhere on screen (dropdowns, tabs, list items), is untouched.
     */
    private fun isIconBackArrowClick(
        event: AccessibilityEvent,
        labels: Set<String>
    ): Boolean {
        if (labels.any { it.trim() in ARROW_GLYPHS }) return true
        if (labels.isNotEmpty()) return false

        val node = event.source ?: return false
        try {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.isEmpty) return false

            val metrics = resources.displayMetrics
            val screenWidth = metrics.widthPixels.coerceAtLeast(1)
            val screenHeight = metrics.heightPixels.coerceAtLeast(1)

            val result =
                bounds.top < screenHeight * 0.20f &&
                    bounds.left < screenWidth * 0.35f &&
                    bounds.width() < screenWidth * 0.25f &&
                    bounds.height() < screenHeight * 0.15f

            if (result) log { "CLICK looks like an arrow-only back button bounds=$bounds" }
            return result
        } finally {
            runCatching { node.recycle() }
        }
    }

    private fun isBoundedInteractiveClick(event: AccessibilityEvent): Boolean {
        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels.coerceAtLeast(1)
        val screenHeight = metrics.heightPixels.coerceAtLeast(1)

        var node = event.source ?: return false
        var depth = 0

        try {
            while (depth <= 2) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)

                val bounded = !bounds.isEmpty &&
                    bounds.width() < screenWidth * 0.90f &&
                    bounds.height() < screenHeight * 0.90f

                val className =
                    node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()

                val interactive =
                    node.isClickable ||
                        node.isCheckable ||
                        node.isSelected ||
                        node.isFocusable ||
                        className.contains("button") ||
                        className.contains("tab") ||
                        className.contains("spinner") ||
                        className.contains("menu")

                if (bounded && interactive) return true

                val parent = node.parent
                node.recycle()
                node = parent ?: return false
                depth++
            }
        } finally {
            runCatching { node.recycle() }
        }

        return false
    }

    private fun scanActiveWindowThrottled(pkg: String, needle: String) {
        // Obtain the root first so an app transition resets the throttle. This makes
        // the first selection in a newly opened app eligible for an immediate scan.
        val root = rootInActiveWindow ?: return
        val rootPackage = try {
            root.packageName?.toString()
        } catch (_: Exception) {
            null
        }

        if (rootPackage == pkg && lastObservedRootPackage != pkg) {
            // Entering/resuming the target app is itself fresh evidence that its
            // currently visible tab should be evaluated, even without a new tap.
            lastInteractionAt = SystemClock.uptimeMillis()
            lastScanAt = 0L
            log { "SCAN root-entered pkg=$pkg; interaction and throttle reset" }

            // Came back after Home / Recents while the overlay was up: apps resume on the
            // screen they left, so bring the overlay back at once. The normal hide rules
            // still remove it if the screen turns out to be a different one.
            if (restorePackage == pkg &&
                SystemClock.uptimeMillis() - restoreAt <= RESTORE_WINDOW_MS &&
                ownerPackage() == null
            ) {
                log { "RESTORE after returning to pkg=$pkg" }
                restorePackage = null
                scheduleShow(pkg)
            }

            // After any show/hide decision above, so it is not cancelled by it.
            scheduleFollowUpScans(pkg, needle)
        }
        lastObservedRootPackage = rootPackage

        val now = SystemClock.uptimeMillis()
        if (now - lastScanAt < SCAN_INTERVAL_MS) {
            root.recycle()
            scheduleTrailingScan(pkg, needle)
            return
        }

        lastScanAt = now

        val state = try {
            if (rootPackage == pkg) {
                scanWindow(root, needle)
            } else {
                WindowState()
            }
        } finally {
            root.recycle()
        }

        if (state.nodeCount == 0) return

        log {
            "SCAN pkg=$pkg nodes=${state.nodeCount} truncated=${state.truncated} " +
                "present=${state.triggerPresent} selected=${state.triggerSelected} " +
                "heading=${state.triggerHeading} otherSel=${state.otherSelected} " +
                "otherHead=${state.otherHeading} owner=${ownerPackage()}"
        }

        val owner = ownerPackage()
        if (owner == null) {
            val recentInteraction =
                now - lastInteractionAt <= RECENT_INTERACTION_MS

            val showMatch =
                state.triggerSelected ||
                    state.triggerHeading ||
                    (
                        recentInteraction &&
                            state.triggerPresent &&
                            !state.otherSelected &&
                            !state.otherHeading
                        )

            if (showMatch) {
                log {
                    "CONTENT_MATCH pkg=$pkg selected=${state.triggerSelected} " +
                        "heading=${state.triggerHeading} recent=$recentInteraction"
                }
                lastContentMatchAt = now
                scheduleShow(pkg)
            }
            return
        }

        if (owner != pkg || !hideOnNavigation() || !pastHideGrace()) return

        // Still on the trigger screen (selected tab or screen title found).
        if (state.triggerSelected || state.triggerHeading || state.focusedTrigger) {
            triggerSignalSeen = true
            absentSince = 0L
            return
        }

        // This app has shown us the trigger screen before, and now that signal is gone:
        // the user has left it (back arrow, even an arrow with no name). Confirm over
        // ~300ms so a half-built WebView tree can not hide the overlay by mistake.
        if (triggerSignalSeen && state.nodeCount >= MIN_TREE_NODES) {
            val confirmMs =
                if (state.truncated) ABSENT_CONFIRM_TRUNCATED_MS else ABSENT_CONFIRM_MS

            if (absentSince == 0L) {
                absentSince = now
                scheduleVerifyScan(pkg, needle, confirmMs)
            } else if (now - absentSince >= confirmMs) {
                stopTriggeredOverlay("TRIGGER_SCREEN_LEFT")
            }
            return
        }
        absentSince = 0L

        // Unknown/empty trees are not treated as navigation. Only positive evidence
        // of a different selected tab or page heading hides the overlay.
        if (state.otherSelected) {
            stopTriggeredOverlay("WEB_OTHER_TAB_SELECTED")
        } else if (state.otherHeading) {
            stopTriggeredOverlay("WEB_HEADING_CHANGED")
        }
    }

    private fun scheduleVerifyScan(pkg: String, needle: String, confirmMs: Long) {
        val job = Runnable {
            if (activeTargetPackage == pkg && autoTriggerEnabled()) {
                scanActiveWindowThrottled(pkg, needle)
            }
        }
        followUps.add(job)
        handler.postDelayed(job, confirmMs + 20L)
    }

    private fun scheduleTrailingScan(pkg: String, needle: String) {
        if (pendingPackage != null || trailingScan != null) return

        val job = Runnable {
            trailingScan = null
            if (pendingPackage == null &&
                autoTriggerEnabled() &&
                matchesTargetFilter(pkg)
            ) {
                scanActiveWindowThrottled(pkg, needle)
            }
        }

        trailingScan = job
        handler.postDelayed(job, TRAILING_SCAN_DELAY_MS)
    }

    /**
     * Several delayed re-checks for WebViews that publish selected/heading metadata
     * some time after a window transition or a tap.
     */
    private fun scheduleFollowUpScans(pkg: String, needle: String) {
        cancelFollowUps()

        for (delayMs in FOLLOW_UP_DELAYS_MS) {
            val job = Runnable {
                if (pendingPackage == null &&
                    autoTriggerEnabled() &&
                    matchesTargetFilter(pkg)
                ) {
                    scanActiveWindowThrottled(pkg, needle)
                }
            }
            followUps.add(job)
            handler.postDelayed(job, delayMs)
        }
    }

    private fun cancelFollowUps() {
        followUps.forEach(handler::removeCallbacks)
        followUps.clear()
    }

    private fun scanWindow(
        root: AccessibilityNodeInfo,
        needle: String
    ): WindowState {
        val result = WindowState()
        val screenHeight = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val scanStartMs = SystemClock.uptimeMillis()
        val earlyExit = activeTargetPackage == null

        walkNode(
            node = root,
            needle = needle,
            depth = 0,
            budget = intArrayOf(MAX_SCAN_NODES),
            screenHeight = screenHeight,
            out = result,
            insideNav = false,
            earlyExit = earlyExit,
            scanStartMs = scanStartMs
        )

        return result
    }

    private fun walkNode(
        node: AccessibilityNodeInfo,
        needle: String,
        depth: Int,
        budget: IntArray,
        screenHeight: Int,
        out: WindowState,
        insideNav: Boolean,
        earlyExit: Boolean,
        scanStartMs: Long
    ) {
        if (depth > MAX_SCAN_DEPTH || budget[0] <= 0) {
            out.truncated = true
            return
        }
        if (SystemClock.uptimeMillis() - scanStartMs > MAX_SCAN_WALL_TIME_MS) {
            out.truncated = true
            return
        }

        budget[0]--
        out.nodeCount++

        val text = node.text?.toString()?.trim().orEmpty()
        val description = node.contentDescription?.toString()?.trim().orEmpty()
        val labels = listOf(text, description).filter { it.isNotBlank() }

        val triggerLabel = labels.any { labelMatches(it, needle) }
        val selected = node.isSelected || node.isChecked
        val focused = node.isFocused || node.isAccessibilityFocused

        if (triggerLabel) {
            out.triggerPresent = true
            if (selected) out.triggerSelected = true
            if (focused) out.focusedTrigger = true
        } else if (selected && labels.any { it.length <= 100 }) {
            out.otherSelected = true
        }

        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        val topProminent =
            !bounds.isEmpty &&
                bounds.top >= 0 &&
                bounds.top < screenHeight * 0.30f &&
                bounds.height() < screenHeight * 0.22f

        val className = node.className?.toString().orEmpty()
        val textNode =
            className.contains("TextView", ignoreCase = true) ||
                className.contains("text", ignoreCase = true) ||
                (Build.VERSION.SDK_INT >= 28 && node.isHeading)

        // Apps built with React Native / Flutter / Compose often expose their screen
        // title as a plain View, not a TextView. A matching label in the title bar area
        // at the very top of the screen counts as the screen title whatever its class.
        val titleBarZone =
            !bounds.isEmpty &&
                bounds.top >= 0 &&
                bounds.top < screenHeight * 0.15f &&
                bounds.height() < screenHeight * 0.12f

        if (topProminent && textNode && !insideNav) {
            if (triggerLabel) {
                out.triggerHeading = true
            } else if (labels.any { it.length in 2..100 }) {
                out.otherHeading = true
            }
        } else if (triggerLabel && titleBarZone && !insideNav && !node.isClickable) {
            out.triggerHeading = true
        }

        if (triggerLabel) {
            log {
                "NODE trigger class=$className selected=$selected focused=$focused " +
                    "heading=${out.triggerHeading} nav=$insideNav depth=$depth " +
                    "bounds=$bounds id=${node.viewIdResourceName}"
            }
        }

        // During a show scan, the target heading/selected tab is sufficient.
        // Stop descending immediately instead of traversing the rest of a WebView tree.
        if (earlyExit &&
            (out.triggerHeading || out.triggerSelected) &&
            !out.otherSelected &&
            !out.otherHeading
        ) {
            return
        }

        val childInsideNav = insideNav || isNavigationContainer(node)

        if (node.childCount > 100) out.truncated = true

        for (i in 0 until minOf(node.childCount, 100)) {
            if (budget[0] <= 0 ||
                SystemClock.uptimeMillis() - scanStartMs > MAX_SCAN_WALL_TIME_MS
            ) {
                out.truncated = true
                break
            }

            if (earlyExit &&
                (out.triggerHeading || out.triggerSelected) &&
                !out.otherSelected &&
                !out.otherHeading
            ) {
                break
            }

            val child = node.getChild(i) ?: continue
            try {
                walkNode(
                    node = child,
                    needle = needle,
                    depth = depth + 1,
                    budget = budget,
                    screenHeight = screenHeight,
                    out = out,
                    insideNav = childInsideNav,
                    earlyExit = earlyExit,
                    scanStartMs = scanStartMs
                )
            } finally {
                child.recycle()
            }
        }
    }

    /**
     * Navigation ancestry is propagated from parent to child. No node.parent
     * IPC calls are made while walking the tree.
     */
    private fun isNavigationContainer(node: AccessibilityNodeInfo): Boolean {
        val className =
            node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val viewId =
            node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()

        return className.contains("navigation") ||
            className.contains("tablayout") ||
            className.contains("tabbar") ||
            className.contains("bottomnavigation") ||
            className.contains("segmented") ||
            viewId.contains("navigation") ||
            viewId.contains("tabbar") ||
            viewId.contains("bottom_nav")
    }

    private fun scheduleShow(pkg: String) {
        if (activeTargetPackage == pkg || pendingPackage == pkg) return

        // A running OverlayService with no active accessibility owner is stale/manual
        // state, not a reason to discard a fresh explicit target selection.
        if (OverlayService.isRunning && activeTargetPackage != null) return

        cancelPendingShow()

        val delay = prefs.getInt(
            OverlayPrefs.KEY_APPEAR_DELAY_MS,
            OverlayPrefs.DEFAULT_APPEAR_DELAY_MS
        ).coerceIn(0, OverlayPrefs.MAX_APPEAR_DELAY_MS)

        log { "SHOW scheduled pkg=$pkg delay=${delay}ms" }

        if (delay <= 20) {
            // Do not enqueue a near-immediate show behind a busy main-looper queue.
            pendingShow = null
            pendingPackage = null
            startTriggeredOverlay(pkg)
            return
        }

        pendingPackage = pkg

        val job = Runnable {
            pendingShow = null
            pendingPackage = null
            startTriggeredOverlay(pkg)
        }

        pendingShow = job
        handler.postDelayed(job, delay.toLong())
    }

    private fun startTriggeredOverlay(pkg: String) {
        if (!autoTriggerEnabled() || !matchesTargetFilter(pkg)) return

        if (!File(filesDir, OverlayPrefs.IMAGE_FILE).exists()) {
            log { "SHOW skipped: no image selected" }
            return
        }

        activeTargetPackage = pkg
        overlayShownAt = SystemClock.uptimeMillis()
        triggerSignalSeen = false
        absentSince = 0L
        restorePackage = null

        val intent = Intent(this, OverlayService::class.java)
            .setAction(OverlayService.ACTION_START)
            .putExtra(OverlayService.EXTRA_TRIGGER_PKG, pkg)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            log { "SHOW pkg=$pkg" }
        } catch (e: Exception) {
            activeTargetPackage = null
            overlayShownAt = 0L
            log { "SHOW failed: $e" }
        }
    }

    private fun cancelPendingShow() {
        trailingScan?.let(handler::removeCallbacks)
        pendingShow?.let(handler::removeCallbacks)
        cancelFollowUps()

        pendingShow = null
        pendingPackage = null
        trailingScan = null
        absentSince = 0L
    }

    private fun stopTriggeredOverlay(reason: String) {
        val wasShowing = activeTargetPackage
            ?: OverlayService.triggeredBy?.takeIf { OverlayService.isRunning }

        // Leaving through Home / Recents remembers the app so the overlay can return
        // with it; any other way of hiding forgets it.
        if (wasShowing != null) {
            if (reason == "HOME_EXIT" || reason == "RECENTS_EXIT") {
                restorePackage = wasShowing
                restoreAt = SystemClock.uptimeMillis()
            } else {
                restorePackage = null
            }
        }

        cancelPendingShow()
        triggerSignalSeen = false

        activeTargetPackage = null
        overlayShownAt = 0L
        OverlayService.triggeredBy = null
        lastObservedRootPackage = null
        lastScanAt = 0L
        lastInteractionAt = 0L

        log { "HIDE reason=$reason" }

        // Remove the window right now; stopping the service alone is slower.
        OverlayService.removeOverlayNow()
        stopService(Intent(this, OverlayService::class.java))
    }
}

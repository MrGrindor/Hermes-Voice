package com.hermesvoice

import android.content.Intent
import android.content.pm.PackageManager
import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Keeps a text snapshot of the last screen that is not Hermes Voice's own UI, so that requests can
 * carry "what the user was just looking at" when **Screen context** is on (Settings). Enabled by the
 * user in the system Accessibility settings; no other permission, no screenshots, no images.
 *
 * The snapshot is only ever held in [ScreenContext] (process memory) and goes only into the gateway
 * prompt text: never into logs, toasts, notifications, prefs or files. Password fields, invisible
 * nodes, our own UI, the system UI and IME/system/overlay windows are never read.
 */
class HermesScreenService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        _activeState.value = true
        Log.i(LOG_TAG, "Screen service: connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    /**
     * The system asking to interrupt accessibility feedback, not a disconnect: the service stays
     * connected, so the state and the snapshot must stay as they are (onUnbind/onDestroy handle end).
     */
    override fun onInterrupt() = Unit

    private fun disconnect() {
        val wasActive = _activeState.value
        _activeState.value = false
        cancelPendingCapture()
        throttle.reset()
        ScreenContext.clear()
        if (wasActive) Log.i(LOG_TAG, "Screen service: disconnected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        try {
            handleEvent(event)
        } catch (e: RuntimeException) {
            // Never log screen text: fixed words plus the exception type only.
            Log.w(LOG_TAG, "Screen service: event skipped: ${describeForLog(e)}")
        }
    }

    private fun handleEvent(event: AccessibilityEvent) {
        // Cheap first: no reading at all while the user has Screen context off.
        if (!SettingsStore(this).screenContext) return
        // While our own card or Settings is in front, the last other-app screen stays the snapshot.
        if (AppVisibility.visible) return

        val ownPackage = applicationContext.packageName
        var packageName = event.packageName?.toString()
        if (packageName.isNullOrEmpty()) {
            // Without the event's package there is nothing new to read; the last one stands.
            packageName = throttle.lastPackage ?: return
        }
        if (packageName == ownPackage || packageName == SYSTEM_UI_PACKAGE) return

        // Throttle before any window or node is read; a throttled event schedules one trailing
        // capture instead of being dropped, so the snapshot ends up the settled screen.
        when (throttle.onEvent(packageName, SystemClock.elapsedRealtime())) {
            ScreenCaptureThrottle.Decision.CaptureNow -> {
                cancelPendingCapture()
                capture(event, packageName)
            }
            ScreenCaptureThrottle.Decision.ScheduleTrailing -> scheduleTrailingCapture()
            ScreenCaptureThrottle.Decision.Ignore -> Unit
        }
    }

    private fun scheduleTrailingCapture() {
        if (pendingCapture != null) return // coalesced: one pending capture per burst is enough
        val runnable = Runnable { runPendingCapture() }
        pendingCapture = runnable
        mainHandler.postDelayed(runnable, THROTTLE_MS)
    }

    private fun cancelPendingCapture() {
        pendingCapture?.let { mainHandler.removeCallbacks(it) }
        pendingCapture = null
        throttle.clearPending()
    }

    /** The trailing capture: re-checks everything cheap and reads the latest package's screen. */
    private fun runPendingCapture() {
        pendingCapture = null
        val packageName = throttle.takePending() ?: return
        if (!SettingsStore(this).screenContext) return
        // Must not read while our own UI is in front.
        if (AppVisibility.visible) return
        if (packageName == applicationContext.packageName || packageName == SYSTEM_UI_PACKAGE) return
        capture(null, packageName)
    }

    private fun capture(event: AccessibilityEvent?, packageName: String) {
        val now = SystemClock.elapsedRealtime()
        val windowList = windows.orEmpty()
        // The window the event came from: IME/system/overlay windows are never read.
        if (event != null) {
            val eventWindow = windowList.firstOrNull { it.id == event.windowId }
            if (eventWindow != null && eventWindow.type in EXCLUDED_WINDOW_TYPES) return
        }
        val activeRoot = rootInActiveWindow
        val root: AccessibilityNodeInfo = when {
            activeRoot?.packageName?.toString() == packageName -> activeRoot
            else -> windowList.firstOrNull {
                it.type !in EXCLUDED_WINDOW_TYPES && it.root?.packageName?.toString() == packageName
            }?.root ?: return
        }

        val rawLines = collectText(root)
        val lines = ScreenText.normalize(rawLines)
        ScreenContext.update(
            ScreenSnapshot(
                packageName = packageName,
                appLabel = appLabelFor(packageName),
                textLines = lines,
                capturedAtRealtimeMs = now,
            )
        )
        throttle.onCaptured(packageName, now)
    }

    /**
     * Top-to-bottom walk of the node tree: `text` and `contentDescription` of visible nodes, never
     * password fields. Bounded (depth and node caps, visited set), and the nodes are recycled on
     * the API levels that require it.
     */
    private fun collectText(root: AccessibilityNodeInfo): List<String> {
        val out = ArrayList<String>()
        val visited = Collections.newSetFromMap(IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        val walked = ArrayList<AccessibilityNodeInfo>(MAX_NODES)
        // Depth-first, children pushed in reverse so the order stays top-to-bottom.
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        while (stack.isNotEmpty() && walked.size < MAX_NODES) {
            val (node, depth) = stack.removeLast()
            if (!visited.add(node)) continue
            walked.add(node)
            if (node.isPassword || !node.isVisibleToUser) continue
            node.text?.toString()?.let { if (it.isNotBlank()) out.add(it) }
            node.contentDescription?.toString()?.let { if (it.isNotBlank()) out.add(it) }
            if (depth < MAX_DEPTH) {
                val childCount = node.childCount
                for (i in childCount - 1 downTo 0) {
                    val child = node.getChild(i) ?: continue
                    stack.addLast(child to depth + 1)
                }
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            for (node in walked) {
                try {
                    node.recycle()
                } catch (_: RuntimeException) {
                    // Already recycled by the framework: nothing to do.
                }
            }
        }
        return out
    }

    /** The app's name, or the package name when it cannot be resolved. */
    private fun appLabelFor(packageName: String): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(packageName, 0)
            }
            packageManager.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            // NameNotFoundException and friends: the package name is the fallback, nothing logged.
            packageName
        }
    }

    private val throttle = ScreenCaptureThrottle(THROTTLE_MS)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingCapture: Runnable? = null

    companion object {
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val THROTTLE_MS = 250L
        private const val MAX_DEPTH = 40
        private const val MAX_NODES = 400

        private val EXCLUDED_WINDOW_TYPES = setOf(
            AccessibilityWindowInfo.TYPE_INPUT_METHOD,
            AccessibilityWindowInfo.TYPE_SYSTEM,
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER,
        )

        private val _activeState = MutableStateFlow(false)

        /** True exactly while the system has our accessibility service connected. */
        val activeState: StateFlow<Boolean> = _activeState.asStateFlow()
        val active: Boolean get() = _activeState.value
    }
}

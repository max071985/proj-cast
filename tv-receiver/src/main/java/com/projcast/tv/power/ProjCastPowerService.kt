package com.projcast.tv.power

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed class ShutdownResult {
    data object Triggered : ShutdownResult()
    data class Failed(val message: String) : ShutdownResult()
}

interface PowerShutdownBridge {
    val isReady: StateFlow<Boolean>
    fun isReadyNow(): Boolean
    fun requestShutdown(onResult: (ShutdownResult) -> Unit)
}

/**
 * Dormant AccessibilityService that only activates for a 5-second one-shot window when
 * ProjCast explicitly requests a projector power-off.
 */
class ProjCastPowerService : AccessibilityService() {

    private data class ShutdownAttempt(
        val deadlineElapsedMs: Long,
        var clickedPowerSubmenu: Boolean,
        val primaryLabels: Set<String>,
        val submenuLabels: Set<String>,
        val onResult: (ShutdownResult) -> Unit
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentAttempt: ShutdownAttempt? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            val attempt = currentAttempt ?: return
            if (SystemClock.elapsedRealtime() >= attempt.deadlineElapsedMs) {
                finishAttempt(
                    ShutdownResult.Failed("Could not find 'Power off' in system power menu")
                )
                return
            }
            if (tryClickPowerOff()) {
                return
            }
            if (currentAttempt === attempt) {
                mainHandler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        _isConnected.value = true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearOnDisconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearOnDisconnect()
        super.onDestroy()
    }

    override fun onInterrupt() {
        // Nothing to interrupt; service is dormant outside one-shot shutdown windows.
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (currentAttempt == null) return
        val pkg = event?.packageName?.toString()
        if (pkg != null && pkg !in ALLOWED_PACKAGES) return
        tryClickPowerOff()
    }

    private fun clearOnDisconnect() {
        mainHandler.removeCallbacks(pollRunnable)
        currentAttempt?.let { attempt ->
            currentAttempt = null
            attempt.onResult(ShutdownResult.Failed("Power Control service disconnected"))
        }
        if (activeInstance === this) {
            activeInstance = null
            _isConnected.value = false
        }
    }

    private fun startShutdownAttempt(onResult: (ShutdownResult) -> Unit) {
        mainHandler.removeCallbacks(pollRunnable)
        currentAttempt?.let { prev ->
            currentAttempt = null
            prev.onResult(ShutdownResult.Failed("Replaced by a newer power-off request"))
        }

        val (primaryLabels, submenuLabels) = resolveSystemPowerLabels()
        val attempt = ShutdownAttempt(
            deadlineElapsedMs = SystemClock.elapsedRealtime() + SHUTDOWN_WINDOW_MS,
            clickedPowerSubmenu = false,
            primaryLabels = primaryLabels,
            submenuLabels = submenuLabels,
            onResult = onResult
        )
        currentAttempt = attempt

        val opened = runCatching { performGlobalAction(GLOBAL_ACTION_POWER_DIALOG) }.getOrDefault(false)
        if (!opened) {
            finishAttempt(ShutdownResult.Failed("System rejected power menu request"))
            return
        }

        if (!tryClickPowerOff() && currentAttempt === attempt) {
            mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        }
    }

    private fun finishAttempt(result: ShutdownResult) {
        mainHandler.removeCallbacks(pollRunnable)
        val attempt = currentAttempt ?: return
        currentAttempt = null
        attempt.onResult(result)
    }

    private fun tryClickPowerOff(): Boolean {
        val attempt = currentAttempt ?: return true
        val roots = collectAllowedRoots()
        if (roots.isEmpty()) return false

        val powerOffNode = findMatchingNode(
            roots = roots,
            targetKind = PowerMenuMatcher.MatchKind.POWER_OFF,
            primaryLabels = attempt.primaryLabels,
            submenuLabels = attempt.submenuLabels
        )
        if (powerOffNode != null) {
            val clicked = clickNodeOrAncestor(powerOffNode)
            if (clicked) {
                finishAttempt(ShutdownResult.Triggered)
                return true
            }
        }

        if (!attempt.clickedPowerSubmenu) {
            val submenuNode = findMatchingNode(
                roots = roots,
                targetKind = PowerMenuMatcher.MatchKind.POWER_SUBMENU,
                primaryLabels = attempt.primaryLabels,
                submenuLabels = attempt.submenuLabels
            )
            if (submenuNode != null && clickNodeOrAncestor(submenuNode)) {
                attempt.clickedPowerSubmenu = true
            }
        }
        return false
    }

    private fun collectAllowedRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        runCatching { windows }.getOrNull()?.forEach { window ->
            val root = window.root ?: return@forEach
            val pkg = root.packageName?.toString()
            if (pkg in ALLOWED_PACKAGES) {
                roots.add(root)
            }
        }
        runCatching { rootInActiveWindow }.getOrNull()?.let { activeRoot ->
            val pkg = activeRoot.packageName?.toString()
            if (pkg in ALLOWED_PACKAGES && roots.none { it == activeRoot }) {
                roots.add(activeRoot)
            }
        }
        return roots
    }

    private fun findMatchingNode(
        roots: List<AccessibilityNodeInfo>,
        targetKind: PowerMenuMatcher.MatchKind,
        primaryLabels: Set<String>,
        submenuLabels: Set<String>
    ): AccessibilityNodeInfo? {
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        for (root in roots.asReversed()) {
            stack.addLast(root to 0)
        }
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_VISITED_NODES) {
            val (node, depth) = stack.removeLast()
            visited++
            val kind = PowerMenuMatcher.classifyLabel(
                text = node.text,
                contentDescription = node.contentDescription,
                primaryLabels = primaryLabels,
                submenuLabels = submenuLabels
            )
            if (kind == targetKind) {
                return node
            }
            if (depth < MAX_TREE_DEPTH) {
                val count = node.childCount
                for (i in count - 1 downTo 0) {
                    node.getChild(i)?.let { child ->
                        stack.addLast(child to (depth + 1))
                    }
                }
            }
        }
        return null
    }

    private fun clickNodeOrAncestor(start: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = start
        var hops = 0
        while (current != null && hops <= MAX_PARENT_HOPS) {
            val hasClickAction = current.isClickable ||
                current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            if (hasClickAction && current.isEnabled) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            current = current.parent
            hops++
        }
        return false
    }

    private fun resolveSystemPowerLabels(): Pair<Set<String>, Set<String>> {
        val sysRes = Resources.getSystem()
        val powerOffId = sysRes.getIdentifier("global_action_power_off", "string", "android")
        val powerOptionsId = sysRes.getIdentifier("global_action_power_options", "string", "android")
        val powerOffLabel = if (powerOffId != 0) runCatching { sysRes.getString(powerOffId) }.getOrNull() else null
        val powerOptionsLabel = if (powerOptionsId != 0) runCatching { sysRes.getString(powerOptionsId) }.getOrNull() else null
        return PowerMenuMatcher.buildPrimaryPowerOffLabels(powerOffLabel) to
            PowerMenuMatcher.buildSubmenuPowerLabels(powerOptionsLabel)
    }

    companion object {
        private const val SHUTDOWN_WINDOW_MS = 5_000L
        private const val POLL_INTERVAL_MS = 200L
        private const val MAX_TREE_DEPTH = 24
        private const val MAX_VISITED_NODES = 256
        private const val MAX_PARENT_HOPS = 6
        private val ALLOWED_PACKAGES = setOf("com.android.systemui", "android")

        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeInstance: ProjCastPowerService? = null

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        fun isReady(): Boolean = activeInstance != null

        fun openAccessibilitySettings(context: Context): Boolean {
            val flags = if (context is Activity) 0 else Intent.FLAG_ACTIVITY_NEW_TASK
            val primary = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                if (flags != 0) addFlags(flags)
            }
            return try {
                context.startActivity(primary)
                true
            } catch (_: ActivityNotFoundException) {
                launchFallbackSettings(context, flags)
            } catch (_: SecurityException) {
                launchFallbackSettings(context, flags)
            }
        }

        private fun launchFallbackSettings(context: Context, flags: Int): Boolean {
            val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                if (flags != 0) addFlags(flags)
            }
            return runCatching {
                context.startActivity(fallback)
                true
            }.getOrDefault(false)
        }

        val Bridge: PowerShutdownBridge = object : PowerShutdownBridge {
            override val isReady: StateFlow<Boolean> = isConnected
            override fun isReadyNow(): Boolean = isReady()
            override fun requestShutdown(onResult: (ShutdownResult) -> Unit) {
                mainHandler.post {
                    val service = activeInstance
                    if (service == null) {
                        onResult(ShutdownResult.Failed("Enable 'ProjCast Power Control' in TV Accessibility settings"))
                    } else {
                        service.startShutdownAttempt(onResult)
                    }
                }
            }
        }
    }
}

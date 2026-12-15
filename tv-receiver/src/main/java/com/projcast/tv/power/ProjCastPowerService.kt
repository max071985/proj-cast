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
    fun cancelShutdown() {}
}

/**
 * Dormant AccessibilityService that only activates for a 5-second one-shot window when
 * ProjCast explicitly requests a projector power-off.
 */
class ProjCastPowerService : AccessibilityService() {

    private data class ShutdownAttempt(
        val deadlineElapsedMs: Long,
        var dialogAttempts: Int,
        var clickReadyElapsedMs: Long,
        var clickedPowerSubmenu: Boolean,
        var clickedPowerOffCount: Int,
        var lastPowerOffClickElapsedMs: Long,
        var nextDialogRetryElapsedMs: Long,
        val primaryLabels: Set<String>,
        val submenuLabels: Set<String>,
        val shuttingDownLabels: Set<String>,
        val onResult: (ShutdownResult) -> Unit
    )

    private data class SystemPowerLabels(
        val primaryLabels: Set<String>,
        val submenuLabels: Set<String>,
        val shuttingDownLabels: Set<String>
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentAttempt: ShutdownAttempt? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            val attempt = currentAttempt ?: return
            if (SystemClock.elapsedRealtime() >= attempt.deadlineElapsedMs) {
                val msg = if (attempt.clickedPowerOffCount > 0) {
                    "Power off was clicked (${attempt.clickedPowerOffCount}x) but projector did not shut down"
                } else {
                    "Could not find 'Power off' in system power menu"
                }
                finishAttempt(ShutdownResult.Failed(msg))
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

        val labels = resolveSystemPowerLabels()
        val now = SystemClock.elapsedRealtime()
        val attempt = ShutdownAttempt(
            deadlineElapsedMs = now + TOTAL_SHUTDOWN_WINDOW_MS,
            dialogAttempts = 1,
            clickReadyElapsedMs = now + INITIAL_SETTLE_DELAY_MS,
            clickedPowerSubmenu = false,
            clickedPowerOffCount = 0,
            lastPowerOffClickElapsedMs = 0L,
            nextDialogRetryElapsedMs = now + RETRY_DIALOG_INTERVAL_MS,
            primaryLabels = labels.primaryLabels,
            submenuLabels = labels.submenuLabels,
            shuttingDownLabels = labels.shuttingDownLabels,
            onResult = onResult
        )
        currentAttempt = attempt

        val opened = runCatching { performGlobalAction(GLOBAL_ACTION_POWER_DIALOG) }.getOrDefault(false)
        if (!opened) {
            finishAttempt(ShutdownResult.Failed("System rejected power menu request"))
            return
        }

        if (currentAttempt === attempt) {
            mainHandler.postDelayed(pollRunnable, INITIAL_SETTLE_DELAY_MS)
        }
    }

    private fun cancelCurrentAttempt() {
        mainHandler.removeCallbacks(pollRunnable)
        currentAttempt = null
    }

    private fun finishAttempt(result: ShutdownResult) {
        mainHandler.removeCallbacks(pollRunnable)
        val attempt = currentAttempt ?: return
        currentAttempt = null
        attempt.onResult(result)
    }

    private fun tryClickPowerOff(): Boolean {
        val attempt = currentAttempt ?: return true
        val now = SystemClock.elapsedRealtime()
        val roots = collectAllowedRoots()

        if (roots.isNotEmpty() && containsShuttingDownNode(roots, attempt.shuttingDownLabels)) {
            finishAttempt(ShutdownResult.Triggered)
            return true
        }

        if (now < attempt.clickReadyElapsedMs) {
            return false
        }

        if (roots.isNotEmpty()) {
            val powerOffNode = findMatchingNode(
                roots = roots,
                targetKind = PowerMenuMatcher.MatchKind.POWER_OFF,
                primaryLabels = attempt.primaryLabels,
                submenuLabels = attempt.submenuLabels
            )
            if (powerOffNode != null &&
                (attempt.clickedPowerOffCount == 0 ||
                    now - attempt.lastPowerOffClickElapsedMs >= RECLICK_COOLDOWN_MS)
            ) {
                if (clickNodeOrAncestor(powerOffNode)) {
                    attempt.clickedPowerOffCount++
                    attempt.lastPowerOffClickElapsedMs = now
                    attempt.nextDialogRetryElapsedMs = now + VERIFY_CLICK_TIMEOUT_MS
                    return false
                }
            }

            if (attempt.clickedPowerOffCount > 0 &&
                now - attempt.lastPowerOffClickElapsedMs >= CONFIRM_DELAY_MS
            ) {
                val confirmNode = findConfirmNode(roots)
                if (confirmNode != null && clickNodeOrAncestor(confirmNode)) {
                    attempt.lastPowerOffClickElapsedMs = now
                    attempt.nextDialogRetryElapsedMs = now + VERIFY_CLICK_TIMEOUT_MS
                    return false
                }
            }

            if (!attempt.clickedPowerSubmenu && attempt.clickedPowerOffCount == 0) {
                val submenuNode = findMatchingNode(
                    roots = roots,
                    targetKind = PowerMenuMatcher.MatchKind.POWER_SUBMENU,
                    primaryLabels = attempt.primaryLabels,
                    submenuLabels = attempt.submenuLabels
                )
                if (submenuNode != null && clickNodeOrAncestor(submenuNode)) {
                    attempt.clickedPowerSubmenu = true
                    attempt.clickReadyElapsedMs = now + INITIAL_SETTLE_DELAY_MS
                    return false
                }
            }
        }

        if (now >= attempt.nextDialogRetryElapsedMs && attempt.dialogAttempts < MAX_DIALOG_ATTEMPTS) {
            val reopened = runCatching { performGlobalAction(GLOBAL_ACTION_POWER_DIALOG) }.getOrDefault(false)
            attempt.dialogAttempts++
            attempt.clickedPowerSubmenu = false
            attempt.clickReadyElapsedMs = now + INITIAL_SETTLE_DELAY_MS
            attempt.nextDialogRetryElapsedMs = now + RETRY_DIALOG_INTERVAL_MS
            if (!reopened && attempt.dialogAttempts >= MAX_DIALOG_ATTEMPTS && attempt.clickedPowerOffCount == 0) {
                finishAttempt(ShutdownResult.Failed("System rejected power menu retry"))
                return true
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

    private fun containsShuttingDownNode(
        roots: List<AccessibilityNodeInfo>,
        shuttingDownLabels: Set<String>
    ): Boolean {
        return findFirstNode(roots) { node ->
            PowerMenuMatcher.isShuttingDownLabel(
                text = node.text,
                contentDescription = node.contentDescription,
                shuttingDownLabels = shuttingDownLabels
            )
        } != null
    }

    private fun findConfirmNode(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        return findFirstNode(roots) { node ->
            PowerMenuMatcher.isConfirmActionLabel(
                text = node.text,
                contentDescription = node.contentDescription
            )
        }
    }

    private fun findMatchingNode(
        roots: List<AccessibilityNodeInfo>,
        targetKind: PowerMenuMatcher.MatchKind,
        primaryLabels: Set<String>,
        submenuLabels: Set<String>
    ): AccessibilityNodeInfo? {
        return findFirstNode(roots) { node ->
            PowerMenuMatcher.classifyLabel(
                text = node.text,
                contentDescription = node.contentDescription,
                primaryLabels = primaryLabels,
                submenuLabels = submenuLabels
            ) == targetKind
        }
    }

    private inline fun findFirstNode(
        roots: List<AccessibilityNodeInfo>,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        for (root in roots.asReversed()) {
            stack.addLast(root to 0)
        }
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_VISITED_NODES) {
            val (node, depth) = stack.removeLast()
            visited++
            if (predicate(node)) {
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

    private fun resolveSystemPowerLabels(): SystemPowerLabels {
        val sysRes = Resources.getSystem()
        val powerOffId = sysRes.getIdentifier("global_action_power_off", "string", "android")
        val powerOptionsId = sysRes.getIdentifier("global_action_power_options", "string", "android")
        val shutdownProgressId = sysRes.getIdentifier("shutdown_progress", "string", "android")
        val powerOffLabel = if (powerOffId != 0) runCatching { sysRes.getString(powerOffId) }.getOrNull() else null
        val powerOptionsLabel = if (powerOptionsId != 0) runCatching { sysRes.getString(powerOptionsId) }.getOrNull() else null
        val shutdownProgressLabel = if (shutdownProgressId != 0) runCatching { sysRes.getString(shutdownProgressId) }.getOrNull() else null
        return SystemPowerLabels(
            primaryLabels = PowerMenuMatcher.buildPrimaryPowerOffLabels(powerOffLabel),
            submenuLabels = PowerMenuMatcher.buildSubmenuPowerLabels(powerOptionsLabel),
            shuttingDownLabels = PowerMenuMatcher.buildShuttingDownLabels(shutdownProgressLabel)
        )
    }

    companion object {
        private const val TOTAL_SHUTDOWN_WINDOW_MS = 18_000L
        private const val INITIAL_SETTLE_DELAY_MS = 350L
        private const val POLL_INTERVAL_MS = 250L
        private const val RECLICK_COOLDOWN_MS = 1_500L
        private const val CONFIRM_DELAY_MS = 500L
        private const val VERIFY_CLICK_TIMEOUT_MS = 5_000L
        private const val RETRY_DIALOG_INTERVAL_MS = 5_000L
        private const val MAX_DIALOG_ATTEMPTS = 3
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
            override fun cancelShutdown() {
                mainHandler.post {
                    activeInstance?.cancelCurrentAttempt()
                }
            }
        }
    }
}

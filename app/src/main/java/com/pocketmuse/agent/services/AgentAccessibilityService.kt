package com.pocketmuse.agent.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class AgentAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Track current foreground package for context
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            currentPackage = pkg
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
    }

    fun dumpScreenSummary(maxItems: Int = 35): String {
        val root = rootInActiveWindow ?: return "Screen access unavailable (no active window)."
        val lines = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        val pkg = root.packageName?.toString().orEmpty()
        lines.add("Active app: $pkg")
        collectNodes(root, lines, seen, maxItems)
        return if (lines.size <= 1) "Active app: $pkg (no readable text nodes found)." else lines.joinToString("\n")
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        seen: MutableSet<String>,
        maxItems: Int
    ) {
        if (node == null || out.size >= maxItems + 1) return
        val label = sequenceOf(node.text?.toString(), node.contentDescription?.toString())
            .filterNotNull()
            .map { it.trim().replace("\n", " ") }
            .firstOrNull { it.isNotEmpty() }

        val editable = node.isEditable
        val clickable = node.isClickable

        if (label != null || editable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val tag = buildString {
                if (editable) append("[INPUT] ")
                else if (clickable) append("[BTN] ")
                append((label ?: "Input field").take(60))
                append(" @(${rect.centerX()},${rect.centerY()})")
            }
            val key = "${label ?: ""}_${rect.centerX() / 20}_${rect.centerY() / 20}"
            if (seen.add(key)) {
                out.add(tag)
            }
        }

        for (i in 0 until node.childCount) {
            if (out.size >= maxItems + 1) break
            collectNodes(node.getChild(i), out, seen, maxItems)
        }
    }

    fun tapByText(target: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val needle = target.trim().lowercase()
        if (needle.isEmpty()) return false

        val matches = root.findAccessibilityNodeInfosByText(target)
        if (!matches.isNullOrEmpty()) {
            for (n in matches) {
                if (clickNodeOrParent(n)) return true
            }
        }
        // Fallback manual recursive match (covers contentDescription too)
        val found = findNodeRecursive(root) { n ->
            val t = n.text?.toString()?.lowercase().orEmpty()
            val d = n.contentDescription?.toString()?.lowercase().orEmpty()
            t.contains(needle) || d.contains(needle)
        } ?: return false
        return clickNodeOrParent(found)
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 5) {
            if (cur.isClickable) {
                val ok = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (ok) return true
            }
            cur = cur.parent
            hops++
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return if (!rect.isEmpty) tapCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat()) else false
    }

    fun tapCoordinates(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f)) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 80)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findNodeRecursive(root) { it.isEditable }
            ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun scroll(direction: String): Boolean {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val startY: Float
        val endY: Float
        when (direction.lowercase()) {
            "up" -> {
                startY = dm.heightPixels * 0.30f
                endY = dm.heightPixels * 0.78f
            }
            else -> {
                startY = dm.heightPixels * 0.78f
                endY = dm.heightPixels * 0.28f
            }
        }
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 320)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performGlobal(name: String): Boolean {
        val action = when (name.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lock_screen" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return false
            "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_TAKE_SCREENSHOT else return false
            else -> return false
        }
        return performGlobalAction(action)
    }

    private fun findNodeRecursive(
        node: AccessibilityNodeInfo?,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val found = findNodeRecursive(node.getChild(i), predicate)
            if (found != null) return found
        }
        return null
    }

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        @Volatile
        var currentPackage: String = ""
            private set

        fun isConnected(): Boolean = instance != null
    }
}

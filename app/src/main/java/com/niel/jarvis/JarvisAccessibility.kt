package com.niel.jarvis

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class JarvisAccessibility : AccessibilityService() {

    companion object {
        var instance: JarvisAccessibility? = null
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    fun readScreen(): String {
        val root = rootInActiveWindow ?: return "I cannot see the screen right now."
        val sb = StringBuilder()
        collect(root, sb)
        val out = sb.toString().trim()
        return if (out.isEmpty()) "The screen shows nothing I can read." else out.take(2500)
    }

    private fun collect(n: AccessibilityNodeInfo, sb: StringBuilder) {
        if (sb.length > 2500) return
        if (n.isPassword) {
            sb.append("[password field] ")
            return
        }
        if (!n.isVisibleToUser) return
        val t = n.text?.toString() ?: ""
        val d = n.contentDescription?.toString() ?: ""
        val label = if (t.isNotBlank()) t else d
        if (label.isNotBlank()) {
            sb.append(label.trim())
            if (n.isClickable) sb.append(" (button)")
            if (n.isEditable) sb.append(" (text box)")
            sb.append(". ")
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            collect(c, sb)
        }
    }

    fun clickText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val nodes = root.findAccessibilityNodeInfosByText(text)
        for (n in nodes) {
            var cur: AccessibilityNodeInfo? = n
            var depth = 0
            while (cur != null && depth < 6) {
                if (cur.isClickable && cur.isEnabled) {
                    return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                cur = cur.parent
                depth++
            }
        }
        return false
    }

    fun typeText(text: String): String {
        val root = rootInActiveWindow ?: return "I cannot see the screen."
        var target: AccessibilityNodeInfo? = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (target == null) target = findEditable(root)
        if (target == null) return "I could not find a text box."
        if (target.isPassword) return "That is a password field, so I will not type there."
        val b = Bundle()
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) "Typed." else "I could not type there."
    }

    private fun findEditable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (n.isEditable && !n.isPassword) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val r = findEditable(c)
            if (r != null) return r
        }
        return null
    }

    private fun findScrollable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (n.isScrollable) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val r = findScrollable(c)
            if (r != null) return r
        }
        return null
    }

    fun scroll(down: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val n = findScrollable(root) ?: return false
        return n.performAction(
            if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        )
    }

    fun global(which: String): Boolean {
        val w = which.lowercase()
        return when {
            w.contains("back") -> performGlobalAction(GLOBAL_ACTION_BACK)
            w.contains("home") -> performGlobalAction(GLOBAL_ACTION_HOME)
            w.contains("recent") -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            w.contains("notification") -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            w.contains("quick") || w.contains("setting") -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            else -> false
        }
    }
}

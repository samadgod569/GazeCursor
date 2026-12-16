package com.crafters.gazecursor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** Lets GazeService tap, swipe and press Back/Home/Recents in any app. */
class GazeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: GazeAccessibilityService? = null
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun tap(x: Float, y: Float) {
        val p = Path().apply { moveTo(x, y); lineTo(x, y + 0.1f) }
        dispatch(GestureDescription.StrokeDescription(p, 0, 70))
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long = 350) {
        val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        dispatch(GestureDescription.StrokeDescription(p, 0, ms))
    }

    private var cache = emptyList<Rect>()
    private var cacheAt = 0L

    /** Bounds of clickable on-screen elements (cached ~300 ms). */
    fun clickableTargets(): List<Rect> {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - cacheAt < 300) return cache
        cacheAt = now
        val out = ArrayList<Rect>()
        val root = rootInActiveWindow
        if (root != null) {
            collect(root, out)
        }
        cache = out
        return out
    }

    private fun collect(n: AccessibilityNodeInfo, out: MutableList<Rect>) {
        if (n.isVisibleToUser) {
            if (n.isClickable && n.isEnabled) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (!r.isEmpty && out.size < 400) out.add(r)
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, out) }
        }
    }

    fun global(action: Int) = performGlobalAction(action)

    private fun dispatch(stroke: GestureDescription.StrokeDescription) {
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }
}

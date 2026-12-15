package com.crafters.gazecursor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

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

    fun global(action: Int) = performGlobalAction(action)

    private fun dispatch(stroke: GestureDescription.StrokeDescription) {
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }
}

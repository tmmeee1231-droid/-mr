package com.manw.agent

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.provider.MediaStore
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Bundle

class ManwRemoteAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() { super.onServiceConnected(); active = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    private fun doGlobalAction(action: Int) { super.performGlobalAction(action) }

    private fun launchPackage(packageName: String) {
        if (!packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) return
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(launchIntent) }
    }

    private fun openCamera() {
        val cameraIntent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = packageManager.resolveActivity(cameraIntent, 0) ?: return
        cameraIntent.setPackage(resolved.activityInfo.packageName)
        runCatching { startActivity(cameraIntent) }
    }

    private fun performTypeText(value: String) {
        val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value.take(500)) }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
    override fun onInterrupt() {}
    override fun onDestroy() { if (active === this) active = null; super.onDestroy() }

    private fun performTap(nx: Float, ny: Float) {
        if (nx !in 0f..1f || ny !in 0f..1f) return
        val x = nx * resources.displayMetrics.widthPixels
        val y = ny * resources.displayMetrics.heightPixels
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 90))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long) {
        if (listOf(x1, y1, x2, y2).any { it !in 0f..1f }) return
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        val path = Path().apply { moveTo(x1*w, y1*h); lineTo(x2*w, y2*h) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration.coerceIn(100L, 1500L)))
            .build()
        dispatchGesture(gesture, null, null)
    }

    companion object {
        @Volatile private var active: ManwRemoteAccessibilityService? = null
        fun tap(x: Float, y: Float): Boolean { val service = active ?: return false; service.performTap(x, y); return true }
        fun launchApp(packageName: String): Boolean { val service = active ?: return false; service.launchPackage(packageName); return true }
        fun openCamera(): Boolean { val service = active ?: return false; service.openCamera(); return true }
        fun globalAction(action: Int): Boolean { val service = active ?: return false; service.doGlobalAction(action); return true }
        fun typeText(value: String): Boolean { val service = active ?: return false; service.performTypeText(value); return true }
        fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long): Boolean {
            val service = active ?: return false
            service.performSwipe(x1, y1, x2, y2, duration)
            return true
        }
    }
}
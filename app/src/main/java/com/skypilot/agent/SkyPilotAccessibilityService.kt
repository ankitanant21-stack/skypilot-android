package com.skypilot.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

class SkyPilotAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastScreenshotAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        AgentBus.accessibilityService = this
        AgentBus.isAccessibilityConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Live snapshots are pulled on demand during an active agent loop.
    }

    override fun onInterrupt() {
        // Nothing to clean up.
    }

    override fun onDestroy() {
        super.onDestroy()
        AgentBus.accessibilityService = null
        AgentBus.isAccessibilityConnected.value = false
    }

    suspend fun captureScreenJpeg(maxWidth: Int = 720, quality: Int = 62): ByteArray? {
        // Android throttles AccessibilityService.takeScreenshot to ~1 call/second.
        val elapsed = System.currentTimeMillis() - lastScreenshotAtMs
        if (elapsed < 1050L) {
            delay(1050L - elapsed)
        }
        lastScreenshotAtMs = System.currentTimeMillis()

        return suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hwBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        try {
                            val raw = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                            val sw = raw?.copy(Bitmap.Config.ARGB_8888, false)
                            raw?.recycle()
                            if (sw == null) {
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            val scale = if (sw.width > maxWidth) maxWidth.toFloat() / sw.width else 1f
                            val targetW = (sw.width * scale).toInt().coerceAtLeast(1)
                            val targetH = (sw.height * scale).toInt().coerceAtLeast(1)
                            val scaled = if (scale < 1f) Bitmap.createScaledBitmap(sw, targetW, targetH, true) else sw
                            val baos = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                            if (scaled !== sw) scaled.recycle()
                            sw.recycle()
                            if (cont.isActive) cont.resume(baos.toByteArray())
                        } catch (_: Throwable) {
                            if (cont.isActive) cont.resume(null)
                        } finally {
                            hwBuffer.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }
    }

    fun dumpInteractiveUiTree(): String {
        val root = rootInActiveWindow ?: return "(no active window)"
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(1)
        val sh = dm.heightPixels.coerceAtLeast(1)
        val lines = mutableListOf<String>()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || lines.size >= 80 || depth > 24) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val interesting = node.isClickable || node.isEditable || node.isScrollable ||
                text.isNotEmpty() || desc.isNotEmpty()

            if (interesting && node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 4 && rect.height() > 4) {
                    val cx = ((rect.exactCenterX() / sw) * 1000).toInt().coerceIn(0, 1000)
                    val cy = ((rect.exactCenterY() / sh) * 1000).toInt().coerceIn(0, 1000)
                    val flags = buildList {
                        if (node.isClickable) add("click")
                        if (node.isEditable) add("edit")
                        if (node.isScrollable) add("scroll")
                    }.joinToString(",")
                    val label = listOf(text, desc).filter { it.isNotEmpty() }.joinToString(" | ").take(60)
                    lines.add("($cx,$cy) [$flags] $label")
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }

        walk(root, 0)
        return if (lines.isEmpty()) "(empty hierarchy)" else lines.joinToString("\n")
    }

    suspend fun performTap(xNorm: Int, yNorm: Int, durationMs: Long = 60L): Boolean {
        val dm = resources.displayMetrics
        val x = (xNorm / 1000f) * dm.widthPixels
        val y = (yNorm / 1000f) * dm.heightPixels
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun performSwipe(x1Norm: Int, y1Norm: Int, x2Norm: Int, y2Norm: Int, durationMs: Long): Boolean {
        val dm = resources.displayMetrics
        val path = Path().apply {
            moveTo((x1Norm / 1000f) * dm.widthPixels, (y1Norm / 1000f) * dm.heightPixels)
            lineTo((x2Norm / 1000f) * dm.widthPixels, (y2Norm / 1000f) * dm.heightPixels)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(120L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    fun performTypeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root) ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun openAppByName(query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return false
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        val exact = apps.firstOrNull { it.loadLabel(pm).toString().trim().lowercase() == q }
        val match = exact ?: apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase().contains(q)
        } ?: return false
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return true
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            findFirstEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val ok = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!ok && cont.isActive) cont.resume(false)
        }
}

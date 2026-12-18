package com.skypilot.agent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full-screen transparent, click-through overlay that renders Skydive-style
 * glowing circles, directional arrows, tap ripples, and floating callout pills.
 */
class OverlayAnnotationView(context: Context) : View(context) {

    private val annotations = mutableListOf<OverlayAnnotation>()

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 14f
        color = Color.argb(90, 56, 189, 248)
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#38BDF8")
    }

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = Color.parseColor("#A78BFA")
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(225, 15, 23, 42)
    }

    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.parseColor("#38BDF8")
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        isFakeBoldText = true
    }

    fun addAnnotation(item: OverlayAnnotation) {
        post {
            annotations.add(item)
            invalidate()
        }
    }

    fun clearAll() {
        post {
            annotations.clear()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()
        annotations.removeAll { now - it.createdAtMs > it.ttlMs }
        if (annotations.isEmpty()) return

        val w = width.toFloat()
        val h = height.toFloat()

        for (item in annotations) {
            val age = (now - item.createdAtMs).coerceAtLeast(0L)
            val progress = (age.toFloat() / item.ttlMs.toFloat()).coerceIn(0f, 1f)
            val fadeAlpha = if (progress > 0.75f) {
                ((1f - progress) / 0.25f * 255f).toInt().coerceIn(0, 255)
            } else {
                255
            }

            val cx = item.xNorm * w
            val cy = item.yNorm * h

            when (item.kind) {
                "circle" -> {
                    val pulse = 1f + 0.08f * sin(age / 140.0).toFloat()
                    val r = item.radiusPx * pulse
                    glowPaint.alpha = (fadeAlpha * 0.35f).toInt()
                    strokePaint.alpha = fadeAlpha
                    canvas.drawCircle(cx, cy, r, glowPaint)
                    canvas.drawCircle(cx, cy, r, strokePaint)
                    if (item.label.isNotBlank()) {
                        drawLabelPill(canvas, cx, cy - r - 28f, item.label, fadeAlpha)
                    }
                }

                "tap_ripple" -> {
                    val r = 20f + progress * 90f
                    ripplePaint.alpha = ((1f - progress) * 255f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(cx, cy, r, ripplePaint)
                }

                "arrow" -> {
                    val x2 = item.x2Norm * w
                    val y2 = item.y2Norm * h
                    glowPaint.alpha = (fadeAlpha * 0.35f).toInt()
                    strokePaint.alpha = fadeAlpha
                    canvas.drawLine(cx, cy, x2, y2, glowPaint)
                    canvas.drawLine(cx, cy, x2, y2, strokePaint)
                    drawArrowHead(canvas, cx, cy, x2, y2, fadeAlpha)
                    if (item.label.isNotBlank()) {
                        drawLabelPill(canvas, (cx + x2) / 2f, (cy + y2) / 2f - 24f, item.label, fadeAlpha)
                    }
                }

                "text" -> {
                    if (item.label.isNotBlank()) {
                        drawLabelPill(canvas, cx, cy, item.label, fadeAlpha)
                    }
                }
            }
        }

        if (annotations.isNotEmpty()) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawArrowHead(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, alpha: Int) {
        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val headLen = 34f
        val path = Path().apply {
            moveTo(x2, y2)
            lineTo(
                (x2 - headLen * cos(angle - Math.PI / 6)).toFloat(),
                (y2 - headLen * sin(angle - Math.PI / 6)).toFloat()
            )
            moveTo(x2, y2)
            lineTo(
                (x2 - headLen * cos(angle + Math.PI / 6)).toFloat(),
                (y2 - headLen * sin(angle + Math.PI / 6)).toFloat()
            )
        }
        strokePaint.alpha = alpha
        canvas.drawPath(path, strokePaint)
    }

    private fun drawLabelPill(canvas: Canvas, centerX: Float, centerY: Float, text: String, alpha: Int) {
        val padH = 26f
        val padV = 16f
        val textW = textPaint.measureText(text)
        val fm = textPaint.fontMetrics
        val textH = fm.descent - fm.ascent

        val minX = textW / 2f + padH + 16f
        val maxX = (width - textW / 2f - padH - 16f).coerceAtLeast(minX)
        val clampedX = centerX.coerceIn(minX, maxX)

        val minY = textH + padV + 60f
        val maxY = (height - padV - 60f).coerceAtLeast(minY)
        val clampedY = centerY.coerceIn(minY, maxY)

        val rect = RectF(
            clampedX - textW / 2f - padH,
            clampedY - textH / 2f - padV,
            clampedX + textW / 2f + padH,
            clampedY + textH / 2f + padV
        )

        pillBgPaint.alpha = (alpha * 0.88f).toInt()
        pillBorderPaint.alpha = alpha
        textPaint.alpha = alpha

        canvas.drawRoundRect(rect, 28f, 28f, pillBgPaint)
        canvas.drawRoundRect(rect, 28f, 28f, pillBorderPaint)
        canvas.drawText(text, clampedX - textW / 2f, clampedY - (fm.ascent + fm.descent) / 2f, textPaint)
    }
}

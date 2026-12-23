package dev.edgekeys

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.SparseBooleanArray
import android.view.MotionEvent
import android.view.View

/**
 * One floating button view. Lives in its own overlay window sized exactly to
 * the button, so only this rectangle intercepts touches - everywhere else the
 * game receives input untouched.
 *
 * Multi-touch rules (spec: track by pointer id, no single global pressed flag):
 *  - every pointer that lands inside the button is tracked by id;
 *  - the key press fires on the 0 -> 1 pointer transition;
 *  - the key release fires on the 1 -> 0 transition (last pointer lifts or
 *    the stream is cancelled);
 *  - extra fingers on an already-pressed button do not duplicate events;
 *  - onDetachedFromWindow (overlay hidden/rebuilt/service stopped) always
 *    releases, so no UI path can leave a key stuck.
 */
class OverlayButton(
    context: Context,
    val spec: ButtonSpec,
    private val callbacks: Callbacks
) : View(context) {

    interface Callbacks {
        fun onPress(buttonId: String)
        fun onRelease(buttonId: String)
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val rect = RectF()
    private val pointers = SparseBooleanArray()

    private val baseColor: Int = try {
        Color.parseColor(spec.colorHex)
    } catch (e: Exception) {
        Color.parseColor("#1E88E5")
    }

    private var pressFired = false
    private var editVisual = false

    var globalOpacity: Float = 0.8f
        set(value) {
            field = value.coerceIn(0.1f, 1f)
            invalidate()
        }

    init {
        text.textSize = dp((spec.heightDp * 0.28f).coerceIn(10f, 22f))
        setEditMode(false)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    fun setEditMode(on: Boolean) {
        editVisual = on
        stroke.color = if (on) 0xFFFFFF00.toInt() else 0xAAFFFFFF.toInt()
        invalidate()
    }

    private fun isAnyPointerDown(): Boolean {
        for (i in 0 until pointers.size()) {
            if (pointers.valueAt(i)) return true
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pressed = pressFired
        val baseAlpha = ((spec.opacity * globalOpacity) * 255f).toInt().coerceIn(24, 255)
        fill.color = baseColor
        fill.alpha = if (pressed) 255 else baseAlpha
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        val radius = dp(12f)
        canvas.drawRoundRect(rect, radius, radius, fill)
        stroke.alpha = if (pressed) 255 else if (editVisual) 230 else 140
        canvas.drawRoundRect(rect, radius, radius, stroke)
        val baseline = height / 2f - (text.descent() + text.ascent()) / 2f
        canvas.drawText(spec.label, width / 2f, baseline, text)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val wasDown = isAnyPointerDown()
                pointers.put(event.getPointerId(event.actionIndex), true)
                if (!wasDown && !pressFired) {
                    pressFired = true
                    callbacks.onPress(spec.id)
                }
                invalidate()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                pointers.delete(event.getPointerId(event.actionIndex))
                if (!isAnyPointerDown() && pressFired) {
                    pressFired = false
                    callbacks.onRelease(spec.id)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                pointers.clear()
                if (pressFired) {
                    pressFired = false
                    callbacks.onRelease(spec.id)
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                pointers.clear()
                if (pressFired) {
                    pressFired = false
                    callbacks.onRelease(spec.id)
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                // Window captured the stream; sliding around keeps the press
                // (physical-key-like behavior) until the pointer lifts.
            }
        }
        return true // consume everything inside the button window
    }

    override fun onDetachedFromWindow() {
        // Overlay rebuilt / hidden / service stopped: guaranteed release.
        pointers.clear()
        if (pressFired) {
            pressFired = false
            callbacks.onRelease(spec.id)
        }
        super.onDetachedFromWindow()
    }

    override fun performClick(): Boolean {
        // Touch is handled in onTouchEvent; override for accessibility lint.
        return super.performClick()
    }
}

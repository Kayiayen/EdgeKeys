package dev.edgekeys

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager

/**
 * Adds/removes one WindowManager overlay window per button and routes press
 * events into [InputManager]. In edit (drag) mode touches move the window
 * instead of sending keys; the new position is persisted as fractions of the
 * real screen size.
 */
class OverlayController(
    context: Context,
    private val input: InputManager,
    private val layout: LayoutManager
) {
    private val appContext = context.applicationContext
    private val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val specs = LinkedHashMap<String, ButtonSpec>()
    private val buttons = HashMap<String, OverlayButton>()
    private val params = HashMap<String, WindowManager.LayoutParams>()
    private val screen = Rect()

    var editMode: Boolean = false
        set(value) {
            field = value
            for (b in buttons.values) b.setEditMode(value)
        }

    val isShowing: Boolean get() = buttons.isNotEmpty()

    private val pressCallbacks = object : OverlayButton.Callbacks {
        override fun onPress(buttonId: String) {
            val spec = specs[buttonId] ?: return
            input.onButtonPressed(buttonId, spec.keycodes)
        }

        override fun onRelease(buttonId: String) {
            input.onButtonReleased(buttonId)
        }
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            screen.set(wm.maximumWindowMetrics.bounds)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            screen.set(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
    }

    /** Rebuild the whole overlay from the persisted layout. */
    fun reload() {
        hideAll()
        for (spec in layout.loadButtons()) addButton(spec)
        setOpacity(layout.opacity())
        editMode = layout.isDragMode()
    }

    fun addButton(spec: ButtonSpec) {
        if (!spec.enabled) return // per-button enable/disable (spec parity)
        if (buttons.containsKey(spec.id)) return
        val density = appContext.resources.displayMetrics.density
        val wPx = (spec.widthDp * density).toInt().coerceAtLeast(1)
        val hPx = (spec.heightDp * density).toInt().coerceAtLeast(1)

        val view = OverlayButton(appContext, spec, pressCallbacks)
        view.globalOpacity = layout.opacity() / 100f
        view.setEditMode(editMode)

        val lp = WindowManager.LayoutParams(
            wPx, hPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                // Split touch: without this flag, whichever pointer stream starts
                // first (a game-area touch OR a button press) monopolizes every
                // concurrent pointer, so Minecraft touch and the overlay buttons
                // would exclude each other instead of working side by side.
                WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = (spec.xFrac * screen.width()).toInt().coerceIn(0, (screen.width() - wPx).coerceAtLeast(0))
        lp.y = (spec.yFrac * screen.height()).toInt().coerceIn(0, (screen.height() - hPx).coerceAtLeast(0))

        attachDragBehavior(view, spec, lp)

        try {
            wm.addView(view, lp)
        } catch (e: Exception) {
            StatusBus.error("overlay", "cannot add button '${spec.label}': ${e.message}")
            return
        }
        specs[spec.id] = spec
        buttons[spec.id] = view
        params[spec.id] = lp
    }

    fun removeButton(id: String) {
        val view = buttons.remove(id) ?: return
        params.remove(id)
        specs.remove(id)
        try {
            wm.removeView(view)
        } catch (_: Exception) {
        }
    }

    fun hideAll() {
        // OverlayButton.onDetachedFromWindow releases any held key first.
        for (view in buttons.values) {
            try {
                wm.removeView(view)
            } catch (_: Exception) {
            }
        }
        buttons.clear()
        params.clear()
        specs.clear()
    }

    fun setOpacity(percent: Int) {
        val f = percent.coerceIn(30, 100) / 100f
        for (b in buttons.values) b.globalOpacity = f
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragBehavior(view: OverlayButton, spec: ButtonSpec, lp: WindowManager.LayoutParams) {
        view.setOnTouchListener { v, event ->
            if (!editMode) return@setOnTouchListener false // normal pressing
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    v.tag = DragState(event.rawX, event.rawY, lp.x, lp.y)
                MotionEvent.ACTION_MOVE -> {
                    val st = v.tag as? DragState
                    if (st != null) {
                        lp.x = (st.startX + (event.rawX - st.rawX).toInt())
                            .coerceIn(0, (screen.width() - v.width).coerceAtLeast(0))
                        lp.y = (st.startY + (event.rawY - st.rawY).toInt())
                            .coerceIn(0, (screen.height() - v.height).coerceAtLeast(0))
                        try {
                            wm.updateViewLayout(v, lp)
                        } catch (_: Exception) {
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.tag = null
                    if (v.width > 0 && v.height > 0) {
                        layout.updatePosition(
                            spec.id,
                            (lp.x + v.width / 2f) / screen.width(),
                            (lp.y + v.height / 2f) / screen.height()
                        )
                    }
                }
            }
            true // consume: no key events in edit mode
        }
    }

    private class DragState(
        val rawX: Float,
        val rawY: Float,
        val startX: Int,
        val startY: Int
    )
}

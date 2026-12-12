/*
 * Fork addition: widget page (left of the home screen) – panel UI.
 * A scrollable two-column grid of widgets on a frosted-glass background.
 */
package app.lawnchair.widgetpage

import android.annotation.SuppressLint
import android.appwidget.AppWidgetHostView
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import app.lawnchair.blur.FallbackBlur
import app.lawnchair.blur.GlassPainter
import app.lawnchair.blur.SamsungNativeBlur
import com.android.launcher3.Insettable
import com.android.launcher3.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor")
class WidgetPageView(
    context: Context,
    private val pageOverlay: WidgetPageOverlay,
) : FrameLayout(context),
    Insettable {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).roundToInt()

    // Explicit Material 3 surface colours: the launcher theme's background is transparent and its
    // text colour is always light (made for the wallpaper).
    private val isNight = (
        resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        ) == android.content.res.Configuration.UI_MODE_NIGHT_YES
    private val textColor = if (isNight) Color.WHITE else Color.rgb(0x1C, 0x1B, 0x1F)
    private val surfaceColor = if (isNight) Color.rgb(0x1C, 0x1B, 0x1F) else Color.rgb(0xF4, 0xEF, 0xF4)
    private val tintPaint = Paint()
    private val bounds = Rect()
    private val bitmapListener = Runnable { invalidate() }

    val grid = WidgetGrid(context, dp(12f))
    private val emptyText = TextView(context).apply {
        setText(R.string.widget_page_empty)
        setTextColor(ColorUtils.setAlphaComponent(textColor, 180))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        gravity = Gravity.CENTER
        setPadding(dp(16f), dp(48f), dp(16f), dp(48f))
    }
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
        clipToPadding = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
    }

    init {
        setWillNotDraw(false)
        val title = TextView(context).apply {
            setText(R.string.widget_page_title)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setPadding(dp(8f), dp(8f), dp(8f), dp(20f))
        }
        val addButton = TextView(context).apply {
            setText(R.string.widget_page_add)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(28f).toFloat()
                setColor(ColorUtils.setAlphaComponent(textColor, 40))
            }
            setOnClickListener { pageOverlay.startAddWidget() }
        }
        content.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(emptyText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(
            addButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16f) },
        )
        scroll.addView(content, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        updateEmptyState()
    }

    fun updateEmptyState() {
        emptyText.visibility = if (grid.childCount == 0) VISIBLE else GONE
    }

    override fun setInsets(insets: Rect) {
        scroll.setPadding(
            insets.left + dp(12f),
            insets.top + dp(16f),
            dp(12f),
            insets.bottom + dp(24f),
        )
    }

    // Fork: One UI's native window blur as the page background when available.
    private var nativeBlurApplied = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        FallbackBlur.addBitmapListener(bitmapListener)
        if (SamsungNativeBlur.isEnabled(context)) {
            post {
                nativeBlurApplied = SamsungNativeBlur.apply(
                    this,
                    FallbackBlur.radiusPx(context),
                    ColorUtils.setAlphaComponent(surfaceColor, 150),
                    0f,
                )
                invalidate()
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        FallbackBlur.removeBitmapListener(bitmapListener)
    }

    override fun onDraw(canvas: Canvas) {
        if (nativeBlurApplied) {
            // The native blur drawable (background) already draws the blur and the tint.
            super.onDraw(canvas)
            return
        }
        bounds.set(0, 0, width, height)
        // Frosted glass: blurred wallpaper (when available) + translucent surface tint.
        val hasGlass = GlassPainter.drawForView(canvas, this, bounds, 0f)
        tintPaint.color = ColorUtils.setAlphaComponent(surfaceColor, if (hasGlass) 150 else 240)
        canvas.drawRect(bounds, tintPaint)
        super.onDraw(canvas)
    }

    // ---- Horizontal swipe to close (swipe towards the left) ----

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var closing = false
    private var velocityTracker: VelocityTracker? = null

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                closing = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()
                velocityTracker?.addMovement(ev)
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (dx < -touchSlop && abs(dx) > abs(dy) * 1.5f) {
                    closing = true
                    pageOverlay.onPanelDragStart()
                    return true
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!closing) return true // swallow touches so they don't reach the workspace
        velocityTracker?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> pageOverlay.onPanelDrag(ev.x - downX)

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.computeCurrentVelocity(1000)
                pageOverlay.onPanelDragEnd(velocityTracker?.xVelocity ?: 0f)
                velocityTracker?.recycle()
                velocityTracker = null
                closing = false
            }
        }
        return true
    }
}

/** Two-column grid; children are [WidgetCell]s spanning one or two columns. */
class WidgetGrid(context: Context, private val gap: Int) : ViewGroup(context) {

    private val columns = 2

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val colW = (width - gap * (columns - 1)) / columns
        var y = 0
        var col = 0
        var rowH = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i) as WidgetCell
            val span = child.item.span.coerceIn(1, columns)
            if (col + span > columns) {
                y += rowH + gap
                col = 0
                rowH = 0
            }
            val w = colW * span + gap * (span - 1)
            val h = (child.item.heightDp * resources.displayMetrics.density).roundToInt()
            child.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
            )
            rowH = max(rowH, h)
            col += span
        }
        if (childCount > 0) y += rowH
        setMeasuredDimension(width, y)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        val colW = (width - gap * (columns - 1)) / columns
        var y = 0
        var col = 0
        var rowH = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i) as WidgetCell
            val span = child.item.span.coerceIn(1, columns)
            if (col + span > columns) {
                y += rowH + gap
                col = 0
                rowH = 0
            }
            val x = col * (colW + gap)
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
            rowH = max(rowH, child.measuredHeight)
            col += span
        }
    }
}

/** Rounded container for one widget, with long-press detection for the edit menu. */
@SuppressLint("ViewConstructor")
class WidgetCell(
    context: Context,
    val item: WidgetPageItem,
    val hostView: AppWidgetHostView?,
    private val onLongPress: (WidgetCell) -> Unit,
    cornerRadiusDp: Int = 24,
    cardColor: Int = Color.TRANSPARENT,
) : FrameLayout(context) {

    private var longPressed = false
    private val detector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onLongPress(e: MotionEvent) {
                longPressed = true
                performHapticFeedback(HAPTIC_FEEDBACK_ENUMS_LONG_PRESS)
                onLongPress(this@WidgetCell)
            }
        },
    )

    init {
        val radius = cornerRadiusDp * resources.displayMetrics.density
        val rounded = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        // Rounded card behind the widget, and the widget itself clipped to the same shape (the
        // widget view clips itself too: Android 12+ host views install their own outline).
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = radius
            setColor(if (hostView == null) Color.argb(60, 128, 128, 128) else cardColor)
        }
        outlineProvider = rounded
        clipToOutline = true
        if (hostView != null) {
            hostView.outlineProvider = rounded
            hostView.clipToOutline = true
            addView(hostView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) longPressed = false
        detector.onTouchEvent(ev)
        return longPressed
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        detector.onTouchEvent(ev)
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val view = hostView ?: return
        if (w <= 0 || h <= 0) return
        val d = resources.displayMetrics.density
        val size = SizeF(w / d, h / d)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            view.updateAppWidgetSize(Bundle(), listOf(size))
        } else {
            @Suppress("DEPRECATION")
            view.updateAppWidgetSize(
                null,
                size.width.toInt(),
                size.height.toInt(),
                size.width.toInt(),
                size.height.toInt(),
            )
        }
    }

    private companion object {
        const val HAPTIC_FEEDBACK_ENUMS_LONG_PRESS = android.view.HapticFeedbackConstants.LONG_PRESS
    }
}

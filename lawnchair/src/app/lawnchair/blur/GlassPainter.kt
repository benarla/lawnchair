/*
 * Fork addition: draws the region of the shared blurred wallpaper that lies under a UI element,
 * giving dock, folder and search bar backgrounds a "frosted glass" look on devices without
 * window blurs (Samsung One UI). Only the wallpaper is blurred, not the icons behind.
 */
package app.lawnchair.blur

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

object GlassPainter {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shaderMatrix = Matrix()
    private val localToWindow = Matrix()
    private val windowToLocal = Matrix()
    private val rect = RectF()
    private var shader: BitmapShader? = null
    private var shaderBitmap: Bitmap? = null

    /**
     * Draws the blurred wallpaper under [view]'s local rectangle [bounds] with rounded corners.
     * Returns false when no blurred wallpaper is available. Main thread only.
     */
    @JvmStatic
    fun drawForView(canvas: Canvas, view: View, bounds: Rect, cornerRadius: Float): Boolean {
        localToWindow.reset()
        view.transformMatrixToGlobal(localToWindow)
        return draw(
            canvas,
            localToWindow,
            bounds.left.toFloat(),
            bounds.top.toFloat(),
            bounds.right.toFloat(),
            bounds.bottom.toFloat(),
            cornerRadius,
        )
    }

    /** Same as [drawForView] for content whose top-left is at ([windowX], [windowY]) in the window. */
    @JvmStatic
    fun drawAt(
        canvas: Canvas,
        windowX: Float,
        windowY: Float,
        width: Float,
        height: Float,
        cornerRadius: Float,
    ): Boolean {
        localToWindow.reset()
        localToWindow.setTranslate(windowX, windowY)
        return draw(canvas, localToWindow, 0f, 0f, width, height, cornerRadius)
    }

    private fun draw(
        canvas: Canvas,
        toWindow: Matrix,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        cornerRadius: Float,
    ): Boolean {
        val bitmap = FallbackBlur.sharedBitmap ?: return false
        val srcW = FallbackBlur.sharedSourceWidth
        val srcH = FallbackBlur.sharedSourceHeight
        if (srcW <= 0 || srcH <= 0 || right <= left || bottom <= top) return false
        if (!toWindow.invert(windowToLocal)) return false

        if (shaderBitmap !== bitmap) {
            shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            shaderBitmap = bitmap
        }
        // bitmap -> window (undo the downscale), then window -> local coordinates.
        shaderMatrix.setScale(srcW.toFloat() / bitmap.width, srcH.toFloat() / bitmap.height)
        // Follow the wallpaper scroll offset, like the system wallpaper.
        shaderMatrix.postTranslate(FallbackBlur.bitmapLeft(), 0f)
        shaderMatrix.postConcat(windowToLocal)
        shader!!.setLocalMatrix(shaderMatrix)
        paint.shader = shader
        rect.set(left, top, right, bottom)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, paint)
        return true
    }
}

/**
 * Background drawable that paints the blurred wallpaper under [host] and then [inner]
 * (typically a translucent tinted rounded rectangle) on top.
 */
class GlassDrawable(
    private val host: View,
    private val inner: Drawable,
    private val cornerRadius: Float,
) : Drawable() {

    private val invalidator = Runnable { invalidateSelf() }

    init {
        host.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                FallbackBlur.addBitmapListener(invalidator)
                invalidateSelf()
            }

            override fun onViewDetachedFromWindow(v: View) {
                FallbackBlur.removeBitmapListener(invalidator)
            }
        })
        if (host.isAttachedToWindow) FallbackBlur.addBitmapListener(invalidator)
    }

    override fun draw(canvas: Canvas) {
        GlassPainter.drawForView(canvas, host, bounds, cornerRadius)
        inner.draw(canvas)
    }

    override fun onBoundsChange(bounds: Rect) {
        inner.bounds = bounds
    }

    override fun setAlpha(alpha: Int) {
        inner.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        inner.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

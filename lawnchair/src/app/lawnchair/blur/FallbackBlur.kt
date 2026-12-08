/*
 * Fork addition: software blur fallback for devices whose SurfaceFlinger does not support
 * cross-window blurs (ro.surface_flinger.supports_background_blur = false), such as Samsung
 * One UI devices. On those devices AOSP/Lawnchair compute a blur radius of 0 and the app drawer
 * shows an opaque fallback colour. This helper re-enables:
 *  - the in-window RenderEffect blur of workspace/hotseat (no permission needed), and
 *  - a pre-blurred copy of the static wallpaper drawn behind the launcher content, faded in with
 *    the launcher depth (needs wallpaper read access, like the existing "Blur wallpaper" option).
 */
package app.lawnchair.blur

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.util.Log
import androidx.core.graphics.ColorUtils
import app.lawnchair.preferences.PreferenceManager
import app.lawnchair.util.FileAccessManager
import app.lawnchair.util.FileAccessState
import com.android.launcher3.Utilities
import com.android.launcher3.util.Themes
import com.android.systemui.shared.system.BlurUtils
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow

object FallbackBlur {

    private const val TAG = "FallbackBlur"

    /** Result of the last attempt to build the blurred wallpaper, shown in settings. */
    enum class WallpaperStatus { NOT_LOADED, LOADED, NO_PERMISSION, LIVE_WALLPAPER, UNAVAILABLE, ERROR }

    @JvmStatic
    @Volatile
    var wallpaperStatus: WallpaperStatus = WallpaperStatus.NOT_LOADED
        private set

    @JvmStatic
    @Volatile
    var wallpaperError: String? = null
        private set

    /** Blurred wallpaper shared with the dock, folders and search bar ("glass" backgrounds). */
    @JvmStatic
    @Volatile
    var sharedBitmap: Bitmap? = null
        private set

    /** Size (px) of the area the shared bitmap covers, i.e. the launcher root view. */
    @JvmStatic
    @Volatile
    var sharedSourceWidth: Int = 0
        private set

    @JvmStatic
    @Volatile
    var sharedSourceHeight: Int = 0
        private set

    /** Incremented each time [sharedBitmap] changes; observed by Compose UI. */
    val bitmapVersion = MutableStateFlow(0)

    private val bitmapListeners = CopyOnWriteArraySet<Runnable>()

    /** Publishes a new blurred wallpaper. Main thread only. */
    @JvmStatic
    fun publishBitmap(bitmap: Bitmap?, sourceWidth: Int, sourceHeight: Int) {
        sharedBitmap = bitmap
        sharedSourceWidth = sourceWidth
        sharedSourceHeight = sourceHeight
        bitmapVersion.value++
        bitmapListeners.forEach { it.run() }
    }

    @JvmStatic
    fun addBitmapListener(listener: Runnable) {
        bitmapListeners.add(listener)
    }

    @JvmStatic
    fun removeBitmapListener(listener: Runnable) {
        bitmapListeners.remove(listener)
    }

    @JvmStatic
    fun isDockGlassEnabled(context: Context): Boolean = isEnabled(context) &&
        PreferenceManager.getInstance(context).fallbackBlurDock.get()

    @JvmStatic
    fun isFolderGlassEnabled(context: Context): Boolean = isEnabled(context) &&
        PreferenceManager.getInstance(context).fallbackBlurFolders.get()

    @JvmStatic
    fun isSearchGlassEnabled(context: Context): Boolean = isEnabled(context) &&
        PreferenceManager.getInstance(context).fallbackBlurSearch.get()

    /** Downscale factor applied before blurring. The bitmap is upscaled (filtered) when drawn. */
    private const val DOWNSCALE = 8

    /** User-selected blur radius (dp, default 30 = quickstep's max_depth_blur_radius_enhanced), in px. */
    @JvmStatic
    fun radiusPx(context: Context): Int {
        val dp = PreferenceManager.getInstance(context).fallbackBlurRadius.get()
        return (dp * context.resources.displayMetrics.density).roundToInt()
    }

    /** True when the device can't render window blurs but can run RenderEffect (API 31+). */
    @JvmStatic
    fun isDeviceEligible(): Boolean = Utilities.ATLEAST_S && !safeSupportsWindowBlurs()

    /** True when the fallback should be used: eligible device and the user setting is on. */
    @JvmStatic
    fun isEnabled(context: Context): Boolean = isDeviceEligible() &&
        PreferenceManager.getInstance(context).enableFallbackBlur.get()

    /** True when blur-styled (translucent) UI should be used: native blur or the fallback. */
    @JvmStatic
    fun isBlurStyleActive(context: Context): Boolean = safeSupportsWindowBlurs() || isEnabled(context)

    /** True when the wallpaper layer of the fallback can be used (wallpaper is readable). */
    @JvmStatic
    fun canReadWallpaper(context: Context): Boolean = FileAccessManager.getInstance(context)
        .wallpaperAccessState.value != FileAccessState.Denied

    private fun safeSupportsWindowBlurs(): Boolean = try {
        BlurUtils.supportsBlursOnWindows()
    } catch (t: Throwable) {
        // Hidden API unavailable: treat as unsupported so the fallback kicks in.
        false
    }

    /** Number of pre-blurred levels used by the progressive blur. */
    const val PROGRESSIVE_LEVELS = 4

    /** Whether the progressive (multi-level) blur is enabled. */
    @JvmStatic
    fun isProgressive(context: Context): Boolean = PreferenceManager.getInstance(context).fallbackBlurProgressive.get()

    /**
     * Material You tint applied over the blurred wallpaper ("tinted glass"), or 0 when disabled.
     * Must be called with a themed (activity) context.
     */
    @JvmStatic
    fun tintColor(context: Context): Int {
        val prefs = PreferenceManager.getInstance(context)
        if (!prefs.fallbackBlurTint.get()) return 0
        val alpha = (prefs.fallbackBlurTintStrength.get().coerceIn(0, 100) * 255 / 100)
        return ColorUtils.setAlphaComponent(Themes.getColorAccent(context), alpha)
    }

    /**
     * Renders the current static wallpaper, centre-cropped to [width] x [height], downscaled and
     * blurred at [levels] increasing radii up to [radiusPx] (full-resolution pixels). The last
     * bitmap is the full blur. [tint] (ARGB, 0 = none) is blended in proportionally to each
     * level. Returns null for missing permission, no image or any failure. Off the main thread.
     */
    @JvmStatic
    fun createBlurredWallpaperLevels(
        context: Context,
        width: Int,
        height: Int,
        radiusPx: Int,
        levels: Int,
        tint: Int,
    ): Array<Bitmap>? {
        if (width <= 0 || height <= 0 || levels < 1) return null
        return try {
            val wm = android.app.WallpaperManager.getInstance(context)
            val isLive = wm.wallpaperInfo != null
            val wallpaper: Drawable? = wm.drawable
            if (wallpaper == null) {
                setStatus(if (isLive) WallpaperStatus.LIVE_WALLPAPER else WallpaperStatus.UNAVAILABLE)
                return null
            }
            val w = max(1, width / DOWNSCALE)
            val h = max(1, height / DOWNSCALE)
            val source = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            drawCenterCrop(wallpaper, Canvas(source), w, h)
            val maxR = radiusPx.toFloat() / DOWNSCALE
            val tintAlpha = Color.alpha(tint)
            val result = Array(levels) { i ->
                val fraction = (i + 1).toFloat() / levels
                val bmp = source.copy(Bitmap.Config.ARGB_8888, true)
                // Three box-blur passes approximate a gaussian blur.
                StackBoxBlur.blur(bmp, max(1, (maxR * fraction).roundToInt()), passes = 3)
                if (tintAlpha > 0) {
                    val levelTint = ColorUtils.setAlphaComponent(tint, (tintAlpha * fraction).roundToInt())
                    Canvas(bmp).drawColor(levelTint)
                }
                bmp
            }
            // A live wallpaper only exposes its static preview/fallback image.
            setStatus(if (isLive) WallpaperStatus.LIVE_WALLPAPER else WallpaperStatus.LOADED)
            result
        } catch (e: SecurityException) {
            Log.w(TAG, "No permission to read the wallpaper", e)
            setStatus(WallpaperStatus.NO_PERMISSION, e.message)
            null
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to create blurred wallpaper", t)
            setStatus(WallpaperStatus.ERROR, "${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun setStatus(status: WallpaperStatus, error: String? = null) {
        wallpaperStatus = status
        wallpaperError = error
    }

    private fun drawCenterCrop(d: Drawable, canvas: Canvas, w: Int, h: Int) {
        val dw = d.intrinsicWidth
        val dh = d.intrinsicHeight
        if (dw <= 0 || dh <= 0) {
            d.setBounds(0, 0, w, h)
            d.draw(canvas)
            return
        }
        val scale = max(w.toFloat() / dw, h.toFloat() / dh)
        val sw = (dw * scale).roundToInt()
        val sh = (dh * scale).roundToInt()
        val left = (w - sw) / 2
        val top = (h - sh) / 2
        d.setBounds(left, top, left + sw, top + sh)
        d.draw(canvas)
    }

    /** Draws [bitmap] stretched over [bounds] with bilinear filtering at [alpha] (0..255). */
    @JvmStatic
    fun drawScaled(canvas: Canvas, bitmap: Bitmap, bounds: Rect, paint: Paint, alpha: Int) {
        paint.alpha = alpha
        paint.isFilterBitmap = true
        canvas.drawBitmap(bitmap, null, bounds, paint)
    }
}

/** Small, dependency-free box blur on an ARGB_8888 bitmap (in place). */
internal object StackBoxBlur {

    fun blur(bitmap: Bitmap, radius: Int, passes: Int) {
        val w = bitmap.width
        val h = bitmap.height
        if (radius < 1 || w < 2 || h < 2) return
        val src = IntArray(w * h)
        val tmp = IntArray(w * h)
        bitmap.getPixels(src, 0, w, 0, 0, w, h)
        repeat(passes) {
            // Horizontal pass: one line per row, pixels 1 apart.
            for (y in 0 until h) boxLine(src, tmp, start = y * w, step = 1, length = w, r = radius)
            // Vertical pass: one line per column, pixels w apart.
            for (x in 0 until w) boxLine(tmp, src, start = x, step = w, length = h, r = radius)
        }
        bitmap.setPixels(src, 0, w, 0, 0, w, h)
    }

    /** Running-sum box filter along one line, clamping at the edges. */
    private fun boxLine(input: IntArray, output: IntArray, start: Int, step: Int, length: Int, r: Int) {
        val div = 2 * r + 1
        val sum = IntArray(4)
        for (i in -r..r) add(sum, input[start + i.coerceIn(0, length - 1) * step], 1)
        for (i in 0 until length) {
            output[start + i * step] = ((sum[0] / div) shl 24) or
                ((sum[1] / div) shl 16) or
                ((sum[2] / div) shl 8) or
                (sum[3] / div)
            add(sum, input[start + (i + r + 1).coerceIn(0, length - 1) * step], 1)
            add(sum, input[start + (i - r).coerceIn(0, length - 1) * step], -1)
        }
    }

    private fun add(sum: IntArray, p: Int, sign: Int) {
        sum[0] += sign * (p ushr 24)
        sum[1] += sign * ((p shr 16) and 0xFF)
        sum[2] += sign * ((p shr 8) and 0xFF)
        sum[3] += sign * (p and 0xFF)
    }
}

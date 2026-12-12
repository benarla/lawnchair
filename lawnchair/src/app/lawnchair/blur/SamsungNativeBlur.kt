/*
 * Fork addition: One UI's own blur (SemBlurInfo, "window" mode) for third-party apps.
 *
 * One UI disables Android's cross-window blur, but its framework exposes a Samsung API that blurs
 * what is behind the app window (the wallpaper) inside a view's bounds, with a tint colour and
 * rounded corners. It is not in the SDK, so it is looked up by reflection and switched off for
 * the session at the first failure. Applying it replaces the view's background with a blur
 * drawable, so it is only used on views whose background we own.
 *
 * Independent implementation; the idea (that this API works for regular apps) comes from the
 * open-source Supernova launcher.
 */
package app.lawnchair.blur

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.util.Log
import android.view.View
import app.lawnchair.preferences.PreferenceManager
import java.lang.reflect.Constructor
import java.lang.reflect.Method

@SuppressLint("PrivateApi")
object SamsungNativeBlur {

    private const val TAG = "SamsungNativeBlur"
    private const val MODE_WINDOW = 0
    private const val FEATURE_WINDOW_BLUR = "SEC_FLOATING_FEATURE_GRAPHICS_SUPPORT_3D_SURFACE_TRANSITION_FLAG"
    private const val SETTING_REDUCE_TRANSPARENCY = "accessibility_reduce_transparency"

    /** One UI logs every apply; radii are rounded to this step to limit calls during animations. */
    private const val RADIUS_STEP = 8

    private class Reflection(
        val builderCtor: Constructor<*>,
        val setRadius: Method,
        val setColor: Method,
        val setCorners: Method,
        val build: Method,
        val setBlurInfo: Method,
    )

    @Volatile
    private var failed = false

    private val reflection: Reflection? by lazy {
        try {
            val infoClass = Class.forName("android.view.SemBlurInfo")
            val builderClass = Class.forName("android.view.SemBlurInfo\$Builder")
            val i = Int::class.javaPrimitiveType
            val f = Float::class.javaPrimitiveType
            Reflection(
                builderCtor = builderClass.getConstructor(i),
                setRadius = builderClass.getMethod("setRadius", i),
                setColor = builderClass.getMethod("setBackgroundColor", i),
                setCorners = builderClass.getMethod("setBackgroundCornerRadius", f, f, f, f),
                build = builderClass.getMethod("build"),
                setBlurInfo = View::class.java.getMethod("semSetBlurInfo", infoClass),
            )
        } catch (t: Throwable) {
            Log.i(TAG, "SemBlurInfo not available: $t")
            null
        }
    }

    /** One UI refuses window blur on models without this graphics feature. */
    private val modelSupportsWindowBlur: Boolean by lazy {
        try {
            val cls = Class.forName("com.samsung.android.feature.SemFloatingFeature")
            val instance = cls.getMethod("getInstance").invoke(null)
            cls.getMethod("getBoolean", String::class.java).invoke(instance, FEATURE_WINDOW_BLUR) as Boolean
        } catch (t: Throwable) {
            false
        }
    }

    /** API present, model supported and "Reduce transparency and blur" off. */
    @JvmStatic
    fun isAvailable(context: Context): Boolean {
        if (failed || reflection == null || !modelSupportsWindowBlur) return false
        val reduce = try {
            Settings.System.getInt(context.contentResolver, SETTING_REDUCE_TRANSPARENCY, 0)
        } catch (t: Throwable) {
            0
        }
        return reduce == 0
    }

    /** Available and enabled in the fork settings (and the fallback blur is on). */
    @JvmStatic
    fun isEnabled(context: Context): Boolean = FallbackBlur.isEnabled(context) &&
        PreferenceManager.getInstance(context).nativeSamsungBlur.get() &&
        isAvailable(context)

    @JvmStatic
    fun step(radiusPx: Int): Int = if (radiusPx <= 0) 0 else (radiusPx / RADIUS_STEP * RADIUS_STEP).coerceAtLeast(1)

    /**
     * Blurs behind [view] with [radiusPx], under [color] (ARGB tint, can be transparent), with
     * the same corner radius everywhere. Returns false if the blur could not be applied.
     */
    @JvmStatic
    fun apply(view: View, radiusPx: Int, color: Int, cornerRadius: Float): Boolean {
        val r = reflection ?: return false
        if (failed) return false
        return try {
            val builder = r.builderCtor.newInstance(MODE_WINDOW)
            r.setRadius.invoke(builder, radiusPx)
            r.setColor.invoke(builder, color)
            r.setCorners.invoke(builder, cornerRadius, cornerRadius, cornerRadius, cornerRadius)
            r.setBlurInfo.invoke(view, r.build.invoke(builder))
            true
        } catch (t: Throwable) {
            failed = true
            Log.w(TAG, "SemBlurInfo apply failed, disabled for this session", t)
            false
        }
    }

    /** Removes the blur (and with it the view's background). */
    @JvmStatic
    fun clear(view: View) {
        val r = reflection ?: return
        if (failed) return
        try {
            r.setBlurInfo.invoke(view, null)
        } catch (t: Throwable) {
            failed = true
            Log.w(TAG, "SemBlurInfo clear failed", t)
        }
    }
}

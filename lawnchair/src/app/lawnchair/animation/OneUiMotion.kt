package app.lawnchair.animation

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.TimeInterpolator
import android.content.Context
import android.os.PowerManager
import android.view.View
import android.view.animation.PathInterpolator
import app.lawnchair.LawnchairApp
import app.lawnchair.LawnchairLauncher
import app.lawnchair.preferences.PreferenceManager
import app.lawnchair.util.isSamsungStock
import com.android.launcher3.CellLayout
import com.android.launcher3.LauncherAnimUtils
import com.android.launcher3.LauncherState
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * "Match One UI animations": home-return motion tuned to feel like One UI Home.
 *
 * On One UI the system does not fly the closing window into a third-party launcher's icon:
 * it shrinks the window under the finger and fades it out. So the launcher makes the landing
 * itself:
 *  - the home content settles in with a soft spring (small zoom, quick fade),
 *  - the icon of the app being closed appears enlarged and eases down to its normal size,
 *    as if the app were shrinking back into it (it never goes below its normal size).
 * The real icon stays visible the whole time (no stand-in surface drawn over it), so its size
 * never jumps.
 */
object OneUiMotion {

    /** One UI's standard "sine out" style easing. */
    @JvmField
    val EASE = PathInterpolator(0.22f, 0.25f, 0f, 1f)

    // Home content (pages + dock): soft spring, almost no overshoot.
    private const val HOME_SCALE_FROM = 0.94f
    private const val HOME_SCALE_DURATION = 500L
    private const val HOME_ALPHA_FROM = 0.4f
    private const val HOME_ALPHA_DURATION = 200L
    private val HOME_SPRING = SpringInterpolator(dampingRatio = 0.8f, frequency = 8f)

    // Icon of the closed app: appears enlarged and eases down to its normal size.
    // The easing is monotonic, so the icon never gets smaller than its normal size.
    private const val ICON_SCALE_FROM = 1.25f
    private const val ICON_DELAY = 90L
    private const val ICON_SCALE_DURATION = 450L
    private const val ICON_ALPHA_DURATION = 110L

    private var running: AnimatorSet? = null

    @JvmStatic
    fun isEnabled(context: Context): Boolean = isSamsungStock &&
        !LawnchairApp.isRecentsEnabled &&
        PreferenceManager.getInstance(context).oneUiMotion.get()

    /** True when the activity stops because the user left for an app (screen still on). */
    @JvmStatic
    fun leftForApp(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isInteractive
    }

    /**
     * Builds the return-home animation. [targetIcon] is the icon of the app being closed, when
     * known; it appears enlarged and eases down to its normal size. Every animated view is restored when the animation ends
     * or is cancelled.
     */
    @JvmStatic
    fun createHomeReveal(
        launcher: LawnchairLauncher,
        startDelay: Long = 0L,
        targetIcon: View? = null,
    ): AnimatorSet {
        running?.cancel()
        val containers = ArrayList<View>()
        launcher.workspace.forEachVisiblePage { page -> containers.add((page as CellLayout).shortcutsAndWidgets) }
        containers.add(launcher.hotseat)

        val set = AnimatorSet()
        for (view in containers) {
            view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            set.play(
                ObjectAnimator.ofFloat(view, LauncherAnimUtils.SCALE_PROPERTY, HOME_SCALE_FROM, 1f).apply {
                    duration = HOME_SCALE_DURATION
                    interpolator = HOME_SPRING
                },
            )
            set.play(
                ObjectAnimator.ofFloat(view, View.ALPHA, HOME_ALPHA_FROM, 1f).apply {
                    duration = HOME_ALPHA_DURATION
                    interpolator = EASE
                },
            )
        }

        val icon = targetIcon?.takeIf { it.isAttachedToWindow }
        val iconAlpha = icon?.alpha ?: 1f
        if (icon != null) {
            val scaleX = ObjectAnimator.ofFloat(icon, View.SCALE_X, ICON_SCALE_FROM, 1f)
            val scaleY = ObjectAnimator.ofFloat(icon, View.SCALE_Y, ICON_SCALE_FROM, 1f)
            for (anim in listOf(scaleX, scaleY)) {
                anim.duration = ICON_SCALE_DURATION
                anim.interpolator = EASE
                anim.startDelay = ICON_DELAY
                set.play(anim)
            }
            set.play(
                ObjectAnimator.ofFloat(icon, View.ALPHA, 0f, iconAlpha).apply {
                    duration = ICON_ALPHA_DURATION
                    this.startDelay = ICON_DELAY
                    interpolator = EASE
                },
            )
        }

        set.startDelay = startDelay
        launcher.pauseExpensiveViewUpdates()
        set.addListener(
            object : AnimatorListenerAdapter() {
                private var done = false

                override fun onAnimationStart(animation: Animator) {
                    // Hide the icon until its pop starts (its animators have their own delay).
                    if (icon != null) {
                        icon.alpha = 0f
                        icon.scaleX = ICON_SCALE_FROM
                        icon.scaleY = ICON_SCALE_FROM
                    }
                }

                override fun onAnimationCancel(animation: Animator) = finish()
                override fun onAnimationEnd(animation: Animator) = finish()
                private fun finish() {
                    if (done) return
                    done = true
                    for (view in containers) {
                        LauncherAnimUtils.SCALE_PROPERTY.set(view, 1f)
                        view.alpha = 1f
                        view.setLayerType(View.LAYER_TYPE_NONE, null)
                    }
                    if (icon != null) {
                        icon.scaleX = 1f
                        icon.scaleY = 1f
                        icon.alpha = iconAlpha
                    }
                    launcher.resumeExpensiveViewUpdates()
                    if (running === set) running = null
                }
            },
        )
        running = set
        return set
    }

    /** Plays the reveal when coming back home without a gesture-nav contract. */
    @JvmStatic
    fun playHomeReveal(launcher: LawnchairLauncher) {
        if (!launcher.isInState(LauncherState.NORMAL)) return
        createHomeReveal(launcher).start()
    }

    /**
     * Damped spring response (0 → 1) as a time interpolator, so it can drive fixed-length
     * animators. [frequency] is the natural frequency over the whole animation; a small
     * correction makes the curve end exactly on 1.
     */
    private class SpringInterpolator(
        private val dampingRatio: Float,
        private val frequency: Float,
    ) : TimeInterpolator {
        private val damped = frequency * sqrt(1f - dampingRatio * dampingRatio)
        private val endError = 1f - raw(1f)

        private fun raw(t: Float): Float {
            val decay = exp(-dampingRatio * frequency * t)
            return 1f - decay * (cos(damped * t) + (dampingRatio * frequency / damped) * sin(damped * t))
        }

        override fun getInterpolation(input: Float): Float {
            if (input <= 0f) return 0f
            if (input >= 1f) return 1f
            val t2 = input * input
            return raw(input) + endError * t2 * t2
        }
    }
}

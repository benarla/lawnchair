package app.lawnchair.animation

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Context
import android.os.PowerManager
import android.util.Property
import android.view.View
import android.view.animation.PathInterpolator
import app.lawnchair.LawnchairApp
import app.lawnchair.LawnchairLauncher
import app.lawnchair.preferences.PreferenceManager
import app.lawnchair.util.isSamsungStock
import com.android.launcher3.CellLayout
import com.android.launcher3.LauncherAnimUtils
import com.android.launcher3.LauncherState
import com.android.launcher3.statemanager.StateManager

/**
 * "Match One UI animations": home-return motion modelled on Amorphous / One UI Home.
 *
 * While One UI shrinks and fades the closing window, the launcher brings its content back:
 *  - the home pages zoom in slightly (96 % → 100 %) and fade in,
 *  - the dock slides back in from the screen edge (from the bottom, or from the side for a
 *    vertical dock) and fades in,
 *  - the icon of the app being closed appears enlarged and eases down to its normal size
 *    (monotonic easing: it never gets smaller than its normal size).
 * All motion uses one decelerating curve with no overshoot. The real icon stays visible the
 * whole time (no stand-in surface drawn over it), so its size never jumps.
 */
object OneUiMotion {

    /** One UI's standard "sine out" style easing (monotonic, no overshoot). */
    @JvmField
    val EASE = PathInterpolator(0.22f, 0.25f, 0f, 1f)

    // Home pages.
    private const val PAGE_SCALE_FROM = 0.96f
    private const val PAGE_ALPHA_FROM = 0.3f
    private const val PAGE_DURATION = 320L
    private const val PAGE_ALPHA_DURATION = 180L

    // Dock: slides in from the edge it is attached to.
    private const val DOCK_OFFSET_DP = 36f
    private const val DOCK_DURATION = 340L
    private const val DOCK_ALPHA_DURATION = 160L

    // Icon of the closed app: enlarged, then eases down to its normal size.
    private const val ICON_SCALE_FROM = 1.2f
    private const val ICON_DELAY = 60L
    private const val ICON_SCALE_DURATION = 380L
    private const val ICON_ALPHA_DURATION = 100L

    // App launch: if the launcher is still in front this long after the launch animation
    // (launch failed, app opened in a pop-up...), the home content is brought back.
    private const val LAUNCH_FALLBACK_DELAY = 1200L

    const val SPEED_MIN = 50
    const val SPEED_MAX = 200

    private var running: AnimatorSet? = null

    /** Puts the home content back after an app launch animation; null when nothing pending. */
    private var launchRestore: (() -> Unit)? = null
    private var launchFallback: Runnable? = null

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

    /** Speed multiplier from the settings slider (50 % to 200 %, 100 % = default speed). */
    private fun speed(context: Context): Float = PreferenceManager.getInstance(context).oneUiMotionSpeed.get().coerceIn(SPEED_MIN, SPEED_MAX) / 100f

    /** Speed captured when an animation is built, used by [animator]. */
    private var currentSpeed = 1f

    private fun animator(view: View, property: Property<View, Float>, from: Float, to: Float, duration: Long, delay: Long = 0L) = ObjectAnimator.ofFloat(view, property, from, to).also {
        it.duration = (duration / currentSpeed).toLong()
        it.startDelay = (delay / currentSpeed).toLong()
        it.interpolator = EASE
    }

    /**
     * Builds the return-home animation. [targetIcon] is the icon of the app being closed, when
     * known. Every animated view gets its original values back when the animation ends or is
     * cancelled; the animation is also cancelled if the launcher leaves the home state.
     */
    @JvmStatic
    fun createHomeReveal(
        launcher: LawnchairLauncher,
        startDelay: Long = 0L,
        targetIcon: View? = null,
    ): AnimatorSet {
        running?.cancel()
        restoreAfterLaunch()
        currentSpeed = speed(launcher)
        val set = AnimatorSet()
        val restores = ArrayList<() -> Unit>()
        val layered = ArrayList<View>()

        // Home pages: slight zoom-in + fade-in.
        val pages = ArrayList<View>()
        launcher.workspace.forEachVisiblePage { page -> pages.add((page as CellLayout).shortcutsAndWidgets) }
        for (view in pages) {
            val baseScale = view.scaleX
            val baseAlpha = view.alpha
            layered.add(view)
            set.play(animator(view, LauncherAnimUtils.SCALE_PROPERTY, baseScale * PAGE_SCALE_FROM, baseScale, PAGE_DURATION))
            set.play(animator(view, View.ALPHA, baseAlpha * PAGE_ALPHA_FROM, baseAlpha, PAGE_ALPHA_DURATION))
            restores.add {
                LauncherAnimUtils.SCALE_PROPERTY.set(view, baseScale)
                view.alpha = baseAlpha
            }
        }

        // Dock: slide in from its edge + fade-in.
        val dock: View = launcher.hotseat
        val dp = launcher.deviceProfile
        val offset = DOCK_OFFSET_DP * launcher.resources.displayMetrics.density
        val baseAlpha = dock.alpha
        layered.add(dock)
        if (dp.isVerticalBarLayout) {
            val baseX = dock.translationX
            val from = if (dp.isSeascape) baseX - offset else baseX + offset
            set.play(animator(dock, View.TRANSLATION_X, from, baseX, DOCK_DURATION))
            restores.add { dock.translationX = baseX }
        } else {
            val baseY = dock.translationY
            set.play(animator(dock, View.TRANSLATION_Y, baseY + offset, baseY, DOCK_DURATION))
            restores.add { dock.translationY = baseY }
        }
        set.play(animator(dock, View.ALPHA, 0f, baseAlpha, DOCK_ALPHA_DURATION))
        restores.add { dock.alpha = baseAlpha }

        // Icon of the closed app: enlarged, then down to its normal size.
        val icon = targetIcon?.takeIf { it.isAttachedToWindow }
        if (icon != null) {
            val baseScaleX = icon.scaleX
            val baseScaleY = icon.scaleY
            val iconAlpha = icon.alpha
            set.play(animator(icon, View.SCALE_X, baseScaleX * ICON_SCALE_FROM, baseScaleX, ICON_SCALE_DURATION, ICON_DELAY))
            set.play(animator(icon, View.SCALE_Y, baseScaleY * ICON_SCALE_FROM, baseScaleY, ICON_SCALE_DURATION, ICON_DELAY))
            set.play(animator(icon, View.ALPHA, 0f, iconAlpha, ICON_ALPHA_DURATION, ICON_DELAY))
            restores.add {
                icon.scaleX = baseScaleX
                icon.scaleY = baseScaleY
                icon.alpha = iconAlpha
            }
        }

        val stateListener = object : StateManager.StateListener<LauncherState> {
            override fun onStateTransitionStart(toState: LauncherState) {
                if (toState != LauncherState.NORMAL) set.cancel()
            }
        }

        set.startDelay = startDelay
        set.addListener(
            object : AnimatorListenerAdapter() {
                private var done = false

                override fun onAnimationStart(animation: Animator) {
                    // Hide the icon until its own (delayed) animation starts.
                    icon?.alpha = 0f
                }

                override fun onAnimationCancel(animation: Animator) = finish()
                override fun onAnimationEnd(animation: Animator) = finish()
                private fun finish() {
                    if (done) return
                    done = true
                    launcher.stateManager.removeStateListener(stateListener)
                    for (restore in restores) restore()
                    for (view in layered) view.setLayerType(View.LAYER_TYPE_NONE, null)
                    launcher.resumeExpensiveViewUpdates()
                    if (running === set) running = null
                }
            },
        )
        for (view in layered) view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        launcher.pauseExpensiveViewUpdates()
        launcher.stateManager.addStateListener(stateListener)
        running = set
        return set
    }

    /**
     * App launch from the home screen: the return-home motion played the other way. Pages zoom
     * out slightly and fade, the dock slides out towards its edge and fades, the tapped icon
     * grows and fades. The content stays like that while the app opens, and is put back when
     * the launcher stops (invisible to the user) or, if the launcher is still in front after a
     * short delay, with the return-home motion.
     */
    @JvmStatic
    fun playAppLaunch(launcher: LawnchairLauncher, launchedFrom: View?) {
        if (!launcher.isInState(LauncherState.NORMAL)) return
        running?.cancel()
        restoreAfterLaunch()
        currentSpeed = speed(launcher)

        val set = AnimatorSet()
        val restores = ArrayList<() -> Unit>()
        val layered = ArrayList<View>()

        val pages = ArrayList<View>()
        launcher.workspace.forEachVisiblePage { page -> pages.add((page as CellLayout).shortcutsAndWidgets) }
        for (view in pages) {
            val baseScale = view.scaleX
            val baseAlpha = view.alpha
            layered.add(view)
            set.play(animator(view, LauncherAnimUtils.SCALE_PROPERTY, baseScale, baseScale * PAGE_SCALE_FROM, PAGE_DURATION))
            set.play(animator(view, View.ALPHA, baseAlpha, baseAlpha * PAGE_ALPHA_FROM, PAGE_ALPHA_DURATION))
            restores.add {
                LauncherAnimUtils.SCALE_PROPERTY.set(view, baseScale)
                view.alpha = baseAlpha
            }
        }

        val dock: View = launcher.hotseat
        val dp = launcher.deviceProfile
        val offset = DOCK_OFFSET_DP * launcher.resources.displayMetrics.density
        val dockAlpha = dock.alpha
        layered.add(dock)
        if (dp.isVerticalBarLayout) {
            val baseX = dock.translationX
            val to = if (dp.isSeascape) baseX - offset else baseX + offset
            set.play(animator(dock, View.TRANSLATION_X, baseX, to, DOCK_DURATION))
            restores.add { dock.translationX = baseX }
        } else {
            val baseY = dock.translationY
            set.play(animator(dock, View.TRANSLATION_Y, baseY, baseY + offset, DOCK_DURATION))
            restores.add { dock.translationY = baseY }
        }
        set.play(animator(dock, View.ALPHA, dockAlpha, 0f, DOCK_ALPHA_DURATION))
        restores.add { dock.alpha = dockAlpha }

        val icon = launchedFrom?.takeIf { it.isAttachedToWindow }
        if (icon != null) {
            val baseScaleX = icon.scaleX
            val baseScaleY = icon.scaleY
            val iconAlpha = icon.alpha
            set.play(animator(icon, View.SCALE_X, baseScaleX, baseScaleX * ICON_SCALE_FROM, ICON_SCALE_DURATION))
            set.play(animator(icon, View.SCALE_Y, baseScaleY, baseScaleY * ICON_SCALE_FROM, ICON_SCALE_DURATION))
            set.play(animator(icon, View.ALPHA, iconAlpha, 0f, ICON_SCALE_DURATION))
            restores.add {
                icon.scaleX = baseScaleX
                icon.scaleY = baseScaleY
                icon.alpha = iconAlpha
            }
        }

        val stateListener = object : StateManager.StateListener<LauncherState> {
            override fun onStateTransitionStart(toState: LauncherState) {
                if (toState != LauncherState.NORMAL) restoreAfterLaunch()
            }
        }
        launchRestore = {
            launcher.stateManager.removeStateListener(stateListener)
            launchFallback?.let { launcher.workspace.removeCallbacks(it) }
            launchFallback = null
            if (running === set) running = null
            set.cancel()
            for (r in restores) r()
            for (view in layered) view.setLayerType(View.LAYER_TYPE_NONE, null)
            launcher.resumeExpensiveViewUpdates()
        }

        set.addListener(
            object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (running === set) running = null
                    if (cancelled || launchRestore == null) return
                    val fallback = Runnable {
                        launchFallback = null
                        if (launchRestore != null && launcher.hasBeenResumed()) {
                            // createHomeReveal puts the content back first, then animates it in.
                            createHomeReveal(launcher).start()
                        }
                    }
                    launchFallback = fallback
                    launcher.workspace.postDelayed(fallback, LAUNCH_FALLBACK_DELAY)
                }
            },
        )
        for (view in layered) view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        launcher.pauseExpensiveViewUpdates()
        launcher.stateManager.addStateListener(stateListener)
        running = set
        set.start()
    }

    /** Puts the home content back if an app launch animation left it hidden. */
    @JvmStatic
    fun restoreAfterLaunch() {
        val restore = launchRestore ?: return
        launchRestore = null
        restore()
    }

    /** Plays the reveal when coming back home without a gesture-nav contract. */
    @JvmStatic
    fun playHomeReveal(launcher: LawnchairLauncher) {
        if (!launcher.isInState(LauncherState.NORMAL)) return
        createHomeReveal(launcher).start()
    }
}

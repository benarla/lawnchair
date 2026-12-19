package app.lawnchair.animation

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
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

/**
 * "Match One UI animations": home-return motion tuned to feel like One UI Home.
 *
 * On One UI a third-party launcher cannot drive the app-close transition itself, but the
 * system still offers the gesture-nav contract (the window shrinks into the app icon) and
 * leaves the launcher free to animate its own content. This object:
 *  - lets the contract run on Samsung (Lawnchair disables it there by default),
 *  - replaces Lawnchair's springy icon / full-screen overlay / depth animation with a single
 *    lightweight reveal of the home content using One UI's easing and timing,
 *  - plays the same reveal when returning home without the contract (button, back gesture).
 */
object OneUiMotion {

    /** One UI's standard "sine out" style easing used for home transitions. */
    @JvmField
    val EASE = PathInterpolator(0.22f, 0.25f, 0f, 1f)

    private const val SCALE_FROM = 0.9f
    private const val SCALE_DURATION = 450L
    private const val ALPHA_FROM = 0f
    private const val ALPHA_DURATION = 220L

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
     * Builds the reveal of the home content (visible pages + dock), One UI style.
     * The returned animator restores every view when it ends or is cancelled.
     */
    @JvmStatic
    fun createHomeReveal(launcher: LawnchairLauncher, startDelay: Long = 0L): AnimatorSet {
        running?.cancel()
        val views = ArrayList<View>()
        launcher.workspace.forEachVisiblePage { page -> views.add((page as CellLayout).shortcutsAndWidgets) }
        views.add(launcher.hotseat)

        val set = AnimatorSet()
        for (view in views) {
            view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            set.play(
                ObjectAnimator.ofFloat(view, LauncherAnimUtils.SCALE_PROPERTY, SCALE_FROM, 1f).apply {
                    duration = SCALE_DURATION
                    interpolator = EASE
                },
            )
            set.play(
                ObjectAnimator.ofFloat(view, View.ALPHA, ALPHA_FROM, 1f).apply {
                    duration = ALPHA_DURATION
                    interpolator = EASE
                },
            )
        }
        set.startDelay = startDelay
        launcher.pauseExpensiveViewUpdates()
        set.addListener(
            object : AnimatorListenerAdapter() {
                private var done = false
                override fun onAnimationCancel(animation: Animator) = finish()
                override fun onAnimationEnd(animation: Animator) = finish()
                private fun finish() {
                    if (done) return
                    done = true
                    for (view in views) {
                        LauncherAnimUtils.SCALE_PROPERTY.set(view, 1f)
                        view.alpha = 1f
                        view.setLayerType(View.LAYER_TYPE_NONE, null)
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
}

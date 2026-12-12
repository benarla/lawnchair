/*
 * Fork addition: widget page shown left of the home screen, in place of the Google feed.
 *
 * It plugs into Launcher3's "-1 screen" overlay hooks (the same ones the feed uses): swiping
 * right on the first page drives [onScrollChange]. Folded, the panel covers the screen. Unfolded
 * (two panels), it takes the left panel and the workspace slides right so the first app page
 * shows on the right, like the iPhone Duo.
 */
package app.lawnchair.widgetpage

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.PopupMenu
import android.window.BackEvent
import app.lawnchair.LawnchairLauncher
import app.lawnchair.preferences.PreferenceManager
import app.lawnchair.preferences2.PreferenceManager2
import app.lawnchair.preferences2.firstCached
import com.android.launcher3.InsettableFrameLayout
import com.android.launcher3.LauncherState
import com.android.launcher3.R
import com.android.launcher3.dragndrop.DragLayer
import com.android.launcher3.statemanager.StateManager
import com.android.launcher3.util.BackPressHandler
import com.android.systemui.plugins.shared.LauncherOverlayManager
import com.android.systemui.plugins.shared.LauncherOverlayManager.LauncherOverlayCallbacks
import kotlin.math.roundToInt

class WidgetPageOverlay(private val launcher: LawnchairLauncher) :
    LauncherOverlayManager,
    LauncherOverlayManager.LauncherOverlay {

    companion object {
        private const val TAG = "WidgetPage"
        private const val HOST_ID = 0x4C57
        private const val REQUEST_BIND = 0x5A11
        private const val REQUEST_CONFIGURE = 0x5A12
        private const val FLING_VELOCITY = 800f

        /** True when the user picked the widget page as feed provider and the feed is on. */
        @JvmStatic
        fun isSelected(context: Context): Boolean {
            val provider = PreferenceManager.getInstance(context).feedProvider.get()
            if (provider != WidgetPageStore.PROVIDER_KEY) return false
            return runCatching { PreferenceManager2.getInstance(context).enableFeed.firstCached() }
                .getOrDefault(true)
        }
    }

    private val host = AppWidgetHost(launcher, HOST_ID)
    private val widgetManager = AppWidgetManager.getInstance(launcher)
    private val items = WidgetPageStore.load(launcher)

    private var callbacks: LauncherOverlayCallbacks? = null
    private var panel: WidgetPageView? = null
    private var progress = 0f
    private var dragging = false
    private var flingVelocity = 0f
    private var animator: ValueAnimator? = null

    /** Workspace translation at full progress (unfolded only), and panel width. */
    private var workspaceShift = 0f
    private var panelWidth = 1

    private var pendingId = -1
    private var pendingInfo: AppWidgetProviderInfo? = null

    val isOpen get() = progress > 0f

    val backHandler = object : BackPressHandler {
        override fun canHandleBack() = isOpen
        override fun onBackInvoked() = hideOverlay(true)
        override fun onBackStarted(backEvent: BackEvent) = Unit
        override fun onBackProgressed(backEvent: BackEvent) = Unit
        override fun onBackCancelled() = Unit
    }

    private val stateListener = object : StateManager.StateListener<LauncherState> {
        override fun onStateTransitionStart(toState: LauncherState) {
            if (toState != LauncherState.NORMAL && isOpen) setProgress(0f)
        }
    }

    /** Close the page when the workspace is scrolled to another page while it is open. */
    private val workspaceScrollListener = ViewTreeObserver.OnScrollChangedListener {
        if (progress >= 1f && !dragging && animator == null && launcher.workspace.nextPage != 0) {
            hideOverlay(true)
        }
    }

    // ---------------- LauncherOverlayManager ----------------

    override fun onAttachedToWindow() {
        launcher.setLauncherOverlay(this)
        launcher.stateManager.addStateListener(stateListener)
        launcher.workspace.viewTreeObserver.addOnScrollChangedListener(workspaceScrollListener)
    }

    override fun onDetachedFromWindow() {
        launcher.stateManager.removeStateListener(stateListener)
        launcher.workspace.viewTreeObserver.removeOnScrollChangedListener(workspaceScrollListener)
    }

    override fun openOverlay() = animateTo(1f)

    override fun hideOverlay(animate: Boolean) {
        if (animate) animateTo(0f) else setProgress(0f)
    }

    override fun hideOverlay(duration: Int) {
        if (duration > 0) animateTo(0f) else setProgress(0f)
    }

    override fun onActivityStarted() {
        runCatching { host.startListening() }.onFailure { Log.w(TAG, "startListening", it) }
    }

    override fun onActivityStopped() {
        runCatching { host.stopListening() }
    }

    override fun onActivityDestroyed() {
        panel?.let { (it.parent as? ViewGroup)?.removeView(it) }
        panel = null
    }

    // ---------------- LauncherOverlay (driven by the workspace edge) ----------------

    override fun setOverlayCallbacks(callbacks: LauncherOverlayCallbacks?) {
        this.callbacks = callbacks
    }

    override fun onScrollInteractionBegin() {
        animator?.cancel()
        dragging = true
        flingVelocity = 0f
        prepare()
    }

    override fun onScrollChange(progress: Float, rtl: Boolean) {
        if (rtl) return
        // progress is the pull distance as a fraction of the workspace width.
        val ws = launcher.workspace.width.coerceAtLeast(1)
        setProgress(progress * ws / panelWidth)
    }

    override fun onFlingVelocity(velocity: Float) {
        flingVelocity = velocity
    }

    override fun onScrollInteractionEnd() {
        dragging = false
        settle(flingVelocity)
    }

    // ---------------- Panel drag (swipe left on the panel closes it) ----------------

    fun onPanelDragStart() {
        animator?.cancel()
        dragging = true
    }

    fun onPanelDrag(dx: Float) {
        setProgress(1f + dx / panelWidth)
    }

    fun onPanelDragEnd(velocityX: Float) {
        dragging = false
        settle(velocityX)
    }

    private fun settle(velocity: Float) {
        val target = when {
            velocity > FLING_VELOCITY -> 1f
            velocity < -FLING_VELOCITY -> 0f
            progress > 0.35f -> 1f
            else -> 0f
        }
        animateTo(target)
    }

    // ---------------- Geometry & progress ----------------

    private fun ensurePanel(): WidgetPageView {
        panel?.let { return it }
        val p = WidgetPageView(launcher, this)
        val lp = InsettableFrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ).apply { ignoreInsets = true }
        p.visibility = android.view.View.INVISIBLE
        // Added to the root view, above the DragLayer: the DragLayer slides and fades out with
        // the overlay progress, which would also hide the page if it were one of its children.
        launcher.rootView.addView(p, lp)
        panel = p
        rebuildWidgets()
        return p
    }

    private fun prepare() {
        val p = ensurePanel()
        val dragLayer = launcher.dragLayer
        val ws = launcher.workspace
        val dp = launcher.deviceProfile
        if (dp.deviceProperties.isTwoPanels && ws.childCount > 0) {
            // Unfolded: the panel takes the place of the first page, which moves to the right.
            val page0 = ws.getChildAt(0)
            val step = if (ws.childCount > 1) {
                ws.getChildAt(1).left - page0.left
            } else {
                page0.width + dp.cellLayoutBorderSpacePx.x
            }
            val loc = IntArray(2)
            page0.getLocationInWindow(loc)
            workspaceShift = step.toFloat()
            val gap = (8 * launcher.resources.displayMetrics.density).roundToInt()
            panelWidth = (loc[0] + step - gap).coerceIn(1, dragLayer.width.coerceAtLeast(1))
        } else {
            workspaceShift = 0f
            panelWidth = dragLayer.width.coerceAtLeast(1)
        }
        val lp = p.layoutParams
        if (lp.width != panelWidth) {
            lp.width = panelWidth
            p.layoutParams = lp
        }
        p.bringToFront()
    }

    private fun setProgress(value: Float) {
        val p = value.coerceIn(0f, 1f)
        progress = p
        val view = panel
        if (view != null) {
            view.visibility = if (p > 0f) android.view.View.VISIBLE else android.view.View.INVISIBLE
            view.translationX = -panelWidth * (1f - p)
        }
        callbacks?.onOverlayScrollChanged(p)
        if (workspaceShift > 0f) {
            // Unfolded: keep the DragLayer (dock, etc.) in place and opaque, only slide the
            // workspace so the first app page lands on the right panel.
            val dragLayer = launcher.dragLayer
            dragLayer.translationX = 0f
            dragLayer.getAlphaProperty(DragLayer.ALPHA_INDEX_OVERLAY).value = 1f
            launcher.workspace.translationX = workspaceShift * p
        } else {
            // Folded: the DragLayer slides out to the right and fades (Launcher3 default).
            launcher.workspace.translationX = 0f
        }
        launcher.onDragLayerHierarchyChanged()
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        if (target > 0f) prepare()
        if (panel == null) {
            setProgress(target)
            return
        }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 260
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { setProgress(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) animator = null
                }
            })
            start()
        }
    }

    // ---------------- Widgets ----------------

    private fun rebuildWidgets() {
        val p = panel ?: return
        p.grid.removeAllViews()
        val it = items.iterator()
        var changed = false
        while (it.hasNext()) {
            val item = it.next()
            val info = widgetManager.getAppWidgetInfo(item.appWidgetId)
            if (info == null) {
                it.remove()
                changed = true
                continue
            }
            p.grid.addView(createCell(item, info))
        }
        if (changed) WidgetPageStore.save(launcher, items)
        p.updateEmptyState()
    }

    private fun createCell(item: WidgetPageItem, info: AppWidgetProviderInfo): WidgetCell {
        val hostView = runCatching { host.createView(launcher, item.appWidgetId, info) }
            .onFailure { Log.w(TAG, "createView", it) }
            .getOrNull()
        val prefs = PreferenceManager.getInstance(launcher)
        val night = (
            launcher.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK
            ) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val card = if (prefs.widgetPageCardBackground.get()) {
            if (night) android.graphics.Color.argb(70, 255, 255, 255) else android.graphics.Color.argb(110, 255, 255, 255)
        } else {
            android.graphics.Color.TRANSPARENT
        }
        return WidgetCell(
            launcher,
            item,
            hostView,
            onLongPress = { cell -> showItemMenu(cell) },
            cornerRadiusDp = prefs.widgetPageCornerRadius.get(),
            cardColor = card,
        )
    }

    /** Lists installed widgets, then binds / configures the chosen one. */
    fun startAddWidget() {
        val pm = launcher.packageManager
        val providers = widgetManager.getInstalledProvidersForProfile(Process.myUserHandle())
            .map { info ->
                val app = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(info.provider.packageName, 0)).toString()
                }.getOrDefault(info.provider.packageName)
                Triple(app, info.loadLabel(pm) ?: "", info)
            }
            .sortedWith(compareBy({ it.first.lowercase() }, { it.second.lowercase() }))
        if (providers.isEmpty()) return
        val labels = providers.map { (app, label, _) -> if (label.isBlank() || label == app) app else "$app — $label" }
        AlertDialog.Builder(launcher, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.widget_page_add)
            .setItems(labels.toTypedArray()) { _, which -> addWidget(providers[which].third) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun addWidget(info: AppWidgetProviderInfo) {
        val id = host.allocateAppWidgetId()
        pendingId = id
        pendingInfo = info
        val bound = runCatching {
            widgetManager.bindAppWidgetIdIfAllowed(id, info.profile, info.provider, null)
        }.getOrDefault(false)
        if (bound) {
            configureOrAdd(id, info)
        } else {
            val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, info.profile)
            runCatching { launcher.startActivityForResult(intent, REQUEST_BIND) }
                .onFailure {
                    Log.w(TAG, "bind", it)
                    host.deleteAppWidgetId(id)
                }
        }
    }

    private fun configureOrAdd(id: Int, info: AppWidgetProviderInfo) {
        val optional = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            (info.widgetFeatures and AppWidgetProviderInfo.WIDGET_FEATURE_CONFIGURATION_OPTIONAL) != 0
        if (info.configure != null && !optional) {
            val started = runCatching {
                host.startAppWidgetConfigureActivityForResult(launcher, id, 0, REQUEST_CONFIGURE, null)
            }.isSuccess
            if (started) return
        }
        commitWidget(id, info)
    }

    /** Returns true when the result belonged to the widget page. */
    fun onActivityResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != REQUEST_BIND && requestCode != REQUEST_CONFIGURE) return false
        val id = pendingId
        val info = pendingInfo ?: widgetManager.getAppWidgetInfo(id)
        if (id == -1 || info == null) return true
        if (resultCode != Activity.RESULT_OK) {
            host.deleteAppWidgetId(id)
            pendingId = -1
            pendingInfo = null
            return true
        }
        if (requestCode == REQUEST_BIND) configureOrAdd(id, info) else commitWidget(id, info)
        return true
    }

    private fun commitWidget(id: Int, info: AppWidgetProviderInfo) {
        pendingId = -1
        pendingInfo = null
        val density = launcher.resources.displayMetrics.density
        val columnPx = panelWidth / 2f
        val span = if (info.minWidth > columnPx * 1.05f) 2 else 1
        val heightDp = ((info.minHeight / density).coerceAtLeast(80f) / 10f).roundToInt() * 10
        val item = WidgetPageItem(id, span, heightDp)
        items.add(item)
        WidgetPageStore.save(launcher, items)
        val p = ensurePanel()
        p.grid.addView(createCell(item, info))
        p.updateEmptyState()
        if (!isOpen) animateTo(1f)
    }

    private fun showItemMenu(cell: WidgetCell) {
        val item = cell.item
        val menu = PopupMenu(launcher, cell)
        menu.menu.add(0, 1, 0, if (item.span == 2) R.string.widget_page_half_width else R.string.widget_page_full_width)
        menu.menu.add(0, 2, 1, R.string.widget_page_taller)
        menu.menu.add(0, 3, 2, R.string.widget_page_shorter)
        menu.menu.add(0, 4, 3, R.string.widget_page_move_up)
        menu.menu.add(0, 5, 4, R.string.widget_page_remove)
        menu.setOnMenuItemClickListener { mi ->
            when (mi.itemId) {
                1 -> item.span = if (item.span == 2) 1 else 2

                2 -> item.heightDp = (item.heightDp + 40).coerceAtMost(800)

                3 -> item.heightDp = (item.heightDp - 40).coerceAtLeast(60)

                4 -> {
                    val i = items.indexOf(item)
                    if (i > 0) {
                        items.removeAt(i)
                        items.add(i - 1, item)
                        WidgetPageStore.save(launcher, items)
                        rebuildWidgets()
                        return@setOnMenuItemClickListener true
                    }
                }

                5 -> {
                    items.remove(item)
                    host.deleteAppWidgetId(item.appWidgetId)
                    WidgetPageStore.save(launcher, items)
                    panel?.grid?.removeView(cell)
                    panel?.updateEmptyState()
                    return@setOnMenuItemClickListener true
                }
            }
            WidgetPageStore.save(launcher, items)
            panel?.grid?.requestLayout()
            true
        }
        menu.show()
    }
}

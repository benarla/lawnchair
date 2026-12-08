/*
 * Fork addition: keeps what was on screen when the Fold is folded/unfolded.
 * The launcher closes folders and rebinds the workspace when the device profile changes, so we
 * snapshot the app drawer state, its scroll position, the current page and the open folder just
 * before, and restore them once the rebind has finished.
 */
package app.lawnchair.fold

import android.os.SystemClock
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import app.lawnchair.preferences.PreferenceManager
import com.android.launcher3.Launcher
import com.android.launcher3.LauncherState
import com.android.launcher3.folder.Folder
import com.android.launcher3.folder.FolderIcon
import com.android.launcher3.model.data.ItemInfo

object FoldContinuity {

    /** A snapshot is only restored if the rebind finishes within this delay. */
    private const val MAX_AGE_MS = 10_000L

    private class Snapshot(
        val inAllApps: Boolean,
        val drawerPosition: Int,
        val screenId: Int,
        val folderId: Int,
        val time: Long,
    )

    private var snapshot: Snapshot? = null

    private fun isEnabled(launcher: Launcher) = PreferenceManager.getInstance(launcher).foldContinuity.get()

    /** Records the visible state. Call before the launcher closes folders for a config change. */
    @JvmStatic
    fun capture(launcher: Launcher) {
        if (!isEnabled(launcher) || !launcher.isStarted) {
            snapshot = null
            return
        }
        runCatching {
            val inAllApps = launcher.stateManager.state == LauncherState.ALL_APPS
            val drawerPosition = if (inAllApps) {
                (launcher.appsView.activeRecyclerView?.layoutManager as? LinearLayoutManager)
                    ?.findFirstVisibleItemPosition() ?: -1
            } else {
                -1
            }
            val workspace = launcher.workspace
            snapshot = Snapshot(
                inAllApps = inAllApps,
                drawerPosition = drawerPosition,
                screenId = workspace.getScreenIdForPageIndex(workspace.currentPage),
                folderId = Folder.getOpen(launcher)?.info?.id ?: -1,
                time = SystemClock.uptimeMillis(),
            )
        }.onFailure { snapshot = null }
    }

    /** Drops a snapshot when the config change turned out not to need a rebind. */
    @JvmStatic
    fun discard() {
        snapshot = null
    }

    /** Restores the snapshot after the workspace has been rebound. */
    @JvmStatic
    fun restore(launcher: Launcher) {
        val snap = snapshot ?: return
        snapshot = null
        if (SystemClock.uptimeMillis() - snap.time > MAX_AGE_MS) return
        // Let the rebind settle (layout of the new device profile) before restoring.
        launcher.workspace.post { runCatching { apply(launcher, snap) } }
    }

    private fun apply(launcher: Launcher, snap: Snapshot) {
        val workspace = launcher.workspace
        if (snap.screenId >= 0) {
            val page = workspace.getPageIndexForScreenId(snap.screenId)
            if (page >= 0 && page != workspace.currentPage) workspace.setCurrentPage(page)
        }
        if (snap.inAllApps) {
            if (launcher.stateManager.state != LauncherState.ALL_APPS) {
                launcher.stateManager.goToState(LauncherState.ALL_APPS, false)
            }
            if (snap.drawerPosition > 0) {
                launcher.appsView.activeRecyclerView?.let { rv ->
                    rv.post { rv.scrollToPosition(snap.drawerPosition) }
                }
            }
            return
        }
        if (snap.folderId >= 0 && Folder.getOpen(launcher) == null) {
            val icon = workspace.mapOverItems { info: ItemInfo?, view: View ->
                info != null && info.id == snap.folderId && view is FolderIcon
            } as? FolderIcon
            icon?.folder?.animateOpen()
        }
    }
}

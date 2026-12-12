package app.lawnchair.backup

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.graphics.drawable.toBitmap
import app.lawnchair.LawnchairProto.BackupInfo
import app.lawnchair.util.hasFlag
import app.lawnchair.util.scaleDownTo
import app.lawnchair.util.scaleDownToDisplaySize
import app.lawnchair.wallpaper.WallpaperColorsCompat
import app.lawnchair.wallpaper.WallpaperManagerCompat
import com.android.launcher3.BuildConfig
import com.android.launcher3.LauncherAppState
import com.android.launcher3.LauncherFiles
import com.android.launcher3.LauncherPrefs
import com.android.launcher3.R
import com.android.launcher3.model.DeviceGridState
import com.android.launcher3.model.ModelDbController
import com.android.launcher3.provider.RestoreDbTask
import com.google.protobuf.Timestamp
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class LawnchairBackup(
    private val context: Context,
    private val uri: Uri,
) {
    lateinit var info: BackupInfo
    var screenshot: Bitmap? = null
    var wallpaper: Bitmap? = null

    suspend fun readInfoAndPreview() {
        var tmpScreenshot: Bitmap? = null
        var tmpWallpaper: Bitmap? = null
        readZip(
            mapOf(
                INFO_FILE_NAME to { info = BackupInfo.newBuilder().mergeFrom(it).build() },
                SCREENSHOT_FILE_NAME to { tmpScreenshot = BitmapFactory.decodeStream(it) },
                WALLPAPER_FILE_NAME to { tmpWallpaper = BitmapFactory.decodeStream(it) },
            ),
        )
        val size = max(info.previewWidth, info.previewHeight).coerceAtMost(4000)
        screenshot = tmpScreenshot?.scaleDownTo(size)
        wallpaper = tmpWallpaper?.scaleDownToDisplaySize(context)
    }

    suspend fun restore(selectedContents: Int) {
        val handlers = mutableMapOf<String, suspend (InputStream) -> Unit>()
        val contents = selectedContents and info.contents
        if (contents.hasFlag(INCLUDE_LAYOUT_AND_SETTINGS)) {
            handlers.putAll(
                getFiles(context, forRestore = true).mapValues { entry ->
                    {
                        val file = entry.value
                        file.parentFile?.mkdirs()
                        file.outputStream().use { out -> it.copyTo(out) }
                    }
                },
            )
        }
        if (contents.hasFlag(INCLUDE_WALLPAPER)) {
            handlers[WALLPAPER_FILE_NAME] = {
                val wallpaperManager = WallpaperManager.getInstance(context)
                wallpaperManager.setBitmap(BitmapFactory.decodeStream(it))
            }
        }
        stagingDir(context).deleteRecursively()
        context.getDatabasePath(LAUNCHER_DB_FILE_NAME).parentFile?.deleteRecursively()
        readZip(handlers)
        // Fork: settings files are only staged here and moved into place at the next start,
        // before anything opens them (applyStagedRestore). Writing them now would be undone by
        // this process: SharedPreferences and DataStore keep the old values in memory and
        // write them back on their next change. The grid state is staged the same way.
        if (contents.hasFlag(INCLUDE_LAYOUT_AND_SETTINGS)) {
            File(stagingDir(context), STAGED_GRID_STATE).outputStream().use { info.gridState.writeTo(it) }
        }

        val dbController = ModelDbController(context)
        RestoreDbTask.performRestore(context, dbController)
    }

    private suspend fun readZip(handlers: Map<String, suspend (InputStream) -> Unit>) {
        withContext(Dispatchers.IO) {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")!!
            pfd.use {
                FileInputStream(it.fileDescriptor).use { inStream ->
                    ZipInputStream(inStream).use { zipIs ->
                        var entry: ZipEntry?
                        while (true) {
                            entry = zipIs.nextEntry
                            if (entry == null) break
                            handlers[entry.name]?.invoke(zipIs)
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val BACKUP_VERSION = 1
        private const val PREFS_FILE_NAME = "${LauncherFiles.SHARED_PREFERENCES_KEY}.xml"
        private const val PREFS_DB_FILE_NAME = "preferences"
        private const val PREFS_DATASTORE_FILE_NAME = "preferences.preferences_pb"

        const val INFO_FILE_NAME = "info.pb"
        const val WALLPAPER_FILE_NAME = "wallpaper.png"
        const val SCREENSHOT_FILE_NAME = "screenshot.png"
        const val LAUNCHER_DB_FILE_NAME = "launcher.db"
        const val RESTORED_DB_FILE_NAME = "restored.db"

        // Fork: also back up the widget page layout; settings are staged during restore.
        private const val WIDGET_PAGE_PREFS_NAME = "lawnchair_widget_page"
        private const val WIDGET_PAGE_FILE_NAME = "$WIDGET_PAGE_PREFS_NAME.xml"
        private const val STAGING_DIR = "restore_staging"
        private const val STAGED_GRID_STATE = "grid_state.pb"

        const val INCLUDE_LAYOUT_AND_SETTINGS = 1 shl 0
        const val INCLUDE_WALLPAPER = 1 shl 1

        const val MIME_TYPE = "application/zip"
        val EXTRA_MIME_TYPES = arrayOf(MIME_TYPE, "application/x-zip", "application/octet-stream")

        val contentOptions = listOf(
            INCLUDE_LAYOUT_AND_SETTINGS to R.string.backup_content_layout_and_settings,
            INCLUDE_WALLPAPER to R.string.backup_content_wallpaper,
        )

        fun generateBackupFileName(): String {
            val fileName = "Lawnchair_Backup ${SimpleDateFormat.getDateTimeInstance().format(Date())}"
            return "$fileName.lawnchairbackup"
        }

        fun getFiles(context: Context, forRestore: Boolean): Map<String, File> {
            if (forRestore) {
                val staging = stagingDir(context)
                return mapOf(
                    LAUNCHER_DB_FILE_NAME to launcherDbFile(context, true),
                    PREFS_FILE_NAME to File(staging, PREFS_FILE_NAME),
                    PREFS_DB_FILE_NAME to File(staging, PREFS_DB_FILE_NAME),
                    PREFS_DATASTORE_FILE_NAME to File(staging, PREFS_DATASTORE_FILE_NAME),
                    WIDGET_PAGE_FILE_NAME to File(staging, WIDGET_PAGE_FILE_NAME),
                )
            }
            return mapOf(
                LAUNCHER_DB_FILE_NAME to launcherDbFile(context, forRestore),
                PREFS_FILE_NAME to prefsFile(context),
                PREFS_DB_FILE_NAME to prefsDbFile(context),
                PREFS_DATASTORE_FILE_NAME to prefsDataStoreFile(context),
                WIDGET_PAGE_FILE_NAME to widgetPagePrefsFile(context),
            )
        }

        @SuppressLint("MissingPermission")
        suspend fun create(context: Context, contents: Int, screenshotBitmap: Bitmap, fileUri: Uri) {
            val idp = LauncherAppState.getIDP(context)
            val createdAt = Timestamp.newBuilder()
                .setSeconds(System.currentTimeMillis() / 1000)
            val colorHints = WallpaperManagerCompat.INSTANCE.get(context).wallpaperColors?.colorHints ?: 0
            val wallpaperSupportsDarkText = (colorHints and WallpaperColorsCompat.HINT_SUPPORTS_DARK_TEXT) != 0
            val info = BackupInfo.newBuilder()
                .setLawnchairVersion(BuildConfig.VERSION_CODE)
                .setBackupVersion(BACKUP_VERSION)
                .setCreatedAt(createdAt)
                .setContents(contents)
                .setGridState(DeviceGridState(idp).toProtoMessage())
                .setPreviewWidth(screenshotBitmap.width)
                .setPreviewHeight(screenshotBitmap.height)
                .setPreviewDarkText(wallpaperSupportsDarkText)
                .build()

            // Fork: flush pending preference writes and the database WAL so the copied files
            // are complete (missing apps / settings after a restore otherwise).
            withContext(Dispatchers.IO) {
                runCatching { LauncherPrefs.getPrefs(context).edit().commit() }
                runCatching {
                    context.getSharedPreferences(WIDGET_PAGE_PREFS_NAME, Context.MODE_PRIVATE).edit().commit()
                }
                runCatching { LauncherAppState.getInstance(context).model.modelDbController.checkpointWal() }
                    .onFailure { android.util.Log.w("LawnchairBackup", "WAL checkpoint failed", it) }
            }
            val pfd = context.contentResolver.openFileDescriptor(fileUri, "w")!!
            withContext(Dispatchers.IO) {
                pfd.use {
                    ZipOutputStream(FileOutputStream(pfd.fileDescriptor).buffered()).use { out ->
                        out.putNextEntry(ZipEntry(INFO_FILE_NAME))
                        info.writeTo(out)

                        if (contents.hasFlag(INCLUDE_WALLPAPER)) {
                            val wallpaperManager = WallpaperManager.getInstance(context)
                            val wallpaperBitmap = wallpaperManager.drawable?.toBitmap()
                            if (wallpaperBitmap != null) {
                                out.putNextEntry(ZipEntry(WALLPAPER_FILE_NAME))
                                wallpaperBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                            }
                        }
                        if (contents.hasFlag(INCLUDE_LAYOUT_AND_SETTINGS)) {
                            out.putNextEntry(ZipEntry(SCREENSHOT_FILE_NAME))
                            screenshotBitmap.compress(Bitmap.CompressFormat.PNG, 85, out)
                        }

                        getFiles(context, forRestore = false).entries.forEach {
                            if (!it.value.exists()) return@forEach
                            out.putNextEntry(ZipEntry(it.key))
                            it.value.inputStream().use { input -> input.copyTo(out) }
                        }
                    }
                }
            }
        }

        private fun launcherDbFile(context: Context, forRestore: Boolean): File {
            // Fork: back up the database actually in use (the DB_FILE preference can point to
            // another file than the grid's default name).
            val dbName = if (forRestore) {
                RESTORED_DB_FILE_NAME
            } else {
                runCatching { LauncherAppState.getInstance(context).model.modelDbController.dbFileName }
                    .getOrNull()?.takeIf { it.isNotEmpty() } ?: LauncherAppState.getIDP(context).dbFile
            }
            return context.getDatabasePath(dbName)
        }

        private fun prefsFile(context: Context): File {
            val dir = context.cacheDir.parent
            return File(dir, "shared_prefs/$PREFS_FILE_NAME")
        }

        private fun prefsDbFile(context: Context): File {
            return context.getDatabasePath(PREFS_DB_FILE_NAME)
        }

        private fun widgetPagePrefsFile(context: Context): File {
            val dir = context.cacheDir.parent
            return File(dir, "shared_prefs/$WIDGET_PAGE_FILE_NAME")
        }

        private fun stagingDir(context: Context): File = File(context.filesDir, STAGING_DIR).apply { mkdirs() }

        /**
         * Fork: moves the settings extracted by the last restore into place. Called from
         * Application.attachBaseContext, before any SharedPreferences / DataStore is opened.
         */
        @JvmStatic
        fun applyStagedRestore(context: Context) {
            val staging = File(context.filesDir, STAGING_DIR)
            if (!staging.isDirectory) return
            try {
                fun move(name: String, target: File) {
                    val src = File(staging, name)
                    if (!src.exists()) return
                    target.parentFile?.mkdirs()
                    src.copyTo(target, overwrite = true)
                }
                move(PREFS_FILE_NAME, prefsFile(context))
                move(WIDGET_PAGE_FILE_NAME, widgetPagePrefsFile(context))
                move(PREFS_DATASTORE_FILE_NAME, prefsDataStoreFile(context))
                move(PREFS_DB_FILE_NAME, prefsDbFile(context))
                val grid = File(staging, STAGED_GRID_STATE)
                if (grid.exists()) {
                    val state = grid.inputStream().use { app.lawnchair.LawnchairProto.GridState.parseFrom(it) }
                    context.getSharedPreferences(LauncherFiles.SHARED_PREFERENCES_KEY, Context.MODE_PRIVATE)
                        .edit()
                        .putString(DeviceGridState.KEY_WORKSPACE_SIZE, state.gridSize)
                        .putInt(DeviceGridState.KEY_HOTSEAT_COUNT, state.hotseatCount)
                        .putInt(DeviceGridState.KEY_DEVICE_TYPE, state.deviceType)
                        .commit()
                }
            } catch (t: Throwable) {
                android.util.Log.e("LawnchairBackup", "Failed to apply staged restore", t)
            } finally {
                staging.deleteRecursively()
            }
        }

        private fun prefsDataStoreFile(context: Context): File {
            return File(context.filesDir, "datastore/${PREFS_DATASTORE_FILE_NAME}")
        }
    }
}

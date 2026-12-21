package app.lawnchair.ui.preferences.destinations

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.lawnchair.animation.FolderAnimationSpeed
import app.lawnchair.animation.OneUiMotion
import app.lawnchair.blur.FallbackBlur
import app.lawnchair.blur.SamsungNativeBlur
import app.lawnchair.preferences.getAdapter
import app.lawnchair.preferences.preferenceManager
import app.lawnchair.preferences2.preferenceManager2
import app.lawnchair.ui.preferences.LocalIsExpandedScreen
import app.lawnchair.ui.preferences.components.WallpaperAccessPermissionDialog
import app.lawnchair.ui.preferences.components.controls.ClickablePreference
import app.lawnchair.ui.preferences.components.controls.ListPreference
import app.lawnchair.ui.preferences.components.controls.ListPreferenceEntry
import app.lawnchair.ui.preferences.components.controls.SliderPreference
import app.lawnchair.ui.preferences.components.controls.SwitchPreference
import app.lawnchair.ui.preferences.components.controls.WarningPreference
import app.lawnchair.ui.preferences.components.layout.ExpandAndShrink
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup
import app.lawnchair.ui.preferences.components.layout.PreferenceLayout
import app.lawnchair.util.FileAccessManager
import app.lawnchair.util.FileAccessState
import app.lawnchair.util.isGestureNavContractCompatible
import app.lawnchair.util.isSamsungStock
import app.lawnchair.util.requestManageAllFilesAccessPermission
import com.android.launcher3.R
import com.android.launcher3.Utilities
import com.google.android.msdl.data.model.FeedbackLevel

@Composable
fun ExperimentalFeaturesPreferences(
    modifier: Modifier = Modifier,
) {
    val prefs = preferenceManager()
    val prefs2 = preferenceManager2()

    PreferenceLayout(
        label = stringResource(id = R.string.experimental_features_label),
        backArrowVisible = !LocalIsExpandedScreen.current,
        modifier = modifier,
    ) {
        val enableWallpaperBlur = prefs.enableWallpaperBlur.getAdapter()
        val context = LocalContext.current
        val fileAccessManager = remember { FileAccessManager.getInstance(context) }
        val allFilesAccessState by fileAccessManager.allFilesAccessState.collectAsStateWithLifecycle()
        val wallpaperAccessState by fileAccessManager.wallpaperAccessState.collectAsStateWithLifecycle()
        val hasPermission = wallpaperAccessState != FileAccessState.Denied
        var showPermissionDialog by remember { mutableStateOf(false) }

        val folderIconShapeAdapter = prefs2.folderShape.getAdapter()
        val folderIconShapeSubtitle = iconShapeEntries(context)
            .firstOrNull { it.value == folderIconShapeAdapter.state.value }
            ?.label?.invoke()
            ?: stringResource(id = R.string.custom)

        PreferenceGroup(
            modifier = Modifier,
            heading = stringResource(R.string.workspace_label),
        ) {
            SwitchPreference(
                adapter = prefs2.enableFontSelection.getAdapter(),
                label = stringResource(id = R.string.font_picker_label),
                description = stringResource(id = R.string.font_picker_description),
            )
            SwitchPreference(
                adapter = prefs.workspaceIncreaseMaxGridSize.getAdapter(),
                label = stringResource(id = R.string.workspace_increase_max_grid_size_label),
                description = stringResource(id = R.string.workspace_increase_max_grid_size_description),
            )
            SwitchPreference(
                adapter = prefs2.showDeckLayout.getAdapter(),
                label = stringResource(R.string.show_deck_layout),
                description = stringResource(R.string.show_deck_layout_description),
            )

            /* TODO: Make this stable in the next version of Lawnchair 16 */
            ListPreference(
                adapter = prefs2.folderAnimationSpeed.getAdapter(),
                entries = FolderAnimationSpeed.entries(),
                label = stringResource(R.string.folder_animation_speed_label),
            )

            // Promote when we found a more permanent place for this feature.
            SwitchPreference(
                adapter = prefs2.alwaysUseDefaultHomePage.getAdapter(),
                label = stringResource(id = R.string.always_use_default_home_page_label),
                description = stringResource(id = R.string.always_use_default_home_page_description),
            )

            // Fork: software blur fallback for devices without window blurs (Samsung One UI).
            if (FallbackBlur.isDeviceEligible()) {
                val enableFallbackBlur = prefs.enableFallbackBlur.getAdapter()
                SwitchPreference(
                    checked = enableFallbackBlur.state.value,
                    onCheckedChange = {
                        enableFallbackBlur.onChange(it)
                        if (it && !hasPermission) {
                            showPermissionDialog = true
                        }
                    },
                    label = stringResource(id = R.string.fallback_blur_label),
                    description = stringResource(id = R.string.fallback_blur_description),
                )
                var fallbackStatus by remember { mutableStateOf(FallbackBlur.wallpaperStatus) }
                LifecycleResumeEffect(Unit) {
                    fallbackStatus = FallbackBlur.wallpaperStatus
                    onPauseOrDispose { }
                }
                if (SamsungNativeBlur.isAvailable(context)) {
                    ExpandAndShrink(visible = enableFallbackBlur.state.value) {
                        SwitchPreference(
                            adapter = prefs.nativeSamsungBlur.getAdapter(),
                            label = stringResource(id = R.string.native_samsung_blur_label),
                            description = stringResource(id = R.string.native_samsung_blur_description),
                        )
                    }
                }
                ExpandAndShrink(visible = enableFallbackBlur.state.value) {
                    SwitchPreference(
                        adapter = prefs.fallbackBlurProgressive.getAdapter(),
                        label = stringResource(id = R.string.fallback_blur_progressive_label),
                        description = stringResource(id = R.string.fallback_blur_progressive_description),
                    )
                }
                val tintAdapter = prefs.fallbackBlurTint.getAdapter()
                ExpandAndShrink(visible = enableFallbackBlur.state.value) {
                    SwitchPreference(
                        adapter = tintAdapter,
                        label = stringResource(id = R.string.fallback_blur_tint_label),
                        description = stringResource(id = R.string.fallback_blur_tint_description),
                    )
                }
                ExpandAndShrink(visible = enableFallbackBlur.state.value && tintAdapter.state.value) {
                    SliderPreference(
                        label = stringResource(id = R.string.fallback_blur_tint_strength),
                        adapter = prefs.fallbackBlurTintStrength.getAdapter(),
                        valueRange = 5..60,
                        step = 5,
                        showUnit = "%",
                    )
                }
                ExpandAndShrink(visible = enableFallbackBlur.state.value) {
                    SwitchPreference(
                        adapter = prefs.fallbackBlurDock.getAdapter(),
                        label = stringResource(id = R.string.fallback_blur_dock_label),
                        description = stringResource(id = R.string.fallback_blur_dock_description),
                    )
                }
                ExpandAndShrink(visible = enableFallbackBlur.state.value) {
                    SwitchPreference(
                        adapter = prefs.fallbackBlurFolders.getAdapter(),
                        label = stringResource(id = R.string.fallback_blur_folders_label),
                    )
                }
                ExpandAndShrink(visible = enableFallbackBlur.state.value) {
                    SwitchPreference(
                        adapter = prefs.fallbackBlurSearch.getAdapter(),
                        label = stringResource(id = R.string.fallback_blur_search_label),
                    )
                }
                ExpandAndShrink(visible = enableFallbackBlur.state.value) {
                    SliderPreference(
                        label = stringResource(id = R.string.wallpaper_background_blur),
                        adapter = prefs.fallbackBlurRadius.getAdapter(),
                        valueRange = 5..100,
                        step = 5,
                        showUnit = "dp",
                    )
                }
                ExpandAndShrink(visible = enableFallbackBlur.state.value) {
                    val statusText = when (fallbackStatus) {
                        FallbackBlur.WallpaperStatus.LOADED -> stringResource(R.string.fallback_blur_status_loaded)
                        FallbackBlur.WallpaperStatus.NO_PERMISSION -> stringResource(R.string.fallback_blur_status_no_permission)
                        FallbackBlur.WallpaperStatus.LIVE_WALLPAPER -> stringResource(R.string.fallback_blur_status_live)
                        FallbackBlur.WallpaperStatus.UNAVAILABLE -> stringResource(R.string.fallback_blur_status_unavailable)
                        FallbackBlur.WallpaperStatus.ERROR -> stringResource(R.string.fallback_blur_status_error, FallbackBlur.wallpaperError.orEmpty())
                        FallbackBlur.WallpaperStatus.NOT_LOADED -> stringResource(R.string.fallback_blur_status_not_loaded)
                    }
                    ClickablePreference(
                        label = stringResource(R.string.fallback_blur_status_label),
                        subtitle = statusText,
                        onClick = {
                            if (Utilities.ATLEAST_R && allFilesAccessState == FileAccessState.Denied) {
                                context.requestManageAllFilesAccessPermission()
                            } else {
                                showPermissionDialog = true
                            }
                        },
                    )
                }
            }

            // Fork: widget page appearance.
            SliderPreference(
                label = stringResource(id = R.string.widget_page_corner_radius),
                adapter = prefs.widgetPageCornerRadius.getAdapter(),
                valueRange = 0..48,
                step = 2,
                showUnit = "dp",
            )
            SwitchPreference(
                adapter = prefs.widgetPageCardBackground.getAdapter(),
                label = stringResource(id = R.string.widget_page_card_background),
            )

            // Fork: keep drawer / page / open folder when folding or unfolding.
            SwitchPreference(
                adapter = prefs.foldContinuity.getAdapter(),
                label = stringResource(id = R.string.fold_continuity_label),
                description = stringResource(id = R.string.fold_continuity_description),
            )

            // Fork: One UI-like home-return animation (Samsung only).
            if (isSamsungStock) {
                val oneUiMotion = prefs.oneUiMotion.getAdapter()
                SwitchPreference(
                    adapter = oneUiMotion,
                    label = stringResource(id = R.string.one_ui_motion_label),
                    description = stringResource(id = R.string.one_ui_motion_description),
                )
                ExpandAndShrink(visible = oneUiMotion.state.value) {
                    Column {
                        SliderPreference(
                            label = stringResource(id = R.string.one_ui_motion_speed_label),
                            adapter = prefs.oneUiMotionSpeed.getAdapter(),
                            valueRange = OneUiMotion.SPEED_MIN..OneUiMotion.SPEED_MAX,
                            step = 10,
                            showUnit = "%",
                        )
                        SwitchPreference(
                            adapter = prefs.oneUiUnlockMotion.getAdapter(),
                            label = stringResource(id = R.string.one_ui_unlock_motion_label),
                            description = stringResource(id = R.string.one_ui_unlock_motion_description),
                        )
                    }
                }
            }

            SwitchPreference(
                checked = hasPermission && enableWallpaperBlur.state.value,
                onCheckedChange = {
                    if (!hasPermission) {
                        showPermissionDialog = true
                    } else {
                        enableWallpaperBlur.onChange(it)
                    }
                },
                label = stringResource(id = R.string.wallpaper_blur),
            )

            val canBlur = hasPermission && enableWallpaperBlur.state.value
            ExpandAndShrink(visible = canBlur) {
                SliderPreference(
                    label = stringResource(id = R.string.wallpaper_background_blur),
                    adapter = prefs.wallpaperBlur.getAdapter(),
                    step = 5,
                    valueRange = 0..100,
                    showUnit = "%",
                )
            }
            ExpandAndShrink(visible = canBlur) {
                SliderPreference(
                    label = stringResource(id = R.string.wallpaper_background_blur_factor),
                    adapter = prefs.wallpaperBlurFactorThreshold.getAdapter(),
                    step = 1F,
                    valueRange = 0F..10F,
                )
            }
        }
        if (showPermissionDialog) {
            WallpaperAccessPermissionDialog(
                managedFilesChecked = allFilesAccessState != FileAccessState.Denied,
                onDismiss = {
                    showPermissionDialog = false
                },
                onPermissionRequest = { fileAccessManager.refresh() },
            )
        }
        LifecycleResumeEffect(Unit) {
            showPermissionDialog = false
            fileAccessManager.refresh()
            onPauseOrDispose { }
        }

        val enableGncAdapter = prefs.enableGnc.getAdapter()
        val vibrationFeedbackLevelAdapter = prefs.vibrationFeedbackLevel.getAdapter()

        PreferenceGroup(
            modifier = Modifier,
            heading = stringResource(R.string.internal_label),
            description = stringResource(R.string.internal_description),
        ) {
            SwitchPreference(
                adapter = enableGncAdapter,
                label = stringResource(id = R.string.gesturenavcontract_label),
                description = stringResource(id = R.string.gesturenavcontract_description),
                enabled = Utilities.ATLEAST_Q,
            )
            ExpandAndShrink(visible = enableGncAdapter.state.value && !isGestureNavContractCompatible) {
                WarningPreference(stringResource(R.string.gesturenavcontract_warning_incompatibility))
            }
            ListPreference(
                adapter = vibrationFeedbackLevelAdapter,
                entries = listOf(
                    ListPreferenceEntry(FeedbackLevel.NO_FEEDBACK.ordinal) {
                        stringResource(R.string.vibration_feedback_no_feedback_choice)
                    },
                    ListPreferenceEntry(FeedbackLevel.MINIMAL.ordinal) {
                        stringResource(R.string.vibration_feedback_minimal_choice)
                    },
                    ListPreferenceEntry(FeedbackLevel.DEFAULT.ordinal) {
                        stringResource(R.string.vibration_feedback_default_choice)
                    },
                    ListPreferenceEntry(FeedbackLevel.EXPRESSIVE.ordinal) {
                        stringResource(R.string.vibration_feedback_expressive_choice)
                    },
                ),
                label = stringResource(R.string.vibration_feedback_level_label),
            )
        }
    }
}

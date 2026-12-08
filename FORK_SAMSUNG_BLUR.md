# Fork: app drawer blur on Samsung One UI

## Why upstream shows no blur on Samsung

Lawnchair's drawer blur relies only on Android cross-window blur
(`SurfaceControl.Transaction#setBackgroundBlurRadius`). It is gated by
`BlurUtils.supportsBlursOnWindows()`, which requires
`ro.surface_flinger.supports_background_blur=1`. Samsung One UI does not enable it, so
`BaseDepthControllerImpl` computes a blur radius of 0. That also disables the in-window
workspace `RenderEffect` blur. The drawer then uses the opaque fallback colour.

Check on a device: Lawnchair settings → Debug menu → "Window blurs" = `false`.

## What this fork changes

When window blurs are unsupported (API 31+) and **Experimental features → Fallback blur**
is on (default):

1. **Workspace/hotseat blur**: the `RenderEffect` blur runs again (`BaseDepthControllerImpl`).
2. **Blurred wallpaper layer**: `LauncherRootView` draws a downscaled, box-blurred copy of the
   static wallpaper behind the launcher content. It fades in with launcher depth. It needs
   wallpaper read access (the same permission as "Blur wallpaper"). With a live wallpaper,
   only the icons are blurred.
3. **Translucent "over blur" drawer colours** are used (`QuickstepLauncher`,
   `ActivityAllAppsContainerView`, search views).

Devices with native window blur are unchanged.

Code: `lawnchair/src/app/lawnchair/blur/FallbackBlur.kt`.

## Build

Push a branch whose name ends in `-dev` to your fork (or run the **CI** workflow manually in
GitHub Actions). Install the `assembleLawnWithQuickstepGithubDebug` artifact
(`app.lawnchair.debug`). It installs alongside the official nightly.

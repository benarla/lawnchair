package com.android.launcher3;

import static com.android.launcher3.config.FeatureFlags.SEPARATE_RECENTS_ACTIVITY;

import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewDebug;
import android.view.WindowInsets;

import com.android.launcher3.graphics.SysUiScrim;
import com.android.launcher3.statemanager.StatefulContainer;

import com.android.launcher3.util.window.WindowManagerProxy;
import com.android.launcher3.views.ActivityContext;

import java.util.Collections;
import java.util.List;

import com.hoko.blur.HokoBlur;
import app.lawnchair.blur.FallbackBlur;
import app.lawnchair.wallpaper.WallpaperManagerCompat;
import com.android.launcher3.util.Executors;
import app.lawnchair.preferences2.PreferenceCacheExtensionsKt;
import app.lawnchair.preferences.PreferenceManager;
import app.lawnchair.preferences2.PreferenceManager2;
import app.lawnchair.util.FileAccessManager;
import app.lawnchair.util.FileAccessState;

public class LauncherRootView extends InsettableFrameLayout {

    private final Rect mTempRect = new Rect();

    private final StatefulContainer mStatefulContainer;

    @ViewDebug.ExportedProperty(category = "launcher")
    private static final List<Rect> SYSTEM_GESTURE_EXCLUSION_RECT =
            Collections.singletonList(new Rect());

    private WindowStateListener mWindowStateListener;
    @ViewDebug.ExportedProperty(category = "launcher")
    private boolean mDisallowBackGesture;
    @ViewDebug.ExportedProperty(category = "launcher")
    private boolean mForceHideBackArrow;

    private final SysUiScrim mSysUiScrim;
    private final boolean mEnableTaskbarOnPhone;

    private final PreferenceManager pref;

    // Fork: blurred-wallpaper layer used when window blurs are unsupported (e.g. Samsung).
    private final boolean mFallbackBlurEnabled;
    private final Paint mFallbackBlurPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect mFallbackBlurBounds = new Rect();
    private Bitmap mFallbackBlurBitmap;
    // Increasing blur levels for the progressive blur; last one == mFallbackBlurBitmap.
    private Bitmap[] mFallbackBlurLevels;
    private float mFallbackBlurProgress;
    private int mFallbackBlurGeneration;
    private final WallpaperManagerCompat.OnColorsChangedListener mFallbackWallpaperListener =
            this::reloadFallbackBlur;
    private final Runnable mFallbackOffsetListener = () -> {
        if (mFallbackBlurProgress > 0f) invalidate();
    };

    public LauncherRootView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mStatefulContainer = ActivityContext.lookupContext(context);
        mSysUiScrim = new SysUiScrim(this);

        pref = PreferenceManager.getInstance(context);
        PreferenceManager2 prefs2 = PreferenceManager2.getInstance(context);
        
        mEnableTaskbarOnPhone = PreferenceCacheExtensionsKt.firstCached(prefs2.getEnableTaskbarOnPhone());

        FileAccessManager fileAccessManager = FileAccessManager.getInstance(context);
        FileAccessState wallpaperAccessState = fileAccessManager.getWallpaperAccessState().getValue();
        if (pref.getEnableWallpaperBlur().get() && wallpaperAccessState != FileAccessState.Denied.INSTANCE) {
            setUpBlur(context);
        }
        mFallbackBlurEnabled = FallbackBlur.isEnabled(context)
                && !pref.getEnableWallpaperBlur().get();
        mUseNativeBlur = mFallbackBlurEnabled
                && app.lawnchair.blur.SamsungNativeBlur.isEnabled(context);
        if (mUseNativeBlur) {
            mNativeBlurMaxRadius = FallbackBlur.radiusPx(context);
            mNativeBlurTint = FallbackBlur.tintColor(context);
        }
    }

    // Fork: One UI's own window blur (SemBlurInfo) on a full-screen view behind the launcher
    // content, used instead of the pre-blurred wallpaper bitmap when available.
    private boolean mUseNativeBlur;
    private View mNativeBlurView;
    private int mNativeBlurShown = -1;
    private int mNativeBlurMaxRadius;
    private int mNativeBlurTint;

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        if (mUseNativeBlur) {
            mNativeBlurView = new View(getContext());
            InsettableFrameLayout.LayoutParams lp = new InsettableFrameLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
            lp.ignoreInsets = true;
            addView(mNativeBlurView, 0, lp);
        }
    }

    private void updateNativeBlur(float progress) {
        if (mNativeBlurView == null) {
            return;
        }
        int radius = app.lawnchair.blur.SamsungNativeBlur.step(
                Math.round(progress * mNativeBlurMaxRadius));
        if (radius == mNativeBlurShown) {
            return;
        }
        mNativeBlurShown = radius;
        if (radius == 0) {
            app.lawnchair.blur.SamsungNativeBlur.clear(mNativeBlurView);
        } else if (!app.lawnchair.blur.SamsungNativeBlur.apply(
                mNativeBlurView, radius, mNativeBlurTint, 0f)) {
            // One UI refused it: fall back to the blurred wallpaper bitmap.
            mUseNativeBlur = false;
            invalidate();
        }
    }

    /**
     * Fork: fades the blurred-wallpaper layer in/out. Called by the depth controller with the
     * current blur amount (0 = no blur, 1 = fully blurred) when window blurs are unsupported.
     */
    public void setFallbackBlurProgress(float progress) {
        progress = Utilities.boundToRange(progress, 0f, 1f);
        if (!mFallbackBlurEnabled || Float.compare(progress, mFallbackBlurProgress) == 0) {
            return;
        }
        mFallbackBlurProgress = progress;
        if (mUseNativeBlur) {
            updateNativeBlur(progress);
            return;
        }
        invalidate();
    }

    private void reloadFallbackBlur() {
        // Always try: the permission state check is stricter than what WallpaperManager needs
        // on some devices, and failures are reported in the settings screen.
        if (!mFallbackBlurEnabled) {
            return;
        }
        final int width = getWidth();
        final int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        final int generation = ++mFallbackBlurGeneration;
        final int radius = FallbackBlur.radiusPx(getContext());
        final int levels = FallbackBlur.isProgressive(getContext())
                ? FallbackBlur.PROGRESSIVE_LEVELS : 1;
        // Resolve the Material You tint on the main thread with the themed context.
        final int tint = FallbackBlur.tintColor(getContext());
        final Context appContext = getContext().getApplicationContext();
        Executors.THREAD_POOL_EXECUTOR.execute(() -> {
            app.lawnchair.blur.BlurredWallpaper result = FallbackBlur.createBlurredWallpaperLevels(
                    appContext, width, height, radius, levels, tint);
            Bitmap[] blurredLevels = result == null ? null : result.levels;
            Bitmap blurred = blurredLevels == null ? null : blurredLevels[blurredLevels.length - 1];
            int scaledWidth = result == null ? width : result.scaledWidth;
            post(() -> {
                // Stale results are dropped; old bitmaps are left to the GC because the
                // RenderThread may still reference them in a pending display list.
                if (generation != mFallbackBlurGeneration) {
                    return;
                }
                mFallbackBlurBitmap = blurred;
                mFallbackBlurLevels = blurredLevels;
                FallbackBlur.publishBitmap(blurred, scaledWidth, height, width);
                invalidate();
            });
        });
    }

    /**
     * Fork: draws the blurred wallpaper for the current depth. With several levels, the two
     * levels around the current progress are cross-faded so the blur radius really grows.
     */
    private void drawFallbackBlur(Canvas canvas) {
        if (mUseNativeBlur) {
            return;
        }
        Bitmap[] levels = mFallbackBlurLevels;
        float p = mFallbackBlurProgress;
        if (levels == null || levels.length == 0 || p <= 0f) {
            return;
        }
        int n = levels.length;
        if (n == 1) {
            FallbackBlur.drawLevel(canvas, levels[0], getHeight(), mFallbackBlurPaint,
                    Math.round(p * 255));
            return;
        }
        float f = p * n;
        int i = Math.min((int) Math.floor(f), n);
        if (i >= n) {
            FallbackBlur.drawLevel(canvas, levels[n - 1], getHeight(), mFallbackBlurPaint, 255);
            return;
        }
        if (i >= 1) {
            FallbackBlur.drawLevel(canvas, levels[i - 1], getHeight(), mFallbackBlurPaint, 255);
        }
        float t = f - i;
        if (t > 0f) {
            FallbackBlur.drawLevel(canvas, levels[i], getHeight(), mFallbackBlurPaint,
                    Math.round(t * 255));
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mFallbackBlurBounds.set(0, 0, w, h);
        if (w != oldw || h != oldh) {
            reloadFallbackBlur();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mFallbackBlurEnabled) {
            WallpaperManagerCompat.INSTANCE.get(getContext())
                    .addOnChangeListener(mFallbackWallpaperListener);
            FallbackBlur.addBitmapListener(mFallbackOffsetListener);
            if (mFallbackBlurBitmap == null) {
                reloadFallbackBlur();
            }
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (mFallbackBlurEnabled) {
            WallpaperManagerCompat.INSTANCE.get(getContext())
                    .removeOnChangeListener(mFallbackWallpaperListener);
            FallbackBlur.removeBitmapListener(mFallbackOffsetListener);
        }
    }

    private void setUpBlur(Context context) {
        var display = mStatefulContainer.getDeviceProfile();
        int width = display.getDeviceProperties().getWidthPx();
        int height = display.getDeviceProperties().getHeightPx();

        var wallpaper = getScaledWallpaperDrawable(width, height);
        if (wallpaper == null) {
            return;
        }

        Bitmap originalBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(originalBitmap);

        wallpaper.setBounds(0, 0, width, height);
        wallpaper.draw(canvas);

        Paint paint = new Paint();
        paint.setColor(Color.WHITE);
        paint.setAlpha((int) (0.2 * 255));
        canvas.drawRect(0, 0, width, height, paint);

        Bitmap blurredBitmap = HokoBlur.with(context)
                .forceCopy(true)
                .scheme(HokoBlur.SCHEME_OPENGL)
                .sampleFactor(pref.getWallpaperBlurFactorThreshold().get())
                .radius(pref.getWallpaperBlur().get())
                .blur(originalBitmap);

        setBackground(new BitmapDrawable(getContext().getResources(), blurredBitmap));
    }

    private Drawable getScaledWallpaperDrawable(int width, int height) {
        WallpaperManager wallpaperManager = WallpaperManager.getInstance(getContext());
        Drawable wallpaperDrawable = wallpaperManager.getDrawable();

        if (wallpaperDrawable != null) {
            Bitmap originalBitmap = Bitmap.createBitmap(
                    width, height, Bitmap.Config.ARGB_8888
            );
            Canvas canvas = new Canvas(originalBitmap);

            wallpaperDrawable.setBounds(0, 0, width, height);
            wallpaperDrawable.draw(canvas);

            return new BitmapDrawable(getContext().getResources(), originalBitmap);
        }
        return null;
    }

    private void handleSystemWindowInsets(Rect insets) {
        // Update device profile before notifying the children.
        mStatefulContainer.getDeviceProfile().updateInsets(insets);
        boolean resetState = !insets.equals(mInsets);
        setInsets(insets);

        if (resetState) {
            mStatefulContainer.getStateManager().reapplyState(true /* cancelCurrentAnimation */);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        return mStatefulContainer.onRootViewDispatchKeyEvent(event)
                || super.dispatchKeyEvent(event);
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        mStatefulContainer.handleConfigurationChanged(
                mStatefulContainer.asContext().getResources().getConfiguration());
        return updateInsets(insets);
    }

    private WindowInsets updateInsets(WindowInsets insets) {
        insets = WindowManagerProxy.INSTANCE.get(getContext())
                .normalizeWindowInsets(getContext(), insets, mTempRect);
        handleSystemWindowInsets(mTempRect);
        return insets;
    }

    @Override
    public void setInsets(Rect insets) {
        // If the insets haven't changed, this is a no-op. Avoid unnecessary layout caused by
        // modifying child layout params.
        if (!insets.equals(mInsets)) {
            super.setInsets(insets);
            mSysUiScrim.onInsetsChanged(insets);
        }
    }

    public void dispatchInsets() {
        if (isAttachedToWindow()) {
            updateInsets(getRootWindowInsets());
        } else {
            mStatefulContainer.getDeviceProfile().updateInsets(mInsets);
        }
        super.setInsets(mInsets);
    }

    public void setWindowStateListener(WindowStateListener listener) {
        mWindowStateListener = listener;
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (mWindowStateListener != null) {
            mWindowStateListener.onWindowFocusChanged(hasWindowFocus);
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        // Fork: retry loading the blurred wallpaper (e.g. after wallpaper access was granted).
        if (visibility == VISIBLE && mFallbackBlurEnabled && mFallbackBlurBitmap == null) {
            reloadFallbackBlur();
        }
        if (mWindowStateListener != null) {
            mWindowStateListener.onWindowVisibilityChanged(visibility);
        }
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        drawFallbackBlur(canvas);
        mSysUiScrim.draw(canvas);
        super.dispatchDraw(canvas);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        SYSTEM_GESTURE_EXCLUSION_RECT.get(0).set(l, t, r, b);
        setDisallowBackGesture(mDisallowBackGesture);
        mSysUiScrim.setSize(r - l, b - t);
    }

    public void setForceHideBackArrow(boolean forceHideBackArrow) {
        this.mForceHideBackArrow = forceHideBackArrow;
        setDisallowBackGesture(mDisallowBackGesture);
    }

    public void setDisallowBackGesture(boolean disallowBackGesture) {
        if (SEPARATE_RECENTS_ACTIVITY.get()) {
            return;
        }
        mDisallowBackGesture = disallowBackGesture;
        if (Utilities.ATLEAST_Q) {
            setSystemGestureExclusionRects((mForceHideBackArrow || mDisallowBackGesture)
                    ? SYSTEM_GESTURE_EXCLUSION_RECT
                    : Collections.emptyList());
        }
    }

    public SysUiScrim getSysUiScrim() {
        return mSysUiScrim;
    }

    public interface WindowStateListener {

        void onWindowFocusChanged(boolean hasFocus);

        void onWindowVisibilityChanged(int visibility);
    }
}

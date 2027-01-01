/*
 * Copyright (C) 2020 The Android Open Source Project
 * Copyright (C) 2027 FundamentalOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.quickstep.util;

import static android.app.WindowConfiguration.ACTIVITY_TYPE_HOME;
import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;

import static com.android.app.animation.Interpolators.ACCELERATE_DECELERATE;
import static com.android.launcher3.states.RotationHelper.deltaRotation;
import static com.android.launcher3.touch.PagedOrientationHandler.MATRIX_POST_TRANSLATE;
import static com.android.quickstep.util.RecentsOrientedState.postDisplayRotation;
import static com.android.quickstep.util.RecentsOrientedState.preDisplayRotation;
import static com.android.window.flags.Flags.enableRectMaximizedWindows;
import static com.android.wm.shell.Flags.splitTighterInnerCornerRadius;
import static com.android.wm.shell.shared.split.SplitScreenConstants.SPLIT_POSITION_BOTTOM_OR_RIGHT;
import static com.android.wm.shell.shared.split.SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT;
import static com.android.wm.shell.shared.split.SplitScreenConstants.SPLIT_POSITION_UNDEFINED;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.Log;
import android.view.RemoteAnimationTarget;
import android.view.SurfaceControl;
import android.view.animation.Interpolator;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.launcher3.DeviceProfile;
import com.android.launcher3.Utilities;
import com.android.launcher3.anim.AnimatedFloat;
import com.android.launcher3.anim.PendingAnimation;
import com.android.launcher3.util.TraceHelper;
import com.android.quickstep.BaseActivityInterface;
import com.android.quickstep.BaseContainerInterface;
import com.android.quickstep.DesktopFullscreenDrawParams;
import com.android.quickstep.FullscreenDrawParams;
import com.android.quickstep.RecentsSurfaceInterface;
import com.android.quickstep.TaskAnimationManager;
import com.android.quickstep.util.SurfaceTransaction.SurfaceProperties;
import com.android.systemui.shared.recents.model.Task;
import com.android.systemui.shared.recents.model.ThumbnailData;
import com.android.systemui.shared.recents.utilities.PreviewPositionHelper;
import com.android.wm.shell.shared.split.SplitBounds;
import com.android.wm.shell.shared.split.SplitScreenConstants;

import java.util.function.Consumer;

/**
 * A utility class which emulates the layout behavior of TaskView and RecentsView
 */
public class TaskViewSimulator implements TransformParams.BuilderProxy {

    private static final String TAG = "TaskViewSimulator";
    private static final boolean DEBUG = false;

    /** How long it takes to go from the state of a hand off to the state of the gesture. */
    private static final long HANDOFF_BLEND_DURATION_MS = 180;

    private final Rect mTmpCropRect = new Rect();
    private final RectF mTempRectF = new RectF();
    private final float[] mTempPoint = new float[2];

    private final Context mContext;
    private final BaseContainerInterface mSizeStrategy;

    @NonNull
    private RecentsOrientedState mOrientationState;
    private final boolean mIsRecentsRtl;

    private final Rect mTaskRect = new Rect();
    private final Rect mFullTaskSize = new Rect();
    private final Rect mCarouselTaskSize = new Rect();
    private PointF mPivotOverride = null;
    private final PointF mPivot = new PointF();
    private DeviceProfile mDp;
    @SplitScreenConstants.SplitPosition
    private int mSplitPosition = SPLIT_POSITION_UNDEFINED;

    private final Matrix mMatrix = new Matrix();
    private final Matrix mMatrixTmp = new Matrix();

    // Thumbnail view properties
    private final Rect mThumbnailPosition = new Rect();
    private final ThumbnailData mThumbnailData = new ThumbnailData();
    private final PreviewPositionHelper mPositionHelper = new PreviewPositionHelper();
    private final Matrix mInversePositionMatrix = new Matrix();

    // TaskView properties
    private final FullscreenDrawParams mCurrentFullscreenParams;
    public final AnimatedFloat taskPrimaryTranslation = new AnimatedFloat();
    public final AnimatedFloat taskSecondaryTranslation = new AnimatedFloat();
    public final AnimatedFloat taskGridTranslationX = new AnimatedFloat();
    public final AnimatedFloat taskGridTranslationY = new AnimatedFloat();
    private float mWindowCornerRadius;

    // Carousel properties
    public final AnimatedFloat carouselScale = new AnimatedFloat();

    // RecentsView properties
    public final AnimatedFloat recentsViewScale = new AnimatedFloat();
    public final AnimatedFloat fullScreenProgress = new AnimatedFloat();
    public final AnimatedFloat recentsViewSecondaryTranslation = new AnimatedFloat();
    public final AnimatedFloat recentsViewPrimaryTranslation = new AnimatedFloat();
    public final AnimatedFloat recentsViewScroll = new AnimatedFloat();

    // Cached calculations
    private boolean mLayoutValid = false;
    private int mOrientationStateId;
    private SplitBounds mSplitBounds;
    private Boolean mDrawsBelowRecents = null;
    private Boolean mDrawAboveOtherApps = null;
    private boolean mIsGridTask;
    private final boolean mIsDesktopTask;
    private boolean mIsAnimatingToCarousel = false;
    private final int mDesktopTaskIndex;

    @Nullable
    private Matrix mTaskRectTransform = null;
    @Nullable
    private Matrix mTaskRectTransformInverse = null;

    // Hand off: the window can start from another state than the gesture would give it, and move
    // to the state of the gesture while mHandoffBlend goes from 1 to 0. See setHandoffState().
    @Nullable
    private HandoffWindowState mHandoffState = null;
    private float mHandoffBlend = 0;
    @Nullable
    private ValueAnimator mHandoffAnimator = null;
    // Whether the last apply() mixed in the state of the hand off, and what it came to.
    private boolean mHandoffApplied = false;
    private final RectF mHandoffCrop = new RectF();
    private float mHandoffCornerRadius;
    private final float[] mHandoffValues = new float[9];
    private final float[] mHandoffValuesOther = new float[9];
    private final Matrix mHandoffInverse = new Matrix();
    private final RectF mHandoffGestureRect = new RectF();
    private final RectF mHandoffStateRect = new RectF();
    private final RectF mHandoffRect = new RectF();
    // Where the gesture had the window when it took it, to know how the finger has moved since
    private final RectF mHandoffGestureStartRect = new RectF();
    private boolean mHandoffHasGestureStartRect = false;
    private final Matrix mHandoffMovedMatrix = new Matrix();

    public TaskViewSimulator(Context context, BaseContainerInterface sizeStrategy,
            boolean isDesktop, int desktopTaskIndex) {
        mContext = context;
        mSizeStrategy = sizeStrategy;
        mIsDesktopTask = isDesktop;
        mDesktopTaskIndex = desktopTaskIndex;

        mOrientationState = TraceHelper.allowIpcs("TaskViewSimulator.init",
                () -> new RecentsOrientedState(context, sizeStrategy));
        mOrientationState.setGestureActive(true);
        mCurrentFullscreenParams = mIsDesktopTask
                ? createDesktopFullscreenDrawParams(context)
                : new FullscreenDrawParams(context);
        mOrientationStateId = mOrientationState.getStateId();
        Resources resources = context.getResources();
        mIsRecentsRtl = mOrientationState.getOrientationHandler().getRecentsRtlSetting(resources);
        carouselScale.value = 1f;
    }

    private DesktopFullscreenDrawParams createDesktopFullscreenDrawParams(Context context) {
        if (enableRectMaximizedWindows()) {
            return new DesktopFullscreenDrawParams(
                    context, /* windowCornerRadiusProvider= */ c -> mWindowCornerRadius);
        }
        return new DesktopFullscreenDrawParams(context);
    }

    /**
     * Sets the device profile for the current state
     */
    public void setDp(DeviceProfile dp) {
        mDp = dp;
        mLayoutValid = false;
        mOrientationState.setDeviceProfile(dp);
        mIsGridTask = dp.getDeviceProperties().isLargeScreen() && !mIsDesktopTask;
        calculateTaskSize();
    }

    /**
     * Updates the task size.
     */
    public void calculateTaskSize() {
        if (mDp == null) {
            return;
        }

        if (mIsGridTask) {
            mSizeStrategy.calculateGridTaskSize(mContext, mDp, mFullTaskSize,
                    mOrientationState.getOrientationHandler());
            mSizeStrategy.calculateTaskSize(mContext, mDp, mCarouselTaskSize,
                    mOrientationState.getOrientationHandler());
        } else {
            mSizeStrategy.calculateTaskSize(mContext, mDp, mFullTaskSize,
                    mOrientationState.getOrientationHandler());
            mCarouselTaskSize.set(mFullTaskSize);
        }

        if (mSplitBounds != null) {
            // The task rect changes according to the staged split task sizes, but recents
            // fullscreen scale and pivot remains the same since the task fits into the existing
            // sized task space bounds
            mTaskRect.set(mFullTaskSize);
            mOrientationState.getOrientationHandler()
                    .setSplitTaskSwipeRect(mDp, mTaskRect, mSplitBounds, mSplitPosition);
        } else if (mIsDesktopTask) {
            // For desktop, tasks can take up only part of the screen size.
            // Full task size represents the whole screen size, but scaled down to fit in recents.
            // Task rect will represent the scaled down thumbnail position and is placed inside
            // full task size as it is on the home screen.
            PointF fullscreenTaskDimension = new PointF();
            BaseActivityInterface.getTaskDimension(mDp, fullscreenTaskDimension);
            // Calculate the scale down factor used in recents
            float scale = mFullTaskSize.width() / fullscreenTaskDimension.x;
            mTaskRect.set(mThumbnailPosition);
            mTaskRect.scale(scale);
            // Ensure the task rect is inside the full task rect
            mTaskRect.offset(mFullTaskSize.left, mFullTaskSize.top);

            Rect taskDimension = new Rect(0, 0, (int) fullscreenTaskDimension.x,
                    (int) fullscreenTaskDimension.y);
            mTmpCropRect.set(mThumbnailPosition);
            if (mTmpCropRect.setIntersect(taskDimension, mThumbnailPosition)) {
                mTmpCropRect.offset(-mThumbnailPosition.left, -mThumbnailPosition.top);
            } else {
                mTmpCropRect.setEmpty();
            }
        } else {
            mTaskRect.set(mFullTaskSize);
        }
    }

    /**
     * Sets the orientation state used for this animation
     */
    public void setOrientationState(@NonNull RecentsOrientedState orientationState) {
        mOrientationState = orientationState;
        mLayoutValid = false;
    }

    /**
     * @see com.android.quickstep.views.RecentsView#FULLSCREEN_PROGRESS
     */
    public float getFullScreenScale() {
        if (mDp == null) {
            return 1;
        }
        float scale = mOrientationState.getFullScreenScaleAndPivot(
                mIsAnimatingToCarousel ? mCarouselTaskSize : mFullTaskSize, mDp, mPivot);
        if (mPivotOverride != null) {
            mPivot.set(mPivotOverride);
        }
        return scale;
    }

    /**
     * Sets the targets which the simulator will control specifically for targets to animate when
     * in split screen
     *
     * @param splitInfo set to {@code null} when not in staged split mode
     * @param task set to {@code null} when not in a desk
     */
    public void setPreview(
            RemoteAnimationTarget runningTarget,
            @Nullable SplitBounds splitInfo,
            @Nullable Task task) {
        mSplitBounds = splitInfo;
        if (mSplitBounds == null) {
            setPreviewBounds(
                    runningTarget.startBounds != null
                            ? runningTarget.startBounds : runningTarget.screenSpaceBounds,
                    runningTarget.contentInsets);
            mSplitPosition = SPLIT_POSITION_UNDEFINED;
        } else {
            // Always use the end bounds for split as we may be reparenting the task from fullscreen
            setPreviewBounds(runningTarget.screenSpaceBounds, runningTarget.contentInsets);
            mSplitPosition = runningTarget.taskId == splitInfo.leftTopTaskId
                    ? SPLIT_POSITION_TOP_OR_LEFT : SPLIT_POSITION_BOTTOM_OR_RIGHT;
            mPositionHelper.setSplitBounds(mSplitBounds, mSplitPosition);
        }
        calculateTaskSize();
        setWindowCornerRadius(task != null ? task.cornerRadius : runningTarget.cornerRadius);
    }

    /**
     * Sets the targets which the simulator will control
     */
    public void setPreviewBounds(Rect bounds, Rect insets) {
        mThumbnailData.insets.set(insets);
        // TODO: What is this?
        mThumbnailData.windowingMode = WINDOWING_MODE_FULLSCREEN;

        mThumbnailPosition.set(bounds);
        mLayoutValid = false;
    }

    private void setWindowCornerRadius(float windowCornerRadius) {
        if (!enableRectMaximizedWindows()) {
            return;
        }

        mWindowCornerRadius = windowCornerRadius;
        mCurrentFullscreenParams.updateCornerRadius(mContext);
    }

    /**
     * Updates the scroll for RecentsView
     */
    public void setScroll(float scroll) {
        recentsViewScroll.value = scroll;
    }

    public void setDrawsBelowRecents(boolean drawsBelowRecents) {
        mDrawsBelowRecents = drawsBelowRecents;
    }

    public boolean getDrawsBelowRecents() {
        return mDrawsBelowRecents != null ? mDrawsBelowRecents : false;
    }

    /**
     * Sets whether the task is part of overview grid and not being focused.
     */
    public void setIsGridTask(boolean isGridTask) {
        mIsGridTask = isGridTask;
    }

    /**
     * Sets whether drawing this app above other apps during animation. It's currently used when
     * activating an app window from the exploded desktop view which will launch the desktop tile
     * and exit Overview.
     */
    public void setDrawsAboveOtherApps(boolean drawsAboveOtherApps) {
        mDrawAboveOtherApps = drawsAboveOtherApps;
    }

    /**
     * Override the pivot used to apply scale changes.
     */
    public void setPivotOverride(PointF pivotOverride) {
        mPivotOverride = pivotOverride;
        getFullScreenScale();
    }

    /**
     * Adds animation for all the components corresponding to transition from an app to carousel.
     */
    public void addAppToCarouselAnim(PendingAnimation pa, Interpolator interpolator,
            boolean isHandlingAtomicEvent) {
        pa.addFloat(fullScreenProgress, AnimatedFloat.VALUE, 1, 0, interpolator);
        if (mDp.getDeviceProperties().isLargeScreen() && !isHandlingAtomicEvent) {
            mIsAnimatingToCarousel = true;
            carouselScale.value = mCarouselTaskSize.width() / (float) mFullTaskSize.width();
        }
        pa.addFloat(recentsViewScale, AnimatedFloat.VALUE, getFullScreenScale(), 1,
                interpolator);
    }

    /**
     * Adds animation for all the components corresponding to transition from overview to the app.
     */
    public void addOverviewToAppAnim(PendingAnimation pa, TimeInterpolator interpolator) {
        pa.addFloat(fullScreenProgress, AnimatedFloat.VALUE, 0, 1, interpolator);
        pa.addFloat(recentsViewScale, AnimatedFloat.VALUE, 1, getFullScreenScale(), interpolator);
    }

    /**
     * Returns the current clipped/visible window bounds in the window coordinate space
     */
    public RectF getCurrentCropRect() {
        if (mHandoffApplied) {
            mTempRectF.set(mHandoffCrop);
            return mTempRectF;
        }
        // Crop rect is the inverse of thumbnail matrix
        mTempRectF.set(0, 0, mTaskRect.width(), mTaskRect.height());
        mInversePositionMatrix.mapRect(mTempRectF);
        return mTempRectF;
    }

    /**
     * Returns the current task bounds in the Launcher coordinate space.
     */
    public RectF getCurrentRect() {
        RectF result = getCurrentCropRect();
        mMatrixTmp.set(mMatrix);
        preDisplayRotation(mOrientationState.getDisplayRotation(), mDp.getDeviceProperties().getWidthPx(), mDp.getDeviceProperties().getHeightPx(),
                mMatrixTmp);
        mMatrixTmp.mapRect(result);
        return result;
    }

    public RecentsOrientedState getOrientationState() {
        return mOrientationState;
    }

    /**
     * Returns the current transform applied to the window
     */
    public Matrix getCurrentMatrix() {
        return mMatrix;
    }

    /**
     * Sets a matrix used to transform the position of tasks. If set, this matrix is applied to
     * the task rect after the task has been scaled and positioned inside the fulltask, but
     * before scaling and translation of the whole recents view is performed.
     */
    public void setTaskRectTransform(@Nullable Matrix taskRectTransform) {
        mTaskRectTransform = taskRectTransform;
        if (mTaskRectTransform != null) {
            // The inverse transform is used to adjust the corner radius of tasks. Since not all
            // tasks will have a taskRectTransform, we construct it lazily.
            if (mTaskRectTransformInverse == null) {
                mTaskRectTransformInverse = new Matrix();
            }
            mTaskRectTransform.invert(mTaskRectTransformInverse);
        }
    }

    /**
     * Calculates the crop rect for desktop tasks given the current matrix.
     */
    private void calculateDesktopTaskCropRect() {
        // The approach here is to map a rect that represents the untransformed thumbnail position
        // using the current matrix. This will give us a rect that can be intersected with
        // [mFullTaskSize]. Using the intersection, we then compute how much of the task window that
        // needs to be cropped (which will be nothing if the window is entirely within the desktop).
        mTempRectF.set(0, 0, mThumbnailPosition.width(), mThumbnailPosition.height());
        mMatrix.mapRect(mTempRectF);

        float offsetX = mTempRectF.left;
        float offsetY = mTempRectF.top;
        float scale = mThumbnailPosition.width() / mTempRectF.width();

        if (mTempRectF.intersect(mFullTaskSize.left, mFullTaskSize.top, mFullTaskSize.right,
                mFullTaskSize.bottom)) {
            mTempRectF.offset(-offsetX, -offsetY);
            mTempRectF.scale(scale);
            mTempRectF.round(mTmpCropRect);
        }
    }

    /**
     * Applies the rotation on the matrix to so that it maps from launcher coordinate space to
     * window coordinate space.
     */
    public void applyWindowToHomeRotation(Matrix matrix) {
        matrix.postTranslate(mDp.getDeviceProperties().getWindowX(), mDp.getDeviceProperties().getWindowY());
        postDisplayRotation(deltaRotation(
                        mOrientationState.getRecentsActivityRotation(),
                        mOrientationState.getDisplayRotation()),
                mDp.getDeviceProperties().getWidthPx(), mDp.getDeviceProperties().getHeightPx(), matrix);
    }

    /**
     * Makes the window start from {@code state} instead of the place the gesture gives it, and
     * move to the place of the gesture while {@link #setHandoffBlend} goes from 1 to 0. The state
     * is copied. It has to be {@link HandoffWindowState#isUsable() usable}, else it is ignored.
     * Nothing changes until the blend is above 0, so call {@link #setHandoffBlend} or
     * {@link #startHandoffBlend} to use it.
     */
    public void setHandoffState(@Nullable HandoffWindowState state) {
        cancelHandoffAnimator();
        if (state == null || !state.isUsable()) {
            mHandoffState = null;
            mHandoffBlend = 0;
            mHandoffApplied = false;
            return;
        }
        mHandoffState = new HandoffWindowState(state);
        mHandoffHasGestureStartRect = false;
    }

    /**
     * Sets how much of the state given to {@link #setHandoffState} is mixed in, from 0, none, to
     * 1, all of it. At 0 the state is dropped. The change shows in the next {@link #apply}.
     */
    public void setHandoffBlend(float blend) {
        mHandoffBlend = Utilities.boundToRange(blend, 0, 1);
        if (mHandoffBlend == 0) {
            clearHandoff();
        }
    }

    /**
     * Moves the blend from 1 to 0 in a short time, and calls {@code onUpdate} after each step, so
     * that the caller can apply the transform again. Does nothing without a state.
     */
    public void startHandoffBlend(@NonNull Runnable onUpdate) {
        if (mHandoffState == null) {
            return;
        }
        cancelHandoffAnimator();
        mHandoffBlend = 1;
        final ValueAnimator animator = ValueAnimator.ofFloat(1, 0);
        animator.setDuration(HANDOFF_BLEND_DURATION_MS);
        animator.setInterpolator(ACCELERATE_DECELERATE);
        animator.addUpdateListener(a -> {
            if (mHandoffAnimator != animator) {
                return;
            }
            setHandoffBlend((Float) a.getAnimatedValue());
            onUpdate.run();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                if (mHandoffAnimator == animator) {
                    mHandoffAnimator = null;
                }
            }
        });
        mHandoffAnimator = animator;
        animator.start();
    }

    /** Whether the window still starts from the state of a hand off. */
    public boolean hasHandoff() {
        return mHandoffState != null && mHandoffBlend > 0;
    }

    /**
     * Drops the state of a hand off and stops moving the blend. What the readers return is the
     * state of the gesture again, so call this after reading where the window is.
     */
    public void clearHandoff() {
        cancelHandoffAnimator();
        mHandoffState = null;
        mHandoffBlend = 0;
        mHandoffApplied = false;
    }

    private void cancelHandoffAnimator() {
        if (mHandoffAnimator != null) {
            final ValueAnimator animator = mHandoffAnimator;
            mHandoffAnimator = null;
            animator.cancel();
        }
    }

    /**
     * Mixes the state of the hand off into the matrix, crop and corner radius that the gesture
     * has just set. The visible part of the window is mixed on the screen. The window itself scales
     * the same way in both directions, so it is not stretched when the parts differ in shape.
     */
    private void applyHandoffBlend() {
        mHandoffApplied = false;
        final HandoffWindowState state = mHandoffState;
        if (state == null || mHandoffBlend <= 0) {
            return;
        }
        final float k = mHandoffBlend;
        mMatrix.getValues(mHandoffValues);
        if (Math.abs(mHandoffValues[Matrix.MSKEW_X]) > 1e-4f
                || Math.abs(mHandoffValues[Matrix.MSKEW_Y]) > 1e-4f) {
            // The gesture rotates the window, there is no straight line to the state.
            return;
        }

        // Where the visible part and its corners are on the screen, for the gesture
        final float gestureRadius = getCornerRadiusForValue(
                mCurrentFullscreenParams.getCurrentCornerRadius());
        final RectF gestureRect = mHandoffGestureRect;
        gestureRect.set(mTmpCropRect);
        mMatrix.mapRect(gestureRect);
        final float gestureScreenRadius = mMatrix.mapRadius(gestureRadius);
        // ... and for the state
        final RectF stateRect = mHandoffStateRect;
        stateRect.set(state.crop);
        state.matrix.mapRect(stateRect);
        float stateScreenRadius = state.matrix.mapRadius(state.cornerRadius);

        // The window of the state moves with the finger from the first frame: it is taken along
        // by what the gesture has done to its own window since it took this one. Mixing with the
        // place where the state was would hold the window back while the finger moves on.
        // A window without a size is not where the gesture has it, its progress is not set yet.
        if (!mHandoffHasGestureStartRect) {
            mHandoffGestureStartRect.set(gestureRect);
            mHandoffHasGestureStartRect = gestureRect.width() > 0;
        }
        final RectF startRect = mHandoffGestureStartRect;
        final float moved = startRect.width() > 0 ? gestureRect.width() / startRect.width() : 1f;
        mHandoffMovedMatrix.set(state.matrix);
        mHandoffMovedMatrix.postTranslate(-startRect.centerX(), -startRect.centerY());
        mHandoffMovedMatrix.postScale(moved, moved);
        mHandoffMovedMatrix.postTranslate(gestureRect.centerX(), gestureRect.centerY());
        stateRect.set(
                gestureRect.centerX() + (stateRect.left - startRect.centerX()) * moved,
                gestureRect.centerY() + (stateRect.top - startRect.centerY()) * moved,
                gestureRect.centerX() + (stateRect.right - startRect.centerX()) * moved,
                gestureRect.centerY() + (stateRect.bottom - startRect.centerY()) * moved);
        stateScreenRadius *= moved;

        // The matrix moves between the two, the screen rect and radius follow it
        mHandoffMovedMatrix.getValues(mHandoffValuesOther);
        for (int i = 0; i < 9; i++) {
            mHandoffValues[i] += (mHandoffValuesOther[i] - mHandoffValues[i]) * k;
        }
        mMatrix.setValues(mHandoffValues);
        if (!mMatrix.invert(mHandoffInverse)) {
            return;
        }
        final RectF rect = mHandoffRect;
        rect.set(
                gestureRect.left + (stateRect.left - gestureRect.left) * k,
                gestureRect.top + (stateRect.top - gestureRect.top) * k,
                gestureRect.right + (stateRect.right - gestureRect.right) * k,
                gestureRect.bottom + (stateRect.bottom - gestureRect.bottom) * k);
        mHandoffInverse.mapRect(rect);
        mHandoffCrop.set(rect);
        rect.roundOut(mTmpCropRect);

        final float screenRadius =
                gestureScreenRadius + (stateScreenRadius - gestureScreenRadius) * k;
        final float scale = mMatrix.mapRadius(1f);
        mHandoffCornerRadius = scale > 0 ? screenRadius / scale : 0;
        mHandoffApplied = true;
    }

    /**
     * Applies the target to the previously set parameters
     */
    public void apply(TransformParams params) {
        apply(params, null);
    }

    /**
     * Applies the target to the previously set parameters, optionally with an overridden
     * surface transaction
     */
    public void apply(TransformParams params, @Nullable SurfaceTransaction surfaceTransaction) {
        apply(params, surfaceTransaction, null /* beforeApply */);
    }

    /**
     * Applies the target to the previously set parameters, optionally with an overridden
     * surface transaction. {@code beforeApply} is called with the transaction after the matrix,
     * crop and corner radius are computed, and before the transaction is applied, so that the
     * caller can add to it what has to happen in the same frame. If a transaction is given,
     * nothing is added to it by this method except by {@code beforeApply}.
     *
     * @return false if there was nothing to apply it to, and {@code beforeApply} was not called
     */
    public boolean apply(TransformParams params, @Nullable SurfaceTransaction surfaceTransaction,
            @Nullable Consumer<SurfaceTransaction> beforeApply) {
        if (mDp == null || mThumbnailPosition.isEmpty()) {
            return false;
        }
        if (!mLayoutValid || mOrientationStateId != mOrientationState.getStateId()) {
            mLayoutValid = true;
            mOrientationStateId = mOrientationState.getStateId();

            getFullScreenScale();
            if (TaskAnimationManager.SHELL_TRANSITIONS_ROTATION) {
                // With shell transitions, the display is rotated early so we need to actually use
                // the rotation when the gesture starts
                mThumbnailData.rotation = mOrientationState.getTouchRotation();
            } else {
                mThumbnailData.rotation = mOrientationState.getDisplayRotation();
            }

            // mIsRecentsRtl is the inverse of TaskView RTL.
            boolean isRtlEnabled = !mIsRecentsRtl;
            mPositionHelper.updateThumbnailMatrix(
                    mThumbnailPosition, mThumbnailData, mTaskRect.width(), mTaskRect.height(),
                    mDp.getDeviceProperties().isLargeScreen(),
                    mOrientationState.getRecentsActivityRotation(), isRtlEnabled,
                    mContext.getResources().getDisplayMetrics().densityDpi);
            mPositionHelper.getMatrix().invert(mInversePositionMatrix);
            if (DEBUG) {
                Log.d(TAG, " taskRect: " + mTaskRect);
            }
        }

        float fullScreenProgress = Utilities.boundToRange(this.fullScreenProgress.value, 0, 1);
        mCurrentFullscreenParams.setProgress(fullScreenProgress, recentsViewScale.value,
                carouselScale.value);

        // Apply thumbnail matrix
        float taskWidth = mTaskRect.width();
        float taskHeight = mTaskRect.height();

        mMatrix.set(mPositionHelper.getMatrix());

        // Apply TaskView matrix: taskRect, optional transform, translate
        mMatrix.postTranslate(mTaskRect.left, mTaskRect.top);
        if (mTaskRectTransform != null) {
            mMatrix.postConcat(mTaskRectTransform);

            // Calculate cropping for desktop tasks. The order is important since it uses the
            // current matrix. Therefore we calculate it here, after applying the task rect
            // transform, but before applying scaling/translation that affects the whole
            // recentsview.
            if (mIsDesktopTask) {
                calculateDesktopTaskCropRect();
            }
        }

        mOrientationState.getOrientationHandler().setPrimary(mMatrix, MATRIX_POST_TRANSLATE,
                taskPrimaryTranslation.value);
        mOrientationState.getOrientationHandler().setSecondary(mMatrix, MATRIX_POST_TRANSLATE,
                taskSecondaryTranslation.value);
        mMatrix.postTranslate(taskGridTranslationX.value, taskGridTranslationY.value);

        mMatrix.postScale(carouselScale.value, carouselScale.value,
                mIsRecentsRtl ? mCarouselTaskSize.right : mCarouselTaskSize.left,
                mCarouselTaskSize.top);

        mOrientationState.getOrientationHandler().setPrimary(
                mMatrix, MATRIX_POST_TRANSLATE, recentsViewScroll.value);

        // Apply RecentsView matrix
        mMatrix.postScale(recentsViewScale.value, recentsViewScale.value, mPivot.x, mPivot.y);
        mOrientationState.getOrientationHandler().setSecondary(mMatrix, MATRIX_POST_TRANSLATE,
                recentsViewSecondaryTranslation.value);
        mOrientationState.getOrientationHandler().setPrimary(mMatrix, MATRIX_POST_TRANSLATE,
                recentsViewPrimaryTranslation.value);
        applyWindowToHomeRotation(mMatrix);

        if (!mIsDesktopTask) {
            // Crop rect is the inverse of thumbnail matrix
            mTempRectF.set(0, 0, taskWidth, taskHeight);
            mInversePositionMatrix.mapRect(mTempRectF);
            mTempRectF.roundOut(mTmpCropRect);
        }
        applyHandoffBlend();

        params.setProgress(1f - fullScreenProgress);
        final SurfaceTransaction transaction = surfaceTransaction == null
                ? params.createSurfaceParams(this) : surfaceTransaction;
        if (beforeApply != null) {
            beforeApply.accept(transaction);
        }
        params.applySurfaceParams(transaction);

        if (!DEBUG) {
            return true;
        }
        Log.d(TAG, "progress: " + fullScreenProgress
                + " carouselScale: " + carouselScale.value
                + " recentsViewScale: " + recentsViewScale.value
                + " crop: " + mTmpCropRect
                + " radius: " + getCurrentCornerRadius()
                + " taskW: " + taskWidth + " H: " + taskHeight
                + " taskRect: " + mTaskRect
                + " taskPrimaryT: " + taskPrimaryTranslation.value
                + " taskSecondaryT: " + taskSecondaryTranslation.value
                + " taskGridTranslationX: " + taskGridTranslationX.value
                + " taskGridTranslationY: " + taskGridTranslationY.value
                + " recentsPrimaryT: " + recentsViewPrimaryTranslation.value
                + " recentsSecondaryT: " + recentsViewSecondaryTranslation.value
                + " recentsScroll: " + recentsViewScroll.value
                + " pivot: " + mPivot
        );
        return true;
    }

    @Override
    public void onBuildTargetParams(
            SurfaceProperties builder, RemoteAnimationTarget app, TransformParams params) {
        builder.setMatrix(mMatrix).setWindowCrop(mTmpCropRect);
        if (mHandoffApplied && mHandoffState != null) {
            builder.setAlpha(params.getTargetAlpha()
                    + (mHandoffState.alpha - params.getTargetAlpha()) * mHandoffBlend);
        }

        float windowRadius = getCurrentCornerRadius();
        if (splitTighterInnerCornerRadius() && mSplitBounds != null) {
            float dividerRadius = getCurrentDividerInnerCornerRadius();
            boolean isTopLeft = mSplitPosition == SPLIT_POSITION_TOP_OR_LEFT;
            float[] radii = SplitCornerRadiusUtil.INSTANCE.getSplitCornerRadii(
                    !mSplitBounds.appsStackedVertically, isTopLeft, windowRadius, dividerRadius);

            // Note: Framework expects radii in order [TL, TR, BL, BR],
            // but SplitCornerRadiusUtil returns them clockwise [TL, TR, BR, BL].
            builder.setCornerRadius(radii[0], radii[1], radii[3], radii[2]);
        } else {
            builder.setCornerRadius(windowRadius);
        }

        if (mDrawsBelowRecents == null && mDrawAboveOtherApps == null) {
            // No reordering will be enforced.
            return;
        }

        // In shell transitions, the animation leashes are reparented to an animation container
        // so we can bump layers as needed.
        int baseLayer = app.prefixOrderIndex - mDesktopTaskIndex;
        // 1000/2000 are arbitrary numbers to give room for multiple layers.
        if (mDrawsBelowRecents != null) {
            baseLayer += mDrawsBelowRecents ? Integer.MIN_VALUE + 2000 :  Integer.MAX_VALUE - 2000;
        }
        if (mDrawAboveOtherApps != null && mDrawAboveOtherApps) {
            baseLayer += 1000;
        }
        SurfaceControl overviewOverlay;
        if (mSizeStrategy instanceof RecentsSurfaceInterface windowInterface
                && (overviewOverlay = windowInterface.getOverviewOverlay()) != null
                && app.taskInfo.getActivityType() != ACTIVITY_TYPE_HOME) {
            // the Overview surface will live on the overviewOverlayLayer meaning that we
            // allow taskview simulator be set above/below this layer as needed for animations.
            builder.setRelativeLayer(overviewOverlay, baseLayer);
        } else {
            builder.setLayer(baseLayer);
        }
    }

    /**
     * Returns the corner radius that should be applied to the target so that it matches the
     * TaskView
     */
    public float getCurrentCornerRadius() {
        if (mHandoffApplied) {
            return mHandoffCornerRadius;
        }
        return getCornerRadiusForValue(mCurrentFullscreenParams.getCurrentCornerRadius());
    }

    /**
     * Returns the divider corner radius that should be applied to the target so that it matches
     * the TaskView
     */
    float getCurrentDividerInnerCornerRadius() {
        return getCornerRadiusForValue(
                mCurrentFullscreenParams.getCurrentDividerInnerCornerRadius());
    }

    private float getCornerRadiusForValue(float visibleRadius) {
        mTempPoint[0] = visibleRadius;
        mTempPoint[1] = 0;
        mInversePositionMatrix.mapVectors(mTempPoint);

        // If this task has another transform of it, then its scale also needs to be taken into
        // consideration for the radius.
        if (mTaskRectTransform != null && mTaskRectTransformInverse != null) {
            mTaskRectTransformInverse.mapVectors(mTempPoint);
        }

        // Ideally we should use square-root. This is an optimization as one of the dimension is 0.
        return Math.max(Math.abs(mTempPoint[0]), Math.abs(mTempPoint[1]));
    }

    /**
     * Returns the corner radius that is actually visible on screen, once the transforms are applied
     * to the window.
     */
    public float getScaledCornerRadius() {
        return mMatrix.mapRadius(getCurrentCornerRadius());
    }
}

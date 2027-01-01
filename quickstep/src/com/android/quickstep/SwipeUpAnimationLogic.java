/*
 * Copyright (C) 2020 The Android Open Source Project
 * Copyright (C) 2026-2027 FundamentalOS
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
package com.android.quickstep;

import static com.android.app.animation.Interpolators.ACCELERATE_1_5;
import static com.android.app.animation.Interpolators.LINEAR;
import static com.android.launcher3.PagedView.INVALID_PAGE;
import static com.android.quickstep.util.SurfaceRectAnimation.ACCELERATE_1_5_EXPONENT;

import android.animation.Animator;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.Matrix.ScaleToFit;
import android.graphics.Rect;
import android.graphics.RectF;
import android.gui.WindowAnimation;
import android.view.RemoteAnimationTarget;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

import com.android.launcher3.DeviceProfile;
import com.android.launcher3.Utilities;
import com.android.launcher3.anim.AnimatedFloat;
import com.android.launcher3.anim.AnimationSuccessListener;
import com.android.launcher3.anim.AnimatorPlaybackController;
import com.android.launcher3.anim.PendingAnimation;
import com.android.launcher3.logging.FileLog;
import com.android.launcher3.touch.PagedOrientationHandler;
import com.android.launcher3.views.ClipIconView;
import com.android.quickstep.RemoteTargetGluer.RemoteTargetHandle;
import com.android.quickstep.orientation.RecentsPagedOrientationHandler;
import com.android.quickstep.util.AnimatorControllerWithResistance;
import com.android.quickstep.util.RectFSpringAnim;
import com.android.quickstep.util.RectFSpringAnim.DefaultSpringConfig;
import com.android.quickstep.util.RectFSpringAnim.TaskbarHotseatSpringConfig;
import com.android.quickstep.util.RectFSpringAnim.WidgetSpringConfig;
import com.android.quickstep.util.SurfaceRectAnimation;
import com.android.quickstep.util.SurfaceTransaction;
import com.android.quickstep.util.SurfaceTransaction.SurfaceProperties;
import com.android.quickstep.util.TaskViewSimulator;
import com.android.quickstep.util.TransformParams;
import com.android.quickstep.util.TransformParams.BuilderProxy;
import com.android.quickstep.views.RecentsView;
import com.android.quickstep.views.TaskView;
import com.android.wm.shell.shared.GroupedTaskInfo;

import java.util.Arrays;
import java.util.function.Consumer;

public abstract class SwipeUpAnimationLogic implements
        RecentsAnimationCallbacks.RecentsAnimationListener {

    protected static final Rect TEMP_RECT = new Rect();
    protected final RemoteTargetGluer mTargetGluer;

    protected DeviceProfile mDp;

    protected final Context mContext;
    protected final GestureState mGestureState;

    protected RemoteTargetHandle[] mRemoteTargetHandles;

    // Shift in the range of [0, 1].
    // 0 => preview snapShot is completely visible, and hotseat is completely translated down
    // 1 => preview snapShot is completely aligned with the recents view and hotseat is completely
    // visible.
    protected final AnimatedFloat mCurrentShift = new AnimatedFloat(this::onCurrentShiftUpdated);
    protected float mCurrentDisplacement;

    // The distance needed to drag to reach the task size in recents.
    protected int mTransitionDragLength;
    // How much further we can drag past recents, as a factor of mTransitionDragLength.
    protected float mDragLengthFactor = 1;

    protected boolean mIsSwipeForSplit;

    public SwipeUpAnimationLogic(Context context, GestureState gestureState,
            RotationTouchHelper rotationTouchHelper) {
        mContext = context;
        mGestureState = gestureState;
        updateIsGestureForSplit(TopTaskTracker.INSTANCE.get(context)
                .getRunningSplitTaskIds(mGestureState.getDisplayId()).length);

        GroupedTaskInfo groupedTaskInfo = null;
        if (mGestureState.getRunningTask() != null) {
            groupedTaskInfo =
                    mGestureState.getRunningTask().getPlaceholderGroupedTaskInfo(
                            /* splitTaskIds = */ null);
        }
        mTargetGluer = new RemoteTargetGluer(mContext, mGestureState.getContainerInterface(),
                groupedTaskInfo);
        mRemoteTargetHandles = mTargetGluer.getRemoteTargetHandles();
        runActionOnRemoteHandles(remoteTargetHandle ->
                remoteTargetHandle.getTaskViewSimulator().getOrientationState().update(
                        rotationTouchHelper.getCurrentActiveRotation(),
                        rotationTouchHelper.getDisplayRotation()
                ));
    }

    protected float getCurrentShiftValue() {
        return mCurrentShift.value;
    }

    protected void initTransitionEndpoints(DeviceProfile dp) {
        mDp = dp;
        mTransitionDragLength = mGestureState.getContainerInterface()
                .getSwipeUpDestinationAndLength(dp, mContext, TEMP_RECT,
                        mRemoteTargetHandles[0].getTaskViewSimulator().getOrientationState()
                                .getOrientationHandler());
        mDragLengthFactor = (float) dp.getDeviceProperties().getHeightPx() / mTransitionDragLength;

        for (RemoteTargetHandle remoteHandle : mRemoteTargetHandles) {
            PendingAnimation pendingAnimation = new PendingAnimation(mTransitionDragLength * 2);
            TaskViewSimulator taskViewSimulator = remoteHandle.getTaskViewSimulator();
            taskViewSimulator.setDp(dp);
            taskViewSimulator.addAppToCarouselAnim(pendingAnimation, LINEAR,
                    mGestureState.isHandlingAtomicEvent());
            AnimatorPlaybackController playbackController =
                    pendingAnimation.createPlaybackController();

            remoteHandle.setPlaybackController(AnimatorControllerWithResistance.createForRecents(
                    playbackController, mContext, taskViewSimulator.getOrientationState(),
                    mDp, taskViewSimulator.recentsViewScale, AnimatedFloat.VALUE,
                    taskViewSimulator.recentsViewSecondaryTranslation, AnimatedFloat.VALUE,
                    /* runningOverHome= */ false, mGestureState.isThreeFingerTrackpadGesture()));
        }
    }

    protected float getShiftFromDisplacement(float displacement) {
        if (displacement > mTransitionDragLength * mDragLengthFactor && mTransitionDragLength > 0) {
            return mDragLengthFactor;
        } else {
            float translation = Math.max(displacement, 0);
            return mTransitionDragLength == 0 ? 0 : translation / mTransitionDragLength;
        }
    }

    @UiThread
    public void updateDisplacement(float displacement) {
        // We are moving in the negative x/y direction
        displacement = overrideDisplacementForTransientTaskbar(-displacement);
        mCurrentDisplacement = displacement;

        mCurrentShift.updateValue(getShiftFromDisplacement(displacement));
    }

    /**
     * When Transient Taskbar is enabled, subclasses can override the displacement to keep the app
     * window at the bottom of the screen while taskbar is being swiped in.
     * @param displacement The distance the user has swiped up from the bottom of the screen. This
     *                     value will be positive unless the user swipe downwards.
     * @return the overridden displacement.
     */
    protected float overrideDisplacementForTransientTaskbar(float displacement) {
        return displacement;
    }

    /**
     * Called when the value of {@link #mCurrentShift} changes
     */
    @UiThread
    public abstract void onCurrentShiftUpdated();

    protected RecentsPagedOrientationHandler getOrientationHandler() {
        // OrientationHandler should be independent of remote target, can directly take one
        return mRemoteTargetHandles[0].getTaskViewSimulator()
                .getOrientationState().getOrientationHandler();
    }

    protected abstract class HomeAnimationFactory {
        // The progress at which a closing window starts fading out.
        private static final float ALPHA_START_PROGRESS = 0f;
        // The progress at which a closing window becomes fully transparent.
        private static final float ALPHA_END_PROGRESS = 0.85f;

        protected float mSwipeVelocity;
        protected float mAlphaEndProgress = ALPHA_END_PROGRESS;

        /**
         * Returns true if we know the home animation involves an item in the hotseat.
         */
        public boolean isInHotseat() {
            return false;
        }

        /**
         * Returns true if the home animation involves a widget.
         */
        public boolean isWidget() {
            return false;
        }

        public @NonNull RectF getWindowTargetRect() {
            PagedOrientationHandler orientationHandler = getOrientationHandler();
            DeviceProfile dp = mDp;
            final int halfIconSize = dp.getWorkspaceProfile().getIconSizePx() / 2;
            float primaryDimension = orientationHandler.getPrimaryValue(
                    dp.getDeviceProperties().getAvailableWidthPx(),
                    dp.getDeviceProperties().getAvailableHeightPx()
            );
            float secondaryDimension = orientationHandler.getSecondaryValue(
                    dp.getDeviceProperties().getAvailableWidthPx(),
                    dp.getDeviceProperties().getAvailableHeightPx()
            );
            final float targetX =  primaryDimension / 2f;
            final float targetY = secondaryDimension - dp.getHotseatProfile().getBarSizePx();
            // Fallback to animate to center of screen.
            return new RectF(targetX - halfIconSize, targetY - halfIconSize,
                    targetX + halfIconSize, targetY + halfIconSize);
        }

        /** Returns the corner radius of the window at the end of the animation. */
        public float getEndRadius(RectF cropRectF) {
            return cropRectF.width() / 2f;
        }

        public abstract @NonNull AnimatorPlaybackController createActivityAnimationToHome();

        public void setSwipeVelocity(float velocity) {
            mSwipeVelocity = velocity;
        }

        public void playAtomicAnimation(float velocity) {
            // No-op
        }

        public void setAnimation(RectFSpringAnim anim) { }

        /**
         * Marks, with {@link RectFSpringAnim#keepOnDetach}, what of this factory goes on with
         * the animation when the window is let go, see {@link RectFSpringAnim#detach}.
         *
         * @return whether the animation can go on by {@link #update}, and only by it, after that.
         *         Then {@link #onDetached} is called when it does.
         */
        protected boolean keepOnDetach(RectFSpringAnim anim) {
            return false;
        }

        /** Called when the animation goes on without the window, see {@link #keepOnDetach}. */
        protected void onDetached(RectFSpringAnim anim) { }

        public void update(RectF currentRect, float progress, float radius, int overlayAlpha) { }

        public void onCancel() { }

        /**
         * @param progress The progress of the animation to the home screen.
         * @return The current alpha to set on the animating app window.
         */
        protected float getWindowAlpha(float progress) {
            // Alpha interpolates between [1, 0] between progress values [start, end]
            final float start = ALPHA_START_PROGRESS;
            final float end = mAlphaEndProgress;

            if (progress <= start) {
                return 1f;
            }
            if (progress >= end) {
                return 0f;
            }
            return Utilities.mapToRange(progress, start, end, 1, 0, ACCELERATE_1_5);
        }

        /**
         * @param progress The progress of the animation to the home screen.
         * @return The current corner radius to set on the animating app window. A negative value
         *   is invalid and should not be used.
         */
        protected float getWindowCornerRadius(float progress) {
            return -1f;
        }

        /**
         * Returns whether the window only moves to its target, fades out up to
         * {@link #mAlphaEndProgress} and gets round corners, so that SurfaceFlinger can do it.
         */
        protected boolean canAnimateInSurfaceFlinger() {
            return false;
        }

        /** Adds what moves together with the window. */
        protected void addSurfaceFollowers(SurfaceRectAnimation animation,
                WindowAnimation.Follower window) { }

        /**
         * Sets a {@link com.android.launcher3.views.ClipIconView.TaskViewArtist} that should be
         * used draw a {@link TaskView} during this home animation.
         */
        public void setTaskViewArtist(ClipIconView.TaskViewArtist taskViewArtist) { }

        public boolean isAnimationReady() {
            return true;
        }

        public boolean isAnimatingIntoIcon() {
            return false;
        }

        @Nullable
        public TaskView getTargetTaskView() {
            return null;
        }

        public boolean isRtl() {
            return Utilities.isRtl(mContext.getResources());
        }

        public boolean isPortrait() {
            return !mDp.getDeviceProperties().isLandscape() && !mDp.isSeascape();
        }
    }

    /**
     * Update with start progress for window animation to home.
     * @param outMatrix {@link Matrix} to map a rect in Launcher space to window space.
     * @param startProgress The progress of {@link #mCurrentShift} to start thw window from.
     * @return {@link RectF} represents the bounds as starting point in window space.
     */
    protected RectF[] updateProgressForStartRect(Matrix[] outMatrix, float startProgress) {
        mCurrentShift.updateValue(startProgress);
        RectF[] startRects = new RectF[mRemoteTargetHandles.length];
        for (int i = 0, mRemoteTargetHandlesLength = mRemoteTargetHandles.length;
                i < mRemoteTargetHandlesLength; i++) {
            RemoteTargetHandle remoteHandle = mRemoteTargetHandles[i];
            TaskViewSimulator tvs = remoteHandle.getTaskViewSimulator();
            tvs.apply(remoteHandle.getTransformParams().setProgress(startProgress));

            startRects[i] = new RectF(tvs.getCurrentCropRect());
            outMatrix[i] = new Matrix();
            tvs.applyWindowToHomeRotation(outMatrix[i]);
            tvs.getCurrentMatrix().mapRect(startRects[i]);
        }
        return startRects;
    }

    /** Helper to avoid writing some for-loops to iterate over {@link #mRemoteTargetHandles} */
    protected void runActionOnRemoteHandles(Consumer<RemoteTargetHandle> consumer) {
        for (RemoteTargetHandle handle : mRemoteTargetHandles) {
            consumer.accept(handle);
        }
    }

    /** @return only the TaskViewSimulators from {@link #mRemoteTargetHandles} */
    protected TaskViewSimulator[] getRemoteTaskViewSimulators() {
        return Arrays.stream(mRemoteTargetHandles)
                .map(remoteTargetHandle -> remoteTargetHandle.getTaskViewSimulator())
                .toArray(TaskViewSimulator[]::new);
    }

    /**
     * Creates an animation that transforms the current app window into the home app.
     * @param startProgress The progress of {@link #mCurrentShift} to start the window from.
     * @param homeAnimationFactory The home animation factory.
     */
    protected RectFSpringAnim[] createWindowAnimationToHome(float startProgress,
            HomeAnimationFactory homeAnimationFactory) {
        // TODO(b/195473584) compute separate end targets for different staged split
        final RectF targetRect = homeAnimationFactory.getWindowTargetRect();
        RectFSpringAnim[] out = new RectFSpringAnim[mRemoteTargetHandles.length];
        Matrix[] homeToWindowPositionMap = new Matrix[mRemoteTargetHandles.length];
        RectF[] startRects = updateProgressForStartRect(homeToWindowPositionMap, startProgress);
        for (int i = 0, mRemoteTargetHandlesLength = mRemoteTargetHandles.length;
                i < mRemoteTargetHandlesLength; i++) {
            RemoteTargetHandle remoteHandle = mRemoteTargetHandles[i];
            out[i] = getWindowAnimationToHomeInternal(
                    homeAnimationFactory,
                    targetRect,
                    remoteHandle.getTransformParams(),
                    remoteHandle.getTaskViewSimulator(),
                    startRects[i],
                    homeToWindowPositionMap[i]);
            // The animation to home has read where the window is and moves it from here on. What
            // a hand off asked for has been used up.
            remoteHandle.getTaskViewSimulator().clearHandoff();
        }
        return out;
    }

    protected void updateIsGestureForSplit(int targetCount) {
        mIsSwipeForSplit = targetCount > 1;
    }

    private RectFSpringAnim getWindowAnimationToHomeInternal(
            HomeAnimationFactory homeAnimationFactory,
            RectF targetRect,
            TransformParams transformParams,
            TaskViewSimulator taskViewSimulator,
            RectF startRect,
            Matrix homeToWindowPositionMap) {
        RectF cropRectF = new RectF(taskViewSimulator.getCurrentCropRect());
        // Move the startRect to Launcher space as floatingIconView runs in Launcher
        Matrix windowToHomePositionMap = new Matrix();

        TaskView targetTaskView = homeAnimationFactory.getTargetTaskView();
        if (targetTaskView == null) {
            // If the start rect ends up overshooting too much to the left/right offscreen, bring it
            // back to fullscreen. This can happen when the recentsScroll value isn't aligned with
            // the pageScroll value for a given taskView, see b/228829958#comment12
            mRemoteTargetHandles[0].getTaskViewSimulator()
                    .getOrientationState()
                    .getOrientationHandler()
                    .fixBoundsForHomeAnimStartRect(startRect, mDp);

        }
        homeToWindowPositionMap.invert(windowToHomePositionMap);
        windowToHomePositionMap.mapRect(startRect);
        RectF invariantStartRect = new RectF(startRect);

        if (targetTaskView != null) {
            Rect thumbnailBounds = new Rect();
            targetTaskView.getThumbnailBounds(thumbnailBounds, /* relativeToDragLayer= */ true);

            invariantStartRect = new RectF(thumbnailBounds);
            invariantStartRect.offsetTo(startRect.left, thumbnailBounds.top);
            startRect = new RectF(thumbnailBounds);
        }

        boolean useTaskbarHotseatParams =
                mDp.getDeviceProperties().getTaskbarConfiguration().isTaskbarPresent()
                && homeAnimationFactory.isInHotseat();
        RectFSpringAnim anim = new RectFSpringAnim(useTaskbarHotseatParams
                ? new TaskbarHotseatSpringConfig(mContext, mDp, startRect, targetRect)
                : (homeAnimationFactory.isWidget()
                        ? new WidgetSpringConfig(mContext, mDp, startRect, targetRect)
                        : new DefaultSpringConfig(mContext, mDp, startRect, targetRect)));

        homeAnimationFactory.setAnimation(anim);

        SpringAnimationRunner runner = new SpringAnimationRunner(
                anim,
                homeAnimationFactory,
                cropRectF,
                homeToWindowPositionMap,
                transformParams,
                taskViewSimulator,
                invariantStartRect);
        anim.addAnimatorListener(runner);
        anim.addOnUpdateListener(runner);
        return anim;
    }

    protected class SpringAnimationRunner extends AnimationSuccessListener
            implements RectFSpringAnim.OnUpdateListener, BuilderProxy {

        private static final String TAG = "SpringAnimationRunner";

        final Rect mCropRect = new Rect();
        final Matrix mMatrix = new Matrix();

        final RectF mWindowCurrentRect = new RectF();
        final Matrix mHomeToWindowPositionMap;
        private final TransformParams mLocalTransformParams;
        final HomeAnimationFactory mAnimationFactory;

        final AnimatorPlaybackController mHomeAnim;
        final RectF mCropRectF;

        final float mStartRadius;
        final float mEndRadius;

        final RectF mRunningTaskViewStartRectF;
        @Nullable
        final TaskView mTargetTaskView;
        final float mRunningTaskViewScrollOffset;
        final float mTaskViewWidth;
        final float mTaskViewHeight;
        final boolean mIsPortrait;
        final Rect mThumbnailStartBounds = new Rect();

        float mTaskViewPivotFractionX;
        float mTaskViewPivotFractionY;
        float mInitialScroll;

        @Nullable
        private final SurfaceRectAnimation mSurfaceAnimation;
        @Nullable
        private final WindowAnimation.Follower mWindowFollower;

        // Set if the animation can go on without the window, see RectFSpringAnim#detach.
        @Nullable
        private RectFSpringAnim mAnim;
        // True while the window is given its last frame, when only it is updated.
        private boolean mDetaching;
        // True if the window is let go. From then on, only the factory is updated.
        private boolean mWindowDetached;

        SpringAnimationRunner(
                RectFSpringAnim anim,
                HomeAnimationFactory factory,
                RectF cropRectF,
                Matrix homeToWindowPositionMap,
                TransformParams transformParams,
                TaskViewSimulator taskViewSimulator,
                RectF invariantStartRect) {
            mAnimationFactory = factory;
            mHomeAnim = factory.createActivityAnimationToHome();
            mCropRectF = cropRectF;
            mHomeToWindowPositionMap = homeToWindowPositionMap;
            mLocalTransformParams = transformParams;

            cropRectF.roundOut(mCropRect);

            // End on a "round-enough" radius so that the shape reveal doesn't have to do too much
            // rounding at the end of the animation.
            mStartRadius = taskViewSimulator.getCurrentCornerRadius();
            mEndRadius = factory.getEndRadius(cropRectF);

            mRunningTaskViewStartRectF = invariantStartRect;
            mTargetTaskView = factory.getTargetTaskView();
            mTaskViewWidth = mTargetTaskView == null ? 0 : mTargetTaskView.getWidth();
            mTaskViewHeight = mTargetTaskView == null ? 0 : mTargetTaskView.getHeight();
            mIsPortrait = factory.isPortrait();
            // Use the running task's start position to determine how much it needs to be offset
            // to end up offscreen.
            mRunningTaskViewScrollOffset = factory.isRtl()
                    ? (Math.min(0, -invariantStartRect.right))
                    : (Math.max(0, mDp.getDeviceProperties().getWidthPx() - invariantStartRect.left));

            if (factory.canAnimateInSurfaceFlinger() && mIsPortrait
                    && homeToWindowPositionMap.isIdentity()
                    && SurfaceRectAnimation.isEnabled(mContext)) {
                mSurfaceAnimation = new SurfaceRectAnimation(anim);
                mWindowFollower = createWindowFollower();
                factory.addSurfaceFollowers(mSurfaceAnimation, mWindowFollower);
            } else {
                mSurfaceAnimation = null;
                mWindowFollower = null;
            }

            // The window is not seen anymore once it is transparent. From there, what follows
            // the rect without it can be left to go on alone. If SurfaceFlinger moves the layers,
            // it stops then, and the launcher draws and moves what is left, see onDetach().
            if (mTargetTaskView == null && factory.keepOnDetach(anim)) {
                mAnim = anim;
                anim.keepOnDetach(this);
                anim.setDetachableFrom(factory.mAlphaEndProgress);
            }
        }

        /** Describes what {@link #onUpdate} does with the window. */
        private WindowAnimation.Follower createWindowFollower() {
            final WindowAnimation.Follower follower = new WindowAnimation.Follower();
            follower.content = RectFSpringAnim.toBounds(mCropRectF);
            follower.fit = WindowAnimation.Fit.FILL;
            follower.endAlpha = 0f;
            follower.alphaStart = HomeAnimationFactory.ALPHA_START_PROGRESS;
            follower.alphaEnd = mAnimationFactory.mAlphaEndProgress;
            follower.alphaExponent = ACCELERATE_1_5_EXPONENT;
            follower.startRadius = mStartRadius;
            follower.endRadius = mEndRadius;
            follower.scaleRadius = true;
            return follower;
        }

        @Override
        public void onUpdate(RectF currentRect, float progress) {
            float cornerRadius = Utilities.mapRange(progress, mStartRadius, mEndRadius);
            if (mWindowDetached) {
                mAnimationFactory.update(currentRect, progress, mMatrix.mapRadius(cornerRadius), 0);
                return;
            }
            float alpha = mAnimationFactory.getWindowAlpha(progress);

            mHomeAnim.setPlayFraction(progress);
            if (mTargetTaskView == null) {
                mHomeToWindowPositionMap.mapRect(mWindowCurrentRect, currentRect);

                if (mAnimationFactory.isWidget()) {
                    RectF cropRectF = new RectF();
                    float scale;
                    if (mCropRectF.height() > mCropRectF.width()) {
                        scale = Math.min(mWindowCurrentRect.width() / mCropRectF.width(), 1f);
                        float unscaledHeight = mWindowCurrentRect.height() / scale;
                        float croppedHeight = mCropRectF.height() - unscaledHeight;
                        float translate = croppedHeight / 2;
                        cropRectF.set(
                                0f, translate, mCropRectF.width(), mCropRectF.height() - translate);
                        mMatrix.setScale(scale, scale);
                        mMatrix.postTranslate(mWindowCurrentRect.left,
                                mWindowCurrentRect.top - croppedHeight * scale / 2);
                    } else {
                        scale = Math.min(mWindowCurrentRect.height() / mCropRectF.height(), 1f);
                        float unscaledWidth = mWindowCurrentRect.width() / scale;
                        float croppedWidth = mCropRectF.width() - unscaledWidth;
                        float translate = croppedWidth / 2;
                        cropRectF.set(
                                translate, 0f, mCropRectF.width() - translate, mCropRectF.height());
                        mMatrix.setScale(scale, scale);
                        mMatrix.postTranslate(mWindowCurrentRect.left - croppedWidth * scale / 2,
                                mWindowCurrentRect.top);
                    }
                    cropRectF.round(mCropRect);

                    float windowRadius = mAnimationFactory.getWindowCornerRadius(progress);
                    if (mAnimationFactory.isWidget() && windowRadius >= 0f) {
                        // The corner radius in the window is scaled by the matrix. So the radius
                        // provided by the animation factory needs to be transformed by the inverse
                        // of the window transform.
                        Matrix inverse = new Matrix();
                        mMatrix.invert(inverse);
                        cornerRadius = inverse.mapRadius(windowRadius);
                    }
                } else {
                    mMatrix.setRectToRect(mCropRectF, mWindowCurrentRect, ScaleToFit.FILL);
                }

                mLocalTransformParams
                        .setTargetAlpha(alpha)
                        .setCornerRadius(cornerRadius);
            } else {
                mHomeToWindowPositionMap.mapRect(mWindowCurrentRect, mRunningTaskViewStartRectF);
                mWindowCurrentRect.offset(mRunningTaskViewScrollOffset * progress, 0f);
                mMatrix.setRectToRect(mCropRectF, mWindowCurrentRect, ScaleToFit.FILL);
                mLocalTransformParams.setCornerRadius(mStartRadius);
            }

            final SurfaceTransaction transaction = mLocalTransformParams.createSurfaceParams(this);
            if (mSurfaceAnimation != null) {
                if (mDetaching) {
                    // SurfaceFlinger lets go of the layers in the frame that gives the window its
                    // last place. The layers that moved with the window are removed in it, and
                    // the views that they stood for draw again, and go on with the animation.
                    mSurfaceAnimation.end(transaction.getTransaction());
                } else {
                    mSurfaceAnimation.update(transaction.getTransaction());
                }
            }
            mLocalTransformParams.applySurfaceParams(transaction);

            if (!mDetaching) {
                mAnimationFactory.update(
                        currentRect,
                        progress,
                        mMatrix.mapRadius(cornerRadius),
                        mTargetTaskView == null ? 0 : (int) (alpha * 255));
            }

            if (mTargetTaskView == null) {
                return;
            }
            if (mAnimationFactory.isAnimatingIntoIcon() && mAnimationFactory.isAnimationReady()) {
                mTargetTaskView.setAnimateToIconAlpha(0f);
                return;
            }
            mTargetTaskView.setAnimateToIconAlpha(
                    mAnimationFactory.isAnimatingIntoIcon() ? 1f : alpha);
            float startWidth = mThumbnailStartBounds.width();
            float startHeight =  mThumbnailStartBounds.height();
            float currentWidth = currentRect.width();
            float currentHeight = currentRect.height();
            float scale;

            boolean isStartWidthValid = Float.compare(startWidth, 0f) > 0;
            boolean isStartHeightValid = Float.compare(startHeight, 0f) > 0;
            if (isStartWidthValid && isStartHeightValid) {
                scale = Math.min(currentWidth, currentHeight) / Math.min(startWidth, startHeight);
            } else {
                FileLog.e(TAG, "TaskView starting bounds are invalid: " + mThumbnailStartBounds);
                if (isStartWidthValid) {
                    scale = currentWidth / startWidth;
                } else if (isStartHeightValid) {
                    scale = currentHeight / startHeight;
                } else {
                    scale = 1f;
                }
            }

            if (Float.isNaN(scale)) {
                FileLog.e(TAG, "Scale is NaN: starting dimensions=[" + startWidth + ", "
                        + startHeight + "], current dimensions=[" + currentWidth + ", "
                        + currentHeight + "]");
            }
            RecentsView recentsView = mTargetTaskView.getRecentsView();
            float scrollDelta = recentsView == null
                    ? 0 : (mInitialScroll - recentsView.getScroller().getCurrX());
            float translationX =
                    getScaledPivotPoint(
                            currentRect.left,
                            currentRect.width(),
                            mTaskViewPivotFractionX)
                    - getScaledPivotPoint(
                            mThumbnailStartBounds.left,
                            mThumbnailStartBounds.width(),
                            mTaskViewPivotFractionX);
            float translationY =
                    getScaledPivotPoint(
                            currentRect.top,
                            currentRect.height(),
                            mTaskViewPivotFractionY)
                    - getScaledPivotPoint(
                            mThumbnailStartBounds.top,
                            mThumbnailStartBounds.height(),
                            mTaskViewPivotFractionY);

            mTargetTaskView.setAnimateToIconScale(scale);
            mTargetTaskView.setAnimateToIconTranslationX(translationX - scrollDelta);
            mTargetTaskView.setAnimateToIconTranslationY(translationY);
        }

        private static float getScaledPivotPoint(float start, float length, float pivotFraction) {
            return start + (length * pivotFraction);
        }

        @Override
        public void onBuildTargetParams(SurfaceProperties builder, RemoteAnimationTarget app,
                TransformParams params) {
            builder.setMatrix(mMatrix)
                    .setWindowCrop(mCropRect)
                    .setCornerRadius(params.getCornerRadius());
            if (mSurfaceAnimation != null) {
                mSurfaceAnimation.addFollower(app.leash, mWindowFollower);
            }
        }

        @Override
        public void onDetach(RectF targetRect) {
            // The window gets the last frame, as at the end of the animation. It is transparent,
            // and is not touched again, the surfaces of the gesture can be released.
            mDetaching = true;
            onUpdate(targetRect, 1f);
            mDetaching = false;
            mWindowDetached = true;
            mHomeAnim.getAnimationPlayer().end();
            mAnimationFactory.onDetached(mAnim);
        }

        @Override
        public void onAnimationEnd(Animator animation) {
            if (mWindowDetached) {
                return;
            }
            if (mSurfaceAnimation != null) {
                // SurfaceFlinger ignored the last place of the window if it was still moving it.
                final SurfaceTransaction transaction = mSurfaceAnimation.isStarted()
                        ? mLocalTransformParams.createSurfaceParams(this)
                        : new SurfaceTransaction();
                mSurfaceAnimation.end(transaction.getTransaction());
                mLocalTransformParams.applySurfaceParams(transaction);
            }
            super.onAnimationEnd(animation);
        }

        @Override
        public void onCancel() {
            cleanUp();
            mAnimationFactory.onCancel();
        }

        @Override
        public void onAnimationStart(Animator animation) {
            setUp();
            mHomeAnim.dispatchOnStart();
            if (mTargetTaskView == null) {
                return;
            }
            Rect thumbnailBounds = new Rect();
            // Use bounds relative to mTargetTaskView since it will be scaled afterwards
            mTargetTaskView.getThumbnailBounds(thumbnailBounds);
            mAnimationFactory.setTaskViewArtist(new ClipIconView.TaskViewArtist(
                    mTargetTaskView::draw,
                    0f,
                    -thumbnailBounds.top,
                    Math.min(mTaskViewHeight, mTaskViewWidth),
                    mIsPortrait));
        }

        private void setUp() {
            if (mTargetTaskView == null) {
                return;
            }
            RecentsView recentsView = mTargetTaskView.getRecentsView();
            if (recentsView != null) {
                recentsView.setOffsetMidpointIndexOverride(
                        recentsView.indexOfChild(mTargetTaskView));
            }
            mTargetTaskView.getThumbnailBounds(
                    mThumbnailStartBounds, /* relativeToDragLayer= */ true);
            if (mAnimationFactory.isAnimatingIntoIcon()) {
                return;
            }
            mTaskViewPivotFractionX = mTargetTaskView.getPivotX() / mTaskViewWidth;
            mTaskViewPivotFractionY = mTargetTaskView.getPivotY() / mTaskViewHeight;
            mInitialScroll = recentsView == null ? 0f : recentsView.getScroller().getCurrX();
        }

        private void cleanUp() {
            if (mTargetTaskView == null) {
                return;
            }
            RecentsView recentsView = mTargetTaskView.getRecentsView();
            if (recentsView != null) {
                recentsView.setOffsetMidpointIndexOverride(INVALID_PAGE);
            }
            mTargetTaskView.setAnimateToIconAlpha(1f);
            mTargetTaskView.setAnimateToIconScale(1f);
            mTargetTaskView.setAnimateToIconTranslationX(0f);
            mTargetTaskView.setAnimateToIconTranslationY(0f);
            mAnimationFactory.setTaskViewArtist(null);
        }

        @Override
        public void onAnimationSuccess(Animator animator) {
            cleanUp();
            mHomeAnim.getAnimationPlayer().end();
        }
    }

    public interface RunningWindowAnim {
        void end();

        void cancel();

        /**
         * Ends what this animation does with the window and the gesture, and lets it go on for
         * what does not depend on them, see {@link RectFSpringAnim#detach}.
         *
         * @return false, and nothing is done, if that can not be done. The animation is still
         *         running then.
         */
        default boolean detach() {
            return false;
        }

        static RunningWindowAnim wrap(Animator animator) {
            return new RunningWindowAnim() {
                @Override
                public void end() {
                    animator.end();
                }

                @Override
                public void cancel() {
                    animator.cancel();
                }
            };
        }

        static RunningWindowAnim wrap(RectFSpringAnim rectFSpringAnim) {
            return new RunningWindowAnim() {
                @Override
                public void end() {
                    rectFSpringAnim.end();
                }

                @Override
                public void cancel() {
                    rectFSpringAnim.cancel();
                }

                @Override
                public boolean detach() {
                    return rectFSpringAnim.detach();
                }
            };
        }
    }
}

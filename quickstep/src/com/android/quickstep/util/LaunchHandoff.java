/*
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
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.WindowManager.TRANSIT_FIRST_CUSTOM;
import static android.window.TransitionInfo.FLAG_IS_WALLPAPER;
import static android.window.TransitionInfo.FLAG_TRANSLUCENT;

import static com.android.launcher3.util.Executors.MAIN_EXECUTOR;
import static com.android.wm.shell.shared.TransitionUtil.isClosingType;
import static com.android.wm.shell.shared.TransitionUtil.isOpeningType;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ValueAnimator;
import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceControl;
import android.window.IRemoteTransitionFinishedCallback;
import android.window.TransitionInfo;
import android.window.WindowContainerTransaction;

import androidx.annotation.AnyThread;
import androidx.annotation.BinderThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.launcher3.R;
import com.android.launcher3.statemanager.StateManager;
import com.android.wm.shell.shared.TransitionUtil;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Passes a window from the animation that opens an app to the gesture that interrupts it.
 *
 * Without this, a gesture that starts while the app is still opening makes the system finish the
 * opening animation, and the window jumps to full size before the gesture moves it from there.
 * Here the window is left where the opening animation had it, and the gesture takes it from that
 * place, see {@link TaskViewSimulator#setHandoffState}.
 *
 * The steps:
 * <ol>
 *   <li>{@link #beginLaunch}, from the remote transition of the launch, makes a {@link Session}
 *       for a launch that can be handed off, and keeps copies of the layers that are needed.
 *   <li>The animation of the icon tells the session where the window is in every frame.
 *   <li>The launcher asks the system for the recents transition of a gesture, which is merged into
 *       the launch ({@link #claim}). The remote transition of the launch calls
 *       {@link #freezeForMerge} before it lets the merge finish the launch. On the main thread,
 *       the animation is stopped, and the last place of the window is kept. If the icon still
 *       fades to the window, the animation plays on until the window is opaque, and is stopped
 *       then.
 *   <li>The finish of the launch puts the window in that place, on its own layer, see
 *       {@link Session#wrapFinish}. The session becomes a {@link HandedOff}.
 *   <li>The gesture takes it with {@link #takeFor}, and draws the first frame with it. If there is
 *       no gesture to take it, the window is put back to full size, see {@link #abandonFor}.
 * </ol>
 *
 * Until the gesture reaches the background state, what is behind the window is kept as it was: a
 * {@link LaunchBackdrop} takes the place of the blurred scrim of the animation, the home screen
 * keeps its scale, and the original icon stays hidden. {@link Visuals} holds it, one for each
 * hand off, and every way out of a hand off ends in releasing it.
 */
public final class LaunchHandoff {

    private static final String TAG = "LaunchHandoff";

    /**
     * The type of the recents transition. This is TRANSIT_START_RECENTS_TRANSITION of the Shell,
     * which the launcher can not use.
     */
    private static final int TRANSIT_START_RECENTS_TRANSITION = TRANSIT_FIRST_CUSTOM + 21;

    /**
     * How long the system waits for the main thread to stop the animation. This includes the time
     * in which the animation plays on because the window is not opaque yet, which is less than
     * 100 ms.
     */
    private static final long FREEZE_WAIT_MS = 150;
    /** How long after the tap on an icon the animation of its launch is expected to start. */
    private static final long EXPECTED_LAUNCH_MS = 500;
    /** How long a window that was handed off waits for a gesture to take it. */
    private static final long HANDED_OFF_TIMEOUT_MS = 500;

    private static final int UNDECIDED = 0;
    private static final int FROZEN = 1;
    private static final int REJECTED = 2;
    // The main thread has the request, and has not stopped the animation yet
    private static final int WAITING = 3;

    private static final LaunchHandoff INSTANCE = new LaunchHandoff();

    /** The launch that is playing, if it can be handed off. */
    @GuardedBy("this")
    @Nullable
    private Session mSession;
    /** The window that was handed off and waits for a gesture. */
    @GuardedBy("this")
    @Nullable
    private HandedOff mHandedOff;
    /** The gesture that asked for the recents transition while a launch could be handed off. */
    @GuardedBy("this")
    @Nullable
    private Object mClaimant;

    /**
     * When the launch of an app from its icon was asked for, as uptime, and 0 once its animation
     * has started or is known not to come.
     */
    private volatile long mIconLaunchExpectedAt;

    // Main thread only
    private boolean mThresholdReached;
    @Nullable
    private Visuals mHandingOffVisuals;
    // A gesture took the window of a launch and goes home without the background state, and the
    // animation that reveals the home screen is to blend the depth, see onHomeRevealStart().
    private boolean mBlendDepthForHome;
    private final ArrayList<Visuals> mActiveVisuals = new ArrayList<>();

    private LaunchHandoff() { }

    public static LaunchHandoff get() {
        return INSTANCE;
    }

    /**
     * Whether the launcher is set up to hand off, see config_continueLaunchIntoGesture.
     */
    public static boolean isEnabled(@NonNull Context context) {
        // The speed of the animations that can be set in the developer options is not known to
        // the layers that are put in place by the finish of the launch, nor to the gesture.
        return ValueAnimator.getDurationScale() == 1f && context.getResources().getBoolean(
                R.bool.config_continueLaunchIntoGesture);
    }

    // ---------------------------------------------------------------------------------------------
    // The launch
    // ---------------------------------------------------------------------------------------------

    /**
     * Called when the transition of an app launch starts. Returns the session if the window of this
     * launch can be handed off: one full screen app opens, the launcher closes, and nothing else
     * happens. Else returns null and the launch goes on as always.
     */
    @BinderThread
    @Nullable
    Session beginLaunch(@NonNull Context context, @NonNull TransitionInfo info) {
        if (!isEnabled(context) || info.getType() >= TRANSIT_FIRST_CUSTOM
                || info.getRootCount() != 1
                || info.getRoot(0).getOffset().x != 0 || info.getRoot(0).getOffset().y != 0) {
            return null;
        }
        final TransitionUtil.LeafTaskFilter leafFilter = new TransitionUtil.LeafTaskFilter(info);
        TransitionInfo.Change app = null;
        TransitionInfo.Change home = null;
        TransitionInfo.Change wallpaper = null;
        for (int i = 0; i < info.getChanges().size(); i++) {
            final TransitionInfo.Change change = info.getChanges().get(i);
            if (change.getEndRotation() != change.getStartRotation()) {
                return null;
            }
            if ((change.getFlags() & FLAG_IS_WALLPAPER) != 0) {
                wallpaper = change;
                continue;
            }
            final ActivityManager.RunningTaskInfo task = change.getTaskInfo();
            if (task == null || !leafFilter.test(change)) {
                continue;
            }
            if (task.getActivityType() == ACTIVITY_TYPE_HOME) {
                if (home != null || !isClosingType(change.getMode())) {
                    return null;
                }
                home = change;
            } else if (isOpeningType(change.getMode()) && app == null) {
                app = change;
            } else {
                // A second app, or an app that is closing or changes
                return null;
            }
        }
        if (app == null || home == null) {
            return null;
        }
        final ActivityManager.RunningTaskInfo task = app.getTaskInfo();
        final Rect bounds = app.getEndAbsBounds();
        if (task.getWindowingMode() != WINDOWING_MODE_FULLSCREEN || task.isFreeform()
                || task.displayId != DEFAULT_DISPLAY
                || (app.getFlags() & FLAG_TRANSLUCENT) != 0
                || bounds.left != 0 || bounds.top != 0 || !app.getLeash().isValid()
                || !home.getLeash().isValid()) {
            return null;
        }
        final Session session = new Session(task.taskId,
                new SurfaceControl(app.getLeash(), "LaunchHandoff.task"),
                new SurfaceControl(home.getLeash(), "LaunchHandoff.home"),
                wallpaper != null && wallpaper.getLeash().isValid()
                        ? new SurfaceControl(wallpaper.getLeash(), "LaunchHandoff.wallpaper")
                        : null);
        final Session previous;
        synchronized (this) {
            previous = mSession;
            mSession = session;
        }
        if (previous != null) {
            // It may never have got to its finish, then nobody else lets go of its layers.
            previous.stopTracking();
            previous.release();
        }
        return session;
    }

    /**
     * Returns the session of the launch of {@code taskId} that is playing, or null.
     * To be called on the main thread, by the animation that moves the window.
     */
    @MainThread
    @Nullable
    public Session getSessionForTask(int taskId) {
        synchronized (this) {
            return mSession != null && mSession.mTaskId == taskId ? mSession : null;
        }
    }

    /** Whether a launch is playing that would be handed off to a gesture. */
    @MainThread
    public boolean isLaunchInFlight() {
        final Session session;
        synchronized (this) {
            session = mSession;
        }
        return session != null && session.isInFlight();
    }

    /**
     * Called when the launcher starts an app from an icon. A gesture can start before the
     * animation of that launch does, and is told with this that a launch is on its way.
     */
    @MainThread
    public void expectIconLaunch() {
        mIconLaunchExpectedAt = SystemClock.uptimeMillis();
    }

    /** The launch that was expected has started its animation, or will not be handed off. */
    @AnyThread
    public void clearExpectedIconLaunch() {
        mIconLaunchExpectedAt = 0;
    }

    private boolean isIconLaunchExpected() {
        final long at = mIconLaunchExpectedAt;
        return at != 0 && SystemClock.uptimeMillis() - at < EXPECTED_LAUNCH_MS;
    }

    /**
     * Whether a launch is playing that would be handed off to a gesture, or is about to. The
     * launcher uses this when it asks for the recents transition. If the launch does not come,
     * or can not be handed off, the gesture goes on as it always did.
     */
    @MainThread
    public boolean isLaunchInFlightOrExpected() {
        return isLaunchInFlight() || isIconLaunchExpected();
    }

    /**
     * The visuals of the hand off, while the animation of the icon is being cancelled because its
     * window is handed off, else null. The end of the animation should not put back what the
     * gesture continues, the scale of the home screen, and gives it to these instead.
     */
    @MainThread
    @Nullable
    public Visuals getHandingOffVisuals() {
        return mHandingOffVisuals;
    }

    /**
     * Whether a launch that can be handed off is playing and a gesture has asked for the recents
     * transition with it. Home becomes visible only after that transition starts, so for a
     * gesture this is already true then. For other ways to home, such as the home button, it is
     * false.
     */
    @MainThread
    public boolean isLaunchClaimed() {
        synchronized (this) {
            if (mClaimant == null) {
                return false;
            }
        }
        return isLaunchInFlight();
    }

    /**
     * Whether the home screen is seen behind the window of a launch that a gesture takes over, or
     * has taken over and not yet hidden: the gesture has claimed a launch, or what is behind a
     * window that was handed off is still kept. The background state would hide the home screen
     * in one step then, see {@link HomeContentFade}.
     */
    @MainThread
    public boolean isHomeSeenBehindLaunch() {
        synchronized (this) {
            if (mClaimant != null) {
                return true;
            }
        }
        return !mActiveVisuals.isEmpty();
    }

    /**
     * Called before the state of the launcher is reset for a gesture that is cleaned up. If a
     * launch that can be handed off is playing, its animation is taken off the state manager, so
     * that it plays on until the window is handed off to a gesture, or it ends, instead of being
     * cancelled by the new state.
     */
    @MainThread
    public void keepLaunchAnimation(@NonNull StateManager<?, ?> stateManager) {
        final Session session;
        synchronized (this) {
            session = mSession;
        }
        if (session != null && session.isInFlight()) {
            stateManager.releaseCurrentAnimation(session.mAnimation);
        }
    }

    /**
     * Called before a gesture sets the background state. That can be before the system asks to
     * finish the launch for the gesture, and the new state would cancel the animation, which
     * leaves nothing to hand off. If the launch is claimed by a gesture, its animation is taken
     * off the state manager like in {@link #keepLaunchAnimation}.
     */
    @MainThread
    public void keepClaimedLaunchAnimation(@NonNull StateManager<?, ?> stateManager) {
        if (isLaunchClaimed()) {
            keepLaunchAnimation(stateManager);
        }
    }

    /**
     * Records that {@code claimant}, the state of a gesture, has asked for the recents transition
     * with the key that asks for a hand off. {@link #abandonFor} with the same object lets the
     * window go if that transition does not start.
     */
    @MainThread
    public void claim(@NonNull Object claimant) {
        mThresholdReached = false;
        mBlendDepthForHome = false;
        synchronized (this) {
            mClaimant = claimant;
        }
    }

    /**
     * Called from the remote transition of the launch before it lets the recents transition
     * finish the launch. Stops the animation of the icon on the main thread, so that the place
     * where it leaves the window is known and the finish can put the window there. If that is not
     * possible, nothing happens and the launch finishes as it did before.
     */
    @BinderThread
    void freezeForMerge(@NonNull Session session, @NonNull TransitionInfo mergingInfo) {
        final boolean claimed;
        synchronized (this) {
            claimed = mClaimant != null;
        }
        if (!claimed || mergingInfo.getType() != TRANSIT_START_RECENTS_TRANSITION) {
            // The merge finishes the launch without a hand off. The animation of the icon is not
            // cancelled by that, nothing else does it now, so it is done here.
            MAIN_EXECUTOR.execute(session::cancelAnimation);
            return;
        }
        final CountDownLatch done = new CountDownLatch(1);
        MAIN_EXECUTOR.execute(() -> {
            boolean called = false;
            try {
                // This may return before the animation is stopped, see Session#mPendingFreeze.
                session.freezeOnMain(done::countDown);
                called = true;
            } finally {
                if (!called) {
                    done.countDown();
                }
            }
        });
        try {
            if (done.await(FREEZE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                return;
            }
            if (session.mDecision.compareAndSet(UNDECIDED, REJECTED)) {
                // The main thread is too busy, the launch finishes as it always did.
                Log.w(TAG, "Main thread did not stop the launch in time");
                return;
            }
            if (session.mDecision.compareAndSet(WAITING, REJECTED)) {
                // The window did not get opaque in time.
                Log.w(TAG, "Not handed off: the animation was not stopped in time");
                MAIN_EXECUTOR.execute(session::onFreezeTimedOut);
                return;
            }
            // The main thread stops the animation right now, it will be quick.
            done.await(FREEZE_WAIT_MS * 4, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Called when the system will not finish the launch of the session through its callback,
     * because it was consumed or aborted. The layers go, and the session is not used again.
     */
    @AnyThread
    void onLaunchConsumed(@NonNull Session session) {
        synchronized (this) {
            if (mSession == session) {
                mSession = null;
            }
        }
        session.stopTracking();
        session.release();
    }

    /** Called when the launch of the session is over. */
    @AnyThread
    private void onLaunchFinished(@NonNull Session session, @Nullable HandedOff handedOff) {
        final HandedOff replaced;
        synchronized (this) {
            if (mSession == session) {
                mSession = null;
            }
            replaced = handedOff != null ? mHandedOff : null;
            if (handedOff != null) {
                mHandedOff = handedOff;
                handedOff.mClaimant = mClaimant;
            }
        }
        if (replaced != null) {
            MAIN_EXECUTOR.execute(() -> replaced.abandon("replaced"));
        }
        if (handedOff == null && session.mHandoffRequested) {
            // The animation was stopped, and there is no window to hand off after all.
            final Visuals visuals = session.mVisuals;
            if (visuals != null) {
                MAIN_EXECUTOR.execute(() -> visuals.release(true));
            }
        }
        if (handedOff != null) {
            handedOff.mTimeout = () -> abandonIfPending(handedOff, "timeout");
            MAIN_EXECUTOR.getHandler().postDelayed(handedOff.mTimeout, HANDED_OFF_TIMEOUT_MS);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // The gesture
    // ---------------------------------------------------------------------------------------------

    /**
     * Returns the window that was handed off for {@code taskId}, if any, and forgets it. The caller
     * has to draw the first frame with it, and then {@link HandedOff#release() release} it, or if
     * it can not, {@link HandedOff#abandon abandon} it. If the window is another one than
     * {@code taskId}, it is put back to full size.
     */
    @MainThread
    @Nullable
    public HandedOff takeFor(int taskId) {
        final HandedOff handedOff;
        synchronized (this) {
            handedOff = mHandedOff;
            mHandedOff = null;
            mClaimant = null;
        }
        if (handedOff == null) {
            return null;
        }
        MAIN_EXECUTOR.getHandler().removeCallbacks(handedOff.mTimeout);
        if (handedOff.mTaskId != taskId) {
            handedOff.abandon("other task");
            return null;
        }
        final Visuals visuals = handedOff.mVisuals;
        if (visuals != null) {
            visuals.mOwner = handedOff.mClaimant;
            visuals.mTaken = true;
            if (mThresholdReached) {
                // The gesture is further than the first frame already.
                visuals.releaseAtThreshold();
            }
        }
        return handedOff;
    }

    // ---------------------------------------------------------------------------------------------
    // What is behind the window
    // ---------------------------------------------------------------------------------------------

    /**
     * Called when a gesture sets the background state. Its depth and blur are what the wallpaper
     * has from here, and the page of the home screen is not visible, so what was kept for a window
     * that was handed to a gesture is let go. A gesture that sets it before it has the window lets
     * the window's visuals go when it takes it.
     */
    @MainThread
    public void onBackgroundStateReached() {
        mThresholdReached = true;
        for (Visuals visuals : new ArrayList<>(mActiveVisuals)) {
            if (visuals.mTaken) {
                visuals.releaseAtThreshold();
            }
        }
    }

    /**
     * Called when the gesture goes home without setting the background state first. The animation
     * to home hides the original icon itself, so what was kept has to go before it is made.
     */
    @MainThread
    public void onHomeAnimationStart(@NonNull Object gesture) {
        // The animation to home moves the home screen from here on.
        HomeContentFade.finishCurrent();
        for (Visuals visuals : new ArrayList<>(mActiveVisuals)) {
            if (visuals.mTaken && visuals.mOwner == gesture) {
                mBlendDepthForHome = true;
                visuals.releaseAtThreshold();
            }
        }
    }

    /**
     * Called before the animation that reveals the home screen after a gesture sets the depth
     * to where it starts. If the gesture took the window of a launch, the depth and the blur
     * behind that window move there in the time in which the backdrop fades out, not in one step.
     */
    @MainThread
    public void onHomeRevealStart(@NonNull BaseDepthControllerImpl<?, ?> depthController) {
        if (mBlendDepthForHome) {
            mBlendDepthForHome = false;
            depthController.blendDepthChange(HomeContentFade.DURATION_MS,
                    false /* keepStateDepth */);
        }
    }

    /**
     * Called when a gesture is over. If it took the window, what was kept behind it is let go. The
     * scale of the home screen is put back if the background state was not set, and the gesture
     * does not go home, where the animation that reveals the home screen writes the scale.
     */
    @MainThread
    public void onGestureEnded(@NonNull Object gesture, boolean toHome) {
        HomeContentFade.finishCurrent();
        abandonFor(gesture, "gesture ended");
        for (Visuals visuals : new ArrayList<>(mActiveVisuals)) {
            if (visuals.mOwner == gesture) {
                visuals.release(!mThresholdReached && !toHome);
            }
        }
    }

    /**
     * To be called when the recents transition that {@code claimant} asked for does not start, or
     * is not needed anymore. If a window was handed off for it, it is put back to full size, and
     * a launch that plays on to be handed off to it finishes without that. A claim, or a window,
     * of another gesture stays.
     */
    @MainThread
    public void abandonFor(@NonNull Object claimant, @NonNull String reason) {
        final Session waiting;
        final HandedOff handedOff;
        synchronized (this) {
            if (mClaimant == claimant) {
                mClaimant = null;
                waiting = mSession;
            } else {
                waiting = null;
            }
            if (mHandedOff != null && mHandedOff.mClaimant == claimant) {
                handedOff = mHandedOff;
                mHandedOff = null;
            } else {
                handedOff = null;
            }
        }
        if (waiting != null) {
            waiting.resolvePendingFreeze("the gesture does not take the window");
        }
        if (handedOff == null) {
            return;
        }
        MAIN_EXECUTOR.getHandler().removeCallbacks(handedOff.mTimeout);
        handedOff.abandon(reason);
    }

    @MainThread
    private void abandonIfPending(@NonNull HandedOff handedOff, @NonNull String reason) {
        synchronized (this) {
            if (mHandedOff != handedOff) {
                return;
            }
            mHandedOff = null;
            mClaimant = null;
        }
        handedOff.abandon(reason);
    }

    /**
     * Called when the launcher is destroyed. The launch can not be handed off anymore.
     */
    @MainThread
    public void onLauncherDestroyed() {
        final Session session;
        synchronized (this) {
            session = mSession;
        }
        if (session != null) {
            session.stopTracking();
        }
        // The views are gone with the launcher, there is nothing to show or scale.
        for (Visuals visuals : new ArrayList<>(mActiveVisuals)) {
            visuals.dropWithoutViews();
        }
        mThresholdReached = false;
        mBlendDepthForHome = false;
    }

    // ---------------------------------------------------------------------------------------------

    /** What is known about one launch that can be handed off. */
    public static final class Session {

        private final int mTaskId;
        // The layers of the task, the launcher, and the wallpaper. Copies that this owns, null
        // once they are released or moved to a HandedOff.
        @GuardedBy("this")
        @Nullable
        private SurfaceControl mTask;
        @GuardedBy("this")
        @Nullable
        private SurfaceControl mHome;
        @GuardedBy("this")
        @Nullable
        private SurfaceControl mWallpaper;

        private final AtomicInteger mDecision = new AtomicInteger(UNDECIDED);
        // Set before the animation is cancelled, so that the finish of the launch sees it.
        private volatile boolean mHandoffRequested = false;
        private volatile HandoffWindowState mHandedState = null;

        // Main thread only
        @Nullable
        private AnimatorSet mAnimation;
        private boolean mAnimationEnded;
        private float mScrimAlpha;
        private float mBlurRadius;
        private final ArrayList<Consumer<Visuals>> mBeforeCancel = new ArrayList<>();
        private final ArrayList<Consumer<Visuals>> mAfterCancel = new ArrayList<>();
        // What is kept behind the window, null until the animation is stopped for a hand off
        private volatile Visuals mVisuals;
        private boolean mFrozen;
        // Also read on binder threads
        private volatile boolean mTracking = true;
        private boolean mLastValid;
        // A frame said that the window can not be handed off
        private boolean mFrameRefused;
        private final HandoffWindowState mLast = new HandoffWindowState();
        // Set while the system waits for the animation to be stopped, and the animation plays on
        // because the window is not opaque yet. To be run once that is decided. Main thread only.
        @Nullable
        private Runnable mPendingFreeze;
        private boolean mResolvePosted;
        private long mPendingSince;

        private Session(int taskId, SurfaceControl task, SurfaceControl home,
                @Nullable SurfaceControl wallpaper) {
            mTaskId = taskId;
            mTask = task;
            mHome = home;
            mWallpaper = wallpaper;
        }

        /**
         * Tells the session which animation moves the window. It has to be the one that opens the
         * app from its icon. Without it, the launch is not handed off.
         */
        @MainThread
        public void attachAnimation(@NonNull AnimatorSet animation) {
            if (!mTracking || mFrozen) {
                return;
            }
            LaunchHandoff.get().clearExpectedIconLaunch();
            mAnimation = animation;
            animation.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator a) {
                    mAnimationEnded = true;
                    resolvePendingFreeze("the animation ended");
                }
            });
        }

        /** Whether the animation is playing and has not been stopped for a hand off. */
        @MainThread
        boolean isInFlight() {
            return mTracking && !mFrozen && !mAnimationEnded && mAnimation != null
                    && mAnimation.isStarted();
        }

        /** Whether the animation was stopped to hand off the window. */
        @MainThread
        public boolean isFrozen() {
            return mFrozen;
        }

        /**
         * Records where the animation put the window in its last frame. Call it for every frame,
         * with what was given to the layer. The window is handed off only from a frame in which
         * it is opaque. If the system waits for that, the animation is stopped after the first
         * such frame.
         */
        @MainThread
        public void recordFrame(@NonNull Matrix matrix, @NonNull Rect crop, float cornerRadius,
                float alpha) {
            if (mFrozen) {
                return;
            }
            mLast.matrix.set(matrix);
            mLast.crop.set(crop);
            mLast.cornerRadius = cornerRadius;
            mLast.alpha = alpha;
            mLastValid = true;
            mFrameRefused = false;
            if (mPendingFreeze != null && alpha >= 1f) {
                postResolvePendingFreeze(null);
            }
        }

        /** Records what the animation wrote to the scrim behind the window in the last frame. */
        @MainThread
        public void recordScrim(float alpha, float blurRadius) {
            mScrimAlpha = alpha;
            mBlurRadius = blurRadius;
        }

        @MainThread
        public float getScrimAlpha() {
            return mScrimAlpha;
        }

        @MainThread
        public float getBlurRadius() {
            return mBlurRadius;
        }

        /**
         * Adds what runs on the main thread when the animation is stopped for a hand off, before
         * and after it is cancelled, with the visuals to keep what is behind the window in. When
         * it runs after, the listeners of the animation have run.
         */
        @MainThread
        public void addFreezeCallbacks(@Nullable Consumer<Visuals> beforeCancel,
                @Nullable Consumer<Visuals> afterCancel) {
            if (beforeCancel != null) {
                mBeforeCancel.add(beforeCancel);
            }
            if (afterCancel != null) {
                mAfterCancel.add(afterCancel);
            }
        }

        /** The window is not in a place that can be handed off, and will not get there. */
        @MainThread
        public void invalidateFrame() {
            if (mFrozen) {
                return;
            }
            mLastValid = false;
            mFrameRefused = true;
            if (mPendingFreeze != null) {
                postResolvePendingFreeze("the window can not be handed off");
            }
        }

        private void stopTracking() {
            mTracking = false;
        }

        /**
         * Cancels the animation of the icon, if it plays. Its listeners do what they do when
         * anything cancels it, and nothing is kept for a gesture.
         */
        @MainThread
        private void cancelAnimation() {
            if (mAnimation != null && !mAnimationEnded && mAnimation.isStarted()) {
                mAnimation.cancel();
            }
        }

        /**
         * Runs on the main thread, in the middle of the merge of the recents transition. Stops
         * the animation, or lets it play on until the window is opaque and stops it then.
         * {@code done} is run when it is decided whether the window is handed off.
         */
        @MainThread
        private void freezeOnMain(@NonNull Runnable done) {
            if (!mDecision.compareAndSet(UNDECIDED, WAITING)) {
                if (mDecision.get() == REJECTED) {
                    // The system did not wait for this, the launch finishes without a hand off.
                    cancelAnimation();
                }
                done.run();
                return;
            }
            final String refused = whyNotHandedOff();
            if (refused != null) {
                reject(refused);
                done.run();
                return;
            }
            if (!isInFlight() || !mLastValid || mLast.alpha < 1f) {
                // The icon still fades to the window, or the first frame is still to come, when
                // the gesture started before the animation. The animation plays on, and what is
                // seen stays continuous. See recordFrame().
                mPendingFreeze = done;
                mPendingSince = SystemClock.uptimeMillis();
                return;
            }
            freezeNow(0);
            done.run();
        }

        /** Why the window can not be handed off, or null if it can, now or in a later frame. */
        @MainThread
        @Nullable
        private String whyNotHandedOff() {
            if (!isInFlight() && !isStillToStart()) {
                return "the animation of the icon does not play";
            }
            if (mFrameRefused) {
                return "the window can not be handed off";
            }
            if (mLastValid && !mLast.isUsable()) {
                return "the window is in a place that the gesture can not continue";
            }
            return null;
        }

        /**
         * Whether the animation of the icon has not started yet, and is expected to. A gesture
         * that starts right after the tap gets here before the animation is made.
         */
        @MainThread
        private boolean isStillToStart() {
            if (!mTracking || mFrozen || mAnimationEnded) {
                return false;
            }
            return mAnimation != null
                    ? !mAnimation.isStarted()
                    : LaunchHandoff.get().isIconLaunchExpected();
        }

        /** The launch finishes without a hand off, as it did before. */
        @MainThread
        private void reject(@NonNull String reason) {
            if (mDecision.compareAndSet(WAITING, REJECTED)) {
                Log.d(TAG, "Not handed off: " + reason);
            }
            cancelAnimation();
        }

        /**
         * Decides a request that waited for the window to get opaque. Called for a frame of the
         * animation, so the animation is not stopped from inside its own update.
         */
        @MainThread
        private void postResolvePendingFreeze(@Nullable String refused) {
            if (mResolvePosted) {
                return;
            }
            mResolvePosted = true;
            MAIN_EXECUTOR.getHandler().postAtFrontOfQueue(() -> resolvePendingFreeze(refused));
        }

        @MainThread
        private void resolvePendingFreeze(@Nullable String refused) {
            final Runnable done = mPendingFreeze;
            if (done == null) {
                return;
            }
            mPendingFreeze = null;
            try {
                final String reason = refused != null ? refused : whyNotHandedOff();
                if (reason != null) {
                    reject(reason);
                } else {
                    freezeNow(SystemClock.uptimeMillis() - mPendingSince);
                }
            } finally {
                done.run();
            }
        }

        /** The system has stopped waiting, and finishes the launch without a hand off. */
        @MainThread
        private void onFreezeTimedOut() {
            mPendingFreeze = null;
            cancelAnimation();
        }

        /** Stops the animation where it is, and keeps the place of the window. */
        @MainThread
        private void freezeNow(long waitedMs) {
            if (!mDecision.compareAndSet(WAITING, FROZEN)) {
                // The system did not wait for this, the launch finishes without a hand off.
                cancelAnimation();
                return;
            }
            Log.d(TAG, "Handed off, after waiting " + waitedMs + " ms for the window");
            final AnimatorSet animation = mAnimation;
            mFrozen = true;
            mHandedState = new HandoffWindowState(mLast);
            mHandoffRequested = true;
            final LaunchHandoff handoff = LaunchHandoff.get();
            // A gesture that has set the background state lets go of this when it takes the
            // window, see takeFor(). Until then the backdrop is where the scrim was, and what is
            // behind the window does not change in the frame in which the launch finishes.
            final Visuals visuals = new Visuals();
            mVisuals = visuals;
            handoff.mActiveVisuals.add(visuals);
            for (Consumer<Visuals> callback : mBeforeCancel) {
                callback.accept(visuals);
            }
            // The animation stops where it is. Its listeners do what they did if it was cancelled
            // by anything else, except for what puts the home screen back, see getHandingOffVisuals().
            // The finish of the launch follows from that or from the merge.
            handoff.mHandingOffVisuals = visuals;
            try {
                animation.cancel();
            } finally {
                handoff.mHandingOffVisuals = null;
            }
            for (Consumer<Visuals> callback : mAfterCancel) {
                callback.accept(visuals);
            }
        }

        /**
         * Wraps the callback that finishes the launch. When the window was handed off, the
         * transaction of the finish puts it in the place of the last frame, after the system has
         * reset it, and keeps the launcher and the wallpaper on the screen.
         */
        @BinderThread
        @NonNull
        IRemoteTransitionFinishedCallback wrapFinish(
                @NonNull IRemoteTransitionFinishedCallback callback) {
            return new IRemoteTransitionFinishedCallback.Stub() {
                @Override
                public void onTransitionFinished(WindowContainerTransaction wct,
                        SurfaceControl.Transaction sct) throws RemoteException {
                    SurfaceControl.Transaction transaction = sct;
                    HandedOff handedOff = null;
                    boolean ownTransaction = false;
                    try {
                        if (mHandoffRequested) {
                            if (transaction == null) {
                                transaction = new SurfaceControl.Transaction();
                                ownTransaction = true;
                            }
                            handedOff = handOff(transaction);
                        }
                        // Nothing is left to hand off, if there was nothing the layers go.
                        if (handedOff == null) {
                            release();
                        }
                        LaunchHandoff.get().onLaunchFinished(Session.this, handedOff);
                        callback.onTransitionFinished(wct, transaction);
                    } finally {
                        if (ownTransaction) {
                            transaction.close();
                        }
                    }
                }
            };
        }

        /** Puts the window where it was, in {@code t}, and moves the layers to a HandedOff. */
        @AnyThread
        @Nullable
        private HandedOff handOff(@NonNull SurfaceControl.Transaction t) {
            final HandoffWindowState state = mHandedState;
            final SurfaceControl task;
            final SurfaceControl home;
            final SurfaceControl wallpaper;
            synchronized (this) {
                task = mTask;
                home = mHome;
                wallpaper = mWallpaper;
                if (state == null || task == null || !task.isValid()) {
                    return null;
                }
                mTask = null;
                mHome = null;
                mWallpaper = null;
            }
            t.setMatrix(task, state.matrix, new float[9]);
            t.setWindowCrop(task, state.crop);
            t.setCornerRadius(task, state.cornerRadius);
            t.setAlpha(task, state.alpha);
            // The launch hides the launcher and the wallpaper when it finishes, but the recents
            // transition needs them, and may not start in the same frame.
            if (home != null && home.isValid()) {
                t.show(home);
            }
            if (wallpaper != null && wallpaper.isValid()) {
                t.show(wallpaper);
            }
            return new HandedOff(mTaskId, state, task, home, wallpaper, mVisuals);
        }

        @AnyThread
        private void release() {
            final SurfaceControl task;
            final SurfaceControl home;
            final SurfaceControl wallpaper;
            synchronized (this) {
                task = mTask;
                home = mHome;
                wallpaper = mWallpaper;
                mTask = null;
                mHome = null;
                mWallpaper = null;
            }
            releaseAll(task, home, wallpaper);
        }
    }

    /**
     * A window that was handed off. Its layer holds the place of the last frame of the animation of
     * the launch. Whoever takes it has to {@link #release} it, once the window is moved by something
     * else, or {@link #abandon} it.
     */
    public static final class HandedOff {

        private final int mTaskId;
        private final HandoffWindowState mState;
        @Nullable
        private SurfaceControl mTask;
        @Nullable
        private SurfaceControl mHome;
        @Nullable
        private SurfaceControl mWallpaper;
        @Nullable
        private Object mClaimant;
        private Runnable mTimeout;
        @Nullable
        private final Visuals mVisuals;

        private HandedOff(int taskId, HandoffWindowState state, SurfaceControl task,
                @Nullable SurfaceControl home, @Nullable SurfaceControl wallpaper,
                @Nullable Visuals visuals) {
            mVisuals = visuals;
            mTaskId = taskId;
            mState = state;
            mTask = task;
            mHome = home;
            mWallpaper = wallpaper;
        }

        public int getTaskId() {
            return mTaskId;
        }

        /** Where the window is. */
        @NonNull
        public HandoffWindowState getState() {
            return mState;
        }

        /**
         * Puts the layer of the task in the state that the system gave it before, so that the new
         * layer that the gesture moves is the only one that moves the window. It has to be in the
         * same transaction in which the gesture puts the window in the place of the state.
         */
        @MainThread
        public void resetTaskLayer(@NonNull SurfaceControl.Transaction t) {
            if (mTask == null || !mTask.isValid()) {
                return;
            }
            t.setMatrix(mTask, 1, 0, 0, 1);
            t.setPosition(mTask, 0, 0);
            t.setCrop(mTask, null);
            t.setWindowCrop(mTask, -1, -1);
            t.setCornerRadius(mTask, 0);
            t.setShadowRadius(mTask, 0);
            t.setAlpha(mTask, 1);
        }

        /** Lets go of the layers. The gesture has taken over. */
        @MainThread
        public void release() {
            releaseAll(mTask, mHome, mWallpaper);
            mTask = null;
            mHome = null;
            mWallpaper = null;
        }

        /**
         * The gesture can not take the window. Puts the task layer back to full size, then
         * {@link #release}. The launcher and the wallpaper are not touched, whether they are shown
         * is up to the next transition: the recents transition may already have shown them.
         */
        @MainThread
        public void abandon(@NonNull String reason) {
            Log.w(TAG, "Window is put back to full size: " + reason);
            if (mVisuals != null) {
                mVisuals.release(true);
            }
            try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
                resetTaskLayer(t);
                t.apply();
            }
            release();
        }
    }

    /**
     * What is kept behind a window that was handed off, until the gesture sets the background
     * state: the layer that replaces the scrim of the animation, the hidden original icon, and the
     * scale of the home screen. There is one for every hand off, and releasing it only touches
     * what it holds. Releasing is done once, later calls do nothing.
     */
    public static final class Visuals {
        @Nullable
        private LaunchBackdrop mBackdrop;
        @Nullable
        private Runnable mRestoreIcon;
        @Nullable
        private Runnable mResetScale;
        // The gesture that took the window, and whether it has
        @Nullable
        private Object mOwner;
        private boolean mTaken;
        private boolean mReleased;

        /** Sets the layer that replaces the scrim. It is removed with the rest. */
        @MainThread
        public void setBackdrop(@Nullable LaunchBackdrop backdrop) {
            if (mReleased && backdrop != null) {
                backdrop.remove();
                return;
            }
            mBackdrop = backdrop;
        }

        /** Sets what shows the original icon again. The icon has been hidden by the caller. */
        @MainThread
        public void setRestoreIcon(@NonNull Runnable restoreIcon) {
            mRestoreIcon = restoreIcon;
        }

        /** Sets what puts the scale of the home screen back to 1. */
        @MainThread
        public void setResetScale(@NonNull Runnable resetScale) {
            mResetScale = resetScale;
        }

        /**
         * The gesture is at the background state, or goes home. The backdrop fades out, the icon is
         * shown again, which is not seen as the page is not visible, and the scale is left to the
         * state.
         */
        @MainThread
        void releaseAtThreshold() {
            if (mReleased) {
                return;
            }
            if (mBackdrop != null) {
                mBackdrop.fadeOutAndRemove();
                mBackdrop = null;
            }
            mResetScale = null;
            release(false);
        }

        /**
         * Removes the backdrop, shows the icon again, and puts the scale back if {@code
         * resetScale}.
         */
        @MainThread
        public void release(boolean resetScale) {
            if (mReleased) {
                return;
            }
            mReleased = true;
            LaunchHandoff.get().mActiveVisuals.remove(this);
            final Runnable restoreIcon = mRestoreIcon;
            final Runnable resetScaleRunnable = mResetScale;
            if (mBackdrop != null) {
                mBackdrop.remove();
            }
            mBackdrop = null;
            mRestoreIcon = null;
            mResetScale = null;
            if (restoreIcon != null) {
                restoreIcon.run();
            }
            if (resetScale && resetScaleRunnable != null) {
                resetScaleRunnable.run();
            }
        }

        /** The launcher is gone with its views, only the layer has to go. */
        @MainThread
        private void dropWithoutViews() {
            mRestoreIcon = null;
            mResetScale = null;
            release(false);
        }
    }

    private static void releaseAll(@Nullable SurfaceControl... layers) {
        for (SurfaceControl layer : layers) {
            if (layer != null) {
                layer.release();
            }
        }
    }
}

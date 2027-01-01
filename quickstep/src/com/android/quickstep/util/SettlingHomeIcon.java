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

import static com.android.launcher3.BaseActivity.EVENT_DESTROYED;
import static com.android.launcher3.BaseActivity.EVENT_STOPPED;
import static com.android.launcher3.LauncherState.NORMAL;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.graphics.RectF;
import android.view.View;

import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

import com.android.launcher3.LauncherState;
import com.android.launcher3.Utilities;
import com.android.launcher3.statemanager.StateManager;
import com.android.launcher3.uioverrides.QuickstepLauncher;
import com.android.launcher3.views.FloatingIconView;

/**
 * Keeps the {@link FloatingIconView} of an animation to home that goes on by itself, after the
 * gesture that started it is over, see {@link RectFSpringAnim#detach}. The icon is in between the
 * place of the window and its slot, and has nothing that ends it but the animation.
 * <p>
 * Where it would be wrong to let it go on, it is ended as it is by the end of the animation: when
 * the home screen is scrolled to another page, when the launcher leaves its normal state, is
 * stopped or destroyed, when the view of the icon on the home screen is removed, and when another
 * gesture starts a recents animation, see {@link #endAll}.
 */
@MainThread
public final class SettlingHomeIcon extends AnimatorListenerAdapter
        implements StateManager.StateListener<LauncherState>, View.OnAttachStateChangeListener {

    @Nullable
    private static SettlingHomeIcon sCurrent;

    private final QuickstepLauncher mLauncher;
    private final FloatingIconView mIcon;
    private final View mOriginal;
    private final Runnable mEnd = this::end;

    private boolean mStopped;

    private SettlingHomeIcon(QuickstepLauncher launcher, FloatingIconView icon, View original) {
        mLauncher = launcher;
        mIcon = icon;
        mOriginal = original;
    }

    /**
     * Starts to keep {@code icon}, which takes the place of {@code original} while {@code anim}
     * goes on. Only one icon is kept, one that was kept before is ended.
     */
    public static void start(QuickstepLauncher launcher, FloatingIconView icon, View original,
            RectFSpringAnim anim) {
        endAll();
        final SettlingHomeIcon settling = new SettlingHomeIcon(launcher, icon, original);
        sCurrent = settling;
        anim.addAnimatorListener(settling);
        launcher.getStateManager().addStateListener(settling);
        launcher.getWorkspace().setOnPageBeginTransitionCallback(settling.mEnd);
        launcher.addEventCallback(EVENT_STOPPED, settling.mEnd);
        launcher.addEventCallback(EVENT_DESTROYED, settling.mEnd);
        original.addOnAttachStateChangeListener(settling);
        // A touch that starts in the launcher does not put this icon in its place, what the
        // touch turns into ends the icon if it has to.
        icon.setKeptOnTouchDown(true);
        if (!original.isAttachedToWindow() || launcher.getWorkspace().isPageInTransition()
                || launcher.getStateManager().getState() != NORMAL) {
            settling.end();
        }
    }

    /**
     * If {@code original} is the view that the icon which is kept takes the place of, ends that
     * icon, and puts where it is in {@code outBounds}. The view that replaces it can start from
     * there, and it is not shown in between if it hides the original itself, which is
     * {@code keepOriginalHidden}.
     *
     * @param startScale The scale that is applied to the bounds to get where the view that
     *                   replaces it starts.
     * @return whether that was the case
     */
    public static boolean takeOver(View original, RectF outBounds, float startScale,
            boolean keepOriginalHidden) {
        final SettlingHomeIcon settling = sCurrent;
        if (settling == null || settling.mOriginal != original
                || settling.mIcon.getCurrentRect().isEmpty()) {
            return false;
        }
        outBounds.set(settling.mIcon.getCurrentRect());
        if (startScale > 0f && startScale != 1f) {
            Utilities.scaleRectFAboutCenter(outBounds, 1f / startScale);
        }
        settling.stop();
        if (keepOriginalHidden) {
            settling.mIcon.fastFinishKeepingOriginalHidden();
        } else {
            settling.mIcon.fastFinish();
        }
        return true;
    }

    /** Ends the icon that is kept, if there is one, as it is by the end of the animation. */
    public static void endAll() {
        if (sCurrent != null) {
            sCurrent.end();
        }
    }

    private void end() {
        if (mStopped) {
            return;
        }
        stop();
        mIcon.fastFinish();
    }

    private void stop() {
        mStopped = true;
        if (sCurrent == this) {
            sCurrent = null;
        }
        mLauncher.getStateManager().removeStateListener(this);
        mLauncher.getWorkspace().setOnPageBeginTransitionCallback(null);
        mLauncher.removeEventCallback(EVENT_STOPPED, mEnd);
        mLauncher.removeEventCallback(EVENT_DESTROYED, mEnd);
        mOriginal.removeOnAttachStateChangeListener(this);
    }

    @Override
    public void onAnimationEnd(Animator animation) {
        stop();
    }

    @Override
    public void onStateTransitionStart(LauncherState toState) {
        if (toState != NORMAL) {
            end();
        }
    }

    @Override
    public void onViewAttachedToWindow(View v) { }

    @Override
    public void onViewDetachedFromWindow(View v) {
        end();
    }
}

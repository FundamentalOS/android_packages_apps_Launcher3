/*
 * Copyright (C) 2026 FundamentalOS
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

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.RectF;
import android.gui.IWindowAnimationListener;
import android.gui.WindowAnimation;
import android.os.Binder;
import android.os.IBinder;
import android.util.Log;
import android.view.SurfaceControl;
import android.view.SurfaceControl.Transaction;

import androidx.annotation.BinderThread;
import androidx.annotation.NonNull;

import com.android.launcher3.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Lets SurfaceFlinger move layers along the path of a {@link RectFSpringAnim}, so that they move
 * evenly even if the launcher is late with a frame.
 * <p>
 * The {@link RectFSpringAnim} runs as well. It moves what the launcher draws itself, and it decides
 * when the animation ends. The caller goes on to set the place of the layers in every frame.
 * SurfaceFlinger ignores that while it moves them, and uses it if it can not run the animation.
 */
public class SurfaceRectAnimation {

    private static final String TAG = "SurfaceRectAnimation";

    /** What {@link com.android.app.animation.Interpolators#ACCELERATE_1_5} raises its input to. */
    public static final float ACCELERATE_1_5_EXPONENT = 3f;

    private final RectFSpringAnim mAnim;
    private final IBinder mToken = new Binder();
    private final List<SurfaceControl> mLayers = new ArrayList<>();
    private final List<WindowAnimation.Follower> mFollowers = new ArrayList<>();

    private final RectF mTarget = new RectF();
    private final RectF mSentTarget = new RectF();

    private boolean mIsStarted;
    private boolean mIsEnded;

    public SurfaceRectAnimation(@NonNull RectFSpringAnim anim) {
        mAnim = anim;
    }

    /** Whether window animations should run in SurfaceFlinger where that is possible. */
    public static boolean isEnabled(Context context) {
        // SurfaceFlinger does not know the speed that can be set in the developer options.
        return ValueAnimator.getDurationScale() == 1f && context.getResources().getBoolean(
                R.bool.config_animateWindowsInSurfaceFlinger);
    }

    /** Whether it is too late to add layers. */
    public boolean isStarted() {
        return mIsStarted;
    }

    /**
     * Adds a layer. The coordinates of its parent have to be those of the {@link RectFSpringAnim}.
     */
    public void addFollower(@NonNull SurfaceControl layer,
            @NonNull WindowAnimation.Follower follower) {
        if (mIsStarted || !layer.isValid()) {
            return;
        }
        mLayers.add(layer);
        mFollowers.add(follower);
    }

    /**
     * Has to be called in every frame of the {@link RectFSpringAnim}, with the transaction that is
     * applied together with what the launcher draws in this frame.
     */
    public void update(@NonNull Transaction transaction) {
        if (mIsEnded) {
            return;
        }
        mTarget.set(mAnim.getTargetRect());

        if (!mIsStarted) {
            mIsStarted = true;
            if (!mLayers.isEmpty()) {
                final WindowAnimation animation = mAnim.toWindowAnimation();
                animation.target = RectFSpringAnim.toBounds(mTarget);
                animation.followers = mFollowers.toArray(new WindowAnimation.Follower[0]);
                transaction.startWindowAnimation(mToken, animation,
                        mLayers.toArray(new SurfaceControl[0]), new Listener());
            }
        } else if (!mTarget.equals(mSentTarget)) {
            transaction.retargetWindowAnimation(mToken, mTarget);
        }
        mSentTarget.set(mTarget);
    }

    /**
     * Ends the animation, wherever it is. The layers go where the transaction puts them, or stay
     * where they are.
     */
    public void end(@NonNull Transaction transaction) {
        if (mIsEnded) {
            return;
        }
        mIsEnded = true;
        if (mIsStarted) {
            transaction.cancelWindowAnimation(mToken);
        }
    }

    private class Listener extends IWindowAnimationListener.Stub {
        @BinderThread
        @Override
        public void onWindowAnimationEnd(int reason, WindowAnimation.State state) {
            if (reason == EndReason.REJECTED) {
                Log.w(TAG, "SurfaceFlinger does not run the animation");
            }
        }
    }
}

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

import static com.android.app.animation.Interpolators.DECELERATE_1_5;
import static com.android.app.animation.Interpolators.LINEAR;
import static com.android.launcher3.util.Executors.MAIN_EXECUTOR;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.util.Log;
import android.view.SurfaceControl;
import android.view.ViewRootImpl;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The dark, blurred layer behind the window of an app that opens. The animation of the launch has
 * its own, in the layers of the transition, which are gone when the launch is finished. When the
 * window is handed to a gesture, this one replaces it in the same frame, and carries on to where the
 * animation of the launch would have ended. It is removed when the gesture reaches the background
 * state, which blurs the wallpaper by itself, or when anything else goes wrong.
 */
public final class LaunchBackdrop {

    private static final String TAG = "LaunchBackdrop";

    private static final long CONTINUE_DURATION_MS = 200;
    private static final long FADE_OUT_DURATION_MS = 120;
    /** The layer is removed after this, whatever happens to its owner. */
    private static final long MAX_LIFETIME_MS = 3000;
    /** Above the content of the window of the launcher, as the layer of the reveal. */
    private static final int LAYER = 1;

    private SurfaceControl mLayer;
    private float mAlpha;
    private float mRadius;
    @Nullable
    private ValueAnimator mAnimator;
    private final Runnable mMaxLifetimeRunnable = this::remove;

    private LaunchBackdrop(SurfaceControl layer, float alpha, float radius) {
        mLayer = layer;
        mAlpha = alpha;
        mRadius = radius;
    }

    /**
     * Replaces {@code oldScrim} with a layer that looks the same, in the window of the launcher,
     * in one transaction that is applied right away. The new layer then moves on to {@code
     * endAlpha} and {@code endRadius}. Returns null, and leaves {@code oldScrim} alone, if the
     * window of the launcher has no layer.
     */
    @MainThread
    @Nullable
    public static LaunchBackdrop takeOver(@Nullable ViewRootImpl viewRoot,
            @NonNull SurfaceControl oldScrim, float alpha, float radius, float endAlpha,
            float endRadius) {
        final SurfaceControl parent = viewRoot != null ? viewRoot.getSurfaceControl() : null;
        if (parent == null || !parent.isValid()) {
            return null;
        }
        final SurfaceControl layer = new SurfaceControl.Builder()
                .setName("App launch backdrop")
                .setCallsite("LaunchBackdrop")
                .setEffectLayer()
                .setOpaque(false)
                .setHidden(true)
                .setParent(parent)
                .build();
        final LaunchBackdrop backdrop = new LaunchBackdrop(layer, alpha, radius);
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            t.setColor(layer, new float[] {0f, 0f, 0f});
            backdrop.write(t);
            t.setLayer(layer, LAYER);
            t.show(layer);
            if (oldScrim.isValid()) {
                // The old layer goes in the same frame as the new one comes. Its owner finds it
                // released and does nothing when the animation ends.
                t.remove(oldScrim);
            }
            t.apply();
        }
        backdrop.animateTo(endAlpha, endRadius, CONTINUE_DURATION_MS, DECELERATE_1_5, false);
        MAIN_EXECUTOR.getHandler().postDelayed(backdrop.mMaxLifetimeRunnable, MAX_LIFETIME_MS);
        return backdrop;
    }

    private void write(SurfaceControl.Transaction t) {
        t.setAlpha(mLayer, mAlpha);
        t.setBackgroundBlurRadius(mLayer, (int) mRadius);
    }

    private void animateTo(float alpha, float radius, long duration,
            android.animation.TimeInterpolator interpolator, boolean removeAtEnd) {
        cancelAnimator();
        final float startAlpha = mAlpha;
        final float startRadius = mRadius;
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(duration);
        animator.setInterpolator(interpolator);
        animator.addUpdateListener(a -> {
            if (mAnimator != animator || mLayer == null) {
                return;
            }
            final float p = (Float) a.getAnimatedValue();
            mAlpha = startAlpha + (alpha - startAlpha) * p;
            mRadius = startRadius + (radius - startRadius) * p;
            try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
                write(t);
                t.apply();
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            private boolean mCancelled;

            @Override
            public void onAnimationCancel(Animator a) {
                mCancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator a) {
                if (mAnimator == animator) {
                    mAnimator = null;
                }
                if (removeAtEnd && !mCancelled) {
                    remove();
                }
            }
        });
        mAnimator = animator;
        animator.start();
    }

    /** Fades the layer out in a short time and removes it. */
    @MainThread
    public void fadeOutAndRemove() {
        if (mLayer != null) {
            animateTo(0f, 0f, FADE_OUT_DURATION_MS, LINEAR, true);
        }
    }

    /** Removes the layer now. Safe to call more than once. */
    @MainThread
    public void remove() {
        cancelAnimator();
        MAIN_EXECUTOR.getHandler().removeCallbacks(mMaxLifetimeRunnable);
        if (mLayer == null) {
            return;
        }
        final SurfaceControl layer = mLayer;
        mLayer = null;
        if (layer.isValid()) {
            try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
                t.remove(layer).apply();
            }
        } else {
            Log.w(TAG, "Layer was already gone");
        }
    }

    private void cancelAnimator() {
        if (mAnimator != null) {
            final ValueAnimator animator = mAnimator;
            mAnimator = null;
            animator.cancel();
        }
    }
}

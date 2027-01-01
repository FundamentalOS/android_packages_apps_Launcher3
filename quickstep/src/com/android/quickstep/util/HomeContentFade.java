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

import static com.android.app.animation.Interpolators.LINEAR;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.launcher3.CellLayout;
import com.android.launcher3.Hotseat;
import com.android.launcher3.Workspace;
import com.android.launcher3.uioverrides.QuickstepLauncher;

import java.util.ArrayList;

/**
 * Fades out the home screen when a gesture sets the background state while the home screen is
 * still seen behind the window of an app that is opening.
 *
 * The background state hides the icons of the home screen in one step. Nobody sees that when the
 * app covers the screen, which it does for every other gesture. Here the icons are put back right
 * after the state is set, and fade out from there. The state, and what the gesture builds on it,
 * stay as they are: this writes the views again in every frame, whatever else has written them,
 * and leaves them as the state had them when it is done.
 */
public final class HomeContentFade {

    /** The same time in which {@link LaunchBackdrop} fades out. */
    private static final long DURATION_MS = 120;

    @Nullable
    private static HomeContentFade sCurrent;

    /** One view of the home screen, as it was seen, and as the state wants it. */
    private static final class Kept {
        final View view;
        final float alpha;
        final float scaleX;
        final float scaleY;
        final float translationX;
        final float translationY;
        float endAlpha;
        float endScaleX;
        float endScaleY;
        float endTranslationX;
        float endTranslationY;
        int endVisibility;

        Kept(View view) {
            this.view = view;
            alpha = view.getVisibility() == View.VISIBLE ? view.getAlpha() : 0;
            scaleX = view.getScaleX();
            scaleY = view.getScaleY();
            translationX = view.getTranslationX();
            translationY = view.getTranslationY();
        }

        void readEnd() {
            endAlpha = view.getAlpha();
            endVisibility = view.getVisibility();
            endScaleX = view.getScaleX();
            endScaleY = view.getScaleY();
            endTranslationX = view.getTranslationX();
            endTranslationY = view.getTranslationY();
        }

        void apply(float progress) {
            final float a = alpha + (endAlpha - alpha) * progress;
            view.setAlpha(a);
            if (a > 0 && view.getVisibility() != View.VISIBLE) {
                view.setVisibility(View.VISIBLE);
            }
            // It stays in the place where it was seen. The animation of a launch that still
            // plays scales it too, for the time of the fade that is not continued.
            view.setScaleX(scaleX);
            view.setScaleY(scaleY);
            view.setTranslationX(translationX);
            view.setTranslationY(translationY);
        }

        void applyEnd() {
            view.setAlpha(endAlpha);
            view.setVisibility(endVisibility);
            view.setScaleX(endScaleX);
            view.setScaleY(endScaleY);
            view.setTranslationX(endTranslationX);
            view.setTranslationY(endTranslationY);
        }
    }

    private final ArrayList<Kept> mKept = new ArrayList<>();
    @Nullable
    private ValueAnimator mAnimator;

    private HomeContentFade() { }

    /**
     * Remembers what the home screen shows. Call it before the background state is set, and
     * {@link #start} after.
     */
    @MainThread
    @NonNull
    public static HomeContentFade capture(@NonNull QuickstepLauncher launcher) {
        finishCurrent();
        final HomeContentFade fade = new HomeContentFade();
        final Workspace<?> workspace = launcher.getWorkspace();
        final Hotseat hotseat = launcher.getHotseat();
        fade.mKept.add(new Kept(workspace));
        if (hotseat != null) {
            fade.mKept.add(new Kept(hotseat));
        }
        final View indicator = workspace.getPageIndicator();
        if (indicator != null) {
            fade.mKept.add(new Kept(indicator));
        }
        for (int i = 0; i < workspace.getChildCount(); i++) {
            final View page = workspace.getChildAt(i);
            if (page instanceof CellLayout) {
                fade.mKept.add(new Kept(page));
                fade.mKept.add(new Kept(((CellLayout) page).getShortcutsAndWidgets()));
            }
        }
        return fade;
    }

    /** Puts the home screen back as it was seen, and fades it to what the state has set. */
    @MainThread
    public void start() {
        boolean changes = false;
        for (int i = 0; i < mKept.size(); i++) {
            final Kept kept = mKept.get(i);
            kept.readEnd();
            changes |= kept.endAlpha != kept.alpha
                    || (kept.endVisibility == View.VISIBLE) != (kept.alpha > 0);
        }
        if (!changes) {
            return;
        }
        final ValueAnimator animator = ValueAnimator.ofFloat(0, 1);
        animator.setDuration(DURATION_MS);
        animator.setInterpolator(LINEAR);
        animator.addUpdateListener(a -> applyProgress(a.getAnimatedFraction()));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                for (int i = 0; i < mKept.size(); i++) {
                    mKept.get(i).applyEnd();
                }
                if (sCurrent == HomeContentFade.this) {
                    sCurrent = null;
                }
            }
        });
        mAnimator = animator;
        sCurrent = this;
        // The first frame is drawn with this, not with what the state has set.
        applyProgress(0);
        animator.start();
    }

    private void applyProgress(float progress) {
        for (int i = 0; i < mKept.size(); i++) {
            mKept.get(i).apply(progress);
        }
    }

    /**
     * Ends the fade that is playing, if any. The home screen is as the state had it after this.
     * To be called before something else starts to move the home screen.
     */
    @MainThread
    public static void finishCurrent() {
        final HomeContentFade current = sCurrent;
        sCurrent = null;
        if (current != null && current.mAnimator != null) {
            current.mAnimator.end();
        }
    }
}

/*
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
package com.android.quickstep.util;

import static com.android.launcher3.views.FloatingIconView.SHAPE_PROGRESS_DURATION;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.gui.WindowAnimation;
import android.gui.WindowAnimation.Fit;
import android.gui.WindowAnimation.Follower;
import android.hardware.HardwareBuffer;
import android.view.SurfaceControl;
import android.view.SurfaceControl.Transaction;
import android.view.ViewRootImpl;

import androidx.annotation.NonNull;

import com.android.launcher3.views.FloatingIconView;

/**
 * Shows the icon of a {@link FloatingIconView} in a layer of its own, so that SurfaceFlinger can
 * move it together with the window that closes into it.
 * <p>
 * The outer layer follows the animation. Its size is that of the window, because an animation never
 * enlarges a layer. The picture of the icon is in a layer inside of it, as soon as it is loaded.
 * Until then, and if there is no picture, the view shows the icon.
 */
public class FloatingIconSurface {

    private final FloatingIconView mView;
    private final SurfaceTransactionApplier mApplier;
    private final SurfaceControl mContainer;
    private final WindowAnimation.Bounds mContent;

    private SurfaceControl mIcon;
    private boolean mIsReleased;
    private boolean mIsRejected;

    /**
     * Adds the icon to an animation, if its shape is one that a layer can have. The corners of the
     * window then change so that they match those of the icon.
     *
     * @param window how the window follows the animation. Its end radius has to be the one of a
     *               circle.
     */
    public static void addTo(@NonNull SurfaceRectAnimation animation,
            @NonNull FloatingIconView view, @NonNull Follower window) {
        final float radiusRatio = view.getIconRadiusRatio();
        final ViewRootImpl root = view.getViewRootImpl();
        if (radiusRatio < 0f || root == null || !root.getSurfaceControl().isValid()) {
            return;
        }
        if (!window.scaleRadius) {
            // Half the width of the visible icon, and not of the view.
            final Rect insets = view.getIconInsets();
            window.endRadius -= (insets.left + insets.right) / 2f;
        }
        window.endRadius *= radiusRatio;
        new FloatingIconSurface(animation, view, window, root.getSurfaceControl());
    }

    private FloatingIconSurface(SurfaceRectAnimation animation, FloatingIconView view,
            Follower window, SurfaceControl parent) {
        mView = view;
        mApplier = new SurfaceTransactionApplier(view);
        mContent = window.content;
        mContainer = new SurfaceControl.Builder()
                .setName("Floating icon")
                .setCallsite("FloatingIconSurface")
                .setParent(parent)
                .setContainerLayer()
                .setHidden(false)
                .build();
        // The animation makes it visible.
        try (Transaction transaction = new Transaction()) {
            transaction.setAlpha(mContainer, 0f).apply();
        }

        final Follower icon = new Follower();
        icon.content = window.content;
        icon.fit = Fit.CROP_CENTER;
        icon.startAlpha = 0f;
        icon.alphaEnd = 1f - SHAPE_PROGRESS_DURATION;
        icon.startRadius = window.startRadius;
        icon.endRadius = window.endRadius;
        icon.scaleRadius = window.scaleRadius;
        animation.addFollower(mContainer, icon);
        animation.setTargetInsets(view.getIconInsets());
        animation.addEndAction(this::release);
        animation.addRejectedAction(this::giveBack);

        view.loadTallIcon(this::show);
    }

    private void show(Bitmap bitmap) {
        if (mIsReleased || mIsRejected) {
            return;
        }
        mIcon = new SurfaceControl.Builder()
                .setName("Floating icon picture")
                .setCallsite("FloatingIconSurface")
                .setParent(mContainer)
                .setHidden(false)
                .build();
        final RectF content =
                new RectF(mContent.left, mContent.top, mContent.right, mContent.bottom);
        final float scale = content.width() / bitmap.getWidth();
        final Matrix matrix = new Matrix();
        matrix.setScale(scale, scale);
        matrix.postTranslate(content.left, content.centerY() - bitmap.getHeight() * scale / 2f);

        final SurfaceTransaction transaction = new SurfaceTransaction();
        transaction.forSurface(mIcon).setMatrix(matrix);
        try (HardwareBuffer buffer = bitmap.getHardwareBuffer()) {
            transaction.getTransaction().setBuffer(mIcon, buffer);
        }
        // The view stops drawing it in the same frame.
        mView.setDrawnInSurface(true);
        mApplier.scheduleApply(transaction);
    }

    /** Lets the view show the icon, because the layer stays invisible without the animation. */
    private void giveBack() {
        mIsRejected = true;
        mView.setDrawnInSurface(false);
    }

    /** The view shows the original icon again in the frame that applies this transaction. */
    private void release(Transaction transaction) {
        mIsReleased = true;
        // If the animation goes on without SurfaceFlinger, the view draws the icon from here.
        mView.setDrawnInSurface(false);
        if (mIcon != null) {
            transaction.remove(mIcon);
        }
        transaction.remove(mContainer);
    }
}

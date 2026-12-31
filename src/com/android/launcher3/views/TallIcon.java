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
package com.android.launcher3.views;

import static com.android.launcher3.icons.IconNormalizer.ICON_VISIBLE_AREA_FACTOR;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader.TileMode;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.android.launcher3.Utilities;
import com.android.launcher3.icons.BitmapRenderer;

/**
 * A picture of an icon that is as tall as a window with the same width. Its middle is the icon
 * without its shape, and above and below the background goes on. A window that closes into an icon
 * can be shown with it by only cropping and scaling it.
 */
public final class TallIcon {

    private TallIcon() { }

    /** Where the icon is in a view with this size. Around it is space for its shadow. */
    @NonNull
    public static Rect getVisibleBounds(int viewWidth, int viewHeight) {
        final Rect bounds = new Rect(0, 0, viewWidth, viewHeight);
        Utilities.scaleRectAboutCenter(bounds, ICON_VISIBLE_AREA_FACTOR);
        return bounds;
    }

    /**
     * Draws the picture. It is as wide as the visible bounds.
     *
     * @param inset from the view to the bounds of the layers of the icon. It is negative if they
     *              are larger than the view.
     * @param aspectRatio the height of the window for each pixel of its width.
     */
    @WorkerThread
    @NonNull
    static Bitmap draw(@NonNull AdaptiveIconDrawable icon, int viewWidth, int viewHeight,
            int inset, float aspectRatio) {
        final Rect visible = getVisibleBounds(viewWidth, viewHeight);
        final int width = visible.width();
        final int height = Math.max(visible.height(), Math.round(width * aspectRatio));

        final Rect layerBounds = new Rect(0, 0, viewWidth, viewHeight);
        layerBounds.inset(inset, inset);
        layerBounds.offset(-visible.left, (height - visible.height()) / 2 - visible.top);

        final Paint background = createBackground(icon.getBackground(), layerBounds);
        final Drawable foreground = icon.getForeground();
        return BitmapRenderer.createHardwareBitmap(width, height, canvas -> {
            if (background != null) {
                canvas.drawPaint(background);
            }
            if (foreground != null) {
                foreground.setBounds(layerBounds);
                foreground.draw(canvas);
            }
        });
    }

    /** Continues the background with the color it has at its edges. */
    @Nullable
    private static Paint createBackground(@Nullable Drawable background, Rect bounds) {
        if (background == null) {
            return null;
        }
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        if (background instanceof ColorDrawable color) {
            paint.setColor(color.getColor());
            return paint;
        }
        final Bitmap bitmap = BitmapRenderer.createHardwareBitmap(bounds.width(), bounds.height(),
                (Canvas canvas) -> {
                    background.setBounds(0, 0, bounds.width(), bounds.height());
                    background.draw(canvas);
                });
        final BitmapShader shader = new BitmapShader(bitmap, TileMode.CLAMP, TileMode.CLAMP);
        final Matrix matrix = new Matrix();
        matrix.setTranslate(bounds.left, bounds.top);
        shader.setLocalMatrix(matrix);
        paint.setShader(shader);
        return paint;
    }
}

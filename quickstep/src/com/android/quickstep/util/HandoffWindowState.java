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

import android.graphics.Matrix;
import android.graphics.Rect;

import androidx.annotation.NonNull;

/**
 * Where a window is on the screen and how it looks, when a gesture takes over from something else
 * that moved it, such as the animation that opens an app. A {@link TaskViewSimulator} can start
 * from it and move to the place the gesture asks for.
 *
 * The matrix maps the window to the screen and has to be a scale and a translation. The crop and
 * the corner radius are in the coordinates of the window, as {@link TaskViewSimulator} sets them.
 */
public class HandoffWindowState {

    /** Maps the window to the screen. */
    public final Matrix matrix = new Matrix();
    /** The visible part of the window, in the coordinates of the window. */
    public final Rect crop = new Rect();
    /** Corner radius, in the coordinates of the window. */
    public float cornerRadius;
    /** Alpha of the window. */
    public float alpha = 1f;

    public HandoffWindowState() { }

    public HandoffWindowState(@NonNull HandoffWindowState other) {
        set(other);
    }

    /** Copies the values of {@code other}. */
    public void set(@NonNull HandoffWindowState other) {
        matrix.set(other.matrix);
        crop.set(other.crop);
        cornerRadius = other.cornerRadius;
        alpha = other.alpha;
    }

    /**
     * Whether a window can be moved from this state in a straight line: the matrix does not
     * rotate or skew, it scales both ways by the same amount, and the crop is not empty.
     */
    public boolean isUsable() {
        final float[] v = new float[9];
        matrix.getValues(v);
        final float sx = v[Matrix.MSCALE_X];
        final float sy = v[Matrix.MSCALE_Y];
        return sx > 0 && Math.abs(sx - sy) < 1e-3f * sx
                && Math.abs(v[Matrix.MSKEW_X]) < 1e-4f && Math.abs(v[Matrix.MSKEW_Y]) < 1e-4f
                && v[Matrix.MPERSP_0] == 0 && v[Matrix.MPERSP_1] == 0
                && !crop.isEmpty();
    }
}

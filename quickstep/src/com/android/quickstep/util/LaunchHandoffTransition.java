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

import android.content.Context;
import android.os.IBinder;
import android.os.RemoteException;
import android.view.SurfaceControl;
import android.window.IRemoteTransition;
import android.window.IRemoteTransitionFinishedCallback;
import android.window.TransitionInfo;
import android.window.WindowAnimationState;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Wraps the remote transition of an app launch, to let {@link LaunchHandoff} keep the window when
 * a gesture interrupts the launch. Everything else is passed to the wrapped transition as it is.
 */
public class LaunchHandoffTransition extends IRemoteTransition.Stub {

    private final Context mContext;
    private final IRemoteTransition mDelegate;

    // The launch that is playing, if it can be handed off.
    @Nullable
    private volatile LaunchHandoff.Session mSession;
    @Nullable
    private volatile IBinder mToken;

    public LaunchHandoffTransition(@NonNull Context context, @NonNull IRemoteTransition delegate) {
        mContext = context.getApplicationContext();
        mDelegate = delegate;
    }

    @Override
    public void startAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction t,
            IRemoteTransitionFinishedCallback finishCallback) throws RemoteException {
        final LaunchHandoff.Session session = LaunchHandoff.get().beginLaunch(mContext, info);
        if (session == null) {
            // This launch can not be handed off, a gesture does not have to wait for it.
            LaunchHandoff.get().clearExpectedIconLaunch();
        }
        mSession = session;
        mToken = token;
        mDelegate.startAnimation(token, info, t,
                session == null ? finishCallback : session.wrapFinish(finishCallback));
    }

    @Override
    public void mergeAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction t,
            IBinder mergeTarget, IRemoteTransitionFinishedCallback finishCallback)
            throws RemoteException {
        final LaunchHandoff.Session session = mSession;
        if (session != null && mergeTarget == mToken) {
            // Has to be done before the merge finishes the launch.
            LaunchHandoff.get().freezeForMerge(session, info);
        }
        mDelegate.mergeAnimation(token, info, t, mergeTarget, finishCallback);
    }

    @Override
    public void onTransitionConsumed(IBinder token, boolean aborted) throws RemoteException {
        final LaunchHandoff.Session session = mSession;
        if (session != null && token == mToken) {
            // No finish callback follows, the session ends here.
            mSession = null;
            LaunchHandoff.get().onLaunchConsumed(session);
        }
        mDelegate.onTransitionConsumed(token, aborted);
    }

    @Override
    public void takeOverAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction t,
            IRemoteTransitionFinishedCallback finishCallback, WindowAnimationState[] states)
            throws RemoteException {
        mDelegate.takeOverAnimation(token, info, t, finishCallback, states);
    }
}

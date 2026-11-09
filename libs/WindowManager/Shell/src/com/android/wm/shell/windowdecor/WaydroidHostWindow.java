/*
 * Copyright (C) 2026 The Android Open Source Project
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
package com.android.wm.shell.windowdecor;

import static android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;
import static android.view.WindowManager.TRANSIT_CHANGE;

import android.app.ActivityManager.RunningTaskInfo;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemProperties;
import android.util.Slog;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.window.TransitionInfo;
import android.window.TransitionRequestInfo;
import android.window.WindowContainerTransaction;

import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;
import com.android.wm.shell.common.DisplayLayout;
import com.android.wm.shell.common.ShellExecutor;
import com.android.wm.shell.transition.Transitions;

import java.util.HashMap;
import java.util.HashSet;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;

import vendor.waydroid.window.V1_4.IWaydroidWindow;
import vendor.waydroid.window.V1_4.IWaydroidWindowCallback;

/** Bridges host configure events to task layout on Shell's main thread. */
public final class WaydroidHostWindow implements Transitions.TransitionHandler {
    private static final String TAG = "WaydroidHostWindow";
    private static volatile WaydroidHostWindow sInstance;
    private final ShellTaskOrganizer mOrganizer;
    private final DisplayController mDisplays;
    private final ShellExecutor mExecutor;
    private final IntFunction<RunningTaskInfo> mTaskInfoProvider;
    private final Transitions mTransitions;
    private final HashMap<IBinder, Integer> mResizeTransitions = new HashMap<>();
    private final HashSet<Integer> mResizing = new HashSet<>();
    private final ConcurrentHashMap<Integer, Rect> mPending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Integer> mStates = new ConcurrentHashMap<>();
    private volatile IWaydroidWindow mWindow;
    private final Runnable mConnect = this::connect;
    private final IWaydroidWindowCallback mCallback = new IWaydroidWindowCallback.Stub() {
        @Override
        public void configure(int taskId, int width, int height, int states) {
            if (width < 0 || height < 0) return;
            mStates.put(taskId, states);
            // Only the newest configure per task matters during an interactive resize.
            if (mPending.put(taskId, new Rect(0, 0, width, height)) == null) {
                mExecutor.execute(() -> drain(taskId));
            }
        }
    };

    static void init(ShellTaskOrganizer organizer, DisplayController displays,
            ShellExecutor executor, Transitions transitions,
            IntFunction<RunningTaskInfo> taskInfoProvider) {
        // The host may restore multi_windows after Shell initialization. Keep
        // the connection ready on Waydroid; each operation still checks enabled().
        if (sInstance == null && ("waydroid".equals(SystemProperties.get("ro.board.platform"))
                || SystemProperties.getBoolean("persist.waydroid.multi_windows", false))) {
            sInstance = new WaydroidHostWindow(organizer, displays, executor, transitions,
                    taskInfoProvider);
            sInstance.connect();
        }
    }

    private WaydroidHostWindow(ShellTaskOrganizer organizer, DisplayController displays,
            ShellExecutor executor, Transitions transitions,
            IntFunction<RunningTaskInfo> taskInfoProvider) {
        mOrganizer = organizer;
        mDisplays = displays;
        mExecutor = executor;
        mTaskInfoProvider = taskInfoProvider;
        mTransitions = transitions;
    }

    private static boolean enabled() {
        return SystemProperties.getBoolean("persist.waydroid.multi_windows", false)
                && !"Waydroid".equals(SystemProperties.get("waydroid.active_apps", "Waydroid"));
    }

    private void connect() {
        try {
            mWindow = IWaydroidWindow.getService(false /* retry */);
            if (mWindow != null) {
                mWindow.linkToDeath(cookie -> mExecutor.execute(this::disconnected), 0);
                mWindow.setCallback(mCallback);
                Slog.i(TAG, "Connected to host window service");
                return;
            }
        } catch (RemoteException | NoSuchElementException e) {
            mWindow = null;
        }
        disconnected();
    }

    private void disconnected() {
        mWindow = null;
        mStates.clear();
        mExecutor.removeCallbacks(mConnect);
        mExecutor.executeDelayed(mConnect, 1000);
    }

    static void onTaskDecorated(int taskId) {
        if (sInstance != null) {
            sInstance.mExecutor.execute(() -> sInstance.resize(taskId, 0, 0));
        }
    }

    private void resize(int taskId, int width, int height) {
        if (!enabled() || mWindow == null) return;
        final RunningTaskInfo task = getTaskInfo(taskId);
        if (task == null || task.getWindowingMode() != WINDOWING_MODE_FREEFORM) return;
        final DisplayLayout display = mDisplays.getDisplayLayout(task.displayId);
        if (display == null) return;
        final float density = task.configuration.densityDpi / 160f;
        final int defaultMin = Math.max(1, Math.round(task.defaultMinSize * density));
        try {
            mWindow.setTaskConstraints(taskId,
                    task.minWidth > 0 ? task.minWidth : defaultMin,
                    task.minHeight > 0 ? task.minHeight : defaultMin);
        } catch (RemoteException e) {
            disconnected();
            return;
        }
        if (width == 0 || height == 0) return;
        final Rect old = task.configuration.windowConfiguration.getBounds();
        if (old.width() == width && old.height() == height) return;
        // Host position is independent of this backing-canvas position. Keep the
        // entire task inside the canvas to avoid SF clipping and input clamping.
        final int x = Math.max(0, Math.min(old.left, display.width() - width));
        final int y = Math.max(0, Math.min(old.top, display.height() - height));
        final Rect bounds = new Rect(x, y, x + width, y + height);
        try {
            // A transition also relayouts decorations for tasks that are not
            // organized yet. Present the final size immediately, without a
            // scaling animation that would commit intermediate host geometry.
            mResizing.add(taskId);
            final IBinder transition = mTransitions.startTransition(TRANSIT_CHANGE,
                    new WindowContainerTransaction().setBounds(task.token, bounds), this);
            mResizeTransitions.put(transition, taskId);
        } catch (RuntimeException e) {
            mResizing.remove(taskId);
            // A task may disappear between the callback and the WM transaction.
            Slog.w(TAG, "Unable to resize task " + taskId, e);
        }
    }

    private void drain(int taskId) {
        if (mResizing.contains(taskId)) return;
        final Rect size = mPending.remove(taskId);
        if (size != null) resize(taskId, size.width(), size.height());
    }

    private void finishResize(IBinder transition) {
        final Integer taskId = mResizeTransitions.remove(transition);
        if (taskId != null) {
            mResizing.remove(taskId);
            mExecutor.execute(() -> drain(taskId));
        }
    }

    @Override
    public boolean startAnimation(IBinder transition, TransitionInfo info,
            SurfaceControl.Transaction startTransaction,
            SurfaceControl.Transaction finishTransaction,
            Transitions.TransitionFinishCallback finishCallback) {
        for (TransitionInfo.Change change : info.getChanges()) {
            final SurfaceControl leash = change.getLeash();
            final Rect bounds = change.getEndAbsBounds();
            final Point position = change.getEndRelOffset();
            startTransaction.setWindowCrop(leash, bounds.width(), bounds.height())
                    .setPosition(leash, position.x, position.y);
            finishTransaction.setWindowCrop(leash, bounds.width(), bounds.height())
                    .setPosition(leash, position.x, position.y);
        }
        startTransaction.apply();
        finishCallback.onTransitionFinished(null);
        finishResize(transition);
        return true;
    }

    @Override
    public WindowContainerTransaction handleRequest(IBinder transition,
            TransitionRequestInfo request) {
        return null;
    }

    @Override
    public void onTransitionConsumed(IBinder transition, boolean aborted,
            SurfaceControl.Transaction finishTransaction) {
        finishResize(transition);
    }

    private RunningTaskInfo getTaskInfo(int taskId) {
        // Android 16 can create a decoration through a transition before the
        // task is reparented into an organized Desk. Such tasks are absent from
        // ShellTaskOrganizer's map but their decoration has the current token.
        final RunningTaskInfo task = mTaskInfoProvider.apply(taskId);
        return task != null ? task : mOrganizer.getRunningTaskInfo(taskId);
    }

    /** Null means Android owns this task's maximize state. */
    public static Boolean getMaximized(int taskId) {
        if (!enabled() || sInstance == null || sInstance.mWindow == null) return null;
        final Integer states = sInstance.mStates.get(taskId);
        return states == null ? null : (states & 3) != 0;
    }

    static boolean setMode(int taskId, int mode) {
        if (!enabled() || sInstance == null || sInstance.mWindow == null) return false;
        final RunningTaskInfo task = sInstance.getTaskInfo(taskId);
        if (task == null || task.getWindowingMode() != WINDOWING_MODE_FREEFORM) return false;
        try {
            return sInstance.mWindow.setWindowMode(taskId, mode);
        } catch (RemoteException e) {
            sInstance.disconnected();
            return false;
        }
    }

    static boolean beginResize(int taskId, int ctrlType, MotionEvent event) {
        if (!enabled() || sInstance == null || sInstance.mWindow == null
                || !event.isFromSource(InputDevice.SOURCE_MOUSE)
                || (event.getButtonState() & MotionEvent.BUTTON_PRIMARY) == 0) return false;
        try {
            return sInstance.mWindow.beginResize(taskId, ctrlType);
        } catch (RemoteException e) {
            sInstance.disconnected();
            return false;
        }
    }
}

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

import android.os.RemoteException;
import android.os.SystemProperties;
import android.view.InputDevice;
import android.view.MotionEvent;

import java.util.NoSuchElementException;

import vendor.waydroid.window.V1_3.IWaydroidWindow;

/** Lets the host compositor move a seamless window without moving the Android task. */
final class WaydroidCaptionMove {
    private IWaydroidWindow mWindow;
    private boolean mMoving;
    private boolean mPending;
    private float mDownX;
    private float mDownY;

    boolean onMotionEvent(int taskId, MotionEvent event, boolean canStart) {
        return onMotionEvent(taskId, event, canStart, false, 0, null);
    }

    boolean onMotionEvent(int taskId, MotionEvent event, boolean canStart,
            boolean deferUntilMove, int touchSlop, DragPositioningCallback positioning) {
        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mMoving = false;
            mPending = false;
            if (!canStart || !event.isFromSource(InputDevice.SOURCE_MOUSE)
                    || (event.getButtonState() & MotionEvent.BUTTON_PRIMARY) == 0
                    || !SystemProperties.getBoolean("persist.waydroid.multi_windows", false)
                    || "Waydroid".equals(SystemProperties.get("waydroid.active_apps", "Waydroid"))) {
                return false;
            }
            try {
                if (mWindow == null) mWindow = IWaydroidWindow.getService(false /* retry */);
                if (mWindow != null && deferUntilMove) {
                    // A caption button must still receive ordinary clicks. Let
                    // Android start its gesture, but hold its moves until slop.
                    mPending = true;
                    mDownX = event.getRawX();
                    mDownY = event.getRawY();
                } else {
                    mMoving = mWindow != null && mWindow.beginMove(taskId);
                }
            } catch (RemoteException | NoSuchElementException e) {
                mWindow = null;
            }
        } else if (action == MotionEvent.ACTION_MOVE && mPending) {
            if (Math.hypot(event.getRawX() - mDownX, event.getRawY() - mDownY) <= touchSlop) {
                return true;
            }
            mPending = false;
            try {
                mMoving = canStart && mWindow.beginMove(taskId);
            } catch (RemoteException e) {
                mWindow = null;
            }
            if (mMoving) {
                // No Android MOVE was delivered. End at the original point to
                // balance positioning state without moving or snapping the task.
                positioning.onDragPositioningEnd(event.getDisplayId(), mDownX, mDownY);
            }
        }
        final boolean handled = mMoving;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            mMoving = false;
            mPending = false;
        }
        return handled;
    }
}

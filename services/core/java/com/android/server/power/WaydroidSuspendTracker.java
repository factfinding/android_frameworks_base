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

package com.android.server.power;

import com.android.internal.annotations.GuardedBy;

/**
 * Records when Waydroid suspended Android.
 *
 * <p>With no Android window open, PowerManagerService asks the host to suspend
 * Android, and the host freezes the whole container until something resumes
 * it. {@link android.os.SystemClock#uptimeMillis} keeps running meanwhile, so a
 * timeout measured in uptime expires while no Android process can run and
 * fires as soon as the container resumes: an application that was starting a
 * service when Android was frozen is reported as not responding before it
 * could run again. Such timeouts count only the time Android was running.
 */
public final class WaydroidSuspendTracker {
    // A timeout that spans more suspensions than this only expires early.
    private static final int HISTORY = 16;

    private static final Object sLock = new Object();
    @GuardedBy("sLock")
    private static final long[] sStart = new long[HISTORY];
    @GuardedBy("sLock")
    private static final long[] sEnd = new long[HISTORY];
    @GuardedBy("sLock")
    private static int sNext;
    @GuardedBy("sLock")
    private static long sSuspendedSince = -1;

    private WaydroidSuspendTracker() {
    }

    /** Android asks the host to suspend it, at uptime {@code now}. */
    static void suspended(long now) {
        synchronized (sLock) {
            sSuspendedSince = now;
        }
    }

    /** The request to suspend Android returned, at uptime {@code now}. */
    static void resumed(long now) {
        synchronized (sLock) {
            if (sSuspendedSince < 0) {
                return;
            }
            sStart[sNext] = sSuspendedSince;
            sEnd[sNext] = now;
            sNext = (sNext + 1) % HISTORY;
            sSuspendedSince = -1;
        }
    }

    /**
     * Returns the uptime milliseconds between {@code from} and {@code to} that
     * Android was running, that is, not suspended by Waydroid.
     */
    public static long runningMillis(long from, long to) {
        long suspended = 0;
        synchronized (sLock) {
            for (int i = 0; i < HISTORY; i++) {
                suspended += overlap(sStart[i], sEnd[i], from, to);
            }
            if (sSuspendedSince >= 0) {
                suspended += overlap(sSuspendedSince, to, from, to);
            }
        }
        return to - from - suspended;
    }

    private static long overlap(long start, long end, long from, long to) {
        return Math.max(0, Math.min(end, to) - Math.max(start, from));
    }
}

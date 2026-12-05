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

package com.android.server.timezonedetector;

import static com.android.server.SystemTimeZone.TIME_ZONE_CONFIDENCE_HIGH;

import android.annotation.NonNull;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.SystemProperties;
import android.util.Slog;

import com.android.i18n.timezone.ZoneInfoDb;
import com.android.server.AlarmManagerInternal;
import com.android.server.LocalServices;

/**
 * Keeps Android's time zone at the host's under Waydroid.
 *
 * <p>Android runs in a container on the host and shares its clock. The
 * desktop names the host's time zone in {@code persist.waydroid.host_timezone}.
 * While that is set, the device time zone follows it: at boot, within a minute
 * after the host's changes, and right after something else sets another zone.
 * Google's setup wizard, completed or skipped, sets America/Los_Angeles a few
 * minutes after the first boot. Empty leaves the time zone to Android's
 * settings.
 */
final class WaydroidHostTimeZone extends BroadcastReceiver {
    private static final String TAG = "WaydroidHostTimeZone";
    private static final String HOST_PROPERTY = "persist.waydroid.host_timezone";
    private static final String DEVICE_PROPERTY = "persist.sys.timezone";

    private String mRejected = "";

    private WaydroidHostTimeZone() {
    }

    /** Applies the host's time zone now and keeps applying it. */
    static void start(@NonNull Context context, @NonNull Handler handler) {
        WaydroidHostTimeZone receiver = new WaydroidHostTimeZone();
        IntentFilter filter = new IntentFilter(Intent.ACTION_TIME_TICK);
        filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        context.registerReceiver(receiver, filter, null, handler);
        handler.post(receiver::follow);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        follow();
    }

    private void follow() {
        final String zone = SystemProperties.get(HOST_PROPERTY);
        if (zone.isEmpty() || zone.equals(SystemProperties.get(DEVICE_PROPERTY))) {
            return;
        }
        if (!ZoneInfoDb.getInstance().hasTimeZone(zone)) {
            if (!zone.equals(mRejected)) {
                Slog.w(TAG, "Unknown host time zone " + zone);
                mRejected = zone;
            }
            return;
        }
        final AlarmManagerInternal alarm = LocalServices.getService(AlarmManagerInternal.class);
        if (alarm == null) {
            return;
        }
        Slog.i(TAG, "Following the host's time zone " + zone);
        alarm.setTimeZone(zone, TIME_ZONE_CONFIDENCE_HIGH, "Waydroid host time zone");
    }
}

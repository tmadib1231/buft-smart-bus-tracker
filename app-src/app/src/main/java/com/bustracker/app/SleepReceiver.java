package com.bustracker.app;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

/**
 * Strict Sleeping Mode alarm (v2.3.17): 8 PM shutdown and
 * 7 AM resume only. No night sentinel or temporary wake.
 * Admin PIN bypass is session-only in the app process.
 */
public class SleepReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        BusStore.ensureSeedImported(context);
        // v2.3.19: every user (admin too) gets the transition
        // notification once, even with the app closed.
        boolean sleeping = SleepingMode.isSleepHour(
            SleepingMode.dhakaHour(System.currentTimeMillis()));
        SleepingMode.notifyTransitionOnce(context, sleeping);
        if (SleepingMode.isSleeping(context)) {
            LocationService.stop(context);
        } else {
            boolean location = context.checkSelfPermission(
                    Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED
                || context.checkSelfPermission(
                    Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            if (location) LocationService.start(context);
        }
        SleepingMode.scheduleNextTransition(context);
    }
}

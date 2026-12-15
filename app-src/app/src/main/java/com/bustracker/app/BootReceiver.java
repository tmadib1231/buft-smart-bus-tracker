package com.bustracker.app;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

/**
 * Restarts nearby-bus monitoring after a reboot or app update
 * (v2.3.7: whenever location permission is granted — alerts
 * default to ALL buses, so no route selection is required).
 * BOOT_COMPLETED / MY_PACKAGE_REPLACED are exempt from the
 * background foreground-service start restrictions.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            BusStore.ensureSeedImported(context);
            boolean location = context.checkSelfPermission(
                    Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED
                || context.checkSelfPermission(
                    Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            SleepingMode.scheduleNextTransition(context);
            if (location) LocationService.start(context);
        }
    }
}

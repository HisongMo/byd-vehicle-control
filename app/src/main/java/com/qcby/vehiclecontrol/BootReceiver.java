package com.qcby.vehiclecontrol;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        SettingsStore.Monitor monitor = new SettingsStore(context).monitor();
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()) && monitor.atBoot();
        boolean updated = Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction()) && monitor.ready();
        if (boot || updated) ProximityService.sync(context);
    }
}

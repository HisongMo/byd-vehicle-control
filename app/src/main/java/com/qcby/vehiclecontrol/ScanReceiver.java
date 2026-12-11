package com.qcby.vehiclecontrol;

import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.util.ArrayList;

public final class ScanReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (ProximityService.RECHECK_ACTION.equals(intent.getAction())) {
            ProximityService.recheck(context);
            return;
        }
        if (!ProximityService.SCAN_ACTION.equals(intent.getAction())
                || !new SettingsStore(context).monitor().ready()
                || !BluetoothAccess.canMonitor(context)) return;
        ArrayList<ScanResult> results = intent.getParcelableArrayListExtra(
                BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT);
        int error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0);
        Intent service = new Intent(context, ProximityService.class).setAction(ProximityService.SCAN_ACTION);
        service.putParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, results);
        service.putExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, error);
        try {
            context.startForegroundService(service);
        } catch (IllegalStateException | SecurityException blocked) {
            ProximityService.reading = new ProximityService.Reading(false, "", null,
                    "系统限制后台启动，请打开应用并允许锁屏后台运行", "");
        }
    }
}

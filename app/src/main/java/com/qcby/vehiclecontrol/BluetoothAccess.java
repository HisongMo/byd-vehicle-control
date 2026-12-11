package com.qcby.vehiclecontrol;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@SuppressLint("MissingPermission")
final class BluetoothAccess {
    record Vehicle(String address, String name, Integer rssi) {}

    static BluetoothAdapter adapter(Context context) {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        return manager == null ? null : manager.getAdapter();
    }

    static String[] permissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION};
    }

    static boolean permitted(Context context) {
        for (String permission : permissions()) {
            if (!granted(context, permission)) return false;
        }
        return true;
    }

    static boolean canMonitor(Context context) {
        return permitted(context) && (Build.VERSION.SDK_INT < 29 || Build.VERSION.SDK_INT >= 31
                || granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION));
    }

    static boolean granted(Context context, String permission) {
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    static List<Vehicle> paired(Context context) {
        List<Vehicle> devices = new ArrayList<>();
        BluetoothAdapter adapter = adapter(context);
        if (!permitted(context) || adapter == null) return devices;
        try {
            for (BluetoothDevice device : adapter.getBondedDevices()) {
                devices.add(new Vehicle(device.getAddress(), name(device, null), null));
            }
        } catch (SecurityException ignored) {
            return devices;
        }
        devices.sort(Comparator.comparing(Vehicle::name).thenComparing(Vehicle::address));
        return devices;
    }

    static Vehicle fromScan(ScanResult result) {
        BluetoothDevice device = result.getDevice();
        String advertised = result.getScanRecord() == null ? null : result.getScanRecord().getDeviceName();
        return new Vehicle(device.getAddress(), name(device, advertised), result.getRssi());
    }

    private static String name(BluetoothDevice device, String advertised) {
        try {
            String name = device.getName();
            if (name != null && !name.trim().isEmpty()) return name;
        } catch (SecurityException ignored) {
            // Advertisement names work even if the paired name is unavailable.
        }
        return advertised == null || advertised.trim().isEmpty() ? "未命名设备" : advertised;
    }
}

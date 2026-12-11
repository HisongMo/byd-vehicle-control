package com.qcby.vehiclecontrol;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.AlarmManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

@SuppressLint("MissingPermission")
public final class ProximityService extends Service {
    static final String SCAN_ACTION = "com.qcby.vehiclecontrol.BLUETOOTH_SCAN";
    static final String RECHECK_ACTION = "com.qcby.vehiclecontrol.BLUETOOTH_RECHECK";
    private static final String CHANNEL = "vehicle_monitor";
    private static final int NOTIFICATION = 42;
    private static volatile ProximityService active;

    record Reading(boolean running, String address, Integer rssi, String detail, String lastAction) {}

    static volatile Reading reading = new Reading(false, "", null, "后台自动控车未运行", "");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::maintainScan;
    private final ScanRecovery scanRecovery = new ScanRecovery();
    private SettingsStore store;
    private SettingsStore.Monitor config;
    private ProximityLogic logic;
    private BluetoothLeScanner scanner;
    private PendingIntent scanIntent;
    private PowerManager.WakeLock cpu;
    private long wakeUntil;
    private volatile int session;
    private volatile long actionSequence;
    private boolean pending;
    private boolean foregroundStarted;
    private long retryAfter;
    private long nextRecheck;
    private String lastAction = "";

    static boolean sync(Context context) {
        Intent intent = new Intent(context, ProximityService.class);
        if (!new SettingsStore(context).monitor().ready() || !BluetoothAccess.canMonitor(context)) {
            cancelRecovery(context);
            context.stopService(intent);
            return false;
        }
        scheduleRecovery(context, 60_000);
        try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
            return true;
        } catch (IllegalStateException | SecurityException e) {
            return false;
        }
    }

    static void recheck(Context context) {
        if (!new SettingsStore(context).monitor().ready() || !BluetoothAccess.canMonitor(context)) {
            sync(context);
            return;
        }
        ProximityService service = active;
        if (service == null || service.config == null) {
            if (!sync(context)) {
                reading = new Reading(false, "", null,
                        "系统阻止自动恢复，请允许自启动和后台运行后打开应用", "");
            }
            return;
        }
        service.holdCpu(7_000);
        service.nextRecheck = 0;
        service.handler.removeCallbacks(service.tick);
        service.maintainScan();
    }

    private static PendingIntent recoveryIntent(Context context) {
        Intent delivery = new Intent(context, ScanReceiver.class).setAction(RECHECK_ACTION);
        return PendingIntent.getBroadcast(context, 44, delivery,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void scheduleRecovery(Context context, long delay) {
        context.getSystemService(AlarmManager.class).setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay,
                recoveryIntent(context));
    }

    private static void cancelRecovery(Context context) {
        context.getSystemService(AlarmManager.class).cancel(recoveryIntent(context));
    }

    @Override public void onCreate() {
        super.onCreate();
        store = new SettingsStore(this);
        cpu = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                "com.qcby.vehiclecontrol:proximity");
        cpu.setReferenceCounted(false);
        active = this;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "后台车辆感应",
                    NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        SettingsStore.Monitor next = store.monitor();
        if (!next.ready() || !BluetoothAccess.canMonitor(this)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        boolean changed = !next.equals(config);
        if (changed) {
            session++;
            pending = false;
            stopScan();
            config = next;
            logic = new ProximityLogic(next.near(), next.far(), next.cooldownSeconds(),
                    next.autoUnlock(), next.autoLock());
            scanRecovery.reset();
            retryAfter = 0;
            lastAction = "";
        }
        String message = "正在监测 " + config.name();
        try {
            if (!foregroundStarted || changed) {
                startForeground(NOTIFICATION, notification(message));
                foregroundStarted = true;
            }
        } catch (SecurityException e) {
            publish(false, null, "蓝牙权限不足，后台服务无法启动");
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        holdCpu(7_000);
        handler.removeCallbacks(tick);
        maintainScan();
        if (intent != null && SCAN_ACTION.equals(intent.getAction())) {
            int error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0);
            if (error != 0) scanFailed();
            else {
                List<ScanResult> results = intent.getParcelableArrayListExtra(
                        BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT);
                if (results != null) {
                    for (ScanResult result : results) {
                        if (result != null && config.address().equals(result.getDevice().getAddress())
                                && SystemClock.elapsedRealtimeNanos() - result.getTimestampNanos()
                                <= ScanRecovery.SIGNAL_TIMEOUT_MILLIS * 1_000_000L) accept(result);
                    }
                }
            }
        }
        return START_STICKY;
    }

    private void maintainScan() {
        if (!config.equals(store.monitor()) || !BluetoothAccess.canMonitor(this)) {
            stopSelf();
            return;
        }
        if (pending) holdCpu(30_000);
        BluetoothAdapter adapter = BluetoothAccess.adapter(this);
        long now = SystemClock.elapsedRealtime();
        scheduleRecheck(now);
        try {
            if (adapter == null || !adapter.isEnabled()) {
                stopScan();
                scanRecovery.reset();
                logic.signalLost();
                publish(true, null, "等待开启蓝牙");
            } else if (scanIntent == null && now >= retryAfter) {
                startScan(adapter);
            } else if (scanIntent != null) {
                if (scanRecovery.missing(now)) {
                    logic.signalLost();
                    publish(true, null, pending ? "蓝牙信号丢失，正在核对操作结果"
                            : "尚未发现车辆，持续扫描中");
                }
                if (!pending && scanRecovery.restartDue(now)) {
                    stopScan();
                    startScan(adapter);
                }
            }
        } catch (IllegalStateException | SecurityException e) {
            scanFailed();
        }
        handler.postDelayed(tick, 1_000);
    }

    private void startScan(BluetoothAdapter adapter) {
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            scanFailed();
            return;
        }
        scanRecovery.started(SystemClock.elapsedRealtime());
        ScanFilter filter = new ScanFilter.Builder().setDeviceAddress(config.address()).build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0).build();
        Intent delivery = new Intent(this, ScanReceiver.class).setAction(SCAN_ACTION);
        scanIntent = PendingIntent.getBroadcast(this, 43, delivery,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));
        int error = scanner.startScan(Collections.singletonList(filter), settings, scanIntent);
        if (error != 0 && error != ScanCallback.SCAN_FAILED_ALREADY_STARTED) {
            scanFailed();
            return;
        }
        publish(true, null, "尚未发现车辆，持续扫描中");
    }

    private void accept(ScanResult result) {
        holdCpu(5_000);
        long now = SystemClock.elapsedRealtime();
        if (scanRecovery.missing(now)) logic.signalLost();
        scanRecovery.seen(now);
        int rssi = result.getRssi();
        if (pending) {
            publish(true, rssi, "正在处理自动控车，请等待结果");
            return;
        }
        if (VehicleApi.manualInProgress.get()) {
            publish(true, rssi, "手动控车进行中，自动控车等待");
            return;
        }
        ProximityLogic.Crossing event = logic.observe(rssi, now);
        if (event != null) send(event);
        else publish(true, rssi, signalDetail(rssi, now));
    }

    private String signalDetail(int rssi, long now) {
        ProximityLogic.Crossing zone = rssi >= config.near() ? ProximityLogic.Crossing.NEAR
                : rssi <= config.far() ? ProximityLogic.Crossing.FAR : null;
        if (zone == null) return "处于靠近与远离阈值之间";
        if (zone == ProximityLogic.Crossing.NEAR && !config.autoUnlock()) return "靠近自动解锁已关闭";
        if (zone == ProximityLogic.Crossing.FAR && !config.autoLock()) return "远离自动锁车已关闭";
        long cooldown = logic.cooldownSeconds(now);
        if (cooldown > 0) return "操作冷却中，还需 " + cooldown + " 秒";
        if (logic.handled(zone)) {
            return zone == ProximityLogic.Crossing.NEAR ? "本次靠近已处理，远离后可再次触发"
                    : "本次远离已处理，靠近后可再次触发";
        }
        return zone == ProximityLogic.Crossing.NEAR ? "已达到靠近阈值，正在确认稳定信号"
                : "已达到远离阈值，正在确认稳定信号";
    }

    private void send(ProximityLogic.Crossing event) {
        pending = true;
        holdCpu(30_000);
        int run = session;
        long sequence = ++actionSequence;
        SettingsStore.Monitor selection = config;
        long manual = VehicleApi.manualRequests.get();
        VehicleApi.Action action = event == ProximityLogic.Crossing.FAR ? VehicleApi.Action.LOCK
                : VehicleApi.Action.UNLOCK;
        lastAction = actionFeedback(action, "正在读取车况");
        publish(true, reading.rssi(), "正在处理自动控车，请等待结果");
        VehicleApi.IO.execute(() -> {
            boolean controlStarted = false;
            try {
                VehicleApi.Endpoint endpoint = store.endpoint();
                if (!current(run, sequence, selection, endpoint, manual)) throw new IOException("设置或手动操作已变更。");
                VehicleStatus status = VehicleApi.status(endpoint);
                Double speed = status.number("speed");
                if (speed == null || speed != 0.0) throw new IOException("车速无法确认为 0。");
                if (!current(run, sequence, selection, endpoint, manual)) throw new IOException("设置或手动操作已变更。");
                Integer signal = reading.rssi();
                if (signal == null || (event == ProximityLogic.Crossing.NEAR && signal < selection.near())
                        || (event == ProximityLogic.Crossing.FAR && signal > selection.far())) {
                    throw new IOException("蓝牙信号已变化。");
                }
                controlStarted = true;
                VehicleApi.control(endpoint, action, status,
                        () -> current(run, sequence, selection, endpoint, manual),
                        progress -> handler.post(() -> showAction(run, sequence, action, progress)),
                        outcome -> handler.post(() -> finishAction(run, sequence, action,
                                outcome.message(), event, false)));
            } catch (IOException e) {
                boolean retryable = !controlStarted;
                handler.post(() -> finishAction(run, sequence, action, e.getMessage(), event, retryable));
            }
        });
    }

    private void showAction(int run, long sequence, VehicleApi.Action action, String result) {
        if (run != session || sequence != actionSequence) return;
        lastAction = actionFeedback(action, result);
        publish(true, reading.rssi(), reading.detail());
        getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(lastAction));
    }

    private String actionFeedback(VehicleApi.Action action, String result) {
        String time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM)
                .format(new java.util.Date());
        return "最近反馈 " + time + "\n" + action.label + " · " + result;
    }

    private void finishAction(int run, long sequence, VehicleApi.Action action, String result,
                              ProximityLogic.Crossing event, boolean retryable) {
        if (run != session || sequence != actionSequence) return;
        pending = false;
        releaseCpu();
        if (retryable) {
            logic.retryBeforeCommand(event, SystemClock.elapsedRealtime());
            result += "，5 秒后重新检查车况";
        }
        Integer signal = reading.rssi();
        publish(true, signal, signal == null ? "等待车辆蓝牙信号"
                : signalDetail(signal, SystemClock.elapsedRealtime()));
        showAction(run, sequence, action, result);
    }

    private boolean current(int run, long sequence, SettingsStore.Monitor selection, VehicleApi.Endpoint endpoint,
                            long manual) throws IOException {
        return session == run && sequence == actionSequence && !VehicleApi.manualInProgress.get()
                && selection.equals(store.monitor()) && endpoint.equals(store.endpoint())
                && manual == VehicleApi.manualRequests.get();
    }

    private void publish(boolean running, Integer rssi, String detail) {
        reading = new Reading(running, config == null ? "" : config.address(), rssi, detail, lastAction);
    }

    private void scanFailed() {
        stopScan();
        scanRecovery.reset();
        logic.signalLost();
        holdCpu(15_000);
        retryAfter = SystemClock.elapsedRealtime() + 12_000;
        publish(true, null, "蓝牙扫描暂不可用，正在等待重试");
    }

    private void stopScan() {
        BluetoothLeScanner currentScanner = scanner;
        PendingIntent currentIntent = scanIntent;
        scanner = null;
        scanIntent = null;
        if (currentScanner != null && currentIntent != null) {
            try {
                currentScanner.stopScan(currentIntent);
            } catch (IllegalStateException | SecurityException ignored) {
                // Bluetooth may have switched off while the service was stopping.
            }
        }
    }

    private void holdCpu(long duration) {
        long now = SystemClock.elapsedRealtime();
        long deadline = now + duration;
        if (!cpu.isHeld() || deadline > wakeUntil) {
            wakeUntil = deadline;
            cpu.acquire(duration);
        }
    }

    private void releaseCpu() {
        if (cpu.isHeld()) cpu.release();
        wakeUntil = 0;
    }

    private void scheduleRecheck(long now) {
        if (now < nextRecheck) return;
        nextRecheck = now + 60_000;
        scheduleRecovery(this, 60_000);
    }

    private Notification notification(String body) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent launch = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return builder.setSmallIcon(R.drawable.ic_scan).setContentTitle("车控助手 · 后台感应")
                .setContentText(body).setStyle(new Notification.BigTextStyle().bigText(body))
                .setContentIntent(launch).setOnlyAlertOnce(true).setOngoing(true).build();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (store.monitor().ready() && BluetoothAccess.canMonitor(this)) {
            scheduleRecovery(this, 5_000);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        session++;
        if (active == this) active = null;
        handler.removeCallbacksAndMessages(null);
        if (store.monitor().ready() && BluetoothAccess.canMonitor(this)) {
            scheduleRecovery(this, 10_000);
        } else {
            cancelRecovery(this);
        }
        stopScan();
        releaseCpu();
        stopForeground(STOP_FOREGROUND_REMOVE);
        reading = new Reading(false, "", null, "后台自动控车未运行", lastAction);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}

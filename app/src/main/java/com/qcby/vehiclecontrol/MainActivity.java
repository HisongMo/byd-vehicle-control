package com.qcby.vehiclecontrol;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;

import static com.qcby.vehiclecontrol.Ui.*;

@SuppressLint("MissingPermission")
public final class MainActivity extends Activity {
    private static final int OVERVIEW = 0;
    private static final int BLUETOOTH = 1;
    private static final int CONFIGURATION = 2;
    private static final int ACCOUNT_SETTINGS = 3;
    private static final int AUTOMATION_SETTINGS = 4;
    private static final int SCAN_PERMISSION = 10;
    private static final int MONITOR_PERMISSION = 11;
    private static final int LOCATION_PERMISSION = 12;
    private static final int NOTIFY_PERMISSION = 13;
    private static final int TURN_ON_BLUETOOTH = 14;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<String, BluetoothAccess.Vehicle> nearby = new LinkedHashMap<>();
    private final Runnable stopDiscovery = this::endScan;
    private final Runnable heartbeat = this::tick;
    private SettingsStore settings;
    private Ui ui;
    private LinearLayout root;
    private LinearLayout navigation;
    private ScrollView scroll;
    private TextView indicator;
    private LinearLayout accountForm;
    private LinearLayout automationForm;
    private OnBackInvokedCallback settingsBack;
    private TextView serviceState;
    private TextView signalValue;
    private TextView signalDetail;
    private TextView discoveryButton;
    private TextView discoveryDetail;
    private LinearLayout discoveryList;
    private BluetoothLeScanner discoveryScanner;
    private ScanCallback discoveryCallback;
    private boolean nearbyChanged;
    private String scanMessage = "尚未扫描";
    private int page;
    private VehicleStatus vehicle;
    private boolean refreshing;
    private boolean sending;
    private boolean checking;
    private boolean foreground;
    private String refreshError = "";
    private String actionMessage = "";
    private boolean actionFailed;
    private volatile int apiRevision;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        settings = new SettingsStore(this);
        ui = new Ui(this);
        page = saved == null ? OVERVIEW : saved.getInt("page", OVERVIEW);
        root = ui.column();
        root.setBackgroundColor(BACKGROUND);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets keyboard = insets.getInsets(WindowInsets.Type.ime());
                root.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, keyboard.bottom));
                if (navigation != null) navigation.setVisibility(keyboard.bottom > bars.bottom || isSecondaryPage() ? View.GONE : View.VISIBLE);
                return WindowInsets.CONSUMED;
            });
        }
        setContentView(root);
        addHeader();
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        navigation = ui.row();
        navigation.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
        navigation.setBackgroundColor(PANEL);
        root.addView(navigation, new LinearLayout.LayoutParams(-1, -2));
        showPage(page);
    }

    private boolean openingLegacyKey;

    @Override protected void onResume() {
        super.onResume();
        openingLegacyKey = false;
        setTaskHidden(false);
        if (com.qcby.vehiclecontrol.legacy.WatchQrManager.isResumeNeeded(this)) {
            openingLegacyKey = true;
            startActivity(new Intent(this, com.qcby.vehiclecontrol.legacy.LegacyKeyActivity.class));
            return;
        }
        foreground = true;
        if (settings.monitor().ready()) ProximityService.sync(this);
        if (page == BLUETOOTH) render(false);
        handler.removeCallbacks(heartbeat);
        tick();
        if (page == OVERVIEW && settings.apiConfigured()) refreshStatus();
    }

    @Override protected void onPause() {
        foreground = false;
        if (!openingLegacyKey && !com.qcby.vehiclecontrol.legacy.WatchQrManager.isResumeNeeded(this)) {
            setTaskHidden(true);
        }
        endScan();
        handler.removeCallbacks(heartbeat);
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("page", page);
    }

    private void setTaskHidden(boolean hidden) {
        ActivityManager manager = getSystemService(ActivityManager.class);
        try {
            for (ActivityManager.AppTask task : manager.getAppTasks()) {
                if (task.getTaskInfo().id == getTaskId()) {
                    task.setExcludeFromRecents(hidden);
                    break;
                }
            }
        } catch (SecurityException | IllegalArgumentException ignored) {
            // The task may have already been removed by the system.
        }
    }

    private boolean isSecondaryPage() {
        return page == ACCOUNT_SETTINGS || page == AUTOMATION_SETTINGS;
    }

    private void updateSettingsBack() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (isSecondaryPage() && settingsBack == null) {
            settingsBack = () -> showPage(CONFIGURATION);
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, settingsBack);
        } else if (!isSecondaryPage() && settingsBack != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(settingsBack);
            settingsBack = null;
        }
    }

    @Override public void onBackPressed() {
        if (isSecondaryPage()) showPage(CONFIGURATION);
        else super.onBackPressed();
    }

    private void addHeader() {
        LinearLayout header = ui.row();
        header.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(12));
        LinearLayout brand = ui.row();
        View mark = ui.icon("car", ACCENT);
        mark.setBackground(ui.background(0xff2b2927, 0, 11));
        mark.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        brand.addView(mark, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)));
        ui.space(brand, 10);
        brand.addView(ui.text("车控助手", 19, TEXT, true));
        header.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        indicator = ui.text("", 12, MUTED, true);
        indicator.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
        header.addView(indicator);
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));
    }

    private void showPage(int next) {
        if (page != next && isSecondaryPage()) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0);
            View focused = getCurrentFocus();
            if (focused != null) focused.clearFocus();
        }
        if (page == BLUETOOTH && next != BLUETOOTH) endScan();
        page = next;
        navigation.removeAllViews();
        tab(OVERVIEW, "overview", "总览");
        tab(BLUETOOTH, "bluetooth", "蓝牙");
        tab(CONFIGURATION, "settings", "设置");
        navigation.setVisibility(isSecondaryPage() ? View.GONE : View.VISIBLE);
        updateSettingsBack();
        render(false);
        if (foreground && page == OVERVIEW && settings.apiConfigured()) refreshStatus();
    }

    private void tab(int destination, String icon, String label) {
        boolean active = destination == page || (destination == CONFIGURATION && isSecondaryPage());
        int color = active ? ACCENT : MUTED;
        LinearLayout item = ui.column();
        item.setGravity(Gravity.CENTER);
        item.setMinimumHeight(ui.dp(56));
        item.setPadding(0, ui.dp(6), 0, ui.dp(5));
        item.addView(ui.icon(icon, color), new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
        ui.gap(item, 4);
        TextView caption = ui.text(label, 12, color, active);
        caption.setGravity(Gravity.CENTER);
        item.addView(caption);
        item.setContentDescription(label);
        item.setSelected(active);
        ui.interactive(item, active ? 0xff302d29 : PANEL, 0, 13, () -> showPage(destination));
        navigation.addView(item, new LinearLayout.LayoutParams(0, -2, 1));
        if (destination != CONFIGURATION) ui.space(navigation, 5);
    }

    private void render(boolean preserveScroll) {
        int offset = preserveScroll ? scroll.getScrollY() : 0;
        scroll.removeAllViews();
        View body = switch (page) {
            case BLUETOOTH -> bluetoothPage();
            case CONFIGURATION -> settingsPage();
            case ACCOUNT_SETTINGS -> {
                if (accountForm == null) accountForm = accountSettingsPage();
                yield accountForm;
            }
            case AUTOMATION_SETTINGS -> {
                if (automationForm == null) automationForm = automationSettingsPage();
                yield automationForm;
            }
            default -> overviewPage();
        };
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        scroll.post(() -> scroll.scrollTo(0, offset));
        updateIndicator();
        updateLive();
    }

    private LinearLayout pageBody() {
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(22));
        return body;
    }

    private void updateIndicator() {
        boolean active = settings.apiConfigured();
        indicator.setText(active ? "账号已登录" : "账号未登录");
        indicator.setTextColor(active ? GREEN : MUTED);
        indicator.setBackground(ui.background(active ? 0xff203a35 : 0xff212d36, 0, 14));
    }

    private LinearLayout overviewPage() {
        LinearLayout body = pageBody();
        LinearLayout heading = ui.row();
        LinearLayout summary = ui.column();
        summary.addView(ui.text("车辆总览", 29, TEXT, true));
        ui.gap(summary, 7);
        summary.addView(ui.text(statusTime(), 13, MUTED, false));
        heading.addView(summary, new LinearLayout.LayoutParams(0, -2, 1));
        TextView refresh = ui.button(refreshing ? "刷新中" : "刷新车况", true, this::refreshStatus);
        refresh.setEnabled(!refreshing && !sending);
        heading.addView(refresh);
        body.addView(heading);
        ui.gap(body, 18);
        if (!settings.apiConfigured()) {
            body.addView(ui.button("登录账号以连接车辆", false, () -> showPage(ACCOUNT_SETTINGS)));
            ui.gap(body, 12);
        }
        if (!refreshError.isEmpty()) {
            body.addView(ui.text(refreshError, 13, ERROR, false));
            ui.gap(body, 12);
        }
        if (vehicle != null) {
            java.util.List<String> warnings = vehicle.warnings();
            if (!warnings.isEmpty()) {
                LinearLayout banner = ui.card();
                banner.setBackground(ui.background(0xff392b23, 0xff8c623e, 16));
                banner.addView(ui.text("最近上报的车辆提醒", 14, ACCENT, true));
                ui.gap(banner, 8);
                banner.addView(ui.text(String.join("\n", warnings), 15, TEXT, false));
                banner.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                body.addView(banner);
                ui.gap(body, 14);
            }
        }
        body.addView(energyCard());
        ui.gap(body, 23);
        section(body, "车辆控制");
        LinearLayout first = ui.row();
        ui.split(first, actionCard(VehicleApi.Action.UNLOCK, "unlock", ACCENT),
                actionCard(VehicleApi.Action.LOCK, "lock", TEXT), 10);
        body.addView(first);
        ui.gap(body, 10);
        LinearLayout second = ui.row();
        second.addView(actionCard(VehicleApi.Action.POWER_OFF_LOCK, "power", ERROR),
                new LinearLayout.LayoutParams(-1, -2));
        body.addView(second);
        if (!actionMessage.isEmpty()) {
            ui.gap(body, 10);
            body.addView(ui.text(actionMessage, 13,
                    sending || checking ? MUTED : actionFailed ? ERROR : GREEN, false));
        }
        ui.gap(body, 23);
        section(body, "行驶与充电");
        LinearLayout data = ui.card();
        metric(data, "总里程", reading("totalMileage", " km"), true);
        metric(data, "最近 50 公里平均能耗", vehicle == null ? "—" : vehicle.recentConsumption(), true);
        metric(data, "累计平均能耗", reading("totalConsumption", "").replace(" · ", "\n"), true);
        metric(data, "充电功率", reading("chargingPower", " kW"), true);
        metric(data, "充电剩余时间", vehicle == null ? "—" : vehicle.chargeTime(), false);
        body.addView(data);
        return body;
    }

    private String statusTime() {
        if (vehicle == null) return "尚未刷新车况";
        Long timestamp = vehicle.reportedAt();
        if (timestamp != null) return "车辆上报于 " + DateFormat.getDateTimeInstance(
                DateFormat.SHORT, DateFormat.MEDIUM).format(new Date(timestamp));
        return "查询于 " + DateFormat.getTimeInstance(DateFormat.MEDIUM).format(new Date(vehicle.receivedAt));
    }

    private LinearLayout energyCard() {
        LinearLayout card = ui.card();
        GradientDrawable fill = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff1f3437, PANEL, 0xff17212a});
        fill.setCornerRadius(ui.dp(21));
        fill.setStroke(ui.dp(1), EDGE);
        card.setBackground(fill);
        LinearLayout dashboard = ui.row();
        LinearLayout main = ui.column();
        main.addView(ui.text("当前电量", 14, GREEN, true));
        ui.gap(main, 7);
        main.addView(ui.text(reading("elecPercent", "%"), 52, TEXT, true));
        ui.gap(main, 7);
        main.addView(ui.text("油量  " + reading("oilPercent", "%"), 15, MUTED, false));
        dashboard.addView(main, new LinearLayout.LayoutParams(0, -2, 1));
        Double charge = vehicle == null ? null : vehicle.number("elecPercent");
        dashboard.addView(ui.gauge(charge), new LinearLayout.LayoutParams(ui.dp(116), ui.dp(116)));
        card.addView(dashboard);
        ui.gap(card, 13);
        ui.divider(card);
        ui.gap(card, 13);
        LinearLayout range = ui.row();
        ui.split(range, valueBlock("纯电续航", reading("evEndurance", " km")),
                valueBlock("燃油续航", reading("oilEndurance", " km")), 12);
        card.addView(range);
        return card;
    }

    private LinearLayout valueBlock(String label, String value) {
        LinearLayout block = ui.column();
        block.addView(ui.text(label, 13, MUTED, false));
        ui.gap(block, 5);
        block.addView(ui.text(value, 23, TEXT, true));
        return block;
    }

    private View actionCard(VehicleApi.Action action, String icon, int color) {
        LinearLayout tile = ui.row();
        tile.setMinimumHeight(ui.dp(61));
        tile.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        View glyph = ui.icon(icon, color);
        tile.addView(glyph, new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
        ui.space(tile, 8);
        tile.addView(ui.text(action.label, 15, TEXT, true));
        ui.interactive(tile, PANEL, EDGE, 14, () -> send(action));
        tile.setContentDescription(action.label);
        tile.setEnabled(!sending);
        tile.setAlpha(sending ? 0.65f : 1);
        return tile;
    }

    private String reading(String field, String unit) {
        return vehicle == null ? "—" : vehicle.reading(field, unit);
    }

    private void metric(LinearLayout layout, String label, String value, boolean separator) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.TOP);
        row.setPadding(0, ui.dp(10), 0, ui.dp(10));
        row.addView(ui.text(label, 14, MUTED, false), new LinearLayout.LayoutParams(0, -2, 1));
        ui.space(row, 10);
        TextView data = ui.text(value, 14, TEXT, true);
        data.setGravity(Gravity.END);
        row.addView(data, new LinearLayout.LayoutParams(0, -2, 1));
        layout.addView(row);
        if (separator) ui.divider(layout);
    }

    private void refreshStatus() {
        if (refreshing || sending) return;
        VehicleApi.Endpoint endpoint = currentEndpoint();
        if (endpoint == null) return;
        int revision = apiRevision;
        refreshing = true;
        refreshError = "";
        render(true);
        VehicleApi.IO.execute(() -> {
            try {
                VehicleStatus result = VehicleApi.status(endpoint);
                runOnUiThread(() -> finishRefresh(revision, result, ""));
            } catch (IOException e) {
                runOnUiThread(() -> finishRefresh(revision, null, e.getMessage()));
            }
        });
    }

    private void finishRefresh(int revision, VehicleStatus result, String error) {
        if (isDestroyed() || apiRevision != revision) return;
        refreshing = false;
        refreshError = result != null && !updateVehicle(result) ? "接口未返回更新的车辆状态。" : error;
        if (page == OVERVIEW) render(true);
    }

    private void send(VehicleApi.Action action) {
        if (sending) return;
        VehicleApi.Endpoint endpoint = currentEndpoint();
        if (endpoint == null) return;
        if (!VehicleApi.manualInProgress.compareAndSet(false, true)) {
            toast("已有车控指令正在发送。");
            return;
        }
        long request = VehicleApi.manualRequests.incrementAndGet();
        int revision = apiRevision;
        VehicleStatus before = vehicle;
        sending = true;
        checking = false;
        actionMessage = "正在发送 " + action.label;
        actionFailed = false;
        render(true);
        VehicleApi.IO.execute(() -> {
            try {
                VehicleApi.control(endpoint, action, before,
                        () -> request == VehicleApi.manualRequests.get() && revision == apiRevision
                                && endpoint.equals(settings.endpoint()),
                        progress -> runOnUiThread(() -> showChecking(revision, request, action, progress)),
                        result -> runOnUiThread(() -> finishSend(revision, request, action, result)));
            } catch (IOException e) {
                VehicleApi.ControlResult result = new VehicleApi.ControlResult(false, e.getMessage(), null);
                runOnUiThread(() -> finishSend(revision, request, action, result));
            } finally {
                VehicleApi.manualInProgress.set(false);
            }
        });
    }

    private void showChecking(int revision, long request, VehicleApi.Action action, String message) {
        if (isDestroyed() || apiRevision != revision || request != VehicleApi.manualRequests.get()) return;
        sending = false;
        checking = true;
        actionMessage = action.label + " · " + message;
        if (page == OVERVIEW) render(true);
    }

    private void finishSend(int revision, long request, VehicleApi.Action action, VehicleApi.ControlResult result) {
        if (isDestroyed() || request != VehicleApi.manualRequests.get()) return;
        sending = false;
        checking = false;
        if (apiRevision == revision) {
            actionMessage = action.label + " · " + result.message();
            actionFailed = !result.confirmed();
            if (result.status() != null && updateVehicle(result.status())) {
                refreshError = "";
            }
        }
        if (page == OVERVIEW) render(true);
    }

    private boolean updateVehicle(VehicleStatus result) {
        Long displayed = vehicle == null ? null : vehicle.reportedAt();
        Long incoming = result.reportedAt();
        if (displayed != null && (incoming == null || incoming < displayed)) return false;
        vehicle = result;
        return true;
    }

    private VehicleApi.Endpoint currentEndpoint() {
        try {
            return settings.endpoint();
        } catch (IOException e) {
            toast(e.getMessage());
            showPage(ACCOUNT_SETTINGS);
            return null;
        }
    }

    private LinearLayout bluetoothPage() {
        LinearLayout body = pageBody();
        title(body, "蓝牙设备");
        SettingsStore.Monitor bound = settings.monitor();
        LinearLayout signal = ui.card();
        signal.addView(ui.text(bound.address().isEmpty() ? "未绑定车辆" : bound.name(), 20, TEXT, true));
        ui.gap(signal, 6);
        signal.addView(ui.text(bound.address().isEmpty() ? "从已配对或附近设备中选择车辆" : bound.address(),
                13, MUTED, false));
        ui.gap(signal, 13);
        signalValue = ui.text("— dBm", 36, GREEN, true);
        signal.addView(signalValue);
        ui.gap(signal, 5);
        signalDetail = ui.text("", 13, MUTED, false);
        signal.addView(signalDetail);
        if (!bound.address().isEmpty()) {
            ui.gap(signal, 14);
            signal.addView(ui.button("解除绑定", false, () -> bind("", "")));
        }
        body.addView(signal);
        ui.gap(body, 22);
        section(body, "已配对设备");
        List<BluetoothAccess.Vehicle> paired = BluetoothAccess.paired(this);
        if (paired.isEmpty()) {
            body.addView(ui.text(BluetoothAccess.permitted(this)
                    ? "系统暂无已配对设备" : "授予蓝牙扫描权限后可查看已配对设备", 14, MUTED, false));
        }
        for (BluetoothAccess.Vehicle device : paired) {
            body.addView(deviceRow(device, device.address().equals(bound.address()) ? "已绑定" : "绑定"));
            ui.gap(body, 7);
        }
        ui.gap(body, 10);
        LinearLayout tools = ui.row();
        discoveryButton = ui.button("扫描附近", true, () -> {
            if (discoveryCallback == null) beginScan();
            else endScan();
        });
        ui.split(tools, discoveryButton, ui.button("系统蓝牙设置", false,
                () -> open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS))), 10);
        body.addView(tools);
        ui.gap(body, 21);
        section(body, "附近设备");
        discoveryDetail = ui.text(scanMessage, 13, MUTED, false);
        body.addView(discoveryDetail);
        ui.gap(body, 10);
        discoveryList = ui.column();
        body.addView(discoveryList);
        nearbyChanged = true;
        return body;
    }

    private View deviceRow(BluetoothAccess.Vehicle device, String action) {
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(13), ui.dp(11), ui.dp(13), ui.dp(11));
        row.setBackground(ui.background(PANEL, EDGE, 13));
        LinearLayout label = ui.column();
        label.addView(ui.text(device.name(), 15, TEXT, true));
        ui.gap(label, 5);
        label.addView(ui.text(device.address(), 12, MUTED, false));
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        if (device.rssi() != null) row.addView(ui.text(device.rssi() + " dBm", 13, GREEN, true));
        if (action != null) {
            ui.space(row, 10);
            if (action.equals("绑定")) row.addView(ui.button(action, false, () -> bind(device.address(), device.name())));
            else row.addView(ui.text(action, 13, GREEN, true));
        }
        return row;
    }

    private void bind(String address, String name) {
        try {
            settings.bind(address, name);
            ProximityService.sync(this);
            automationForm = null;
            render(true);
        } catch (IOException e) {
            toast(e.getMessage());
        }
    }

    private void beginScan() {
        if (!BluetoothAccess.permitted(this)) {
            requestPermissions(BluetoothAccess.permissions(), SCAN_PERMISSION);
            return;
        }
        BluetoothAdapter adapter = BluetoothAccess.adapter(this);
        if (adapter == null) {
            toast("此设备没有蓝牙适配器。");
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), TURN_ON_BLUETOOTH);
                return;
            }
            discoveryScanner = adapter.getBluetoothLeScanner();
            if (discoveryScanner == null) throw new IllegalStateException();
            nearby.clear();
            nearbyChanged = true;
            scanMessage = "正在扫描附近 BLE 广播";
            discoveryCallback = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    handler.post(() -> {
                        if (discoveryCallback != this) return;
                        BluetoothAccess.Vehicle device = BluetoothAccess.fromScan(result);
                        if (nearby.size() < 80 || nearby.containsKey(device.address())) {
                            nearby.put(device.address(), device);
                            nearbyChanged = true;
                        }
                    });
                }

                @Override public void onBatchScanResults(List<ScanResult> results) {
                    for (ScanResult result : results) onScanResult(0, result);
                }

                @Override public void onScanFailed(int code) {
                    handler.post(() -> {
                        if (discoveryCallback != this) return;
                        endScan();
                        scanMessage = "扫描失败，系统错误 " + code;
                        updateLive();
                    });
                }
            };
            discoveryScanner.startScan(null, new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), discoveryCallback);
            handler.postDelayed(stopDiscovery, 15_000);
        } catch (IllegalStateException | SecurityException | ActivityNotFoundException e) {
            endScan();
            scanMessage = "无法扫描，请检查蓝牙与系统权限";
        }
        updateLive();
    }

    private void endScan() {
        if (discoveryCallback == null) return;
        ScanCallback active = discoveryCallback;
        discoveryCallback = null;
        handler.removeCallbacks(stopDiscovery);
        try {
            discoveryScanner.stopScan(active);
        } catch (IllegalStateException | SecurityException ignored) {
            // Bluetooth can be disabled before the scan closes.
        }
        discoveryScanner = null;
        scanMessage = nearby.isEmpty() ? "扫描结束，未发现附近广播" : "扫描结束 · " + nearby.size() + " 个设备";
        updateLive();
    }

    private boolean accountBusy;
    private long accountRevision;

    private LinearLayout settingsPage() {
        LinearLayout body = pageBody();
        title(body, "设置");
        body.addView(ui.button("账号设置", false, () -> showPage(ACCOUNT_SETTINGS)));
        ui.gap(body, 12);
        body.addView(ui.button("自动化设置", false, () -> showPage(AUTOMATION_SETTINGS)));
        ui.gap(body, 12);
        body.addView(ui.button("老钥匙扫码配网（ESP32）", false, () -> {
            openingLegacyKey = true;
            startActivity(new Intent(this, com.qcby.vehiclecontrol.legacy.LegacyKeyActivity.class));
        }));
        return body;
    }

    private LinearLayout secondaryPage(String label) {
        LinearLayout body = pageBody();
        body.addView(ui.button("‹ 返回设置", false, () -> showPage(CONFIGURATION)));
        ui.gap(body, 18);
        title(body, label);
        return body;
    }

    private LinearLayout accountSettingsPage() {
        LinearLayout body = secondaryPage("账号设置");
        LinearLayout api = ui.card();
        Switch authorizedAccount = toggle(api, "授权账号登录", settings.authorizedAccount());
        ui.gap(api, 13);
        EditText username = field(api, "账号 / 手机号", "输入比亚迪账号", settings.apiConfigured() ? settings.host() : "",
                InputType.TYPE_CLASS_PHONE);
        ui.gap(api, 13);
        EditText loginPassword = field(api, "登录密码", "输入账号登录密码", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        loginPassword.setSaveEnabled(false);
        ui.gap(api, 13);
        EditText pin = field(api, "六位操作 PIN", "输入比亚迪操作 PIN", "",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setSaveEnabled(false);
        if (Build.VERSION.SDK_INT >= 26) {
            loginPassword.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            pin.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        ui.gap(api, 13);
        TextView accountResult = ui.text(settings.apiConfigured() ? "账号已登录，可刷新车况" : "请登录并选择车辆", 13, MUTED, false);
        api.addView(accountResult);
        api.addView(ui.button("登录并选择车辆", true, () -> {
            String phone = username.getText().toString().trim();
            String secret = loginPassword.getText().toString();
            String operationPin = pin.getText().toString();
            boolean authorized = authorizedAccount.isChecked();
            if (phone.isEmpty() || secret.isEmpty() || !operationPin.matches("[0-9]{6}")) {
                feedback(accountResult, "请填写账号、登录密码和六位操作 PIN", true);
                return;
            }
            if (accountBusy) return;
            accountBusy = true;
            final long revision = ++accountRevision;
            feedback(accountResult, "正在登录并获取车辆列表", false);
            VehicleApi.IO.execute(() -> {
                try {
                    String record = LocalAccount.login(phone, secret, authorized);
                    org.json.JSONArray cars = new org.json.JSONObject(record).getJSONArray("vehicles");
                    String[] names = new String[cars.length()];
                    for (int i = 0; i < names.length; i++) {
                        org.json.JSONObject car = cars.getJSONObject(i);
                        names[i] = car.optString("autoAlias", car.optString("modelName", "车辆"))
                                + " · " + car.optString("autoPlate")
                                + (car.optBoolean("shared", false) ? " · 授权车辆" : "");
                    }
                    runOnUiThread(() -> {
                        if (revision != accountRevision || isFinishing() || isDestroyed()) return;
                        new android.app.AlertDialog.Builder(this).setTitle("选择车辆")
                                .setItems(names, (dialog, index) -> {
                                    feedback(accountResult, "正在验证操作 PIN", false);
                                    VehicleApi.IO.execute(() -> {
                                        try {
                                            String selected = LocalAccount.select(record, index, operationPin);
                                            runOnUiThread(() -> {
                                                if (revision != accountRevision || isFinishing() || isDestroyed()) return;
                                                try {
                                                    settings.saveAccount(phone, selected);
                                                    apiRevision++;
                                                    vehicle = null;
                                                    refreshError = "";
                                                    actionMessage = "";
                                                    loginPassword.setText("");
                                                    pin.setText("");
                                                    feedback(accountResult, "已登录 · " + names[index], false);
                                                    updateIndicator();
                                                } catch (IOException error) {
                                                    feedback(accountResult, error.getMessage(), true);
                                                } finally { accountBusy = false; }
                                            });
                                        } catch (IOException error) {
                                            runOnUiThread(() -> {
                                                if (revision != accountRevision) return;
                                                accountBusy = false;
                                                feedback(accountResult, error.getMessage(), true);
                                            });
                                        }
                                    });
                                }).setNegativeButton("取消", (dialog, which) -> accountBusy = false)
                                .setOnCancelListener(dialog -> accountBusy = false).show();
                    });
                } catch (Exception error) {
                    runOnUiThread(() -> {
                        if (revision != accountRevision) return;
                        accountBusy = false;
                        feedback(accountResult, error instanceof IOException ? error.getMessage() : "登录响应处理失败", true);
                    });
                }
            });
        }));
        ui.gap(api, 12);
        api.addView(ui.button("退出登录", false, () -> {
            try {
                accountRevision++;
                accountBusy = false;
                settings.logout();
                automationForm = null;
                serviceState = null;
                ProximityService.sync(this);
                apiRevision++;
                vehicle = null;
                refreshing = false;
                updateIndicator();
                feedback(accountResult, "已退出登录", false);
            } catch (IOException error) {
                feedback(accountResult, error.getMessage(), true);
            }
        }));
        body.addView(api);
        return body;
    }

    private LinearLayout automationSettingsPage() {
        LinearLayout body = secondaryPage("自动化设置");
        LinearLayout monitor = ui.card();
        SettingsStore.Monitor saved = settings.monitor();
        Switch autoUnlock = toggle(monitor, "靠近自动解锁", saved.autoUnlock());
        Switch autoLock = toggle(monitor, "远离自动锁车", saved.autoLock());
        Switch boot = toggle(monitor, "开机自启动", saved.atBoot());
        serviceState = ui.text("", 13, MUTED, false);
        monitor.addView(serviceState);
        ui.gap(monitor, 12);
        monitor.addView(ui.text("收到稳定信号且接口确认车速为 0 时，执行已开启的自动操作。", 13, MUTED, false));
        ui.gap(monitor, 14);
        LinearLayout limits = ui.row();
        LinearLayout close = ui.column();
        LinearLayout far = ui.column();
        int signed = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED;
        EditText near = field(close, "靠近阈值 (dBm)", "-60", String.valueOf(saved.near()), signed);
        EditText away = field(far, "远离阈值 (dBm)", "-82", String.valueOf(saved.far()), signed);
        ui.split(limits, close, far, 10);
        monitor.addView(limits);
        ui.gap(monitor, 13);
        EditText cooldown = field(monitor, "操作冷却时间 (秒)", "30", String.valueOf(saved.cooldownSeconds()),
                InputType.TYPE_CLASS_NUMBER);
        ui.gap(monitor, 15);
        TextView monitorResult = ui.text("", 13, MUTED, false);
        monitorResult.setVisibility(View.GONE);
        monitor.addView(ui.button("保存自动化设置", true, () -> {
            try {
                if ((autoUnlock.isChecked() || autoLock.isChecked()) && settings.monitor().address().isEmpty()) {
                    throw new IOException("请先在蓝牙页面绑定车辆。");
                }
                settings.saveMonitor(autoUnlock.isChecked(), autoLock.isChecked(), boot.isChecked(),
                        Integer.parseInt(near.getText().toString().trim()),
                        Integer.parseInt(away.getText().toString().trim()),
                        Integer.parseInt(cooldown.getText().toString().trim()));
                feedback(monitorResult, "自动化设置已保存", false);
                if (autoUnlock.isChecked() || autoLock.isChecked()) enableMonitor();
                else ProximityService.sync(this);
                updateLive();
            } catch (NumberFormatException e) {
                feedback(monitorResult, "请输入整数阈值和冷却时间。", true);
            } catch (IOException e) {
                feedback(monitorResult, e.getMessage(), true);
            }
        }));
        monitor.addView(monitorResult);
        body.addView(monitor);
        ui.gap(body, 12);
        LinearLayout system = ui.row();
        ui.split(system, ui.button("应用权限", false, this::appSettings),
                ui.button("锁屏后台设置", false, this::backgroundSettings), 10);
        body.addView(system);
        return body;
    }

    private void enableMonitor() {
        if (!BluetoothAccess.permitted(this)) {
            requestPermissions(BluetoothAccess.permissions(), MONITOR_PERMISSION);
        } else if (!BluetoothAccess.canMonitor(this)) {
            if (Build.VERSION.SDK_INT == 29) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, LOCATION_PERMISSION);
            } else {
                toast("请在系统应用权限中将位置信息设为始终允许。");
                appSettings();
            }
        } else {
            if (!ProximityService.sync(this)) toast("后台服务未能启动，请检查系统权限。");
            if (Build.VERSION.SDK_INT >= 33 && !BluetoothAccess.granted(this, Manifest.permission.POST_NOTIFICATIONS)
                    && !getPreferences(MODE_PRIVATE).getBoolean("notification_asked", false)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("notification_asked", true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY_PERMISSION);
            }
        }
    }

    private void backgroundSettings() {
        PowerManager power = getSystemService(PowerManager.class);
        if (power.isIgnoringBatteryOptimizations(getPackageName())) {
            appSettings();
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException | SecurityException error) {
            open(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == SCAN_PERMISSION || request == MONITOR_PERMISSION || request == LOCATION_PERMISSION) {
            if (page == BLUETOOTH) render(true);
            if (request == SCAN_PERMISSION && BluetoothAccess.permitted(this)) beginScan();
            else if (request == MONITOR_PERMISSION && BluetoothAccess.permitted(this)) enableMonitor();
            else if (request == LOCATION_PERMISSION && BluetoothAccess.canMonitor(this)) enableMonitor();
            else toast("蓝牙或位置权限未授予，可在应用权限中修改。");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == TURN_ON_BLUETOOTH && result == RESULT_OK && page == BLUETOOTH) beginScan();
    }

    private void tick() {
        updateLive();
        handler.postDelayed(heartbeat, 800);
    }

    private void updateLive() {
        ProximityService.Reading current = ProximityService.reading;
        if (page == AUTOMATION_SETTINGS && serviceState != null) {
            SettingsStore.Monitor saved = settings.monitor();
            String bound = saved.address().isEmpty() ? "尚未绑定车辆" : "绑定车辆  " + saved.name();
            serviceState.setText(bound + "\n" + (saved.enabled() && !BluetoothAccess.canMonitor(this)
                    ? "等待授予后台扫描权限" : current.detail()));
            if (saved.enabled() && !getSystemService(PowerManager.class)
                    .isIgnoringBatteryOptimizations(getPackageName())) {
                serviceState.append("\n省电限制可能暂停锁屏控车，请打开“锁屏后台设置”");
            }
        }
        if (page != BLUETOOTH || signalValue == null) return;
        SettingsStore.Monitor bound = settings.monitor();
        BluetoothAccess.Vehicle seen = nearby.get(bound.address());
        Integer rssi = current.address().equals(bound.address()) ? current.rssi() : null;
        boolean fromDiscovery = rssi == null && seen != null;
        if (fromDiscovery) rssi = seen.rssi();
        signalValue.setText(rssi == null ? "— dBm" : rssi + " dBm");
        String detail = fromDiscovery
                ? (discoveryCallback == null ? "上次附近扫描结果" : "来自本次附近扫描")
                : current.detail();
        signalDetail.setText(current.lastAction().isEmpty() ? detail : detail + "\n" + current.lastAction());
        discoveryButton.setText(discoveryCallback == null ? "扫描附近" : "停止扫描");
        discoveryDetail.setText(discoveryCallback == null ? scanMessage : scanMessage + " · " + nearby.size() + " 个设备");
        if (nearbyChanged) {
            nearbyChanged = false;
            discoveryList.removeAllViews();
            List<BluetoothAccess.Vehicle> devices = new ArrayList<>(nearby.values());
            devices.sort(Comparator.comparingInt(BluetoothAccess.Vehicle::rssi).reversed());
            for (BluetoothAccess.Vehicle device : devices) {
                discoveryList.addView(deviceRow(device,
                        device.address().equals(bound.address()) ? "已绑定" : "绑定"));
                ui.gap(discoveryList, 7);
            }
        }
    }

    private void title(LinearLayout body, String label) {
        body.addView(ui.text(label, 29, TEXT, true));
        ui.gap(body, 16);
    }

    private void section(LinearLayout body, String label) {
        body.addView(ui.text(label, 19, TEXT, true));
        ui.gap(body, 10);
    }

    private Switch toggle(LinearLayout group, String label, boolean checked) {
        Switch value = new Switch(this);
        value.setText(label);
        value.setTextSize(15);
        value.setTextColor(TEXT);
        value.setChecked(checked);
        value.setMinimumHeight(ui.dp(48));
        group.addView(value, new LinearLayout.LayoutParams(-1, -2));
        return value;
    }

    private EditText field(LinearLayout container, String label, String example, String initial, int type) {
        TextView title = ui.text(label, 14, TEXT, true);
        container.addView(title);
        ui.gap(container, 6);
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setTextSize(15);
        edit.setTextColor(TEXT);
        edit.setHintTextColor(MUTED);
        edit.setInputType(type);
        edit.setHint(example);
        edit.setText(initial);
        edit.setMinimumHeight(ui.dp(49));
        edit.setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9));
        edit.setBackground(ui.background(BACKGROUND, EDGE, 12));
        edit.setId(View.generateViewId());
        title.setLabelFor(edit.getId());
        container.addView(edit, new LinearLayout.LayoutParams(-1, -2));
        return edit;
    }

    private void feedback(TextView target, String message, boolean failed) {
        target.setVisibility(View.VISIBLE);
        target.setPadding(0, ui.dp(9), 0, 0);
        target.setTextColor(failed ? ERROR : GREEN);
        target.setText(message);
    }

    private void appSettings() {
        open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
    }

    private void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            toast("此设备的系统设置中没有对应页面。");
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private final class Choice {
        final LinearLayout view = ui.row();
        final TextView firstButton;
        final TextView secondButton;
        boolean second;

        Choice(String firstText, String secondText, boolean second, String description) {
            this.second = second;
            this.firstButton = ui.button(firstText, false, () -> select(false));
            this.secondButton = ui.button(secondText, false, () -> select(true));
            this.firstButton.setContentDescription(description + " " + firstText);
            this.secondButton.setContentDescription(description + " " + secondText);
            ui.split(view, firstButton, secondButton, 8);
            select(second);
        }

        private void select(boolean value) {
            second = value;
            style(firstButton, !second, () -> select(false));
            style(secondButton, second, () -> select(true));
        }

        private void style(TextView button, boolean selected, Runnable action) {
            button.setSelected(selected);
            button.setTextColor(selected ? ACCENT : MUTED);
            ui.interactive(button, selected ? 0xff352e26 : BACKGROUND, selected ? ACCENT : EDGE, 12, action);
        }
    }
}

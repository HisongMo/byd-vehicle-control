package com.qcby.vehiclecontrol;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

final class GatewayAccountMonitor implements AutoCloseable {
    private static final long CHECK_INTERVAL_SECONDS = 300;
    private static final long NOTIFICATION_RETRY_DELAY = TimeUnit.MINUTES.toNanos(30);

    private record Health(String state, long checkedAt, String reason, String upstreamCode, String notification) {}

    private final Supplier<GatewayVehicle> vehicle;
    private final GatewaySettings settings;
    private final Semaphore access;
    private final GatewayServerChan notifier;
    private final Path deliveredMarker;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private volatile Health health;
    private int unavailableChecks;
    private boolean deliveryRecorded;
    private Long nextDelivery;

    GatewayAccountMonitor(Supplier<GatewayVehicle> vehicle, GatewaySettings settings, Semaphore access,
                          GatewayServerChan notifier, Path stateDir) {
        this.vehicle = vehicle;
        this.settings = settings;
        this.access = access;
        this.notifier = notifier;
        deliveredMarker = stateDir.resolve("account-alert-delivered");
        deliveryRecorded = Files.isRegularFile(deliveredMarker);
        health = new Health(vehicle.get() == null ? "not_configured" : "pending", 0, null, null, deliveryState());
    }

    void start() {
        worker.scheduleWithFixedDelay(this::checkOnce, 30, CHECK_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    JSONObject status() {
        Health snapshot = health;
        return new JSONObject().put("state", snapshot.state).put("checkedAt", snapshot.checkedAt)
                .put("reason", snapshot.reason).put("upstreamCode", snapshot.upstreamCode)
                .put("notification", snapshot.notification).put("intervalSeconds", CHECK_INTERVAL_SECONDS);
    }

    void checkOnce() {
        if (!access.tryAcquire()) return;
        Health failed = null;
        try {
            GatewayVehicle current = vehicle.get();
            if (current == null) return;
            boolean recovered = current.checkAccount(unavailableChecks > 0);
            try {
                settings.rememberVehicle(current.selectedVin());
            } catch (IOException | IllegalArgumentException error) {
                System.err.println("Could not persist the selected vehicle for account recovery.");
            }
            markHealthy(recovered ? "recovered" : "healthy");
        } catch (GatewayVehicle.AccountProbeUnavailable error) {
            unavailableChecks++;
            health = new Health("check_unavailable", System.currentTimeMillis(), "upstream_unavailable", null, deliveryState());
        } catch (IOException error) {
            String code = error instanceof LocalAccount.UpstreamException upstream ? upstream.getCode() : null;
            String reason = error instanceof GatewayVehicle.VehicleUnavailable ? error.getMessage() :
                    (code == null ? "upstream_unavailable" : "upstream_rejected");
            failed = markFailed(reason, code);
        } catch (RuntimeException error) {
            failed = markFailed("gateway_error", null);
        } finally {
            access.release();
        }
        if (failed != null) notifyFailure(failed);
    }

    private synchronized Health markFailed(String reason, String code) {
        health = new Health("recovery_failed", System.currentTimeMillis(), reason, code, deliveryState());
        return health;
    }

    synchronized void markHealthy(String state) {
        unavailableChecks = 0;
        deliveryRecorded = false;
        nextDelivery = null;
        try {
            Files.deleteIfExists(deliveredMarker);
        } catch (IOException error) {
            System.err.println("Could not clear previous account alert marker.");
        }
        health = new Health(state, System.currentTimeMillis(), null, null, deliveryState());
    }

    private String deliveryState() {
        if (notifier == null) return "disabled";
        if (deliveryRecorded) return "sent";
        return nextDelivery == null ? "ready" : "retry_pending";
    }

    private void notifyFailure(Health failed) {
        synchronized (this) {
            if (notifier == null || deliveryRecorded || health != failed ||
                    (nextDelivery != null && System.nanoTime() - nextDelivery < 0)) return;
            nextDelivery = System.nanoTime() + NOTIFICATION_RETRY_DELAY;
        }
        boolean delivered = false;
        try {
            notifier.send("车控网关账号自动恢复失败", description(failed));
            delivered = true;
        } catch (IOException | RuntimeException error) {
            // The request URL contains a credential. Never log exceptions or upstream response bodies.
            System.err.println("ServerChan account alert delivery failed; will retry after cooldown.");
        }
        synchronized (this) {
            if (health != failed) return;
            if (delivered) {
                deliveryRecorded = true;
                try {
                    GatewaySettings.writePrivate(deliveredMarker, "sent\n");
                } catch (IOException error) {
                    System.err.println("Could not persist account alert delivery marker.");
                }
                System.out.println("ServerChan accepted account recovery failure notification.");
            }
            health = new Health(failed.state, failed.checkedAt, failed.reason, failed.upstreamCode, deliveryState());
        }
    }

    private static String description(Health failed) {
        String detail = switch (failed.reason) {
            case "vehicle_selection_required" -> "账号有多辆车，需要指定目标车辆。";
            case "vehicle_not_found" -> "未找到原绑定车辆，请检查车辆授权。";
            case "upstream_rejected" -> "比亚迪拒绝了账号登录或 PIN 校验（代码 " + failed.upstreamCode + "）。";
            case "upstream_unavailable" -> "网关暂时无法完成比亚迪账号登录或 PIN 校验。";
            default -> "网关遇到内部错误，暂时无法恢复账号。";
        };
        if ("25".equals(failed.upstreamCode)) detail += " 请检查官方 APP 是否已设置六位操作 PIN。";
        return detail + "\n\n请打开车控网关管理后台检查账号、车辆授权和网络。";
    }

    @Override public void close() { worker.shutdownNow(); }
}

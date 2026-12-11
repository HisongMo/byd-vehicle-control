package com.qcby.vehiclecontrol;

import org.json.JSONObject;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class GatewayVehicle {
    private static final long MAX_STATUS_AGE_MS = 30_000;
    static final boolean ALLOW_STALE_DOOR_PRECHECK =
            Boolean.parseBoolean(Gateway.env("GATEWAY_ALLOW_STALE_DOOR_PRECHECK", "false").trim());
    private static final long LOGIN_RETRY_DELAY = TimeUnit.MINUTES.toNanos(5);
    private static final String[] READINGS = {
            "elecPercent", "oilPercent", "evEndurance", "oilEndurance", "enduranceMileage",
            "totalMileage", "recentlyFiftyAverageEle", "recentlyFiftyAverageFuel", "totalConsumption",
            "chargingPower", "remainingHours", "remainingMinutes", "speed", "okLight", "powerGear",
            "leftFrontDoor", "rightFrontDoor", "leftRearDoor", "rightRearDoor",
            "leftFrontDoorLock", "rightFrontDoorLock", "leftRearDoorLock", "rightRearDoorLock",
            "leftFrontWindow", "rightFrontWindow", "leftRearWindow", "rightRearWindow"
    };

    record Result(String state, String reason, String upstreamCode) {
        Result(String state, String reason) { this(state, reason, null); }
    }

    private final String username;
    private final String password;
    private final String pin;
    private final boolean authorized;
    private String selectedVin;
    private String session;
    private IOException loginFailure;
    private long retryLoginAt;

    GatewayVehicle(String username, String password, String pin, boolean authorized, String vin) {
        this.username = username;
        this.password = password;
        this.pin = pin;
        this.authorized = authorized;
        selectedVin = vin;
    }

    private String account() throws IOException {
        if (session != null) return session;
        return refreshAccount();
    }

    private String refreshAccount() throws IOException {
        if (loginFailure != null && System.nanoTime() - retryLoginAt < 0) throw loginFailure;
        try {
            session = loginAndSelect();
            loginFailure = null;
            return session;
        } catch (IOException error) {
            loginFailure = error;
            retryLoginAt = System.nanoTime() + LOGIN_RETRY_DELAY;
            throw error;
        }
    }

    private String loginAndSelect() throws IOException {
        String login = LocalAccount.login(username, password, authorized);
        var vehicles = new JSONObject(login).getJSONArray("vehicles");
        int selected = -1;
        if (selectedVin.isEmpty() && vehicles.length() == 1) {
            selected = 0;
        } else if (!selectedVin.isEmpty()) {
            for (int i = 0; i < vehicles.length(); i++) {
                if (selectedVin.equalsIgnoreCase(vehicles.getJSONObject(i).getString("vin"))) selected = i;
            }
        }
        if (selected < 0) throw new VehicleUnavailable(selectedVin.isEmpty() ? "vehicle_selection_required" : "vehicle_not_found");
        String validated = LocalAccount.select(login, selected, pin);
        selectedVin = vehicles.getJSONObject(selected).getString("vin");
        return validated;
    }

    void validateAccount() throws IOException { account(); }
    String selectedVin() { return selectedVin; }

    boolean checkAccount(boolean recoverAfterReadFailure) throws IOException {
        boolean recovery = session != null || loginFailure != null;
        if (session != null) {
            try {
                if (LocalAccount.selectedVehicleAvailable(session)) return false;
                session = null;
            } catch (IOException error) {
                if (error instanceof LocalAccount.UpstreamException upstream && upstream.getSessionExpired()) session = null;
                else if (!recoverAfterReadFailure) throw new AccountProbeUnavailable(error);
            }
        }
        refreshAccount();
        return recovery;
    }

    static final class AccountProbeUnavailable extends IOException {
        AccountProbeUnavailable(IOException cause) { super(cause); }
    }

    static final class VehicleUnavailable extends IOException {
        VehicleUnavailable(String reason) { super(reason); }
    }

    private VehicleStatus readStatus() throws IOException {
        String current = account();
        String report;
        try {
            report = LocalAccount.status(current);
        } catch (LocalAccount.UpstreamException error) {
            if (!error.getSessionExpired()) throw error;
            session = null;
            report = LocalAccount.status(account());
        }
        VehicleStatus status = VehicleStatus.from(new JSONObject(report));
        if (status.reportedAt() == null) throw new VehicleUnavailable("invalid_report_time");
        return status;
    }

    JSONObject status() throws IOException {
        VehicleStatus status = readStatus();
        JSONObject readings = new JSONObject();
        for (String field : READINGS) {
            String value = status.value(field);
            if ((field.equals("remainingHours") || field.equals("remainingMinutes")) &&
                    value != null && value.startsWith("-")) value = null;
            readings.put(field, value == null ? JSONObject.NULL : value);
        }
        return new JSONObject().put("reportedAt", status.reportedAt()).put("fresh", fresh(status))
                .put("stationary", stationary(status)).put("readings", readings).put("warnings", status.warnings());
    }

    private static boolean fresh(VehicleStatus status) {
        return reportAgeAllowed(status, false);
    }

    private static boolean reportAgeAllowed(VehicleStatus status, boolean allowOld) {
        Long reportedAt = status.reportedAt();
        if (reportedAt == null) return false;
        long age = System.currentTimeMillis() - reportedAt;
        return age >= -5_000 && (allowOld || age <= MAX_STATUS_AGE_MS);
    }

    private static boolean stationary(VehicleStatus status) {
        return fresh(status) && reportedSpeedIsZero(status);
    }

    private static boolean reportedSpeedIsZero(VehicleStatus status) {
        String speed = status.value("speed");
        if (speed == null) return false;
        try {
            return new BigDecimal(speed.replaceFirst("(?i)\\s*km/h$", "")).signum() == 0;
        } catch (NumberFormatException error) {
            return false;
        }
    }

    static boolean precheckAllowsControl(VehicleStatus status, VehicleApi.Action action) {
        boolean allowOld = ALLOW_STALE_DOOR_PRECHECK &&
                (action == VehicleApi.Action.LOCK || action == VehicleApi.Action.UNLOCK);
        return reportAgeAllowed(status, allowOld) && reportedSpeedIsZero(status);
    }

    Result control(VehicleApi.Action action) {
        VehicleStatus before;
        try {
            before = readStatus();
        } catch (VehicleUnavailable error) {
            return new Result("blocked", error.getMessage());
        } catch (LocalAccount.UpstreamException error) {
            return new Result("blocked", "precheck_rejected", error.getCode());
        } catch (IOException error) {
            return new Result("blocked", "precheck_unavailable");
        }
        if (!precheckAllowsControl(before, action)) return new Result("blocked", "stationary_not_confirmed");

        long started = System.currentTimeMillis();
        boolean shutdownAcknowledged = false;
        String upstreamCode = null;
        try {
            String reply = LocalAccount.command(session, action.id);
            if (action == VehicleApi.Action.POWER_OFF_LOCK) {
                if (!LocalAccount.COMMAND_SUCCESS.equals(reply)) {
                    return new Result("unconfirmed", "shutdown_not_acknowledged_lock_not_sent");
                }
                shutdownAcknowledged = true;
                LocalAccount.command(session, VehicleApi.Action.LOCK.id);
            }
        } catch (LocalAccount.UpstreamException error) {
            if (error.getSessionExpired()) session = null;
            if (action == VehicleApi.Action.POWER_OFF_LOCK && !shutdownAcknowledged) {
                return new Result("unconfirmed", "shutdown_not_acknowledged_lock_not_sent", error.getCode());
            }
            upstreamCode = error.getCode();
        } catch (IOException error) {
            if (action == VehicleApi.Action.POWER_OFF_LOCK && !shutdownAcknowledged) {
                return new Result("unconfirmed", "shutdown_not_acknowledged_lock_not_sent");
            }
        }

        // Read back the physical state. Unknown receipts only trigger reads, never another command.
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Thread.sleep(1_100);
                VehicleStatus current = readStatus();
                if (fresh(current) && current.reportedAfter(started, before.reportedAt()) &&
                        current.target(action) == VehicleStatus.Target.REACHED) {
                    return new Result("confirmed", "vehicle_status_confirmed");
                }
            } catch (IOException error) {
                break;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return new Result("unconfirmed", "target_state_unconfirmed", upstreamCode);
    }

    static String actionName(VehicleApi.Action action) {
        return action.name().toLowerCase(Locale.ROOT);
    }
}

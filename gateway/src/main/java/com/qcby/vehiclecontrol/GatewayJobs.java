package com.qcby.vehiclecontrol;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

final class GatewayJobs implements AutoCloseable {
    record Submission(int httpStatus, JSONObject body) {}

    private final Path directory;
    private final Supplier<GatewayVehicle> vehicle;
    private final Semaphore access;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private UUID active;

    GatewayJobs(Path directory, Supplier<GatewayVehicle> vehicle, Semaphore access) {
        this.directory = directory;
        this.vehicle = vehicle;
        this.access = access;
    }

    synchronized Submission submit(UUID id, VehicleApi.Action action) throws IOException {
        String actionName = GatewayVehicle.actionName(action);
        JSONObject previous = lookup(id);
        if (previous != null) {
            if (!actionName.equals(previous.getString("action"))) {
                return new Submission(409, Gateway.error("id_used_for_different_action"));
            }
            return new Submission("in_progress".equals(previous.getString("state")) ? 202 : 200, previous);
        }
        if (!access.tryAcquire()) return new Submission(409, Gateway.error("vehicle_busy"));
        GatewayVehicle selected = vehicle.get();
        if (selected == null) {
            access.release();
            return new Submission(409, Gateway.error("account_not_configured"));
        }

        JSONObject accepted = new JSONObject().put("id", id.toString()).put("action", actionName)
                .put("state", "in_progress").put("acceptedAt", System.currentTimeMillis());
        try {
            save(id, accepted);
            active = id;
            worker.execute(() -> run(id, action, selected, new JSONObject(accepted.toString())));
        } catch (IOException | RuntimeException error) {
            active = null;
            access.release();
            throw error;
        }
        return new Submission(202, accepted);
    }

    synchronized JSONObject lookup(UUID id) throws IOException {
        Path path = file(id);
        if (Files.notExists(path)) return null;
        JSONObject result = new JSONObject(Files.readString(path));
        if ("in_progress".equals(result.getString("state")) && !id.equals(active)) {
            result.put("state", "unknown").put("reason", "gateway_interrupted");
        }
        return result;
    }

    private void run(UUID id, VehicleApi.Action action, GatewayVehicle selected, JSONObject result) {
        GatewayVehicle.Result outcome;
        try {
            outcome = selected.control(action);
        } catch (RuntimeException error) {
            System.err.println("Control failed unexpectedly, request " + id);
            outcome = new GatewayVehicle.Result("unknown", "gateway_error");
        }
        result.put("state", outcome.state()).put("reason", outcome.reason())
                .put("finishedAt", System.currentTimeMillis());
        if (outcome.upstreamCode() != null) result.put("upstreamCode", outcome.upstreamCode());
        synchronized (this) {
            try {
                save(id, result);
            } catch (IOException error) {
                System.err.println("Could not save control outcome, request " + id);
            } finally {
                active = null;
                access.release();
            }
        }
    }

    private Path file(UUID id) {
        return directory.resolve(id + ".json");
    }

    private void save(UUID id, JSONObject result) throws IOException {
        Path temp = Files.createTempFile(directory, ".job-", ".tmp");
        try {
            Files.writeString(temp, result.toString());
            Files.move(temp, file(id), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override public void close() {
        worker.shutdownNow();
    }
}

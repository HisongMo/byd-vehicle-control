package com.qcby.vehiclecontrol;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.lang.ref.Reference;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

public final class Gateway {
    private static final String COMMANDS = "/v1/commands";
    private static final int MAX_BODY = 1_024;

    private final GatewaySettings settings;
    private final Semaphore access = new Semaphore(1);
    private volatile GatewayVehicle vehicle;
    private final GatewayJobs jobs;
    private final GatewayAdmin admin;
    private final GatewayAccountMonitor monitor;

    private Gateway(Path state, GatewaySettings settings, String adminPassword) {
        this.settings = settings;
        if (settings.account() != null) vehicle = settings.account().vehicle();
        jobs = new GatewayJobs(state, () -> vehicle, access);
        String sendKey = env("GATEWAY_SERVERCHAN_SENDKEY", "").trim();
        monitor = new GatewayAccountMonitor(() -> vehicle, settings, access,
                sendKey.isEmpty() ? null : new GatewayServerChan(sendKey), state);
        admin = adminPassword.isEmpty() ? null : new GatewayAdmin(this, settings, adminPassword);
    }

    public static void main(String[] args) {
        try {
            start();
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        } catch (IOException e) {
            System.err.println("Gateway startup failed. Check the listen port and state directory.");
            System.exit(1);
        }
    }

    private static void start() throws IOException {
        String adminPassword = env("GATEWAY_ADMIN_PASSWORD", "");
        if (!adminPassword.isEmpty() && (adminPassword.isBlank() || adminPassword.length() < 16 || adminPassword.length() > 256)) {
            throw new IllegalArgumentException("GATEWAY_ADMIN_PASSWORD must contain 16 to 256 characters.");
        }
        int port;
        try {
            port = Integer.parseInt(env("GATEWAY_PORT", "8080"));
            if (port < 1 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("GATEWAY_PORT must be between 1 and 65535.");
        }

        Path state = Files.createDirectories(Path.of(env("GATEWAY_STATE_DIR", "gateway-state")));
        FileChannel lockFile = FileChannel.open(state.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (lockFile.tryLock() == null) throw new IOException("State directory is already in use.");
            GatewaySettings settings = new GatewaySettings(state);
            if (adminPassword.isEmpty() && (settings.account() == null || !settings.tokenConfigured())) {
                throw new IllegalArgumentException("Set GATEWAY_ADMIN_PASSWORD for web setup, or configure the account and device token.");
            }
            Gateway gateway = new Gateway(state, settings, adminPassword);
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
            var workers = Executors.newFixedThreadPool(8);
            server.setExecutor(workers);
            server.createContext("/", gateway::handle);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.stop(1);
                gateway.monitor.close();
                gateway.jobs.close();
                workers.shutdownNow();
                // The process keeps the directory lock until it exits.
                Reference.reachabilityFence(lockFile);
            }));
            server.start();
            gateway.monitor.start();
            System.out.println("Gateway listening on 127.0.0.1:" + port);
            System.out.println("Allow stale door precheck: " + GatewayVehicle.ALLOW_STALE_DOOR_PRECHECK);
        } catch (IOException | RuntimeException error) {
            lockFile.close();
            throw error;
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            try {
                route(exchange);
            } catch (GatewayVehicle.VehicleUnavailable failure) {
                send(exchange, 409, error(failure.getMessage()));
            } catch (LocalAccount.UpstreamException failure) {
                JSONObject detail = error("upstream_rejected");
                if (failure.getCode() != null) detail.put("upstreamCode", failure.getCode());
                send(exchange, 502, detail);
            } catch (IOException failure) {
                if (exchange.getResponseCode() == -1) send(exchange, 503, error("temporarily_unavailable"));
            } catch (RuntimeException failure) {
                System.err.println("Gateway request processing failed.");
                send(exchange, 500, error("gateway_error"));
            }
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        if (path.equals("/admin") || path.startsWith("/admin/")) {
            if (admin == null) send(exchange, 404, error("not_found"));
            else admin.route(exchange, path);
            return;
        }
        if (path.equals("/healthz")) {
            if (method(exchange, "GET")) send(exchange, 200, new JSONObject().put("ok", true));
            return;
        }
        var headers = exchange.getRequestHeaders().get("Authorization");
        String authorization = headers != null && headers.size() == 1 ? headers.get(0) : "";
        if (!authorization.startsWith("Bearer ") || !settings.accepts(authorization.substring(7))) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            send(exchange, 401, error("unauthorized"));
            return;
        }
        if (exchange.getRequestURI().getRawQuery() != null) {
            send(exchange, 400, error("query_not_supported"));
            return;
        }
        if (path.equals("/v1/vehicle/status")) {
            if (method(exchange, "GET")) send(exchange, 200, status());
        } else if (path.equals(COMMANDS)) {
            if (method(exchange, "POST")) submit(exchange);
        } else if (path.startsWith(COMMANDS + "/")) {
            if (method(exchange, "GET")) result(exchange, path.substring(COMMANDS.length() + 1));
        } else {
            send(exchange, 404, error("not_found"));
        }
    }

    JSONObject status() throws IOException {
        if (!access.tryAcquire()) throw new GatewayVehicle.VehicleUnavailable("vehicle_busy");
        try {
            if (vehicle == null) throw new GatewayVehicle.VehicleUnavailable("account_not_configured");
            return vehicle.status();
        } finally {
            access.release();
        }
    }

    JSONObject accountHealth() { return monitor.status(); }

    void configureAccount(JSONObject data) throws IOException {
        if (!access.tryAcquire()) throw new GatewayVehicle.VehicleUnavailable("vehicle_busy");
        try {
            GatewaySettings.Account previous = settings.account();
            String username = data.getString("username").trim();
            String password = data.getString("password");
            String pin = data.getString("pin");
            if (previous != null && username.equals(previous.username())) {
                if (password.isEmpty()) password = previous.password();
                if (pin.isEmpty()) pin = previous.pin();
            }
            GatewaySettings.Account candidate = new GatewaySettings.Account(username, password, pin,
                    data.getBoolean("authorized"), data.getString("vin"));
            GatewayVehicle replacement = candidate.vehicle();
            replacement.validateAccount();
            settings.saveAccount(candidate.withVin(replacement.selectedVin()));
            vehicle = replacement;
            monitor.markHealthy("healthy");
        } finally {
            access.release();
        }
    }

    private void submit(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
            send(exchange, 415, error("use_application_json"));
            return;
        }
        byte[] payload = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (payload.length > MAX_BODY) {
            send(exchange, 413, error("body_too_large"));
            return;
        }
        UUID id;
        VehicleApi.Action action;
        try {
            JSONObject body = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            id = requestId(body.getString("id"));
            action = VehicleApi.Action.valueOf(body.getString("action").toUpperCase(Locale.ROOT));
        } catch (JSONException | IllegalArgumentException failure) {
            send(exchange, 400, error("invalid_id_or_action"));
            return;
        }
        GatewayJobs.Submission result = jobs.submit(id, action);
        send(exchange, result.httpStatus(), result.body());
    }

    private void result(HttpExchange exchange, String rawId) throws IOException {
        UUID id;
        try {
            id = requestId(rawId);
        } catch (IllegalArgumentException failure) {
            send(exchange, 400, error("invalid_id"));
            return;
        }
        JSONObject result = jobs.lookup(id);
        if (result == null) send(exchange, 404, error("command_not_found"));
        else send(exchange, 200, result);
    }

    private static UUID requestId(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) throw new IllegalArgumentException();
        return id;
    }

    static boolean method(HttpExchange exchange, String allowed) throws IOException {
        if (allowed.equals(exchange.getRequestMethod())) return true;
        exchange.getResponseHeaders().set("Allow", allowed);
        send(exchange, 405, error("method_not_allowed"));
        return false;
    }

    static JSONObject error(String code) {
        return new JSONObject().put("error", code);
    }

    static void send(HttpExchange exchange, int status, JSONObject body) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", body.toString().getBytes(StandardCharsets.UTF_8));
    }

    static void send(HttpExchange exchange, int status, String type, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null ? fallback : value;
    }

}

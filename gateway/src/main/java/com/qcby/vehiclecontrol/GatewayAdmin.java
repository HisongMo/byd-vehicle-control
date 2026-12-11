package com.qcby.vehiclecontrol;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

final class GatewayAdmin {
    private static final String COOKIE = "__Host-qcby_admin";
    private static final int SESSION_SECONDS = 8 * 60 * 60;
    private static final long LOGIN_WINDOW_MS = 60_000;
    private static final int MAX_LOGIN_FAILURES = 8;

    private final Gateway gateway;
    private final GatewaySettings settings;
    private final byte[] passwordHash;
    private final Map<String, Long> sessions = new LinkedHashMap<>();
    private int loginFailures;
    private long failureWindow;

    GatewayAdmin(Gateway gateway, GatewaySettings settings, String adminPassword) {
        this.gateway = gateway;
        this.settings = settings;
        passwordHash = GatewaySettings.hash(adminPassword);
    }

    void route(HttpExchange exchange, String path) throws IOException {
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; " +
                "connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Frame-Options", "DENY");

        if (exchange.getRequestURI().getRawQuery() != null) {
            Gateway.send(exchange, 400, Gateway.error("query_not_supported"));
            return;
        }
        switch (path) {
            case "/admin" -> {
                if (Gateway.method(exchange, "GET")) {
                    headers.set("Location", "admin/");
                    headers.set("Cache-Control", "no-store");
                    exchange.sendResponseHeaders(308, -1);
                }
            }
            case "/admin/" -> asset(exchange, "index.html", "text/html");
            case "/admin/admin.css" -> asset(exchange, "admin.css", "text/css");
            case "/admin/admin.js" -> asset(exchange, "admin.js", "text/javascript");
            case "/admin/api/login" -> {
                JSONObject body = readPost(exchange);
                if (body != null) login(exchange, body.optString("password", ""));
            }
            case "/admin/api/config", "/admin/api/account", "/admin/api/account-health", "/admin/api/status", "/admin/api/token", "/admin/api/logout" -> {
                String session = cookie(exchange);
                if (!signedIn(session)) {
                    Gateway.send(exchange, 401, Gateway.error("admin_sign_in_required"));
                    return;
                }
                switch (path) {
                    case "/admin/api/config" -> {
                        if (Gateway.method(exchange, "GET")) Gateway.send(exchange, 200, config());
                    }
                    case "/admin/api/status" -> {
                        if (Gateway.method(exchange, "GET")) Gateway.send(exchange, 200, gateway.status());
                    }
                    case "/admin/api/account-health" -> {
                        if (Gateway.method(exchange, "GET")) Gateway.send(exchange, 200, gateway.accountHealth());
                    }
                    case "/admin/api/account" -> {
                        JSONObject body = readPost(exchange);
                        if (body != null) updateAccount(exchange, body);
                    }
                    case "/admin/api/token" -> {
                        if (readPost(exchange) != null) {
                            Gateway.send(exchange, 200, new JSONObject().put("token", settings.rotateToken()));
                        }
                    }
                    case "/admin/api/logout" -> {
                        if (readPost(exchange) != null) {
                            signOut(session);
                            setCookie(exchange, "", 0);
                            Gateway.send(exchange, 200, new JSONObject().put("ok", true));
                        }
                    }
                }
            }
            default -> Gateway.send(exchange, 404, Gateway.error("not_found"));
        }
    }

    private void updateAccount(HttpExchange exchange, JSONObject body) throws IOException {
        try {
            gateway.configureAccount(body);
        } catch (JSONException error) {
            Gateway.send(exchange, 400, Gateway.error("invalid_body"));
            return;
        } catch (IllegalArgumentException error) {
            String reason = error.getMessage();
            if (!"invalid_account_credentials".equals(reason) && !"invalid_vin".equals(reason) &&
                    !"invalid_operation_pin".equals(reason)) reason = "invalid_account_credentials";
            Gateway.send(exchange, 400, Gateway.error(reason));
            return;
        }
        Gateway.send(exchange, 200, config());
    }

    private JSONObject config() {
        GatewaySettings.Account account = settings.account();
        JSONObject config = new JSONObject().put("accountConfigured", account != null)
                .put("tokenConfigured", settings.tokenConfigured()).put("accountHealth", gateway.accountHealth());
        if (account != null) {
            config.put("username", account.username()).put("authorized", account.authorized()).put("vin", account.vin());
        }
        return config;
    }

    private synchronized void login(HttpExchange exchange, String password) throws IOException {
        long now = System.currentTimeMillis();
        if (now - failureWindow >= LOGIN_WINDOW_MS) {
            failureWindow = now;
            loginFailures = 0;
        }
        if (loginFailures >= MAX_LOGIN_FAILURES) {
            exchange.getResponseHeaders().set("Retry-After", String.valueOf((failureWindow + LOGIN_WINDOW_MS - now + 999) / 1000));
            Gateway.send(exchange, 429, Gateway.error("too_many_attempts"));
            return;
        }
        if (!MessageDigest.isEqual(passwordHash, GatewaySettings.hash(password))) {
            loginFailures++;
            Gateway.send(exchange, 401, Gateway.error("invalid_admin_password"));
            return;
        }
        loginFailures = 0;
        sessions.values().removeIf(expiry -> expiry <= now);
        sessions.remove(cookie(exchange));
        if (sessions.size() >= 16) sessions.remove(sessions.keySet().iterator().next());
        String session = GatewaySettings.randomSecret();
        sessions.put(session, now + SESSION_SECONDS * 1000L);
        setCookie(exchange, session, SESSION_SECONDS);
        Gateway.send(exchange, 200, config());
    }

    private synchronized boolean signedIn(String session) {
        Long expiry = sessions.get(session);
        if (expiry == null) return false;
        if (expiry > System.currentTimeMillis()) return true;
        sessions.remove(session);
        return false;
    }

    private synchronized void signOut(String session) { sessions.remove(session); }

    private static String cookie(HttpExchange exchange) {
        var values = exchange.getRequestHeaders().get("Cookie");
        if (values != null) {
            String prefix = COOKIE + "=";
            for (String header : values) {
                for (String fragment : header.split(";")) {
                    String entry = fragment.trim();
                    if (entry.startsWith(prefix)) return entry.substring(prefix.length());
                }
            }
        }
        return "";
    }

    private static void setCookie(HttpExchange exchange, String value, int maxAge) {
        exchange.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + value + "; Max-Age=" + maxAge +
                "; Path=/; Secure; HttpOnly; SameSite=Strict");
    }

    private static JSONObject readPost(HttpExchange exchange) throws IOException {
        if (!Gateway.method(exchange, "POST")) return null;
        // A cross-origin form cannot set this header, and the server does not grant CORS access.
        if (!"1".equals(exchange.getRequestHeaders().getFirst("X-QCBY-Admin"))) {
            Gateway.send(exchange, 403, Gateway.error("admin_request_header_required"));
            return null;
        }
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
            Gateway.send(exchange, 415, Gateway.error("use_application_json"));
            return null;
        }
        byte[] body = exchange.getRequestBody().readNBytes(4097);
        if (body.length > 4096) {
            Gateway.send(exchange, 413, Gateway.error("body_too_large"));
            return null;
        }
        try {
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException error) {
            Gateway.send(exchange, 400, Gateway.error("invalid_body"));
            return null;
        }
    }

    private static void asset(HttpExchange exchange, String name, String type) throws IOException {
        if (!Gateway.method(exchange, "GET")) return;
        try (var content = GatewayAdmin.class.getResourceAsStream("/admin/" + name)) {
            if (content == null) throw new IOException("Missing admin page resource.");
            Gateway.send(exchange, 200, type + "; charset=utf-8", content.readAllBytes());
        }
    }
}

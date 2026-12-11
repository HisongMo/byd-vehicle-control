package com.qcby.vehiclecontrol;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

final class GatewaySettings {
    private static final SecureRandom RANDOM = new SecureRandom();

    record Account(String username, String password, String pin, boolean authorized, String vin) {
        Account {
            username = username.trim();
            vin = vin.trim();
            if (username.isEmpty() || username.length() > 128 || password.isBlank() || password.length() > 256) {
                throw new IllegalArgumentException("invalid_account_credentials");
            }
            if (!pin.matches("[0-9]{6}")) throw new IllegalArgumentException("invalid_operation_pin");
            if (!vin.isEmpty() && !vin.matches("(?i)[A-HJ-NPR-Z0-9]{17}")) throw new IllegalArgumentException("invalid_vin");
        }

        GatewayVehicle vehicle() { return new GatewayVehicle(username, password, pin, authorized, vin); }

        Account withVin(String selected) { return new Account(username, password, pin, authorized, selected); }

        @Override public String toString() { return "Account([redacted])"; }
    }

    private final Path accountFile;
    private final Path tokenFile;
    private volatile Account account;
    private volatile byte[] tokenHash;

    GatewaySettings(Path directory) throws IOException {
        accountFile = directory.resolve("account.json");
        tokenFile = directory.resolve("device-token.sha256");
        if (Files.notExists(accountFile)) {
            String username = Gateway.env("BYD_USERNAME", "");
            String password = Gateway.env("BYD_PASSWORD", "");
            String pin = Gateway.env("BYD_PIN", "");
            if (!(username.isEmpty() && password.isEmpty() && pin.isEmpty())) {
                String authorized = Gateway.env("BYD_AUTHORIZED_ACCOUNT", "false");
                if (!authorized.equals("true") && !authorized.equals("false")) {
                    throw new IllegalArgumentException("BYD_AUTHORIZED_ACCOUNT must be true or false.");
                }
                account = new Account(username, password, pin, Boolean.parseBoolean(authorized), Gateway.env("BYD_VIN", ""));
            }
        } else {
            JSONObject saved = new JSONObject(Files.readString(accountFile));
            account = new Account(saved.getString("username"), saved.getString("password"), saved.getString("pin"),
                    saved.getBoolean("authorized"), saved.getString("vin"));
        }

        if (Files.notExists(tokenFile)) {
            String token = Gateway.env("GATEWAY_TOKEN", "");
            if (!token.isEmpty()) {
                if (!validToken(token)) throw new IllegalArgumentException("GATEWAY_TOKEN must be 64 hex characters.");
                tokenHash = hash(token);
            }
        } else {
            String encodedHash = Files.readString(tokenFile).trim();
            if (!validToken(encodedHash)) throw new IOException("Invalid saved token hash.");
            tokenHash = HexFormat.of().parseHex(encodedHash);
        }
    }

    Account account() { return account; }
    boolean tokenConfigured() { return tokenHash != null; }

    boolean accepts(String token) {
        byte[] expected = tokenHash;
        return expected != null && validToken(token) && MessageDigest.isEqual(expected, hash(token));
    }

    private static boolean validToken(String value) { return value.matches("[0-9a-fA-F]{64}"); }

    void saveAccount(Account updated) throws IOException {
        JSONObject data = new JSONObject().put("username", updated.username()).put("password", updated.password())
                .put("pin", updated.pin()).put("authorized", updated.authorized()).put("vin", updated.vin());
        writePrivate(accountFile, data.toString());
        account = updated;
    }

    void rememberVehicle(String vin) throws IOException {
        Account current = account;
        if (current != null && current.vin().isEmpty() && Files.isRegularFile(accountFile)) saveAccount(current.withVin(vin));
    }

    synchronized String rotateToken() throws IOException {
        String token = randomSecret();
        byte[] replacement = hash(token);
        writePrivate(tokenFile, HexFormat.of().formatHex(replacement));
        tokenHash = replacement;
        return token;
    }

    static void writePrivate(Path path, String content) throws IOException {
        // createTempFile creates a private file on POSIX systems. Rename keeps its permissions.
        Path temp = Files.createTempFile(path.getParent(), ".settings-", ".tmp");
        try {
            Files.writeString(temp, content);
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static String randomSecret() {
        byte[] values = new byte[32];
        RANDOM.nextBytes(values);
        return HexFormat.of().formatHex(values);
    }

    static byte[] hash(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}

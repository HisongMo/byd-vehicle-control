package com.qcby.vehiclecontrol;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

final class GatewayServerChan {
    private final URI destination;

    GatewayServerChan(String sendKey) {
        if (!sendKey.matches("SCT[0-9A-Za-z]{16,120}")) {
            throw new IllegalArgumentException("GATEWAY_SERVERCHAN_SENDKEY must be a ServerChan Turbo SendKey.");
        }
        destination = URI.create("https://sctapi.ftqq.com/" + sendKey + ".send");
    }

    void send(String title, String description) throws IOException {
        HttpURLConnection request = (HttpURLConnection) destination.toURL().openConnection();
        try {
            request.setRequestMethod("POST");
            request.setInstanceFollowRedirects(false);
            request.setConnectTimeout(8_000);
            request.setReadTimeout(8_000);
            request.setDoOutput(true);
            request.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            byte[] form = ("title=" + URLEncoder.encode(title, StandardCharsets.UTF_8) +
                    "&desp=" + URLEncoder.encode(description, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
            request.setFixedLengthStreamingMode(form.length);
            try (var output = request.getOutputStream()) {
                output.write(form);
            }
            if (request.getResponseCode() != 200) throw new IOException("Notification HTTP failure.");
            try (var input = request.getInputStream()) {
                byte[] response = input.readNBytes(16_385);
                if (response.length > 16_384 || new JSONObject(new String(response, StandardCharsets.UTF_8)).optInt("code", -1) != 0) {
                    throw new IOException("Notification rejected.");
                }
            }
        } catch (JSONException error) {
            throw new IOException("Invalid notification response.");
        } finally {
            request.disconnect();
        }
    }
}

package com.qcby.vehiclecontrol;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Objects;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public final class SettingsStore {
    static final String SETTINGS = "vehicle_settings";
    private static final String KEY_ALIAS = "vehicle-api-password";
    private static final String PASSWORD = "encrypted_password";
    private static final String PASSWORD_IV = "password_iv";
    private static final String LEGACY_LAN_ALIAS = "esp32-legacy-lan-password";
    private static final String LEGACY_LAN_IP = "legacy_lan_ip";
    private static final String LEGACY_LAN_CODE = "legacy_lan_encrypted_code";
    private static final String LEGACY_LAN_IV = "legacy_lan_iv";
    private static final String LEGACY_KEY_ALIAS = "byd-legacy-key-cache";
    private static final String LEGACY_KEY = "legacy_key_ciphertext";
    private static final String LEGACY_KEY_IV = "legacy_key_iv";

    public record LegacyLan(String ip, String code) {
        @Override public String toString() { return "LegacyLan"; }
    }

    public record LegacyKeyCache(String mac, String phone, String password, boolean bleOnly) {
        private static final LegacyKeyCache EMPTY = new LegacyKeyCache("", "", "", false);

        public boolean isPresent() {
            return !mac.isEmpty() || !phone.isEmpty() || !password.isEmpty();
        }

        @Override public String toString() { return "LegacyKeyCache"; }
    }

    record Monitor(String address, String name, boolean autoUnlock, boolean autoLock, boolean atBoot,
                   int near, int far, int cooldownSeconds) {
        boolean enabled() {
            return autoUnlock || autoLock;
        }
        boolean ready() {
            return enabled() && !address.isEmpty();
        }
    }

    private final SharedPreferences preferences;

    SettingsStore(Context context) {
        preferences = context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE);
    }

    String scheme() {
        return preferences.getString("scheme", "https");
    }

    String host() {
        return preferences.getString("host", "");
    }

    boolean apiConfigured() {
        return scheme().equals("account") && !host().isEmpty() && preferences.contains(PASSWORD);
    }

    boolean authorizedAccount() {
        return preferences.getBoolean("authorized_account", false);
    }

    VehicleApi.Endpoint endpoint() throws IOException {
        if (!apiConfigured()) throw new IOException("请先登录比亚迪账号并选择车辆。");
        return VehicleApi.Endpoint.parse(scheme(), host(), password());
    }

    void saveAccount(String username, String record) throws IOException {
        saveApi("account", username, record);
    }

    void logout() throws IOException {
        if (!preferences.edit().remove("host").remove(PASSWORD).remove(PASSWORD_IV)
                .remove("scheme").remove("monitor_enabled")
                .remove("authorized_account")
                .putBoolean("auto_unlock", false).putBoolean("auto_lock", false).commit()) {
            throw new IOException("退出登录失败");
        }
    }

    String password() throws IOException {
        String encrypted = preferences.getString(PASSWORD, null);
        if (encrypted == null) return "";
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] iv = Base64.decode(preferences.getString(PASSWORD_IV, ""), Base64.NO_WRAP);
            cipher.init(Cipher.DECRYPT_MODE, secretKey(false), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)),
                    StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("无法读取控车密码，请在设置中重新保存。", e);
        }
    }

    void saveApi(String scheme, String host, String password) throws IOException {
        String address = host.trim();
        SharedPreferences.Editor editor = preferences.edit().putString("scheme", scheme);
        if (address.isEmpty() && password.isEmpty()) {
            editor.remove("host").remove(PASSWORD).remove(PASSWORD_IV);
        } else {
            VehicleApi.Endpoint endpoint = VehicleApi.Endpoint.parse(scheme, address, password);
            if (scheme.equals("account")) {
                try {
                    editor.putBoolean("authorized_account",
                            new org.json.JSONObject(password).optBoolean("authorizedAccount", false));
                } catch (org.json.JSONException error) {
                    throw new IOException("账号信息格式异常，请重新登录。");
                }
            }
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, secretKey(true));
                editor.putString("host", endpoint.authority())
                        .putString(PASSWORD_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                        .putString(PASSWORD, Base64.encodeToString(
                                cipher.doFinal(password.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP));
            } catch (GeneralSecurityException e) {
                throw new IOException("无法加密控车密码。", e);
            }
        }
        if (!editor.commit()) throw new IOException("保存 API 设置失败。");
    }

    Monitor monitor() {
        boolean previous = preferences.getBoolean("monitor_enabled", false);
        return new Monitor(preferences.getString("address", ""),
                preferences.getString("device_name", ""),
                preferences.getBoolean("auto_unlock", previous),
                preferences.getBoolean("auto_lock", previous),
                preferences.getBoolean("at_boot", false),
                preferences.getInt("near", -60),
                preferences.getInt("far", -82),
                preferences.getInt("cooldown", 30));
    }

    void saveMonitor(boolean autoUnlock, boolean autoLock, boolean atBoot, int near, int far,
                     int cooldown) throws IOException {
        if (near < -100 || near > -20 || far < -110 || far >= near) {
            throw new IOException("靠近阈值须在 −100 到 −20 dBm，远离阈值须在 −110 dBm 以上且小于靠近阈值。");
        }
        if (cooldown < 5 || cooldown > 3600) throw new IOException("冷却时间须在 5 到 3600 秒之间。");
        if (!preferences.edit().remove("monitor_enabled").putBoolean("auto_unlock", autoUnlock)
                .putBoolean("auto_lock", autoLock).putBoolean("at_boot", atBoot)
                .remove("power_on").putInt("near", near).putInt("far", far)
                .putInt("cooldown", cooldown).commit()) {
            throw new IOException("保存自动化设置失败。");
        }
    }

    void bind(String address, String name) throws IOException {
        SharedPreferences.Editor editor = preferences.edit()
                .putString("address", address).putString("device_name", name);
        if (!Objects.equals(address, monitor().address())) {
            editor.remove("monitor_enabled").putBoolean("auto_unlock", false).putBoolean("auto_lock", false);
        }
        if (!editor.commit()) throw new IOException("保存车辆绑定失败。");
    }

    public static LegacyLan readLegacyLan(Context context) throws IOException {
        SharedPreferences prefs = new SettingsStore(context).preferences;
        String ip = prefs.getString(LEGACY_LAN_IP, "");
        String ciphertext = prefs.getString(LEGACY_LAN_CODE, null);
        if (ciphertext == null) return new LegacyLan(ip, "");
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] iv = Base64.decode(prefs.getString(LEGACY_LAN_IV, ""), Base64.NO_WRAP);
            cipher.init(Cipher.DECRYPT_MODE, secretKey(LEGACY_LAN_ALIAS, false), new GCMParameterSpec(128, iv));
            cipher.updateAAD(ip.getBytes(StandardCharsets.US_ASCII));
            byte[] plaintext = cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP));
            try {
                return new LegacyLan(ip, new String(plaintext, StandardCharsets.UTF_8));
            } finally {
                java.util.Arrays.fill(plaintext, (byte) 0);
            }
        } catch (GeneralSecurityException | IOException | IllegalArgumentException e) {
            throw new IOException("无法读取已保存的 LAN 口令，请重新输入。");
        }
    }

    public static void saveLegacyLan(Context context, String ip, String code) throws IOException {
        SharedPreferences prefs = new SettingsStore(context).preferences;
        byte[] plaintext = code.getBytes(StandardCharsets.UTF_8);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey(LEGACY_LAN_ALIAS, true));
            cipher.updateAAD(ip.getBytes(StandardCharsets.US_ASCII));
            String ciphertext = Base64.encodeToString(cipher.doFinal(plaintext), Base64.NO_WRAP);
            if (!prefs.edit().putString(LEGACY_LAN_IP, ip).putString(LEGACY_LAN_CODE, ciphertext)
                    .putString(LEGACY_LAN_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP)).commit()) {
                throw new IOException("保存 LAN 设置失败。");
            }
        } catch (GeneralSecurityException e) {
            throw new IOException("无法加密 LAN 口令。");
        } finally {
            java.util.Arrays.fill(plaintext, (byte) 0);
        }
    }

    public static synchronized LegacyKeyCache readLegacyKey(Context context) {
        try {
            SharedPreferences prefs = new SettingsStore(context).preferences;
            String ciphertext = prefs.getString(LEGACY_KEY, null);
            if (ciphertext == null) return LegacyKeyCache.EMPTY;

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] iv = Base64.decode(prefs.getString(LEGACY_KEY_IV, ""), Base64.NO_WRAP);
            cipher.init(Cipher.DECRYPT_MODE, secretKey(LEGACY_KEY_ALIAS, false), new GCMParameterSpec(128, iv));
            byte[] plaintext = cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP));
            try {
                JSONObject key = new JSONObject(new String(plaintext, StandardCharsets.UTF_8));
                return new LegacyKeyCache(key.getString("mac"), key.getString("phone"),
                        key.getString("password"), key.getBoolean("bleOnly"));
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
        } catch (GeneralSecurityException | IOException | JSONException | RuntimeException ignored) {
            return LegacyKeyCache.EMPTY;
        }
    }

    public static synchronized boolean saveLegacyKey(Context context, String mac, String phone, String password,
                                                     boolean bleOnly) {
        try {
            SharedPreferences prefs = new SettingsStore(context).preferences;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey(LEGACY_KEY_ALIAS, true));
            byte[] plaintext = new JSONObject().put("mac", Objects.requireNonNull(mac))
                    .put("phone", Objects.requireNonNull(phone)).put("password", Objects.requireNonNull(password))
                    .put("bleOnly", bleOnly).toString().getBytes(StandardCharsets.UTF_8);
            try {
                String ciphertext = Base64.encodeToString(cipher.doFinal(plaintext), Base64.NO_WRAP);
                String iv = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
                return prefs.edit().putString(LEGACY_KEY, ciphertext).putString(LEGACY_KEY_IV, iv).commit();
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
        } catch (GeneralSecurityException | IOException | JSONException | RuntimeException ignored) {
            return false;
        }
    }

    public static synchronized void clearLegacyKey(Context context) {
        SharedPreferences prefs = new SettingsStore(context).preferences;
        if (!prefs.edit().remove(LEGACY_KEY).remove(LEGACY_KEY_IV).commit()) {
            throw new IllegalStateException("Unable to clear the legacy key cache");
        }
    }

    private SecretKey secretKey(boolean create) throws GeneralSecurityException, IOException {
        return secretKey(KEY_ALIAS, create);
    }

    private static SecretKey secretKey(String alias, boolean create) throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        SecretKey stored = (SecretKey) keyStore.getKey(alias, null);
        if (stored != null) return stored;
        if (!create) throw new GeneralSecurityException("Encryption key is unavailable");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}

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
    private static final String LEGACY_LAN_ALIAS = "esp32-legacy-lan-password";
    private static final String LEGACY_LAN_IP = "legacy_lan_ip";
    private static final String LEGACY_LAN_CODE = "legacy_lan_encrypted_code";
    private static final String LEGACY_LAN_IV = "legacy_lan_iv";
    private static final String LEGACY_KEY_ALIAS = "byd-legacy-key-cache";
    private static final String LEGACY_KEY = "legacy_key_ciphertext";
    private static final String LEGACY_KEY_IV = "legacy_key_iv";
    private static final String DK_KEY_ALIAS = "byd-dk-key-cache";
    private static final String DK_KEY = "dk_key_ciphertext";
    private static final String DK_KEY_IV = "dk_key_iv";

    public record LegacyLan(String ip, String code) {
        @Override public String toString() { return "LegacyLan"; }
    }

    public record LegacyKeyCache(String mac, String phone, String password, boolean bleOnly, int addrType) {
        private static final LegacyKeyCache EMPTY = new LegacyKeyCache("", "", "", false, -1);

        public boolean isPresent() {
            return !mac.isEmpty() || !phone.isEmpty() || !password.isEmpty();
        }

        @Override public String toString() { return "LegacyKeyCache"; }
    }

    public record DkKeyCache(String mac, int addrType, int keySlot, String dkHex, int protocol, long expireTime) {
        private static final DkKeyCache EMPTY = new DkKeyCache("", 0, -1, "", 1, 0L);

        public boolean isPresent() {
            return !mac.isEmpty() || !dkHex.isEmpty();
        }

        @Override public String toString() { return "DkKeyCache"; }
    }

    private SettingsStore() {}

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE);
    }

    public static LegacyLan readLegacyLan(Context context) throws IOException {
        SharedPreferences prefs = preferences(context);
        String ip = prefs.getString(LEGACY_LAN_IP, "192.168.1.135");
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
                Arrays.fill(plaintext, (byte) 0);
            }
        } catch (GeneralSecurityException | IOException | IllegalArgumentException e) {
            throw new IOException("无法读取已保存的 LAN 口令，请重新输入。");
        }
    }

    public static void saveLegacyLan(Context context, String ip, String code) throws IOException {
        SharedPreferences prefs = preferences(context);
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
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    public static synchronized LegacyKeyCache readLegacyKey(Context context) {
        try {
            SharedPreferences prefs = preferences(context);
            String ciphertext = prefs.getString(LEGACY_KEY, null);
            if (ciphertext == null) return LegacyKeyCache.EMPTY;

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] iv = Base64.decode(prefs.getString(LEGACY_KEY_IV, ""), Base64.NO_WRAP);
            cipher.init(Cipher.DECRYPT_MODE, secretKey(LEGACY_KEY_ALIAS, false), new GCMParameterSpec(128, iv));
            byte[] plaintext = cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP));
            try {
                JSONObject key = new JSONObject(new String(plaintext, StandardCharsets.UTF_8));
                return new LegacyKeyCache(key.getString("mac"), key.getString("phone"),
                        key.getString("password"), key.getBoolean("bleOnly"), key.optInt("addrType", -1));
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
        } catch (GeneralSecurityException | IOException | JSONException | RuntimeException ignored) {
            return LegacyKeyCache.EMPTY;
        }
    }

    public static synchronized boolean saveLegacyKey(Context context, String mac, String phone, String password,
                                                     boolean bleOnly, int addrType) {
        try {
            SharedPreferences prefs = preferences(context);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey(LEGACY_KEY_ALIAS, true));
            byte[] plaintext = new JSONObject().put("mac", Objects.requireNonNull(mac))
                    .put("phone", Objects.requireNonNull(phone)).put("password", Objects.requireNonNull(password))
                    .put("bleOnly", bleOnly).put("addrType", addrType).toString().getBytes(StandardCharsets.UTF_8);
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

    public static synchronized DkKeyCache readDkKey(Context context) {
        try {
            SharedPreferences prefs = preferences(context);
            String ciphertext = prefs.getString(DK_KEY, null);
            if (ciphertext == null) return DkKeyCache.EMPTY;

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] iv = Base64.decode(prefs.getString(DK_KEY_IV, ""), Base64.NO_WRAP);
            cipher.init(Cipher.DECRYPT_MODE, secretKey(DK_KEY_ALIAS, false), new GCMParameterSpec(128, iv));
            byte[] plaintext = cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP));
            try {
                JSONObject obj = new JSONObject(new String(plaintext, StandardCharsets.UTF_8));
                return new DkKeyCache(
                        obj.optString("mac", ""),
                        obj.has("addressChoice") ? obj.optInt("addrType", -1) :
                                (obj.optInt("addrType", 0) == 1 ? 1 : -1),
                        obj.optInt("keySlot", -1),
                        obj.optString("dkHex", ""),
                        obj.optInt("protocol", 1),
                        obj.optLong("expireTime", 0L));
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
        } catch (GeneralSecurityException | IOException | JSONException | RuntimeException ignored) {
            return DkKeyCache.EMPTY;
        }
    }

    public static synchronized boolean saveDkKey(Context context, String mac, int addrType, int keySlot,
                                                 String dkHex, int protocol, long expireTime) {
        try {
            SharedPreferences prefs = preferences(context);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey(DK_KEY_ALIAS, true));
            byte[] plaintext = new JSONObject()
                    .put("mac", Objects.requireNonNull(mac))
                    .put("addrType", addrType).put("addressChoice", true)
                    .put("keySlot", keySlot)
                    .put("dkHex", Objects.requireNonNull(dkHex))
                    .put("protocol", protocol)
                    .put("expireTime", expireTime)
                    .toString().getBytes(StandardCharsets.UTF_8);
            try {
                String ciphertext = Base64.encodeToString(cipher.doFinal(plaintext), Base64.NO_WRAP);
                String iv = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
                return prefs.edit().putString(DK_KEY, ciphertext).putString(DK_KEY_IV, iv).commit();
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
        } catch (GeneralSecurityException | IOException | JSONException | RuntimeException ignored) {
            return false;
        }
    }

    public static synchronized void clearLegacyKey(Context context) {
        SharedPreferences prefs = preferences(context);
        if (!prefs.edit().remove(LEGACY_KEY).remove(LEGACY_KEY_IV).remove(DK_KEY).remove(DK_KEY_IV).commit()) {
            throw new IllegalStateException("Unable to clear the key cache");
        }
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

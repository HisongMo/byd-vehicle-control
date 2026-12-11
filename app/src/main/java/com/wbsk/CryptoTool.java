package com.wbsk;

public final class CryptoTool {
    private static volatile boolean loaded = false;
    private static String loadError = "";

    private CryptoTool() {
    }

    public static synchronized void ensureLoaded() {
        if (loaded) return;
        try {
            System.loadLibrary("wbsk_crypto_tool");
            loaded = true;
            loadError = "";
        } catch (Throwable t) {
            loaded = false;
            loadError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    public static boolean isLoaded() {
        ensureLoaded();
        return loaded;
    }

    public static String lastError() {
        ensureLoaded();
        return loadError;
    }

    public static native byte[] aesEncryptByteArr(byte[] data, String key, byte[] iv);

    public static native byte[] aesDecryptByteArr(byte[] data, String key, byte[] iv);
}

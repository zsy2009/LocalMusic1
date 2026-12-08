package org.musiccloud.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

final class Activation {
    static final String ASSET = "musiccloud-activation.json";
    private static final Pattern RELAY_HOSTNAME = Pattern.compile(
            "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?",
            Pattern.CASE_INSENSITIVE);
    private static final String KEY_ALIAS = "musiccloud-authorization-v1";
    private final JSONObject envelope;
    private final String identity;
    private final SharedPreferences preferences;

    Activation(Context context) throws IOException, JSONException {
        JSONObject packaged;
        try (InputStream input = context.getAssets().open(ASSET)) {
            byte[] bytes = new byte[8192];
            int size = 0;
            int count;
            while (size < bytes.length && (count = input.read(bytes, size, bytes.length - size)) != -1) {
                size += count;
            }
            if (size == bytes.length) throw new IOException("Activation asset is too large");
            packaged = new JSONObject(new String(bytes, 0, size, StandardCharsets.UTF_8));
        }
        if (packaged.getInt("version") != 1) throw new JSONException("Unsupported activation asset");
        preferences = context.getSharedPreferences("activation", Context.MODE_PRIVATE);
        boolean updateOnly = packaged.optBoolean("update_only");
        envelope = updateOnly ? null : packaged;
        identity = updateOnly ? preferences.getString("id", "") : packaged.getString("id");
        if ((!updateOnly || !identity.isEmpty()) && !UUID.fromString(identity).toString().equals(identity)) {
            throw new JSONException("Invalid activation identity");
        }
    }

    boolean canUnlock() {
        return envelope != null;
    }

    Settings unlock(String text) throws GeneralSecurityException, JSONException {
        if (!canUnlock()) throw new GeneralSecurityException("Update package has no activation data");
        return unlock(envelope, text);
    }

    static Settings unlock(JSONObject envelope, String text) throws GeneralSecurityException, JSONException {
        String identity = envelope.getString("id");
        String code = text.trim();
        if (!code.matches("MC1-[A-Za-z0-9_-]{22}")) throw new GeneralSecurityException("Invalid code");
        PBEKeySpec spec = new PBEKeySpec(code.toCharArray(), decode(envelope.getString("salt")), 210_000, 256);
        try {
            byte[] bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(bytes, "AES"),
                    new GCMParameterSpec(128, decode(envelope.getString("nonce"))));
            cipher.updateAAD(("musiccloud-activation:v1:" + identity).getBytes(StandardCharsets.UTF_8));
            byte[] plaintext = cipher.doFinal(decode(envelope.getString("ciphertext")));
            return new Settings(identity, new JSONObject(new String(plaintext, StandardCharsets.UTF_8)));
        } finally {
            spec.clearPassword();
        }
    }

    Settings restore() throws GeneralSecurityException, IOException, JSONException {
        if (!hasSaved()) return null;
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey key = (SecretKey) store.getKey(KEY_ALIAS, null);
        if (key == null) return null;
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, decode(preferences.getString("iv", ""))));
        cipher.updateAAD(identity.getBytes(StandardCharsets.UTF_8));
        return parse(cipher.doFinal(decode(preferences.getString("settings", ""))));
    }

    boolean hasSaved() {
        return !identity.isEmpty() && identity.equals(preferences.getString("id", null));
    }

    void save(Settings settings) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey key = (SecretKey) store.getKey(KEY_ALIAS, null);
        if (key == null) {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build());
            key = generator.generateKey();
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(identity.getBytes(StandardCharsets.UTF_8));
        byte[] ciphertext = cipher.doFinal(settings.document.toString().getBytes(StandardCharsets.UTF_8));
        if (!preferences.edit().putString("id", identity).putString("iv", encode(cipher.getIV()))
                .putString("settings", encode(ciphertext)).commit()) {
            throw new IOException("Could not save Android authorization");
        }
    }

    String override(String key) {
        return preferences.getString(identity + "." + key, "");
    }

    void updateOverrides(String host, String port) {
        preferences.edit().putString(identity + ".host", host).putString(identity + ".port", port).apply();
    }

    void clear() {
        preferences.edit().remove("id").remove("iv").remove("settings").apply();
    }

    private Settings parse(byte[] bytes) throws JSONException {
        return new Settings(identity, new JSONObject(new String(bytes, StandardCharsets.UTF_8)));
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] decode(String value) {
        return Base64.getUrlDecoder().decode(value);
    }

    static boolean isIPv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) return false;
        }
        return true;
    }

    static boolean isRelayAddress(String host) {
        return host.length() <= 253 && (isIPv4(host) || RELAY_HOSTNAME.matcher(host).matches());
    }

    static final class Settings {
        final JSONObject document;
        final String username;
        final String ipv4;
        final int sshPort;
        final String fingerprint;
        final String httpsHost;
        final int relayPort;
        final String password;

        Settings(String identity, JSONObject json) throws JSONException {
            document = json;
            username = "mc-" + identity;
            ipv4 = json.getString("ipv4");
            sshPort = json.getInt("ssh_port");
            fingerprint = json.getString("ssh_fingerprint");
            httpsHost = json.getString("https_host");
            relayPort = json.getInt("relay_port");
            password = json.getString("password");
            if (!isIPv4(ipv4) || !validPort(sshPort) || !validPort(relayPort)
                    || !fingerprint.matches("SHA256:[A-Za-z0-9+/]{43}")
                    || !BuildConfig.TLS_HOST.equals(httpsHost)
                    || !password.matches("[A-Za-z0-9_-]{43}")) {
                throw new JSONException("Activation settings are invalid");
            }
        }

        String publicHttpsHost() {
            return BuildConfig.PUBLIC_RELAY_FINGERPRINT.equals(fingerprint) ? BuildConfig.PUBLIC_HTTPS_HOST : "";
        }

        static boolean validPort(int port) {
            return port >= 1 && port <= 65535;
        }
    }
}

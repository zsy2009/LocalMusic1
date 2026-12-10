package org.musiccloud.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class SessionStore {
    private static final String ALIAS = "musiccloud.account.v1";
    private static final String ENTRY = "session";
    private static final int IV_BYTES = 12;
    private final SharedPreferences preferences;

    SessionStore(Context context) {
        preferences = context.getSharedPreferences("native_account", Context.MODE_PRIVATE);
    }

    boolean hasSession() { return preferences.contains(ENTRY); }

    String read() {
        String saved = preferences.getString(ENTRY, "");
        if (saved.isEmpty()) return "";
        try {
            ByteBuffer input = ByteBuffer.wrap(Base64.decode(saved, Base64.NO_WRAP));
            byte[] iv = new byte[IV_BYTES];
            input.get(iv);
            byte[] encrypted = new byte[input.remaining()];
            input.get(encrypted);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IOException | RuntimeException error) {
            clear();
            return "";
        }
    }

    void save(String serialized) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key(true));
            byte[] iv = cipher.getIV();
            if (iv.length != IV_BYTES) throw new IOException("Unexpected keystore IV length");
            byte[] encrypted = cipher.doFinal(serialized.getBytes(StandardCharsets.UTF_8));
            byte[] bytes = ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted).array();
            preferences.edit().putString(ENTRY, Base64.encodeToString(bytes, Base64.NO_WRAP)).apply();
        } catch (GeneralSecurityException | RuntimeException error) {
            throw new IOException("无法保存登录状态，请重试。", error);
        }
    }

    void clear() { preferences.edit().remove(ENTRY).apply(); }

    private SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey(ALIAS, null) instanceof SecretKey existing) return existing;
        if (!create) throw new GeneralSecurityException("Session key missing");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}

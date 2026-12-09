package io.github.abxian.clipboardvault;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class ConnectionStore {
    private static final String KEY = "clipboard-vault-device";
    private final SharedPreferences prefs;

    ConnectionStore(Context context) {
        prefs = context.getSharedPreferences("connection", Context.MODE_PRIVATE);
    }

    Workspace load() throws Exception {
        String origin = prefs.getString("origin", "");
        String encoded = prefs.getString("encrypted", "");
        String nonce = prefs.getString("nonce", "");
        if (origin.isEmpty() || encoded.isEmpty() || nonce.isEmpty()) return null;
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(nonce, Base64.NO_WRAP)));
        cipher.updateAAD(origin.getBytes(StandardCharsets.UTF_8));
        byte[] plaintext = cipher.doFinal(Base64.decode(encoded, Base64.NO_WRAP));
        return new Workspace(origin, new String(plaintext, StandardCharsets.UTF_8));
    }

    void save(Workspace workspace) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        cipher.updateAAD(workspace.origin.getBytes(StandardCharsets.UTF_8));
        byte[] encrypted = cipher.doFinal(workspace.token().getBytes(StandardCharsets.UTF_8));
        boolean saved = prefs.edit().putString("origin", workspace.origin)
                .putString("encrypted", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString("nonce", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP)).commit();
        if (!saved) throw new GeneralSecurityException("could not persist encrypted connection");
    }

    void clear() {
        prefs.edit().clear().apply();
    }

    boolean autoUpload() { return prefs.getBoolean("autoUpload", false); }

    void setAutoUpload(boolean enabled) { prefs.edit().putBoolean("autoUpload", enabled).apply(); }

    long uploadedAt() { return prefs.getLong("uploadedAt", -1); }

    void setUploadedAt(long timestamp) { prefs.edit().putLong("uploadedAt", timestamp).apply(); }

    private static SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey(KEY, null) instanceof SecretKey existing) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return generator.generateKey();
    }
}

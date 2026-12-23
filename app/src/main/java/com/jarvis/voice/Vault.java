package com.jarvis.voice;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public class Vault {
    private static final String ALIAS = "jarvis_client_key_v2";
    private final SharedPreferences prefs;

    public Vault(Context c) {
        prefs = c.getSharedPreferences("jarvis_secure", Context.MODE_PRIVATE);
    }

    private SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);

        if (store.containsAlias(ALIAS)) {
            return (SecretKey) store.getKey(ALIAS, null);
        }

        KeyGenerator generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        );

        generator.init(new KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());

        return generator.generateKey();
    }

    public synchronized void save(String token) throws Exception {
        saveNamed("data", "iv", token);
    }

    public synchronized String read() throws Exception {
        return readNamed("data", "iv");
    }

    public synchronized void clear() {
        prefs.edit().remove("data").remove("iv").apply();
    }

    public synchronized void saveSecret(String name, String value) throws Exception {
        saveNamed("sec_data_" + name, "sec_iv_" + name, value);
    }

    public synchronized String readSecret(String name) throws Exception {
        return readNamed("sec_data_" + name, "sec_iv_" + name);
    }

    public synchronized void clearSecret(String name) {
        prefs.edit().remove("sec_data_" + name).remove("sec_iv_" + name).apply();
    }

    public synchronized boolean hasSecret(String name) {
        String d = prefs.getString("sec_data_" + name, "");
        String iv = prefs.getString("sec_iv_" + name, "");
        return !d.isEmpty() && !iv.isEmpty();
    }

    private void saveNamed(String dataKey, String ivKey, String value) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key());
        byte[] data = c.doFinal(value.getBytes(StandardCharsets.UTF_8));
        boolean saved = prefs.edit()
            .putString(dataKey, Base64.encodeToString(data, Base64.NO_WRAP))
            .putString(ivKey, Base64.encodeToString(c.getIV(), Base64.NO_WRAP))
            .commit();
        if (!saved) throw new Exception("Storage error");
    }

    private String readNamed(String dataKey, String ivKey) throws Exception {
        String data = prefs.getString(dataKey, "");
        String iv = prefs.getString(ivKey, "");
        if (data.isEmpty() || iv.isEmpty()) return "";
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(),
            new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
        return new String(
            c.doFinal(Base64.decode(data, Base64.NO_WRAP)),
            StandardCharsets.UTF_8
        );
    }
}

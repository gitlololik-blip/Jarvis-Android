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
            KeyProperties.PURPOSE_ENCRYPT |
            KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());

        return generator.generateKey();
    }

    public synchronized void save(String token) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key());

        byte[] data = c.doFinal(token.getBytes(StandardCharsets.UTF_8));

        boolean saved = prefs.edit()
            .putString("data", Base64.encodeToString(data, Base64.NO_WRAP))
            .putString("iv", Base64.encodeToString(c.getIV(), Base64.NO_WRAP))
            .commit();

        if (!saved) throw new Exception("Storage error");
    }

    public synchronized String read() throws Exception {
        String data = prefs.getString("data", "");
        String iv = prefs.getString("iv", "");

        if (data.isEmpty() || iv.isEmpty()) return "";

        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(),
            new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));

        return new String(
            c.doFinal(Base64.decode(data, Base64.NO_WRAP)),
            StandardCharsets.UTF_8
        );
    }

    public synchronized void clear() {
        prefs.edit().clear().apply();
    }
}

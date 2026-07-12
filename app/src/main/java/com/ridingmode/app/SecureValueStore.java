package com.ridingmode.app;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class SecureValueStore {
    private static final String TAG = "SecureValueStore";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "riding_mode_contacts_v1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String PREFIX = "enc-v1:";
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;
    private static final int MAX_PLAINTEXT_BYTES = 32 * 1024;
    private static final int MAX_ENCRYPTED_VALUE_CHARS = 64 * 1024;
    private static final Object KEY_LOCK = new Object();

    private SecureValueStore() { }

    static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    static String encrypt(String plaintext) {
        if (plaintext == null) return null;
        byte[] plaintextBytes = plaintext.getBytes(StandardCharsets.UTF_8);
        if (plaintextBytes.length > MAX_PLAINTEXT_BYTES) return null;
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] ciphertext = cipher.doFinal(plaintextBytes);
            String iv = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
            String body = Base64.encodeToString(ciphertext, Base64.NO_WRAP);
            return PREFIX + iv + ":" + body;
        } catch (Exception e) {
            Log.w(TAG, "Local contact encryption failed", e);
            return null;
        }
    }

    static String decrypt(String encryptedValue) {
        if (!isEncrypted(encryptedValue)
                || encryptedValue.length() > MAX_ENCRYPTED_VALUE_CHARS) return null;
        try {
            String payload = encryptedValue.substring(PREFIX.length());
            int separator = payload.indexOf(':');
            if (separator <= 0 || separator >= payload.length() - 1) return null;
            byte[] iv = Base64.decode(payload.substring(0, separator), Base64.NO_WRAP);
            byte[] ciphertext = Base64.decode(payload.substring(separator + 1), Base64.NO_WRAP);
            if (iv.length != GCM_IV_BYTES
                    || ciphertext.length < GCM_TAG_BYTES
                    || ciphertext.length > MAX_PLAINTEXT_BYTES + GCM_TAG_BYTES) return null;
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plaintext = cipher.doFinal(ciphertext);
            if (plaintext.length > MAX_PLAINTEXT_BYTES) return null;
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w(TAG, "Local contact decryption failed", e);
            return null;
        }
    }

    static void resetKey() {
        synchronized (KEY_LOCK) {
            try {
                KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
                keyStore.load(null);
                if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS);
            } catch (Exception e) {
                Log.w(TAG, "Local contact key reset failed", e);
            }
        }
    }

    private static SecretKey getOrCreateKey() throws Exception {
        synchronized (KEY_LOCK) {
            KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
            keyStore.load(null);
            if (keyStore.containsAlias(KEY_ALIAS)) {
                KeyStore.Entry entry = keyStore.getEntry(KEY_ALIAS, null);
                if (entry instanceof KeyStore.SecretKeyEntry) {
                    return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                }
                keyStore.deleteEntry(KEY_ALIAS);
            }

            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(false)
                    .build();
            generator.init(spec);
            return generator.generateKey();
        }
    }
}

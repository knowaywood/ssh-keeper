package io.sshkeeper.mobile;

import android.app.Activity;
import android.hardware.biometrics.*;
import android.os.CancellationSignal;
import android.security.keystore.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.function.Consumer;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

final class Vault {
    private static final String OLD_KEY = "ssh-keeper-v1";
    private static final String LOCAL_KEY = "ssh-keeper-local-v3";
    private static final String STORE = "AndroidKeyStore";
    private static final int AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG
        | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    // Never replace the old, per-operation key. It is still required to migrate saved records.
    static synchronized SecretKey localKey() throws Exception {
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);
        if (store.containsAlias(LOCAL_KEY)) return (SecretKey) store.getKey(LOCAL_KEY, null);
        KeyGenerator generator = KeyGenerator.getInstance("AES", STORE);
        generator.init(new KeyGenParameterSpec.Builder(LOCAL_KEY,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return generator.generateKey();
    }

    static void verify(Activity activity, String title, Runnable done, Consumer<String> failed) {
        prompt(activity, title, null, ignored -> done.run(), failed);
    }

    static void unlockOld(Activity activity, String identity, byte[] input, String title,
                          Consumer<byte[]> done, Consumer<String> failed) {
        Cipher cipher;
        try {
            KeyStore store = KeyStore.getInstance(STORE);
            store.load(null);
            cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, store.getKey(OLD_KEY, null), new GCMParameterSpec(128, input, 0, 12));
        } catch (Exception e) {
            Arrays.fill(input, (byte) 0);
            failed.accept("Cannot unlock the old credential. Restore it from a backup.");
            return;
        }
        prompt(activity, title, cipher, result -> {
            byte[] data;
            try {
                Cipher c = result.getCryptoObject().getCipher();
                c.updateAAD(identity.getBytes(StandardCharsets.UTF_8));
                data = c.doFinal(input, 12, input.length - 12);
            } catch (Exception e) {
                failed.accept("Could not read the old credential.");
                return;
            } finally { Arrays.fill(input, (byte) 0); }
            done.accept(data);
        }, reason -> { Arrays.fill(input, (byte) 0); failed.accept(reason); });
    }

    private static void prompt(Activity activity, String title, Cipher cipher,
                               Consumer<BiometricPrompt.AuthenticationResult> done, Consumer<String> failed) {
        try {
            BiometricPrompt prompt = new BiometricPrompt.Builder(activity)
                .setTitle(title).setAllowedAuthenticators(AUTH).build();
            BiometricPrompt.AuthenticationCallback callback = new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationError(int code, CharSequence text) {
                    failed.accept(text.toString());
                }
                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    if (activity.isDestroyed() || activity.isFinishing()) failed.accept("Verification interrupted.");
                    else done.accept(result);
                }
            };
            CancellationSignal signal = new CancellationSignal();
            if (cipher == null) prompt.authenticate(signal, activity.getMainExecutor(), callback);
            else prompt.authenticate(new BiometricPrompt.CryptoObject(cipher), signal, activity.getMainExecutor(), callback);
        } catch (RuntimeException e) {
            failed.accept("Device verification unavailable. Check your screen lock.");
        }
    }
}

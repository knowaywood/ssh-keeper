package io.sshkeeper.mobile;

import android.app.Activity;
import android.hardware.biometrics.*;
import android.os.CancellationSignal;
import android.security.keystore.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import java.util.function.Consumer;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

final class Vault {
    private static final String LABEL = "ssh-keeper-v1";
    private static final String STORE = "AndroidKeyStore";
    private static final int AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG
        | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    private static SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);
        if (store.containsAlias(LABEL)) return (SecretKey) store.getKey(LABEL, null);
        KeyGenerator generator = KeyGenerator.getInstance("AES", STORE);
        generator.init(new KeyGenParameterSpec.Builder(LABEL,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG |
                KeyProperties.AUTH_DEVICE_CREDENTIAL).build());
        return generator.generateKey();
    }

    // A fresh authenticated operation is required for each save or use.
    static void authenticate(Activity activity, String identity, byte[] input, boolean save,
                             Consumer<byte[]> done, Consumer<String> failed) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            if (save) cipher.init(Cipher.ENCRYPT_MODE, key());
            else cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, input, 0, 12));
            BiometricPrompt prompt = new BiometricPrompt.Builder(activity)
                .setTitle(save ? "保存 SSH 密码" : "使用已保存的密码")
                .setAllowedAuthenticators(AUTH).build();
            prompt.authenticate(new BiometricPrompt.CryptoObject(cipher), new CancellationSignal(),
                activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationError(int code, CharSequence text) {
                        Arrays.fill(input, (byte) 0);
                        failed.accept(text.toString());
                    }
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        try {
                            Cipher c = result.getCryptoObject().getCipher();
                            c.updateAAD(identity.getBytes(StandardCharsets.UTF_8));
                            if (save) {
                                byte[] data = c.doFinal(input);
                                byte[] iv = c.getIV();
                                byte[] blob = Arrays.copyOf(iv, iv.length + data.length);
                                System.arraycopy(data, 0, blob, iv.length, data.length);
                                done.accept(blob);
                            } else {
                                done.accept(c.doFinal(input, 12, input.length - 12));
                            }
                        } catch (Exception e) {
                            failed.accept("密码操作失败，请重新保存密码");
                        } finally { Arrays.fill(input, (byte) 0); }
                    }
                });
        } catch (Exception e) {
            Arrays.fill(input, (byte) 0);
            failed.accept("无法使用系统密钥库。请先设置锁屏密码，或使用临时密码连接。");
        }
    }
}

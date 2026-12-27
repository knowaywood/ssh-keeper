package io.sshkeeper.mobile;

import android.app.Activity;
import java.security.GeneralSecurityException;
import java.util.*;
import java.util.function.Consumer;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Device-local encrypted records. Only legacy records need an authenticated key to decrypt. */
final class Credentials implements AutoCloseable {
    static final String WRAP_ID = "ssh-keeper:credential-key:v2";
    private static final byte[] V2 = "SSHK-AES2:".getBytes(UTF_8);
    private static final byte[] FORMAT = "SSHK-AES3:".getBytes(UTF_8);
    private static final int IV = 12;
    private final byte[] oldKey;
    private SecretKey local;
    private boolean closed;

    Credentials() { this(null); }
    private Credentials(byte[] oldKey) { this.oldKey = oldKey; }

    @Override public void close() {
        if (oldKey != null) Arrays.fill(oldKey, (byte) 0);
        local = null;
        closed = true;
    }

    private static boolean startsWith(byte[] blob, byte[] prefix) {
        if (blob.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (blob[i] != prefix[i]) return false;
        return true;
    }

    static boolean current(byte[] blob) { return startsWith(blob, FORMAT); }
    static boolean wrapped(byte[] blob) { return startsWith(blob, V2); }

    static void verified(Activity activity, String title, boolean needsOldKey,
                         Consumer<Credentials> done, Consumer<String> failed) {
        if (!needsOldKey) {
            Vault.verify(activity, title, () -> done.accept(new Credentials()), failed);
            return;
        }
        String wrapped = activity.getSharedPreferences("credential-key", Activity.MODE_PRIVATE)
            .getString("wrapped", null);
        byte[] blob;
        try { blob = Base64.getDecoder().decode(wrapped == null ? "" : wrapped); }
        catch (IllegalArgumentException invalid) { failed.accept("Invalid old device key."); return; }
        if (blob.length == 0) { failed.accept("Missing old device key."); return; }
        Vault.unlockOld(activity, WRAP_ID, blob, title, key -> {
            if (key.length != 32) {
                Arrays.fill(key, (byte) 0);
                failed.accept("Invalid old device key.");
                return;
            }
            done.accept(new Credentials(key));
        }, failed);
    }

    byte[] convert(String id, byte[] input, boolean save) throws Exception {
        try {
            if (closed) throw new GeneralSecurityException("Credential operation ended");
            boolean v2 = !save && wrapped(input);
            if (v2 && oldKey == null) throw new GeneralSecurityException("Old key required");
            if (!v2 && local == null) local = Vault.localKey();
            SecretKey key = v2 ? new SecretKeySpec(oldKey, "AES") : local;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] format = v2 ? V2 : FORMAT;
            int offset = format.length + IV;
            if (save) cipher.init(Cipher.ENCRYPT_MODE, key);
            else {
                if (!startsWith(input, format) || input.length < offset + 16)
                    throw new GeneralSecurityException("Invalid record");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, input, format.length, IV));
            }
            cipher.updateAAD(format);
            cipher.updateAAD(id.getBytes(UTF_8));
            if (!save) return cipher.doFinal(input, offset, input.length - offset);
            byte[] nonce = cipher.getIV();
            if (nonce.length != IV) throw new GeneralSecurityException("Invalid nonce");
            byte[] data = cipher.doFinal(input);
            byte[] blob = Arrays.copyOf(format, offset + data.length);
            System.arraycopy(nonce, 0, blob, format.length, IV);
            System.arraycopy(data, 0, blob, offset, data.length);
            return blob;
        } finally { Arrays.fill(input, (byte) 0); }
    }

    static void use(Activity activity, String id, byte[] input, boolean save,
                    Consumer<byte[]> done, Consumer<String> failed) {
        if (!save && !current(input)) {
            Arrays.fill(input, (byte) 0);
            failed.accept("Older credential. Run Export Backup once to upgrade it, or save it again.");
            return;
        }
        new Credentials().apply(activity, id, input, save, done, failed);
    }

    void apply(Activity activity, String id, byte[] input, boolean save,
               Consumer<byte[]> done, Consumer<String> failed) {
        new Thread(() -> {
            byte[] output;
            try (Credentials ignored = this) { output = convert(id, input, save); }
            catch (Exception invalid) {
                activity.runOnUiThread(() -> failed.accept("Could not access the saved credential."));
                return;
            }
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed() || activity.isFinishing()) {
                    Arrays.fill(output, (byte) 0);
                    failed.accept("Credential access interrupted.");
                } else done.accept(output);
            });
        }, "credential-access").start();
    }
}

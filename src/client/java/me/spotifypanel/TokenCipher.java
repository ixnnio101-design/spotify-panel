package me.spotifypanel;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/** Local AES-GCM protection for the persisted Spotify refresh token. */
final class TokenCipher {
    private static final String PREFIX = "enc:v1:";
    private static final String KEY_FILE = ".spotify-panel-token.key";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private TokenCipher() {}

    static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    static String encrypt(String plaintext, Path configDirectory) throws IOException {
        if (plaintext == null || plaintext.isEmpty()) return "";
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(loadOrCreateKey(configDirectory), "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] payload = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, payload, 0, iv.length);
            System.arraycopy(encrypted, 0, payload, iv.length, encrypted.length);
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload);
        } catch (GeneralSecurityException e) {
            throw new IOException("AES-GCM encryption failed", e);
        }
    }

    static String decrypt(String stored, Path configDirectory) throws IOException {
        if (stored == null || stored.isEmpty()) return "";
        if (!isEncrypted(stored)) return stored;
        try {
            byte[] payload = Base64.getUrlDecoder().decode(stored.substring(PREFIX.length()));
            if (payload.length < IV_BYTES + 16) throw new IOException("Encrypted refresh token is truncated");
            byte[] iv = java.util.Arrays.copyOfRange(payload, 0, IV_BYTES);
            byte[] ciphertext = java.util.Arrays.copyOfRange(payload, IV_BYTES, payload.length);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,
                    new SecretKeySpec(loadOrCreateKey(configDirectory), "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(ciphertext), java.nio.charset.StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("Could not decrypt Spotify refresh token", e);
        }
    }

    private static synchronized byte[] loadOrCreateKey(Path configDirectory) throws IOException {
        Files.createDirectories(configDirectory);
        Path keyPath = configDirectory.resolve(KEY_FILE);
        if (Files.exists(keyPath)) return readKey(keyPath);

        byte[] key = new byte[KEY_BYTES];
        RANDOM.nextBytes(key);
        try {
            Files.write(keyPath, key, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            // Restrict access on POSIX systems. Windows inherits the user's config-directory ACL.
            try {
                Files.setPosixFilePermissions(keyPath,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException | IOException ignored) {
                // POSIX permissions are not available on every supported filesystem.
            }
            return key;
        } catch (FileAlreadyExistsException race) {
            return readKey(keyPath);
        }
    }

    private static byte[] readKey(Path keyPath) throws IOException {
        byte[] key = Files.readAllBytes(keyPath);
        if (key.length != KEY_BYTES) {
            throw new IOException("Spotify token encryption key has an invalid length: " + keyPath);
        }
        return key;
    }
}

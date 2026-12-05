package me.spotifypanel.integrations.spotify;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * AES-GCM protection for the persisted refresh token.
 *
 * The sidecar key keeps the token out of the plain JSON file. It is not an OS
 * credential vault: someone who copies both files can still decrypt the token.
 */
final class TokenCipher {
    private static final String PREFIX = "enc:v1:";
    private static final String KEY_FILE = ".spotify-panel-token.key";
    private static final byte[] AAD = "spotify-panel-refresh-token:v1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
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
            cipher.updateAAD(AAD);
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] payload = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, payload, 0, iv.length);
            System.arraycopy(encrypted, 0, payload, iv.length, encrypted.length);
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload);
        } catch (GeneralSecurityException e) {
            throw new IOException("Could not encrypt Spotify refresh token", e);
        }
    }

    static String decrypt(String stored, Path configDirectory) throws IOException {
        if (stored == null || stored.isEmpty()) return "";
        if (!isEncrypted(stored)) return stored; // supports transparent migration of old config files
        try {
            byte[] payload = Base64.getUrlDecoder().decode(stored.substring(PREFIX.length()));
            if (payload.length < IV_BYTES + 16) throw new IOException("Encrypted refresh token is truncated");
            byte[] iv = Arrays.copyOfRange(payload, 0, IV_BYTES);
            byte[] ciphertext = Arrays.copyOfRange(payload, IV_BYTES, payload.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,
                    new SecretKeySpec(loadExistingKey(configDirectory), "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(AAD);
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
            restrictFilePermissions(keyPath);
            return key;
        } catch (FileAlreadyExistsException race) {
            return readKey(keyPath);
        }
    }

    private static byte[] loadExistingKey(Path configDirectory) throws IOException {
        Path keyPath = configDirectory.resolve(KEY_FILE);
        if (!Files.isRegularFile(keyPath)) {
            throw new IOException("Spotify token encryption key is missing. Run /spotify login again.");
        }
        return readKey(keyPath);
    }

    private static byte[] readKey(Path keyPath) throws IOException {
        byte[] key = Files.readAllBytes(keyPath);
        if (key.length != KEY_BYTES) {
            throw new IOException("Spotify token encryption key has an invalid length: " + keyPath);
        }
        return key;
    }

    static void restrictFilePermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException | SecurityException ignored) {
            // Windows and filesystems without POSIX permissions use the directory's ACL.
        }
    }
}

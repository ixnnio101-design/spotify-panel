package me.spotifypanel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

final class TokenCipherTest {
    @TempDir
    Path tempDir;

    @Test
    void encryptsAndDecryptsRefreshTokens() throws Exception {
        String token = "spotify-refresh-token-secret";
        String encrypted = TokenCipher.encrypt(token, tempDir);

        assertNotEquals(token, encrypted);
        assertTrue(TokenCipher.isEncrypted(encrypted));
        assertEquals(token, TokenCipher.decrypt(encrypted, tempDir));
    }

    @Test
    void usesDifferentNoncesForRepeatedEncryption() throws Exception {
        String first = TokenCipher.encrypt("same-token", tempDir);
        String second = TokenCipher.encrypt("same-token", tempDir);

        assertNotEquals(first, second);
        assertEquals("same-token", TokenCipher.decrypt(first, tempDir));
        assertEquals("same-token", TokenCipher.decrypt(second, tempDir));
    }

    @Test
    void rejectsTamperedCiphertext() throws Exception {
        String encrypted = TokenCipher.encrypt("refresh-token", tempDir);
        String tampered = encrypted.substring(0, encrypted.length() - 2) + "AA";

        assertThrows(IOException.class, () -> TokenCipher.decrypt(tampered, tempDir));
    }
}

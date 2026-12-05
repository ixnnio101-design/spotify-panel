package me.spotifypanel.integrations.spotify;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

public final class Config {
    private static final Logger LOG = LoggerFactory.getLogger("spotifypanel");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public String clientId = "";
    public String refreshToken = "";
    public boolean visible = true;
    /** SSD-кэш выключен по умолчанию и включается командой /spotifycache ssd on. */
    public boolean ssdCacheEnabled = false;
    /** HTTP-прокси "host:port" для запросов к Spotify (пусто = напрямую). */
    public String proxy = "";
    /** ID плейлистов, добавленных по ссылке (/spotify playlist add). */
    public List<String> extraPlaylists = new ArrayList<>();

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("spotifypanel.json");
    }

    public static Config load() {
        try {
            Path p = file();
            if (Files.exists(p)) {
                com.google.gson.JsonObject json =
                        com.google.gson.JsonParser.parseString(Files.readString(p)).getAsJsonObject();
                Config c = GSON.fromJson(json, Config.class);
                if (c == null) c = new Config();

                String storedToken = json.has("refreshToken") && !json.get("refreshToken").isJsonNull()
                        ? json.get("refreshToken").getAsString() : "";
                if (TokenCipher.isEncrypted(storedToken)) {
                    try {
                        c.refreshToken = TokenCipher.decrypt(storedToken, p.getParent());
                    } catch (IOException decryptionError) {
                        c.refreshToken = "";
                        LOG.error("Не удалось расшифровать refresh token Spotify. Выполни /spotify login заново.",
                                decryptionError);
                    }
                } else {
                    // Migrate old plaintext configurations on the next save.
                    c.refreshToken = storedToken;
                    if (!storedToken.isBlank()) c.save();
                }
                return c.fix();
            }
        } catch (Exception e) {
            LOG.warn("Не удалось прочитать конфигурацию Spotify Panel; используются настройки по умолчанию.", e);
        }
        return new Config();
    }

    private Config fix() {
        if (clientId == null) clientId = "";
        if (refreshToken == null) refreshToken = "";
        if (proxy == null) proxy = "";
        if (extraPlaylists == null) extraPlaylists = new ArrayList<>();
        return this;
    }

    public synchronized void save() {
        Path temporary = null;
        try {
            Path target = file();
            Path parent = target.getParent();
            Files.createDirectories(parent);

            com.google.gson.JsonObject json =
                    com.google.gson.JsonParser.parseString(GSON.toJson(this)).getAsJsonObject();
            String token = refreshToken == null ? "" : refreshToken;
            // Never fall back to plaintext if encryption fails.
            json.addProperty("refreshToken",
                    token.isBlank() ? "" : TokenCipher.encrypt(token, parent));

            temporary = Files.createTempFile(parent, "spotifypanel-", ".tmp");
            TokenCipher.restrictFilePermissions(temporary);
            Files.writeString(temporary, GSON.toJson(json), java.nio.charset.StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException atomicMoveUnavailable) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            TokenCipher.restrictFilePermissions(target);
        } catch (Exception e) {
            LOG.error("Не удалось безопасно сохранить конфигурацию Spotify Panel.", e);
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) {}
            }
        }
    }
}

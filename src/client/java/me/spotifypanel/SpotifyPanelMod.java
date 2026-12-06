package me.spotifypanel;

import me.spotifypanel.spotify.CacheManager;
import me.spotifypanel.spotify.SpotifyAuth;
import me.spotifypanel.spotify.SpotifyClient;
import me.spotifypanel.spotify.SpotifyCommands;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

public class SpotifyPanelMod implements ClientModInitializer {
    public static final String ID = "spotify-panel";

    public static Config config;
    public static SpotifyAuth auth;
    public static SpotifyClient spotify;
    public static CacheManager cacheManager;

    @Override
    public void onInitializeClient() {
        config = Config.load();
        auth = new SpotifyAuth(config);
        cacheManager = new CacheManager(config);
        cacheManager.initialize();
        spotify = new SpotifyClient(auth, cacheManager);
        spotify.start();

        SpotifyCommands.register();
        PanelControls.register();
        WorldPanel.register();
        EasterEggRenderer.register();
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT, Identifier.of(ID, "panel"), PanelRenderer::render);
    }

    /** Сообщение игроку в чат (безопасно вызывать из любого потока). */
    public static void say(String msg) {
        MinecraftClient mc = MinecraftClient.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendMessage(Text.literal("[Spotify] " + msg), false);
            }
        });
    }
}

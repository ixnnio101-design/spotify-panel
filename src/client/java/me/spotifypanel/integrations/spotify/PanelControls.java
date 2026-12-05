package me.spotifypanel.integrations.spotify;

import me.spotifypanel.SpotifyPanelMod;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

/** Rebindable keyboard shortcuts for the world-space Spotify panel. */
public final class PanelControls {
    private static final KeyBinding.Category CATEGORY = KeyBinding.Category.create(
            Identifier.of("spotify-panel", "controls"));

    private static KeyBinding toggleMode;
    private static KeyBinding previousTrack;
    private static KeyBinding playPause;
    private static KeyBinding nextTrack;
    private static KeyBinding volumeDown;
    private static KeyBinding volumeUp;
    private static KeyBinding toggleShuffle;
    private static KeyBinding cycleRepeat;

    private PanelControls() {}

    public static void register() {
        toggleMode = register("key.spotify-panel.toggle_interaction_mode", GLFW.GLFW_KEY_H);
        previousTrack = register("key.spotify-panel.previous_track", GLFW.GLFW_KEY_UNKNOWN);
        playPause = register("key.spotify-panel.play_pause", GLFW.GLFW_KEY_UNKNOWN);
        nextTrack = register("key.spotify-panel.next_track", GLFW.GLFW_KEY_UNKNOWN);
        volumeDown = register("key.spotify-panel.volume_down", GLFW.GLFW_KEY_UNKNOWN);
        volumeUp = register("key.spotify-panel.volume_up", GLFW.GLFW_KEY_UNKNOWN);
        toggleShuffle = register("key.spotify-panel.toggle_shuffle", GLFW.GLFW_KEY_UNKNOWN);
        cycleRepeat = register("key.spotify-panel.cycle_repeat", GLFW.GLFW_KEY_UNKNOWN);

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.currentScreen != null) return;

            while (toggleMode.wasPressed()) {
                WorldPanel.toggleInteractionMode();
            }

            if (!WorldPanel.isInteractionMode() || SpotifyPanelMod.spotify == null) return;
            SpotifyClient spotify = SpotifyPanelMod.spotify;

            while (previousTrack.wasPressed()) spotify.previous(SpotifyPanelMod::say);
            while (playPause.wasPressed()) spotify.togglePlay(SpotifyPanelMod::say);
            while (nextTrack.wasPressed()) spotify.next(SpotifyPanelMod::say);

            while (volumeDown.wasPressed()) {
                spotify.volume(Math.max(0, spotify.snapshot().volume() - 5), SpotifyPanelMod::say);
            }
            while (volumeUp.wasPressed()) {
                spotify.volume(Math.min(100, spotify.snapshot().volume() + 5), SpotifyPanelMod::say);
            }
            while (toggleShuffle.wasPressed()) {
                spotify.shuffle(!spotify.snapshot().shuffle(), SpotifyPanelMod::say);
            }
            while (cycleRepeat.wasPressed()) {
                String current = spotify.snapshot().repeat();
                String next = "off".equals(current) ? "context"
                        : ("context".equals(current) ? "track" : "off");
                spotify.repeat(next, SpotifyPanelMod::say);
            }
        });
    }

    private static KeyBinding register(String translationKey, int defaultKey) {
        return KeyBindingHelper.registerKeyBinding(new KeyBinding(
                translationKey, InputUtil.Type.KEYSYM, defaultKey, CATEGORY));
    }
}

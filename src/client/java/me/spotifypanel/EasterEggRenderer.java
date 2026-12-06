package me.spotifypanel;

import me.spotifypanel.spotify.SpotifyClient;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.util.Identifier;
import net.minecraft.world.World;
import org.w3c.dom.Node;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.Iterator;
import java.util.Locale;

/** Night-only E.T. animation pinned to a fixed patch of the Overworld sky. */
public final class EasterEggRenderer {
    private static final Identifier TEXTURE_ID =
            Identifier.of("spotify-panel", "dynamic/e_t_alien_easter_egg");
    private static final String GIF_RESOURCE =
            "/assets/spotify-panel/easteregg/et_alien_easter_egg.gif";

    // [start inclusive, lyric end]. The small fade-out tail is handled separately.
    private static final long[][] CUE_WINDOWS = {
            {26_420L, 40_990L},
            {70_970L, 85_300L},
            {129_320L, 143_790L},
            {184_370L, 198_540L}
    };

    private static final long FADE_IN_MS = 180L;
    private static final long FADE_OUT_MS = 160L;
    // The animation is projected as a distant sky object: walking never changes its
    // direction, while camera rotation moves it naturally across the screen.
    private static final double SKY_ELEVATION_DEGREES = 22.0;
    private static final int DISPLAY_SIZE_MIN = 96;
    private static final int DISPLAY_SIZE_MAX = 160;

    // Toy-Box - E.T. is approximately 140 BPM. Fifteen beats per GIF loop
    // keeps the original animation speed while locking each loop to the beat grid.
    private static final double BEAT_BPM = 140.0;
    private static final double BEATS_PER_GIF_LOOP = 15.0;
    private static final double BEAT_BOB_HEIGHT = 0.45;

    // RGB565 is used to keep the decoded 197-frame animation's RAM footprint bounded.
    private static volatile short[][] framePixels;
    private static int frameWidth;
    private static int frameHeight;
    private static boolean loadAttempted;
    private static NativeImageBackedTexture texture;
    private static int uploadedFrame = -1;

    private static long activeCueStart = -1L;
    private static String capturedTrackUri = "";
    private static boolean skyDirectionCaptured;
    private static double anchorYaw;
    private static double anchorPitch;

    private EasterEggRenderer() {}

    public static void register() {
        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.of("spotify-panel", "e_t_sky_animation"),
                EasterEggRenderer::drawHud
        );

        // Decode the embedded GIF away from the render thread. GPU texture creation
        // and frame uploads still happen on the client render thread.
        Thread preloader = new Thread(EasterEggRenderer::ensureGifLoaded,
                "SpotifyPanel-EasterEgg-Preloader");
        preloader.setDaemon(true);
        preloader.start();
    }

    private static void drawHud(DrawContext context, RenderTickCounter tickCounter) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null || client.player == null) {
            skyDirectionCaptured = false;
            activeCueStart = -1L;
            return;
        }

        SpotifyClient spotify = SpotifyPanelMod.spotify;
        SpotifyClient.Snapshot snapshot = spotify == null ? null : spotify.snapshot();
        String trackUri = snapshot == null || snapshot.track() == null
                ? "" : snapshot.track().uri();
        if (trackUri != null && !trackUri.isBlank() && !trackUri.equals(capturedTrackUri)) {
            capturedTrackUri = trackUri;
            skyDirectionCaptured = false;
            activeCueStart = -1L;
        }

        long progressMs = snapshot == null ? 0L : Math.max(0L, snapshot.currentProgress());
        long[] cue = isTargetTrackPlaying(snapshot) ? findCueWindow(progressMs) : null;
        if (!isNight(client) || cue == null) {
            activeCueStart = -1L;
            return;
        }

        if (!skyDirectionCaptured) {
            // Save one celestial direction for the whole track. Walking cannot change it.
            anchorYaw = client.gameRenderer.getCamera().getYaw();
            anchorPitch = client.gameRenderer.getCamera().getPitch() - SKY_ELEVATION_DEGREES;
            skyDirectionCaptured = true;
        }

        if (activeCueStart != cue[0]) {
            activeCueStart = cue[0];
            uploadedFrame = -1;
        }

        double alphaProgress = Math.min(1.0,
                Math.max(0.0, (progressMs - cue[0]) / (double) FADE_IN_MS));
        if (progressMs > cue[1]) {
            alphaProgress = Math.max(0.0,
                    Math.min(1.0, 1.0 - (progressMs - cue[1]) / (double) FADE_OUT_MS));
        }
        if (alphaProgress <= 0.0 || framePixels == null || !ensureTexture(client)) {
            return;
        }

        // Lock animation frames to the song beat grid (approximately 140 BPM).
        double beatPosition = progressMs * BEAT_BPM / 60_000.0;
        double loopPosition = (beatPosition % BEATS_PER_GIF_LOOP) / BEATS_PER_GIF_LOOP;
        int frameIndex = Math.min(framePixels.length - 1,
                (int) Math.floor(loopPosition * framePixels.length));
        if (frameIndex != uploadedFrame) {
            uploadFrame(frameIndex);
            uploadedFrame = frameIndex;
        }

        drawSkyProjection(client, context, progressMs, (int) Math.round(255.0 * alphaProgress));
    }

    private static long[] findCueWindow(long progressMs) {
        for (long[] cue : CUE_WINDOWS) {
            if (progressMs >= cue[0] && progressMs < cue[1] + FADE_OUT_MS) {
                return cue;
            }
        }
        return null;
    }

    private static boolean isNight(MinecraftClient client) {
        if (client.world == null || !client.world.getRegistryKey().equals(World.OVERWORLD)) {
            return false;
        }
        long dayTime = Math.floorMod(client.world.getTimeOfDay(), 24_000L);
        return dayTime >= 13_000L && dayTime < 23_000L;
    }

    private static boolean isTargetTrackPlaying(SpotifyClient.Snapshot snapshot) {
        if (snapshot == null || snapshot.status() != SpotifyClient.Status.ACTIVE
                || !snapshot.playing() || snapshot.track() == null) {
            return false;
        }

        SpotifyClient.Track track = snapshot.track();
        String title = track.title() == null ? "" : track.title().strip();
        String artists = track.artists() == null ? "" : track.artists().toLowerCase(Locale.ROOT);
        return (title.equalsIgnoreCase("E.T.") || title.equalsIgnoreCase("E.T"))
                && artists.contains("toy-box");
    }

    private static double wrapDegrees(double value) {
        value %= 360.0;
        if (value >= 180.0) value -= 360.0;
        if (value < -180.0) value += 360.0;
        return value;
    }

    /**
     * Draw the GIF as a flat HUD quad at a saved celestial bearing.
     * The point is angular, not a finite world coordinate, so walking toward it
     * cannot make it larger or bring the player any closer.
     */
    private static void drawSkyProjection(MinecraftClient client, DrawContext context,
                                          long progressMs, int alpha) {
        double currentYaw = client.gameRenderer.getCamera().getYaw();
        double currentPitch = client.gameRenderer.getCamera().getPitch();

        double deltaYaw = Math.toRadians(wrapDegrees(anchorYaw - currentYaw));
        double deltaPitch = Math.toRadians(anchorPitch - currentPitch);

        // Hide it when the saved direction is behind the camera or far outside the view.
        if (Math.abs(deltaYaw) > Math.toRadians(80.0)
                || Math.abs(deltaPitch) > Math.toRadians(80.0)) {
            return;
        }

        int screenWidth = context.getScaledWindowWidth();
        int screenHeight = context.getScaledWindowHeight();
        double verticalFov = Math.toRadians(client.options.getFov().getValue());
        double focalLength = screenHeight / (2.0 * Math.tan(verticalFov * 0.5));

        double centerX = screenWidth * 0.5 + Math.tan(deltaYaw) * focalLength;
        double centerY = screenHeight * 0.5 + Math.tan(deltaPitch) * focalLength;

        // A small vertical pulse on each beat makes the GIF visibly nod to the rhythm.
        double beatPhase = (progressMs * BEAT_BPM / 60_000.0) % 1.0;
        double beatPulse = Math.pow(Math.max(0.0, Math.cos(2.0 * Math.PI * beatPhase)), 6.0);
        centerY -= 5.0 * beatPulse;

        int size = Math.max(DISPLAY_SIZE_MIN,
                Math.min(DISPLAY_SIZE_MAX, screenWidth / 8));
        int x = (int) Math.round(centerX - size * 0.5);
        int y = (int) Math.round(centerY - size * 0.5);

        if (x + size < 0 || y + size < 0 || x > screenWidth || y > screenHeight) {
            return;
        }

        int tint = (alpha << 24) | 0x00FFFFFF;
        context.drawTexture(RenderPipelines.GUI_TEXTURED, TEXTURE_ID,
                x, y, 0.0f, 0.0f, size, size, frameWidth, frameHeight, tint);
    }

    private static boolean ensureGifLoaded() {
        if (framePixels != null) return true;
        if (loadAttempted) return false;
        loadAttempted = true;

        try (InputStream stream = EasterEggRenderer.class.getResourceAsStream(GIF_RESOURCE)) {
            if (stream == null) {
                throw new IllegalStateException("Missing embedded GIF resource: " + GIF_RESOURCE);
            }
            try (ImageInputStream imageInput = ImageIO.createImageInputStream(stream)) {
                if (imageInput == null) {
                    throw new IllegalStateException("Could not open embedded GIF stream");
                }
                Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
                if (!readers.hasNext()) {
                    throw new IllegalStateException("No GIF ImageIO reader available");
                }

                ImageReader reader = readers.next();
                try {
                    reader.setInput(imageInput, false, false);
                    frameWidth = reader.getWidth(0);
                    frameHeight = reader.getHeight(0);
                    int frameCount = Math.max(0, Math.min(240, reader.getNumImages(true)));
                    if (frameCount < 2 || frameWidth < 720 || frameHeight < 720) {
                        throw new IllegalStateException("Embedded animation must be at least 720x720 and animated");
                    }

                    BufferedImage canvas = new BufferedImage(frameWidth, frameHeight,
                            BufferedImage.TYPE_INT_ARGB);
                    short[][] decoded = new short[frameCount][frameWidth * frameHeight];
                    String previousDisposal = "none";
                    Rectangle previousRect = new Rectangle(0, 0, frameWidth, frameHeight);
                    BufferedImage restorePrevious = null;

                    for (int frameIndex = 0; frameIndex < frameCount; frameIndex++) {
                        if (frameIndex > 0) {
                            if ("restoreToBackgroundColor".equals(previousDisposal)) {
                                Graphics2D graphics = canvas.createGraphics();
                                try {
                                    graphics.setComposite(AlphaComposite.Clear);
                                    graphics.fill(previousRect);
                                } finally {
                                    graphics.dispose();
                                }
                            } else if ("restoreToPrevious".equals(previousDisposal)
                                    && restorePrevious != null) {
                                canvas = copyImage(restorePrevious);
                            }
                        }

                        Node metadata = reader.getImageMetadata(frameIndex)
                                .getAsTree("javax_imageio_gif_image_1.0");
                        Node descriptor = findChild(metadata, "ImageDescriptor");
                        int left = intAttribute(descriptor, "imageLeftPosition", 0);
                        int top = intAttribute(descriptor, "imageTopPosition", 0);
                        int imageWidth = intAttribute(descriptor, "imageWidth", frameWidth);
                        int imageHeight = intAttribute(descriptor, "imageHeight", frameHeight);
                        Rectangle currentRect = new Rectangle(left, top, imageWidth, imageHeight);

                        Node control = findChild(metadata, "GraphicControlExtension");
                        String disposal = stringAttribute(control, "disposalMethod", "none");
                        restorePrevious = "restoreToPrevious".equals(disposal)
                                ? copyImage(canvas) : null;

                        BufferedImage frame = reader.read(frameIndex);
                        Graphics2D graphics = canvas.createGraphics();
                        try {
                            graphics.setComposite(AlphaComposite.SrcOver);
                            graphics.drawImage(frame, left, top, null);
                        } finally {
                            graphics.dispose();
                        }

                        short[] pixels = decoded[frameIndex];
                        int pixelIndex = 0;
                        for (int y = 0; y < frameHeight; y++) {
                            for (int x = 0; x < frameWidth; x++) {
                                int argb = canvas.getRGB(x, y);
                                int red = (argb >>> 19) & 0x1F;
                                int green = (argb >>> 10) & 0x3F;
                                int blue = (argb >>> 3) & 0x1F;
                                pixels[pixelIndex++] = (short) ((red << 11) | (green << 5) | blue);
                            }
                        }

                        previousDisposal = disposal;
                        previousRect = currentRect;
                    }
                    framePixels = decoded;
                } finally {
                    reader.dispose();
                }
            }
        } catch (Exception exception) {
            System.err.println("[SpotifyPanel] Could not load embedded E.T. easter egg GIF: "
                    + exception.getMessage());
            return false;
        }
        return true;
    }

    private static Node findChild(Node parent, String name) {
        if (parent == null) return null;
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (name.equals(node.getNodeName())) return node;
        }
        return null;
    }

    private static String stringAttribute(Node node, String name, String fallback) {
        if (node == null || node.getAttributes() == null) return fallback;
        Node attribute = node.getAttributes().getNamedItem(name);
        return attribute == null ? fallback : attribute.getNodeValue();
    }

    private static int intAttribute(Node node, String name, int fallback) {
        try {
            return Integer.parseInt(stringAttribute(node, name, Integer.toString(fallback)));
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static BufferedImage copyImage(BufferedImage source) {
        BufferedImage copy = new BufferedImage(source.getWidth(), source.getHeight(),
                BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = copy.createGraphics();
        try {
            graphics.setComposite(AlphaComposite.Src);
            graphics.drawImage(source, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return copy;
    }

    private static boolean ensureTexture(MinecraftClient client) {
        if (texture != null) return true;
        if (framePixels == null || framePixels.length == 0) return false;

        texture = new NativeImageBackedTexture("Spotify Panel E.T. sky texture",
                frameWidth, frameHeight, false);
        client.getTextureManager().registerTexture(TEXTURE_ID, texture);
        uploadFrame(0);
        uploadedFrame = 0;
        return true;
    }

    private static void uploadFrame(int frameIndex) {
        if (texture == null || framePixels == null || frameIndex < 0
                || frameIndex >= framePixels.length) {
            return;
        }
        NativeImage image = texture.getImage();
        if (image == null) return;

        short[] pixels = framePixels[frameIndex];
        int index = 0;
        for (int y = 0; y < frameHeight; y++) {
            for (int x = 0; x < frameWidth; x++) {
                int rgb565 = Short.toUnsignedInt(pixels[index++]);
                int red5 = (rgb565 >>> 11) & 0x1F;
                int green6 = (rgb565 >>> 5) & 0x3F;
                int blue5 = rgb565 & 0x1F;
                int red = (red5 * 255 + 15) / 31;
                int green = (green6 * 255 + 31) / 63;
                int blue = (blue5 * 255 + 15) / 31;
                image.setColorArgb(x, y, 0xFF000000 | (red << 16) | (green << 8) | blue);
            }
        }
        texture.upload();
    }

}

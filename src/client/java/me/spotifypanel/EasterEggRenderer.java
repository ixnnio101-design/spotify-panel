package me.spotifypanel;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.LightmapTextureManager;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import org.joml.Matrix4f;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Night-only E.T. easter egg for the Toy-Box track.
 *
 * The supplied short video is bundled as an animated GIF. Frames are decoded
 * once, while a single small dynamic texture is reused for the whole animation.
 */
public final class EasterEggRenderer {
    private static final Identifier TEXTURE_ID =
            Identifier.of("spotify-panel", "dynamic/e_t_alien_easter_egg");
    private static final String GIF_RESOURCE =
            "/assets/spotify-panel/textures/misc/et_alien_easter_egg.gif";

    private static final long FRAME_DURATION_NS = 125_000_000L; // 8 FPS
    private static final long FADE_DURATION_NS = 900_000_000L;
    private static final double PANEL_DISTANCE = 18.0;
    private static final double PANEL_HEIGHT = 8.0;
    private static final double PANEL_SIZE = 6.0;

    private static BufferedImage[] frames;
    private static boolean loadAttempted;
    private static NativeImageBackedTexture texture;
    private static int uploadedFrame = -1;

    private static boolean wasTargetActive;
    private static long animationStartNs;
    private static long lastUpdateNs;
    private static double fadeProgress;

    private EasterEggRenderer() {}

    public static void register() {
        WorldRenderEvents.BEFORE_TRANSLUCENT.register(EasterEggRenderer::draw);
    }

    private static void draw(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null || client.player == null || context.matrices() == null
                || context.consumers() == null) {
            return;
        }

        long now = System.nanoTime();
        SpotifyClient clientSpotify = SpotifyPanelMod.spotify;
        SpotifyClient.Snapshot snapshot = clientSpotify == null ? null : clientSpotify.snapshot();
        boolean night = isNight(client);
        boolean targetActive = night && isTargetTrackPlaying(snapshot);

        if (targetActive && !wasTargetActive) {
            // Restart the short animation whenever the matching track starts at night.
            animationStartNs = now;
            uploadedFrame = -1;
        }
        wasTargetActive = targetActive;

        double dt = lastUpdateNs == 0L ? 0.0
                : Math.max(0.0, Math.min(0.1, (now - lastUpdateNs) / 1_000_000_000.0));
        lastUpdateNs = now;
        double fadeStep = dt / (FADE_DURATION_NS / 1_000_000_000.0);
        fadeProgress = targetActive
                ? Math.min(1.0, fadeProgress + fadeStep)
                : Math.max(0.0, fadeProgress - fadeStep);

        if (fadeProgress <= 0.0) return;
        if (!ensureGifLoaded(client)) return;
        if (!ensureTexture(client)) return;

        int frameIndex = (int) (((now - animationStartNs) / FRAME_DURATION_NS) % frames.length);
        if (frameIndex != uploadedFrame) {
            uploadFrame(frameIndex);
            uploadedFrame = frameIndex;
        }

        // Smoothstep avoids a linear-looking start and stop.
        double alphaProgress = fadeProgress * fadeProgress * (3.0 - 2.0 * fadeProgress);
        int alpha = (int) Math.round(255.0 * alphaProgress);
        renderBillboard(context, client, alpha);
    }

    private static boolean isNight(MinecraftClient client) {
        if (client.world == null || !client.world.getRegistryKey().equals(World.OVERWORLD)) {
            return false;
        }
        long dayTime = Math.floorMod(client.world.getTimeOfDay(), 24_000L);
        // Vanilla night runs from 13,000 through 22,999 ticks of the day.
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

    private static boolean ensureGifLoaded(MinecraftClient client) {
        if (frames != null) return true;
        if (loadAttempted) return false;
        loadAttempted = true;

        try (InputStream stream = EasterEggRenderer.class.getResourceAsStream(GIF_RESOURCE)) {
            if (stream == null) throw new IllegalStateException("Missing resource " + GIF_RESOURCE);
            try (ImageInputStream imageInput = ImageIO.createImageInputStream(stream)) {
                if (imageInput == null) throw new IllegalStateException("Could not open GIF image stream");
                Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
                if (!readers.hasNext()) throw new IllegalStateException("No GIF ImageIO reader available");

                ImageReader reader = readers.next();
                try {
                    reader.setInput(imageInput, false, false);
                    int frameCount = Math.max(0, Math.min(240, reader.getNumImages(true)));
                    if (frameCount == 0) throw new IllegalStateException("GIF contains no frames");

                    int width = reader.getWidth(0);
                    int height = reader.getHeight(0);
                    List<BufferedImage> decoded = new ArrayList<>(frameCount);
                    for (int i = 0; i < frameCount; i++) {
                        BufferedImage frame = reader.read(i);
                        if (frame == null) continue;
                        BufferedImage fullFrame = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
                        java.awt.Graphics2D graphics = fullFrame.createGraphics();
                        try {
                            graphics.drawImage(frame, 0, 0, width, height, null);
                        } finally {
                            graphics.dispose();
                        }
                        decoded.add(fullFrame);
                    }
                    if (decoded.isEmpty()) throw new IllegalStateException("GIF frames could not be decoded");
                    frames = decoded.toArray(BufferedImage[]::new);
                } finally {
                    reader.dispose();
                }
            }
        } catch (Exception exception) {
            System.err.println("[SpotifyPanel] Could not load E.T. easter egg GIF: " + exception.getMessage());
            return false;
        }

        return true;
    }

    private static boolean ensureTexture(MinecraftClient client) {
        if (texture != null) return true;
        if (frames == null || frames.length == 0) return false;

        BufferedImage first = frames[0];
        texture = new NativeImageBackedTexture(
                "Spotify Panel E.T. easter egg",
                first.getWidth(),
                first.getHeight(),
                false
        );
        texture.setFilter(true, false);
        client.getTextureManager().registerTexture(TEXTURE_ID, texture);
        uploadFrame(0);
        uploadedFrame = 0;
        return true;
    }

    private static void uploadFrame(int frameIndex) {
        if (texture == null || frames == null || frames.length == 0) return;
        NativeImage image = texture.getImage();
        if (image == null) return;

        BufferedImage frame = frames[frameIndex];
        int width = Math.min(image.getWidth(), frame.getWidth());
        int height = Math.min(image.getHeight(), frame.getHeight());
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setColorArgb(x, y, frame.getRGB(x, y));
            }
        }
        texture.upload();
    }

    private static void renderBillboard(WorldRenderContext context, MinecraftClient client, int alpha) {
        Camera camera = client.gameRenderer.getCamera();
        float yaw = (float) Math.toRadians(camera.getYaw());
        double sinYaw = Math.sin(yaw);
        double cosYaw = Math.cos(yaw);

        // A vertical, camera-facing plane positioned ahead and above the player.
        Vec3d forward = new Vec3d(-sinYaw, 0.0, cosYaw).normalize();
        Vec3d right = new Vec3d(-cosYaw, 0.0, -sinYaw).normalize();
        Vec3d cameraPos = context.worldState().cameraRenderState.pos;
        Vec3d center = cameraPos.add(forward.multiply(PANEL_DISTANCE)).add(0.0, PANEL_HEIGHT, 0.0);

        Vec3d halfWidth = right.multiply(PANEL_SIZE * 0.5);
        Vec3d halfHeight = new Vec3d(0.0, PANEL_SIZE * 0.5, 0.0);
        Vec3d bottomLeft = center.subtract(halfWidth).subtract(halfHeight);
        Vec3d bottomRight = center.add(halfWidth).subtract(halfHeight);
        Vec3d topRight = center.add(halfWidth).add(halfHeight);
        Vec3d topLeft = center.subtract(halfWidth).add(halfHeight);

        MatrixStack matrices = context.matrices();
        matrices.push();
        matrices.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
        Matrix4f matrix = matrices.peek().getPositionMatrix();

        VertexConsumer vertices = context.consumers().getBuffer(RenderLayers.entityTranslucent(TEXTURE_ID));
        float normalX = (float) -forward.x;
        float normalZ = (float) -forward.z;

        vertex(vertices, matrix, bottomLeft, 0.0f, 1.0f, alpha, normalX, normalZ);
        vertex(vertices, matrix, bottomRight, 1.0f, 1.0f, alpha, normalX, normalZ);
        vertex(vertices, matrix, topRight, 1.0f, 0.0f, alpha, normalX, normalZ);
        vertex(vertices, matrix, topLeft, 0.0f, 0.0f, alpha, normalX, normalZ);
        matrices.pop();
    }

    private static void vertex(VertexConsumer vertices, Matrix4f matrix, Vec3d position,
                               float u, float v, int alpha, float normalX, float normalZ) {
        vertices.vertex(matrix, (float) position.x, (float) position.y, (float) position.z)
                .color(255, 255, 255, alpha)
                .texture(u, v)
                .overlay(OverlayTexture.DEFAULT_UV)
                .light(LightmapTextureManager.MAX_LIGHT_COORDINATE)
                .normal(normalX, 0.0f, normalZ);
    }
}

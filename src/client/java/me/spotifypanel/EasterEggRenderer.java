package me.spotifypanel;

import me.spotifypanel.spotify.SpotifyClient;

import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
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
import org.joml.Matrix4f;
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
    // Render on a sky dome: camera translation never changes this compass direction,
    // so the player cannot physically approach or walk through the animation.
    private static final double DISPLAY_DISTANCE = 512.0;
    private static final double DISPLAY_WIDTH = 120.0;
    private static final double DISPLAY_ELEVATION = Math.toRadians(22.0);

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
    private static Vec3d anchorDirection;
    private static Vec3d anchorRight;
    private static Vec3d anchorNormal;
    private static Identifier anchorDimension;

    private EasterEggRenderer() {}

    public static void register() {
        WorldRenderEvents.BEFORE_TRANSLUCENT.register(EasterEggRenderer::draw);

        // Decode the embedded GIF away from the render thread. GPU texture creation
        // and frame uploads still happen on the client render thread.
        Thread preloader = new Thread(EasterEggRenderer::ensureGifLoaded,
                "SpotifyPanel-EasterEgg-Preloader");
        preloader.setDaemon(true);
        preloader.start();
    }

    private static void draw(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null || client.player == null || context.matrices() == null
                || context.consumers() == null) {
            if (client.world == null || client.player == null) {
                clearWorldAnchor();
            }
            return;
        }

        SpotifyClient spotify = SpotifyPanelMod.spotify;
        SpotifyClient.Snapshot snapshot = spotify == null ? null : spotify.snapshot();
        boolean targetTrack = isTargetTrackPlaying(snapshot);
        long progressMs = snapshot == null ? 0L : Math.max(0L, snapshot.currentProgress());
        long[] cue = targetTrack ? findCueWindow(progressMs) : null;
        boolean active = isNight(client) && cue != null;
        if (!active) {
            activeCueStart = -1L;
            return;
        }

        Identifier dimension = client.world.getRegistryKey().getValue();
        if (anchorDirection == null || !dimension.equals(anchorDimension)) {
            captureWorldAnchor(client, dimension);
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

        // Choose frames by musical position rather than wall-clock frame rate.
        // The GIF therefore returns to its first frame on the same beat every loop.
        double beatPosition = progressMs * BEAT_BPM / 60_000.0;
        double loopPosition = (beatPosition % BEATS_PER_GIF_LOOP) / BEATS_PER_GIF_LOOP;
        int frameIndex = Math.min(framePixels.length - 1,
                (int) Math.floor(loopPosition * framePixels.length));
        if (frameIndex != uploadedFrame) {
            uploadFrame(frameIndex);
            uploadedFrame = frameIndex;
        }

        int alpha = (int) Math.round(255.0 * alphaProgress);
        Vec3d cameraPos = context.worldState().cameraRenderState.pos;
        renderFlatPlane(context, cameraPos, alpha, progressMs);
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

    /** Capture one fixed compass direction on the sky dome, not a reachable world coordinate. */
    private static void captureWorldAnchor(MinecraftClient client, Identifier dimension) {
        double yaw = Math.toRadians(client.gameRenderer.getCamera().getYaw());
        double sinYaw = Math.sin(yaw);
        double cosYaw = Math.cos(yaw);

        Vec3d horizontalForward = new Vec3d(-sinYaw, 0.0, cosYaw);
        anchorRight = new Vec3d(-cosYaw, 0.0, -sinYaw);
        Vec3d direction = horizontalForward.multiply(Math.cos(DISPLAY_ELEVATION))
                .add(0.0, Math.sin(DISPLAY_ELEVATION), 0.0);
        anchorDirection = direction.normalize();
        anchorNormal = anchorDirection.multiply(-1.0);
        anchorDimension = dimension;
    }

    private static void clearWorldAnchor() {
        anchorDirection = null;
        anchorRight = null;
        anchorNormal = null;
        anchorDimension = null;
        activeCueStart = -1L;
        uploadedFrame = -1;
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

    private static void renderFlatPlane(WorldRenderContext context, Vec3d cameraPos,
                                         int alpha, long progressMs) {
        if (anchorDirection == null || anchorRight == null || anchorNormal == null) {
            return;
        }

        // One gentle downward nod per beat; the GIF's own frame sequence is beat-locked too.
        double beatPhase = (progressMs * BEAT_BPM / 60_000.0) % 1.0;
        double beatBob = -BEAT_BOB_HEIGHT
                * (0.5 + 0.5 * Math.cos(2.0 * Math.PI * beatPhase));

        // Build a point on the fixed sky direction around the current camera. Translate
        // the world-render matrix by -cameraPos below, just like the other world-space
        // renderers in this project. The resulting direction stays fixed as the player moves.
        Vec3d center = cameraPos.add(anchorDirection.multiply(DISPLAY_DISTANCE))
                .add(0.0, beatBob, 0.0);
        Vec3d right = anchorRight.multiply(DISPLAY_WIDTH * 0.5);
        double aspectRatio = frameWidth > 0 ? frameHeight / (double) frameWidth : 1.0;
        Vec3d up = new Vec3d(0.0, DISPLAY_WIDTH * aspectRatio * 0.5, 0.0);

        Vec3d topLeft = center.subtract(right).add(up);
        Vec3d topRight = center.add(right).add(up);
        Vec3d bottomRight = center.add(right).subtract(up);
        Vec3d bottomLeft = center.subtract(right).subtract(up);

        MatrixStack matrices = context.matrices();
        matrices.push();
        matrices.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        VertexConsumer vertices = context.consumers()
                .getBuffer(RenderLayers.entityTranslucent(TEXTURE_ID));

        // Reversed winding keeps the visible face toward the camera. V=0 is the
        // top row of NativeImage, so the original GIF orientation is preserved.
        vertex(vertices, matrix, topLeft, 0.0f, 0.0f, alpha);
        vertex(vertices, matrix, bottomLeft, 0.0f, 1.0f, alpha);
        vertex(vertices, matrix, bottomRight, 1.0f, 1.0f, alpha);
        vertex(vertices, matrix, topRight, 1.0f, 0.0f, alpha);

        matrices.pop();
    }

    private static void vertex(VertexConsumer vertices, Matrix4f matrix, Vec3d position,
                               float u, float v, int alpha) {
        vertices.vertex(matrix, (float) position.x, (float) position.y, (float) position.z)
                .color(255, 255, 255, alpha)
                .texture(u, v)
                .overlay(OverlayTexture.DEFAULT_UV)
                .light(LightmapTextureManager.MAX_LIGHT_COORDINATE)
                .normal((float) anchorNormal.x, (float) anchorNormal.y, (float) anchorNormal.z);
    }
}

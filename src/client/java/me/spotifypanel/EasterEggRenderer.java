package me.spotifypanel;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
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
    private static final int TARGET_FPS = 30;
    private static final double SKY_RADIUS = 192.0;
    private static final double PATCH_WIDTH = Math.toRadians(52.0);
    private static final double PATCH_HEIGHT = Math.toRadians(40.0);
    private static final int PATCH_COLUMNS = 18;
    private static final int PATCH_ROWS = 14;
    private static final double SKY_ELEVATION = Math.toRadians(22.0);

    // RGB565 keeps the decoded 197-frame animation's RAM footprint bounded.
    private enum GifLoadState { NOT_REQUESTED, LOADING, LOADED, FAILED }

    private static volatile short[][] framePixels;
    private static int frameWidth;
    private static int frameHeight;
    private static GifLoadState gifLoadState = GifLoadState.NOT_REQUESTED;
    private static long loadGeneration;
    private static String activeTargetTrackUri = "";
    private static String releasedAtEndTrackUri = "";
    private static NativeImageBackedTexture texture;
    private static int uploadedFrame = -1;

    private static long activeCueStart = -1L;
    private static String capturedTrackUri = "";
    private static boolean skyBasisCaptured;
    private static Vec3d skyForward;
    private static Vec3d skyRight;
    private static Vec3d skyUp;

    private EasterEggRenderer() {}

    public static void register() {
        WorldRenderEvents.BEFORE_TRANSLUCENT.register(EasterEggRenderer::draw);
        ClientTickEvents.END_CLIENT_TICK.register(EasterEggRenderer::updateGifLifecycle);
    }

    /**
     * Starts GIF decoding only while the target track is selected and playing.
     * Playback changes are observed on client ticks, including while no world is rendered.
     */
    private static void updateGifLifecycle(MinecraftClient client) {
        SpotifyClient spotify = SpotifyPanelMod.spotify;
        SpotifyClient.Snapshot snapshot = spotify == null ? null : spotify.snapshot();

        String nextTrackUri = isTargetTrackSelected(snapshot)
                ? snapshot.track().uri() : "";
        if (nextTrackUri == null || nextTrackUri.isBlank()) {
            nextTrackUri = "";
        }

        if (!nextTrackUri.equals(activeTargetTrackUri)) {
            releaseGif(client);
            activeTargetTrackUri = nextTrackUri;
            releasedAtEndTrackUri = "";
        }

        if (nextTrackUri.isEmpty() || snapshot == null) {
            return;
        }

        if (!snapshot.playing()) {
            long durationMs = snapshot.track().durationMs();
            if (durationMs > 0 && snapshot.currentProgress() >= durationMs - 1_000L
                    && !nextTrackUri.equals(releasedAtEndTrackUri)) {
                // Spotify can keep the ended track selected with playing=false.
                releaseGif(client);
                releasedAtEndTrackUri = nextTrackUri;
            }
            return;
        }

        releasedAtEndTrackUri = "";
        if (gifLoadState != GifLoadState.NOT_REQUESTED) {
            return;
        }

        gifLoadState = GifLoadState.LOADING;
        long generation = loadGeneration;
        String requestedTrackUri = nextTrackUri;

        Thread loader = new Thread(() -> {
            DecodedGif decoded = decodeGif();
            client.execute(() -> {
                // A track may have changed while ImageIO was decoding. Discard stale data.
                if (generation != loadGeneration
                        || !requestedTrackUri.equals(activeTargetTrackUri)
                        || gifLoadState != GifLoadState.LOADING) {
                    return;
                }

                if (decoded == null) {
                    gifLoadState = GifLoadState.FAILED;
                    return;
                }

                frameWidth = decoded.width();
                frameHeight = decoded.height();
                framePixels = decoded.frames();
                gifLoadState = GifLoadState.LOADED;
            });
        }, "SpotifyPanel-EasterEgg-Decoder");
        loader.setDaemon(true);
        loader.start();
    }

    /** Releases decoded RAM data and the GPU texture. Must run on the client thread. */
    private static void releaseGif(MinecraftClient client) {
        loadGeneration++;
        gifLoadState = GifLoadState.NOT_REQUESTED;
        framePixels = null;
        frameWidth = 0;
        frameHeight = 0;
        uploadedFrame = -1;
        activeCueStart = -1L;
        skyBasisCaptured = false;

        if (texture != null) {
            client.getTextureManager().destroyTexture(TEXTURE_ID);
            texture = null;
        }
    }

    private static void draw(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null || client.player == null || context.matrices() == null
                || context.consumers() == null) {
            return;
        }

        SpotifyClient spotify = SpotifyPanelMod.spotify;
        SpotifyClient.Snapshot snapshot = spotify == null ? null : spotify.snapshot();
        String trackUri = snapshot == null || snapshot.track() == null
                ? "" : snapshot.track().uri();
        if (trackUri != null && !trackUri.isBlank() && !trackUri.equals(capturedTrackUri)) {
            capturedTrackUri = trackUri;
            skyBasisCaptured = false;
        }

        boolean targetTrack = isTargetTrackPlaying(snapshot);
        long progressMs = snapshot == null ? 0L : snapshot.currentProgress();
        long[] cue = targetTrack ? findCueWindow(progressMs) : null;
        boolean active = isNight(client) && cue != null;
        if (!active) {
            activeCueStart = -1L;
            return;
        }

        long cueStart = cue[0];
        long cueEnd = cue[1];
        if (!skyBasisCaptured) {
            captureSkyBasis(client);
            skyBasisCaptured = true;
        }
        if (activeCueStart != cueStart) {
            activeCueStart = cueStart;
            uploadedFrame = -1;
        }

        double alphaProgress = Math.min(1.0,
                Math.max(0.0, (progressMs - cueStart) / (double) FADE_IN_MS));
        if (progressMs > cueEnd) {
            alphaProgress = Math.max(0.0,
                    Math.min(1.0, 1.0 - (progressMs - cueEnd) / (double) FADE_OUT_MS));
        }
        if (alphaProgress <= 0.0 || framePixels == null || !ensureTexture(client)) {
            return;
        }

        long elapsedMs = Math.max(0L, progressMs - cueStart);
        int frameIndex = (int) ((elapsedMs * TARGET_FPS / 1_000L) % framePixels.length);
        if (frameIndex != uploadedFrame) {
            uploadFrame(frameIndex);
            uploadedFrame = frameIndex;
        }

        int alpha = (int) Math.round(255.0 * alphaProgress);
        renderSkyPatch(context, alpha);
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

    private static boolean isTargetTrackSelected(SpotifyClient.Snapshot snapshot) {
        if (snapshot == null || snapshot.status() != SpotifyClient.Status.ACTIVE
                || snapshot.track() == null) {
            return false;
        }

        SpotifyClient.Track track = snapshot.track();
        String title = track.title() == null ? "" : track.title().strip();
        String artists = track.artists() == null ? "" : track.artists().toLowerCase(Locale.ROOT);
        return (title.equalsIgnoreCase("E.T.") || title.equalsIgnoreCase("E.T"))
                && artists.contains("toy-box");
    }

    private static boolean isTargetTrackPlaying(SpotifyClient.Snapshot snapshot) {
        return snapshot != null && snapshot.playing() && isTargetTrackSelected(snapshot);
    }

    /** Capture the compass direction once for this track; the patch no longer follows the camera. */
    private static void captureSkyBasis(MinecraftClient client) {
        double yaw = Math.toRadians(client.gameRenderer.getCamera().getYaw());
        double sinYaw = Math.sin(yaw);
        double cosYaw = Math.cos(yaw);
        double sinElevation = Math.sin(SKY_ELEVATION);
        double cosElevation = Math.cos(SKY_ELEVATION);

        skyForward = new Vec3d(-sinYaw * cosElevation, sinElevation, cosYaw * cosElevation);
        skyRight = new Vec3d(-cosYaw, 0.0, -sinYaw);
        skyUp = new Vec3d(sinYaw * sinElevation, cosElevation, -cosYaw * sinElevation);
    }

    private static DecodedGif decodeGif() {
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
                    int decodedWidth = reader.getWidth(0);
                    int decodedHeight = reader.getHeight(0);
                    int frameCount = Math.max(0, Math.min(240, reader.getNumImages(true)));
                    if (frameCount < 2 || decodedWidth < 720 || decodedHeight < 720) {
                        throw new IllegalStateException("Embedded animation must be at least 720x720 and animated");
                    }

                    BufferedImage canvas = new BufferedImage(decodedWidth, decodedHeight,
                            BufferedImage.TYPE_INT_ARGB);
                    short[][] decoded = new short[frameCount][decodedWidth * decodedHeight];
                    String previousDisposal = "none";
                    Rectangle previousRect = new Rectangle(0, 0, decodedWidth, decodedHeight);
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
                        int imageWidth = intAttribute(descriptor, "imageWidth", decodedWidth);
                        int imageHeight = intAttribute(descriptor, "imageHeight", decodedHeight);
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
                        for (int y = 0; y < decodedHeight; y++) {
                            for (int x = 0; x < decodedWidth; x++) {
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
                    return new DecodedGif(decodedWidth, decodedHeight, decoded);
                } finally {
                    reader.dispose();
                }
            }
        } catch (Exception exception) {
            System.err.println("[SpotifyPanel] Could not load embedded E.T. easter egg GIF: "
                    + exception.getMessage());
            return null;
        }
    }

    private record DecodedGif(int width, int height, short[][] frames) {}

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

    private static void renderSkyPatch(WorldRenderContext context, int alpha) {
        if (skyForward == null || skyRight == null || skyUp == null) return;

        MatrixStack matrices = context.matrices();
        matrices.push();
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        VertexConsumer vertices = context.consumers()
                .getBuffer(RenderLayers.entityTranslucent(TEXTURE_ID));

        for (int row = 0; row < PATCH_ROWS; row++) {
            double v0 = row / (double) PATCH_ROWS;
            double v1 = (row + 1) / (double) PATCH_ROWS;
            for (int column = 0; column < PATCH_COLUMNS; column++) {
                double u0 = column / (double) PATCH_COLUMNS;
                double u1 = (column + 1) / (double) PATCH_COLUMNS;

                vertex(vertices, matrix, skyPoint(u0, v0), (float) u0, (float) (1.0 - v0), alpha);
                vertex(vertices, matrix, skyPoint(u1, v0), (float) u1, (float) (1.0 - v0), alpha);
                vertex(vertices, matrix, skyPoint(u1, v1), (float) u1, (float) (1.0 - v1), alpha);
                vertex(vertices, matrix, skyPoint(u0, v1), (float) u0, (float) (1.0 - v1), alpha);
            }
        }
        matrices.pop();
    }

    private static SkyVertex skyPoint(double u, double v) {
        double longitude = (u - 0.5) * PATCH_WIDTH;
        double latitude = (0.5 - v) * PATCH_HEIGHT;
        double forward = Math.cos(longitude) * Math.cos(latitude);
        double right = Math.sin(longitude) * Math.cos(latitude);
        double up = Math.sin(latitude);

        double x = skyForward.x * forward + skyRight.x * right + skyUp.x * up;
        double y = skyForward.y * forward + skyRight.y * right + skyUp.y * up;
        double z = skyForward.z * forward + skyRight.z * right + skyUp.z * up;
        Vec3d position = new Vec3d(x * SKY_RADIUS, y * SKY_RADIUS, z * SKY_RADIUS);
        return new SkyVertex(position, -x, -y, -z);
    }

    private static void vertex(VertexConsumer vertices, Matrix4f matrix, SkyVertex point,
                               float u, float v, int alpha) {
        Vec3d position = point.position();
        vertices.vertex(matrix, (float) position.x, (float) position.y, (float) position.z)
                .color(255, 255, 255, alpha)
                .texture(u, v)
                .overlay(OverlayTexture.DEFAULT_UV)
                .light(LightmapTextureManager.MAX_LIGHT_COORDINATE)
                .normal((float) point.nx(), (float) point.ny(), (float) point.nz());
    }

    private record SkyVertex(Vec3d position, double nx, double ny, double nz) {}
}

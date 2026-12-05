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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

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

    // Decode one composited ARGB frame at a time; never keep the full 197-frame GIF in RAM.
    private enum GifLoadState { NOT_REQUESTED, LOADING, LOADED, FAILED }

    private static final ExecutorService GIF_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "SpotifyPanel-EasterEgg-GIF");
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicBoolean gifLoading = new AtomicBoolean();
    private static GifDecoder gifDecoder; // owned exclusively by GIF_EXECUTOR
    private static volatile GifFrame readyFrame;
    private static volatile int requestedFrame = -1;
    private static volatile int frameWidth;
    private static volatile int frameHeight;
    private static volatile int frameCount;
    private static volatile GifLoadState gifLoadState = GifLoadState.NOT_REQUESTED;
    private static volatile long loadGeneration;
    private static String activeTargetTrackUri = "";
    private static String releasedAtEndTrackUri = "";
    private static NativeImageBackedTexture texture;
    private static int uploadedFrame = -1;

    private record GifFrame(int index, int[] argbPixels) {}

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
        requestedFrame = 0;
        scheduleGifDecode(loadGeneration);
    }

    /** Releases decoded RAM data and the GPU texture. Must run on the client thread. */
    private static void releaseGif(MinecraftClient client) {
        loadGeneration++;
        gifLoadState = GifLoadState.NOT_REQUESTED;
        requestedFrame = -1;
        readyFrame = null;
        frameWidth = 0;
        frameHeight = 0;
        frameCount = 0;
        uploadedFrame = -1;
        activeCueStart = -1L;
        skyBasisCaptured = false;

        // The decoder is worker-owned. Queue its disposal so it cannot race with ImageIO.
        GIF_EXECUTOR.execute(() -> {
            if (gifDecoder != null) {
                gifDecoder.close();
                gifDecoder = null;
            }
        });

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
        if (alphaProgress <= 0.0) return;

        long elapsedMs = Math.max(0L, progressMs - cueStart);
        int timelineFrame = (int) (elapsedMs * TARGET_FPS / 1_000L);
        requestFrame(timelineFrame);

        // Keep the most recent decoded frame visible while the next frame is prepared.
        GifFrame frame = readyFrame;
        if (frame == null || !ensureTexture(client)) return;
        if (frame.index() != uploadedFrame) {
            uploadFrame(frame);
            uploadedFrame = frame.index();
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

    private static void requestFrame(int frameIndex) {
        if (frameIndex < 0 || gifLoadState == GifLoadState.NOT_REQUESTED
                || gifLoadState == GifLoadState.FAILED) return;
        int expected = frameCount > 0 ? Math.floorMod(frameIndex, frameCount) : frameIndex;
        GifFrame current = readyFrame;
        if (current != null && current.index() == expected) return;
        requestedFrame = frameIndex;
        scheduleGifDecode(loadGeneration);
    }

    private static void scheduleGifDecode(long generation) {
        if (gifLoading.compareAndSet(false, true)) {
            GIF_EXECUTOR.execute(() -> decodeRequestedFrames(generation));
        }
    }

    /** Opens the decoder at track start and advances it away from Minecraft's render thread. */
    private static void decodeRequestedFrames(long generation) {
        try {
            if (generation != loadGeneration) return;
            if (gifDecoder == null) {
                GifDecoder opened = GifDecoder.open();
                if (generation != loadGeneration) {
                    opened.close();
                    return;
                }
                gifDecoder = opened;
                frameWidth = opened.width;
                frameHeight = opened.height;
                frameCount = opened.count;
            }

            while (generation == loadGeneration) {
                int requested = requestedFrame;
                if (requested < 0 || frameCount <= 0) break;
                int target = Math.floorMod(requested, frameCount);

                if (target < gifDecoder.currentFrame) {
                    gifDecoder.close();
                    gifDecoder = null;
                    GifDecoder reopened = GifDecoder.open();
                    if (generation != loadGeneration) {
                        reopened.close();
                        break;
                    }
                    gifDecoder = reopened;
                    frameWidth = reopened.width;
                    frameHeight = reopened.height;
                    frameCount = reopened.count;
                    target = Math.floorMod(requested, frameCount);
                }

                GifFrame decoded = gifDecoder.decodeTo(target);
                if (generation != loadGeneration) break;
                if (requestedFrame == requested) readyFrame = decoded;
                if (requestedFrame == requested) break;
            }

            if (generation == loadGeneration && readyFrame != null
                    && gifLoadState == GifLoadState.LOADING) {
                gifLoadState = GifLoadState.LOADED;
            }
        } catch (Exception exception) {
            if (generation == loadGeneration) {
                gifLoadState = GifLoadState.FAILED;
                requestedFrame = -1;
                System.err.println("[SpotifyPanel] Could not decode embedded E.T. GIF: "
                        + exception.getMessage());
            }
        } finally {
            gifLoading.set(false);
            long currentGeneration = loadGeneration;
            GifFrame current = readyFrame;
            int request = requestedFrame;
            boolean needsAnotherFrame = request >= 0 && frameCount > 0
                    && (current == null || current.index() != Math.floorMod(request, frameCount));
            if (currentGeneration != generation && gifLoadState == GifLoadState.LOADING) {
                scheduleGifDecode(currentGeneration);
            } else if (currentGeneration == generation && needsAnotherFrame
                    && gifLoadState != GifLoadState.FAILED) {
                scheduleGifDecode(generation);
            }
        }
    }

    private static final class GifDecoder implements AutoCloseable {
        private final ImageInputStream input;
        private final ImageReader reader;
        private final int width;
        private final int height;
        private final int count;
        private final BufferedImage canvas;
        private int currentFrame = -1;
        private String previousDisposal = "none";
        private Rectangle previousRect;
        private BufferedImage restorePrevious;

        private GifDecoder(ImageInputStream input, ImageReader reader,
                           int width, int height, int count) {
            this.input = input;
            this.reader = reader;
            this.width = width;
            this.height = height;
            this.count = count;
            this.canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            this.previousRect = new Rectangle(0, 0, width, height);
        }

        private static GifDecoder open() throws Exception {
            InputStream stream = EasterEggRenderer.class.getResourceAsStream(GIF_RESOURCE);
            if (stream == null) throw new IllegalStateException("Missing embedded GIF: " + GIF_RESOURCE);

            ImageInputStream input = ImageIO.createImageInputStream(stream);
            if (input == null) {
                stream.close();
                throw new IllegalStateException("Could not open embedded GIF stream");
            }

            ImageReader reader = null;
            try {
                Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
                if (!readers.hasNext()) throw new IllegalStateException("No GIF ImageIO reader available");
                reader = readers.next();
                reader.setInput(input, false, false);

                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                int count = reader.getNumImages(true);
                long pixelCount = (long) width * height;
                if (count < 2 || width < 720 || height < 720
                        || pixelCount > 64L * 1024L * 1024L) {
                    throw new IllegalStateException("Embedded GIF must be animated and at least 720x720");
                }
                return new GifDecoder(input, reader, width, height, count);
            } catch (Exception exception) {
                if (reader != null) reader.dispose();
                input.close();
                throw exception;
            }
        }

        private GifFrame decodeTo(int target) throws Exception {
            if (target < currentFrame || target >= count) {
                throw new IllegalArgumentException("Invalid GIF frame index: " + target);
            }

            while (currentFrame < target) {
                int nextIndex = currentFrame + 1;
                if (nextIndex > 0) {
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
                        Graphics2D graphics = canvas.createGraphics();
                        try {
                            graphics.setComposite(AlphaComposite.Src);
                            graphics.drawImage(restorePrevious, 0, 0, null);
                        } finally {
                            graphics.dispose();
                        }
                    }
                }

                Node metadata = reader.getImageMetadata(nextIndex)
                        .getAsTree("javax_imageio_gif_image_1.0");
                Node descriptor = findChild(metadata, "ImageDescriptor");
                int left = intAttribute(descriptor, "imageLeftPosition", 0);
                int top = intAttribute(descriptor, "imageTopPosition", 0);
                int imageWidth = intAttribute(descriptor, "imageWidth", width);
                int imageHeight = intAttribute(descriptor, "imageHeight", height);
                Rectangle currentRect = new Rectangle(left, top, imageWidth, imageHeight);

                Node control = findChild(metadata, "GraphicControlExtension");
                String disposal = stringAttribute(control, "disposalMethod", "none");
                restorePrevious = "restoreToPrevious".equals(disposal) ? copyImage(canvas) : null;

                BufferedImage frame = reader.read(nextIndex);
                Graphics2D graphics = canvas.createGraphics();
                try {
                    graphics.setComposite(AlphaComposite.SrcOver);
                    graphics.drawImage(frame, left, top, null);
                } finally {
                    graphics.dispose();
                }

                previousDisposal = disposal;
                previousRect = currentRect;
                currentFrame = nextIndex;
            }

            // Preserve full ARGB color and transparency at the original frame dimensions.
            int[] pixels = canvas.getRGB(0, 0, width, height, null, 0, width);
            return new GifFrame(target, pixels);
        }

        @Override
        public void close() {
            try {
                reader.dispose();
            } finally {
                try {
                    input.close();
                } catch (Exception ignored) {
                }
            }
        }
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
        if (frameWidth <= 0 || frameHeight <= 0) return false;

        texture = new NativeImageBackedTexture("Spotify Panel E.T. sky texture",
                frameWidth, frameHeight, false);
        client.getTextureManager().registerTexture(TEXTURE_ID, texture);
        return true;
    }

    private static void uploadFrame(GifFrame frame) {
        if (texture == null || frame == null
                || frame.argbPixels().length != frameWidth * frameHeight) return;
        NativeImage image = texture.getImage();
        if (image == null) return;

        int[] pixels = frame.argbPixels();
        int index = 0;
        for (int y = 0; y < frameHeight; y++) {
            for (int x = 0; x < frameWidth; x++) {
                image.setColorArgb(x, y, pixels[index++]);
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

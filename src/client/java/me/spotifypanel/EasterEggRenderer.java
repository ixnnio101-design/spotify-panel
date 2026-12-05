package me.spotifypanel;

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
import java.awt.RenderingHints;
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
    // Decode at the GIF's source cadence, but cap texture uploads to reduce render-thread work.
    private static final int SOURCE_FPS = 30;
    private static final int MAX_TEXTURE_FPS = 24;
    private static final long MIN_FRAME_REQUEST_INTERVAL_NS = 1_000_000_000L / MAX_TEXTURE_FPS;
    // The source GIF is 720x720. At this sky distance, a 384px texture is sufficient
    // for the on-screen size while cutting CPU pixel copies and GPU uploads substantially.
    private static final int MAX_TEXTURE_DIMENSION = 384;
    // The effect is anchored once at the first cue for a track.
    // The quad is deliberately small and flat instead of being wrapped around a sky dome.
    private static final double PATCH_DISTANCE = 96.0;
    private static final double PATCH_WIDTH_BLOCKS = 18.0;
    private static final double PATCH_ELEVATION = Math.toRadians(25.0);

    // The full-resolution GIF is decoded on demand, one composited frame at a time.
    // No downsampling or RGB565 conversion is used; only the current ARGB frame is retained.
    private static final ExecutorService GIF_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "SpotifyPanel-EasterEgg-GIF");
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicBoolean gifLoading = new AtomicBoolean();
    private static volatile GifDecoder gifDecoder;
    private static volatile GifFrame readyFrame;
    private static volatile int requestedFrame = -1;
    private static volatile int frameWidth;
    private static volatile int frameHeight;
    private static volatile int frameCount;
    private static volatile boolean loadAttempted;
    private static volatile boolean loadFailed;
    private static NativeImageBackedTexture texture;
    private static int uploadedFrame = -1;
    private static long lastFrameRequestNanos;

    private record GifFrame(int index, int[] argbPixels) {}

    private static long activeCueStart = -1L;
    private static String capturedTrackUri = "";
    private static boolean patchAnchorCaptured;
    private static Vec3d patchCenterWorld;
    private static Vec3d patchRight;
    private static Vec3d patchUp;
    private static Vec3d patchNormal;

    private EasterEggRenderer() {}

    public static void register() {
        // GIF decoding is deliberately lazy: a session that never triggers the Easter egg
        // allocates neither the decoder buffers nor the dynamic GPU texture.
        WorldRenderEvents.BEFORE_TRANSLUCENT.register(EasterEggRenderer::draw);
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
            patchAnchorCaptured = false;
            patchCenterWorld = null;
            patchRight = null;
            patchUp = null;
            patchNormal = null;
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
        if (!patchAnchorCaptured) {
            capturePatchAnchor(client);
            patchAnchorCaptured = true;
        }
        if (activeCueStart != cueStart) {
            activeCueStart = cueStart;
            uploadedFrame = -1;
            lastFrameRequestNanos = 0L;
        }

        double alphaProgress = Math.min(1.0,
                Math.max(0.0, (progressMs - cueStart) / (double) FADE_IN_MS));
        if (progressMs > cueEnd) {
            alphaProgress = Math.max(0.0,
                    Math.min(1.0, 1.0 - (progressMs - cueEnd) / (double) FADE_OUT_MS));
        }
        if (alphaProgress <= 0.0) return;

        long elapsedMs = Math.max(0L, progressMs - cueStart);
        int timelineFrame = (int) (elapsedMs * SOURCE_FPS / 1_000L);
        requestFrame(timelineFrame);

        // Keep the last decoded frame visible while the GIF worker prepares the next one.
        // Requiring an exact frame match here made the entire image disappear between decodes.
        GifFrame frame = readyFrame;
        if (frame == null || !ensureTexture(client)) return;
        if (frame.index() != uploadedFrame) {
            uploadFrame(frame);
            uploadedFrame = frame.index();
        }

        int alpha = (int) Math.round(255.0 * alphaProgress);
        renderFlatPatch(context, client, alpha);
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

    /**
     * Fix the animation to a real world position at the start of the first cue.
     * Moving or turning afterwards does not move the image; it remains at this point
     * for the rest of the track's cue windows.
     */
    private static void capturePatchAnchor(MinecraftClient client) {
        var camera = client.gameRenderer.getCamera();
        double yaw = Math.toRadians(camera.getYaw());
        double sinYaw = Math.sin(yaw);
        double cosYaw = Math.cos(yaw);
        double sinElevation = Math.sin(PATCH_ELEVATION);
        double cosElevation = Math.cos(PATCH_ELEVATION);

        Vec3d forward = new Vec3d(
                -sinYaw * cosElevation, sinElevation, cosYaw * cosElevation).normalize();
        patchRight = new Vec3d(-cosYaw, 0.0, -sinYaw).normalize();
        patchUp = new Vec3d(
                sinYaw * sinElevation, cosElevation, -cosYaw * sinElevation).normalize();
        patchNormal = forward.negate();

        // Store a world-space anchor well out in the sky to avoid nearby terrain and trees
        // cutting through the image. Its position and orientation remain fixed for this track.
        patchCenterWorld = camera.getCameraPos().add(forward.multiply(PATCH_DISTANCE));
    }

    private static void requestFrame(int frameIndex) {
        if (loadFailed || frameIndex < 0) return;
        int expected = frameCount > 0 ? Math.floorMod(frameIndex, frameCount) : frameIndex;
        GifFrame current = readyFrame;
        if (current != null && current.index() == expected) return;
        if (requestedFrame == frameIndex) return;

        long now = System.nanoTime();
        if (lastFrameRequestNanos != 0L
                && now - lastFrameRequestNanos < MIN_FRAME_REQUEST_INTERVAL_NS) {
            return;
        }
        lastFrameRequestNanos = now;
        requestedFrame = frameIndex;
        if (gifLoading.compareAndSet(false, true)) {
            GIF_EXECUTOR.execute(EasterEggRenderer::decodeRequestedFrames);
        }
    }

    /** Runs only when the E.T. cue is visible, and never on Minecraft's render thread. */
    private static void decodeRequestedFrames() {
        try {
            if (gifDecoder == null) {
                loadAttempted = true;
                gifDecoder = GifDecoder.open();
                frameWidth = gifDecoder.outputWidth;
                frameHeight = gifDecoder.outputHeight;
                frameCount = gifDecoder.count;
            }

            while (true) {
                int requested = requestedFrame;
                if (requested < 0) break;
                int target = Math.floorMod(requested, frameCount);

                if (target < gifDecoder.currentFrame) {
                    gifDecoder.close();
                    gifDecoder = GifDecoder.open();
                    frameWidth = gifDecoder.outputWidth;
                    frameHeight = gifDecoder.outputHeight;
                    frameCount = gifDecoder.count;
                    target = Math.floorMod(requested, frameCount);
                }

                GifFrame decoded = gifDecoder.decodeTo(target);
                if (requestedFrame == requested) readyFrame = decoded;
                if (requestedFrame == requested) break;
            }
        } catch (Exception exception) {
            loadFailed = true;
            requestedFrame = -1;
            System.err.println("[SpotifyPanel] Could not decode embedded E.T. GIF: "
                    + exception.getMessage());
        } finally {
            gifLoading.set(false);
            int requested = requestedFrame;
            GifFrame current = readyFrame;
            int expected = frameCount > 0 && requested >= 0
                    ? Math.floorMod(requested, frameCount) : requested;
            if (!loadFailed && requested >= 0
                    && (current == null || current.index() != expected)
                    && gifLoading.compareAndSet(false, true)) {
                GIF_EXECUTOR.execute(EasterEggRenderer::decodeRequestedFrames);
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
        private final int outputWidth;
        private final int outputHeight;
        private final BufferedImage outputCanvas;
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
            double scale = Math.min(1.0, MAX_TEXTURE_DIMENSION / (double) Math.max(width, height));
            this.outputWidth = Math.max(1, (int) Math.round(width * scale));
            this.outputHeight = Math.max(1, (int) Math.round(height * scale));
            this.outputCanvas = new BufferedImage(outputWidth, outputHeight, BufferedImage.TYPE_INT_ARGB);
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

            // Composite at source resolution first so GIF disposal/transparency remain correct,
            // then downscale once on the decoder thread. Only the smaller texture reaches the GPU.
            Graphics2D scaled = outputCanvas.createGraphics();
            try {
                scaled.setComposite(AlphaComposite.Src);
                scaled.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                scaled.drawImage(canvas, 0, 0, outputWidth, outputHeight, null);
            } finally {
                scaled.dispose();
            }
            int[] pixels = outputCanvas.getRGB(0, 0, outputWidth, outputHeight,
                    null, 0, outputWidth);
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
        if (texture == null || frame == null || frame.argbPixels().length != frameWidth * frameHeight) return;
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

    /**
     * Draw one camera-relative quad at the stored world position.
     * UV v=0 is the top edge of the GIF, so the decoded frame is not vertically flipped.
     */
    private static void renderFlatPatch(WorldRenderContext context, MinecraftClient client, int alpha) {
        if (patchCenterWorld == null || patchRight == null || patchUp == null || patchNormal == null) return;

        Vec3d cameraPosition = client.gameRenderer.getCamera().getCameraPos();
        Vec3d center = patchCenterWorld.subtract(cameraPosition);
        Vec3d halfRight = patchRight.multiply(PATCH_WIDTH_BLOCKS * 0.5);
        double aspect = frameWidth > 0 && frameHeight > 0
                ? frameHeight / (double) frameWidth : 1.0;
        double height = PATCH_WIDTH_BLOCKS * aspect;
        Vec3d halfUp = patchUp.multiply(height * 0.5);

        Vec3d bottomLeft = center.subtract(halfRight).subtract(halfUp);
        Vec3d bottomRight = center.add(halfRight).subtract(halfUp);
        Vec3d topRight = center.add(halfRight).add(halfUp);
        Vec3d topLeft = center.subtract(halfRight).add(halfUp);

        MatrixStack matrices = context.matrices();
        matrices.push();
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        VertexConsumer vertices = context.consumers()
                .getBuffer(RenderLayers.entityTranslucent(TEXTURE_ID));

        // Winding order makes the visible side face back toward the point where it was placed.
        vertex(vertices, matrix, bottomLeft, 0.0f, 1.0f, alpha);
        vertex(vertices, matrix, bottomRight, 1.0f, 1.0f, alpha);
        vertex(vertices, matrix, topRight, 1.0f, 0.0f, alpha);
        vertex(vertices, matrix, topLeft, 0.0f, 0.0f, alpha);
        matrices.pop();
    }

    private static void vertex(VertexConsumer vertices, Matrix4f matrix, Vec3d position,
                               float u, float v, int alpha) {
        vertices.vertex(matrix, (float) position.x, (float) position.y, (float) position.z)
                .color(255, 255, 255, alpha)
                .texture(u, v)
                .overlay(OverlayTexture.DEFAULT_UV)
                .light(LightmapTextureManager.MAX_LIGHT_COORDINATE)
                .normal((float) patchNormal.x, (float) patchNormal.y, (float) patchNormal.z);
    }
}

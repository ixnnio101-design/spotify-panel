package me.spotifypanel;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.render.VertexFormats;
import me.spotifypanel.spotify.SpotifyClient;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.render.BuiltBuffer;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.client.util.BufferAllocator;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;
import net.minecraft.world.World;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3f;
import org.joml.Vector4f;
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
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Replaces the vanilla moon in Minecraft's own sky-rendering pass with the
 * animated E.T. image during the configured parts of the target Spotify track.
 */
public final class EasterEggRenderer {
    private static final Identifier TEXTURE_ID =
            Identifier.of("spotify-panel", "dynamic/e_t_alien_easter_egg_moon");
    private static final String GIF_RESOURCE =
            "/assets/spotify-panel/easteregg/et_alien_easter_egg.gif";

    // [start inclusive, lyric end]. The fade-out tail is handled separately.
    private static final long[][] CUE_WINDOWS = {
            {26_420L, 40_990L},
            {70_970L, 85_300L},
            {129_320L, 143_790L},
            {184_370L, 198_540L}
    };

    private static final long FADE_IN_MS = 180L;
    private static final long FADE_OUT_MS = 160L;
    private static final int TARGET_FPS = 30;

    // Preserve the smaller image requested earlier while keeping it in the moon's
    // native sky position. The local Z offset moves the image slightly upward
    // within the moon's own plane without tilting that plane.
    private static final float MOON_SIZE_FACTOR = 0.65F;
    private static final float MOON_RAISE = 0.45F;
    private static final float VANILLA_MOON_SCALE = 20.0F;
    private static final float VANILLA_MOON_HEIGHT = 100.0F;

    // Decoded frames are kept only for the lifetime of the actively playing E.T. track.
    // 197 RGB565 frames at 720x720 occupy about 195 MiB, so they must not be loaded at startup.
    private record DecodedGif(short[][] frames, int width, int height) {}

    private static final ExecutorService GIF_DECODER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "SpotifyPanel-EasterEgg-Decoder");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile DecodedGif decodedGif;
    private static String activeTrackUri = "";
    private static boolean gifLoadStarted;
    private static long loadGeneration;

    private static NativeImageBackedTexture texture;
    private static GpuBuffer moonQuadBuffer;
    private static int uploadedFrame = -1;

    private EasterEggRenderer() {}

    /** Registers lightweight lifecycle tracking; the GIF itself is not decoded here. */
    public static void register() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            SpotifyClient spotify = SpotifyPanelMod.spotify;
            updatePlaybackState(client, spotify == null ? null : spotify.snapshot());
        });
    }

    /**
     * Called from SkyRendering.renderMoon. Returning true cancels the vanilla moon
     * only while the replacement texture and geometry are ready.
     */
    public static boolean renderMoon(MatrixStack matrices, float vanillaAlpha) {
        MinecraftClient client = MinecraftClient.getInstance();
        SpotifyClient spotify = SpotifyPanelMod.spotify;
        SpotifyClient.Snapshot snapshot = spotify == null ? null : spotify.snapshot();
        updatePlaybackState(client, snapshot);

        if (client.world == null || client.player == null || matrices == null
                || !isNight(client) || !isTargetTrackPlaying(snapshot)) {
            return false;
        }

        DecodedGif gif = decodedGif;
        if (gif == null || gif.frames().length == 0) {
            return false;
        }

        long progressMs = snapshot.currentProgress();
        long[] cue = findCueWindow(progressMs);
        if (cue == null) {
            return false;
        }

        double fade = getCueAlpha(progressMs, cue[0], cue[1]);
        if (fade <= 0.0 || !ensureTexture(client, gif) || !ensureMoonQuad()) {
            return false;
        }

        long elapsedMs = Math.max(0L, progressMs - cue[0]);
        int frameIndex = (int) ((elapsedMs * TARGET_FPS / 1_000L) % gif.frames().length);
        if (frameIndex != uploadedFrame) {
            uploadFrame(frameIndex, gif);
            uploadedFrame = frameIndex;
        }

        drawInVanillaMoonSlot(client, matrices, (float) (vanillaAlpha * fade));
        return true;
    }

    /**
     * Called on the client thread. A generation token prevents a decode that finishes
     * after track change/pause from putting its large frame array back into memory.
     */
    private static void updatePlaybackState(MinecraftClient client, SpotifyClient.Snapshot snapshot) {
        if (client.player == null || client.world == null || !isTargetTrackPlaying(snapshot)) {
            releasePlaybackResources(client);
            return;
        }

        String trackUri = snapshot.track().uri();
        if (trackUri == null || trackUri.isBlank()) {
            releasePlaybackResources(client);
            return;
        }

        if (!trackUri.equals(activeTrackUri)) {
            releasePlaybackResources(client);
            activeTrackUri = trackUri;
        }

        if (decodedGif != null || gifLoadStarted) {
            return;
        }

        gifLoadStarted = true;
        long generation = ++loadGeneration;
        GIF_DECODER.execute(() -> {
            DecodedGif decoded = decodeGif();
            client.execute(() -> {
                if (generation != loadGeneration || !trackUri.equals(activeTrackUri)) {
                    return;
                }
                if (decoded != null) {
                    decodedGif = decoded;
                }
            });
        });
    }

    private static void releasePlaybackResources(MinecraftClient client) {
        if (activeTrackUri.isEmpty() && !gifLoadStarted && decodedGif == null && texture == null) {
            return;
        }

        // Invalidate any worker result that has not reached the client thread yet.
        loadGeneration++;
        activeTrackUri = "";
        gifLoadStarted = false;
        decodedGif = null;
        uploadedFrame = -1;

        if (texture != null) {
            client.getTextureManager().destroyTexture(TEXTURE_ID);
            texture = null;
        }
    }

    private static long[] findCueWindow(long progressMs) {
        for (long[] cue : CUE_WINDOWS) {
            if (progressMs >= cue[0] && progressMs < cue[1] + FADE_OUT_MS) {
                return cue;
            }
        }
        return null;
    }

    private static double getCueAlpha(long progressMs, long cueStart, long cueEnd) {
        if (progressMs <= cueEnd) {
            return Math.min(1.0,
                    Math.max(0.0, (progressMs - cueStart) / (double) FADE_IN_MS));
        }
        return Math.max(0.0,
                Math.min(1.0, 1.0 - (progressMs - cueEnd) / (double) FADE_OUT_MS));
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

    private static boolean ensureTexture(MinecraftClient client, DecodedGif gif) {
        if (texture != null) {
            NativeImage currentImage = texture.getImage();
            if (currentImage != null) {
                return true;
            }
            client.getTextureManager().destroyTexture(TEXTURE_ID);
            texture = null;
        }

        if (gif == null || gif.frames().length == 0) {
            return false;
        }

        texture = new NativeImageBackedTexture("Spotify Panel animated moon",
                gif.width(), gif.height(), false);
        client.getTextureManager().registerTexture(TEXTURE_ID, texture);
        uploadedFrame = -1;
        return texture.getImage() != null;
    }

    private static boolean ensureMoonQuad() {
        if (moonQuadBuffer != null) {
            return true;
        }

        VertexFormat vertexFormat = VertexFormats.POSITION_TEXTURE;
        try (BufferAllocator allocator =
                     BufferAllocator.fixedSized(4 * vertexFormat.getVertexSize())) {
            BufferBuilder builder =
                    new BufferBuilder(allocator, VertexFormat.DrawMode.QUADS, vertexFormat);

            // Same square orientation as the vanilla moon quad, but with full 0..1 UVs.
            builder.vertex(-1.0F, 0.0F, -1.0F).texture(0.0F, 0.0F);
            builder.vertex(1.0F, 0.0F, -1.0F).texture(1.0F, 0.0F);
            builder.vertex(1.0F, 0.0F, 1.0F).texture(1.0F, 1.0F);
            builder.vertex(-1.0F, 0.0F, 1.0F).texture(0.0F, 1.0F);

            try (BuiltBuffer builtBuffer = builder.end()) {
                moonQuadBuffer = RenderSystem.getDevice().createBuffer(
                        () -> "Spotify Panel E.T. moon quad",
                        32,
                        builtBuffer.getBuffer());
            }
        }
        return moonQuadBuffer != null;
    }

    private static void drawInVanillaMoonSlot(MinecraftClient client,
                                               MatrixStack matrices,
                                               float alpha) {
        Matrix4fStack modelView = RenderSystem.getModelViewStack();
        modelView.pushMatrix();
        try {
            modelView.mul(matrices.peek().getPositionMatrix());
            modelView.translate(0.0F, VANILLA_MOON_HEIGHT, 0.0F);
            modelView.translate(0.0F, 0.0F, -MOON_RAISE);
            float scale = VANILLA_MOON_SCALE * MOON_SIZE_FACTOR;
            modelView.scale(scale, 1.0F, scale);

            GpuBufferSlice transforms = RenderSystem.getDynamicUniforms().write(
                    modelView,
                    new Vector4f(1.0F, 1.0F, 1.0F, alpha),
                    new Vector3f(),
                    new Matrix4f());

            GpuTextureView colorAttachment =
                    client.getFramebuffer().getColorAttachmentView();
            GpuTextureView depthAttachment =
                    client.getFramebuffer().getDepthAttachmentView();

            RenderSystem.ShapeIndexBuffer indexBufferBuilder =
                    RenderSystem.getSequentialBuffer(VertexFormat.DrawMode.QUADS);
            GpuBuffer indexBuffer = indexBufferBuilder.getIndexBuffer(6);

            try (RenderPass renderPass = RenderSystem.getDevice()
                    .createCommandEncoder()
                    .createRenderPass(
                            () -> "Spotify Panel E.T. sky moon",
                            colorAttachment,
                            OptionalInt.empty(),
                            depthAttachment,
                            OptionalDouble.empty())) {
                renderPass.setPipeline(RenderPipelines.POSITION_TEX_COLOR_CELESTIAL);
                RenderSystem.bindDefaultUniforms(renderPass);
                renderPass.setUniform("DynamicTransforms", transforms);
                renderPass.bindTexture(
                        "Sampler0",
                        texture.getGlTextureView(),
                        texture.getSampler());
                renderPass.setVertexBuffer(0, moonQuadBuffer);
                renderPass.setIndexBuffer(indexBuffer, indexBufferBuilder.getIndexType());
                renderPass.drawIndexed(0, 0, 6, 1);
            }
        } finally {
            modelView.popMatrix();
        }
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
                        throw new IllegalStateException(
                                "Embedded animation must be at least 720x720 and animated");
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
                                pixels[pixelIndex++] =
                                        (short) ((red << 11) | (green << 5) | blue);
                            }
                        }

                        previousDisposal = disposal;
                        previousRect = currentRect;
                    }
                    return new DecodedGif(decoded, decodedWidth, decodedHeight);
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

    private static void uploadFrame(int frameIndex, DecodedGif gif) {
        if (texture == null || gif == null || frameIndex < 0
                || frameIndex >= gif.frames().length) {
            return;
        }
        NativeImage image = texture.getImage();
        if (image == null) return;

        short[] pixels = gif.frames()[frameIndex];
        // Flip the source image by 180 degrees without rotating the sky quad itself.
        for (int y = 0; y < gif.height(); y++) {
            int sourceY = gif.height() - 1 - y;
            for (int x = 0; x < gif.width(); x++) {
                int sourceX = gif.width() - 1 - x;
                int rgb565 = Short.toUnsignedInt(pixels[sourceY * gif.width() + sourceX]);
                int red5 = (rgb565 >>> 11) & 0x1F;
                int green6 = (rgb565 >>> 5) & 0x3F;
                int blue5 = rgb565 & 0x1F;
                int red = (red5 * 255 + 15) / 31;
                int green = (green6 * 255 + 31) / 63;
                int blue = (blue5 * 255 + 15) / 31;
                image.setColorArgb(x, y,
                        0xFF000000 | (red << 16) | (green << 8) | blue);
            }
        }
        texture.upload();
    }
}

package me.spotifypanel.integrations.spotify;

import net.minecraft.client.texture.NativeImage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntBinaryOperator;

/** Owns Spotify artwork download, decoding, weighted memory caches and transient retries. */
public final class SpotifyArtworkManager {
    private static final Logger LOG = LoggerFactory.getLogger("spotifypanel");
    private static final int RAW = 256;

    private final CacheManager cacheManager;

    public SpotifyArtworkManager(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }
    private final ScheduledExecutorService coverExec = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "spotifypanel-covers");
        t.setDaemon(true);
        return t;
    });

    // обложки
    // Pixel arrays are the largest RAM cache. Weighted LRU caps prevent browsing a large
    // library from retaining every downloaded cover and every generated display size.
    private final BoundedLruCache<String, int[]> rawCache = new BoundedLruCache<>(
            64L * 1024L * 1024L, pixels -> (long) pixels.length * Integer.BYTES);
    private final BoundedLruCache<String, int[]> mosaics = new BoundedLruCache<>(
            24L * 1024L * 1024L, pixels -> (long) pixels.length * Integer.BYTES);
    private final BoundedLruCache<String, Integer> coverAccents = new BoundedLruCache<>(
            512L * 1024L, ignored -> 32L);
    private final Set<String> coverLoading = ConcurrentHashMap.newKeySet();
    // Failed artwork is retried with exponential backoff instead of being marked
    // permanently unavailable. This handles temporary CDN/network/decode failures.
    private final Map<String, Long> coverRetryAtMs = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> coverAttempts = new ConcurrentHashMap<>();
    // Render thread drains these URLs and repaints only the visible artwork regions.
    private final ConcurrentLinkedQueue<String> completedCoverUrls = new ConcurrentLinkedQueue<>();

    // ------------------------------------------------------------- covers

    /** Artwork pixels, asynchronously loaded and downsampled. Returns null while the first attempt/retry is pending. */
    public int[] pixels(String url, int size) {
        if (url == null || url.isBlank() || size <= 0) return null;
        // Spotify artwork is served over HTTPS. Ignore malformed/non-web URLs instead of
        // creating a permanent retry loop for an invalid value from incomplete metadata.
        if (!url.startsWith("https://") && !url.startsWith("http://")) return null;
        String key = url + "|" + size;
        int[] m = mosaics.get(key);
        if (m != null) return m;
        int[] raw = rawCache.get(url);
        if (raw == null) {
            long now = System.currentTimeMillis();
            long retryAt = coverRetryAtMs.getOrDefault(url, 0L);
            if (now >= retryAt && coverLoading.add(url)) {
                try {
                    coverExec.execute(() -> loadRaw(url));
                } catch (RuntimeException rejected) {
                    coverLoading.remove(url);
                    LOG.debug("Artwork load could not be queued: {}", url, rejected);
                }
            }
            return null;
        }
        m = downsample(RAW, RAW, (x, y) -> raw[y * RAW + x], size);
        int[] existing = mosaics.putIfAbsent(key, m);
        return existing != null ? existing : m;
    }

    /** URLs whose artwork has just become available; consumed by the world-panel renderer. */
    public List<String> drainCompletedCoverUrls() {
        List<String> completed = new ArrayList<>();
        String url;
        while ((url = completedCoverUrls.poll()) != null) completed.add(url);
        return completed;
    }

    /** Returns an artwork-derived accent color for the selected library header. */
    public int coverAccentColor(String url) {
        if (url == null || url.isBlank()) return 0xFF52635B;
        Integer cached = coverAccents.get(url);
        if (cached != null) return cached;
        // Also starts the asynchronous artwork download if the cover is not cached yet.
        pixels(url, 8);
        int[] raw = rawCache.get(url);
        if (raw == null) return 0xFF52635B;
        int accent = extractAccentColor(raw);
        coverAccents.put(url, accent);
        return accent;
    }

    private static int extractAccentColor(int[] pixels) {
        long allR = 0, allG = 0, allB = 0, allCount = 0;
        double r = 0, g = 0, b = 0, weightSum = 0;
        // Sample every fourth pixel. Saturated mid-range pixels get more weight than
        // white borders, black shadows and nearly-neutral artwork.
        for (int y = 0; y < RAW; y += 4) {
            for (int x = 0; x < RAW; x += 4) {
                int c = pixels[y * RAW + x];
                int cr = (c >>> 16) & 255;
                int cg = (c >>> 8) & 255;
                int cb = c & 255;
                allR += cr; allG += cg; allB += cb; allCount++;

                int max = Math.max(cr, Math.max(cg, cb));
                int min = Math.min(cr, Math.min(cg, cb));
                double saturation = max == 0 ? 0 : (max - min) / (double) max;
                double luminance = (0.2126 * cr + 0.7152 * cg + 0.0722 * cb) / 255.0;
                double visibility = 0.30 + 0.70 * (1.0 - Math.abs(luminance - 0.52) / 0.52);
                double weight = (0.18 + saturation * 2.2) * Math.max(0.20, visibility);
                if (luminance < 0.035 || luminance > 0.97) weight *= 0.22;
                r += cr * weight; g += cg * weight; b += cb * weight; weightSum += weight;
            }
        }
        if (weightSum < 1 || allCount == 0) return 0xFF52635B;
        int rr = (int) Math.round(r / weightSum);
        int gg = (int) Math.round(g / weightSum);
        int bb = (int) Math.round(b / weightSum);
        // If the image is almost entirely monochrome, keep its neutral character.
        double saturation = Math.max(rr, Math.max(gg, bb)) == 0 ? 0
                : (Math.max(rr, Math.max(gg, bb)) - Math.min(rr, Math.min(gg, bb)))
                / (double) Math.max(rr, Math.max(gg, bb));
        if (saturation < 0.10) {
            rr = (int) (allR / allCount);
            gg = (int) (allG / allCount);
            bb = (int) (allB / allCount);
        }
        return 0xFF000000 | (rr << 16) | (gg << 8) | bb;
    }

    private void loadRaw(String url) {
        long serverRetryDelayMs = 0L;
        try {
            int[] raw = null;
            boolean loadedFromDisk = false;

            // Disk reads happen only on the artwork worker, never on Minecraft's render thread.
            if (cacheManager.isEnabled()) {
                byte[] cachedPng = cacheManager.loadCover(url);
                if (cachedPng != null) {
                    raw = decodeAwt(cachedPng);
                    if (raw == null) raw = decodeNative(cachedPng);
                    loadedFromDisk = raw != null;
                    if (raw == null) cacheManager.removeCover(url);
                }
            }

            if (raw == null) {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12)).GET().build();
                HttpResponse<byte[]> response = Net.http().send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() != 200) {
                    serverRetryDelayMs = Net.retryAfterDelayMillis(
                            response.headers().firstValue("Retry-After").orElse(""), 0L, 300_000L);
                    throw new IOException("HTTP " + response.statusCode());
                }
                byte[] downloaded = response.body();
                raw = decodeAwt(downloaded);
                if (raw == null) raw = decodeNative(downloaded);
                if (raw == null) throw new IOException("Unsupported or invalid artwork image");

                // Persist only a resized 256x256 PNG, never the original artwork file.
                if (cacheManager.isEnabled()) {
                    byte[] resizedPng = encodePng(raw);
                    cacheManager.storeCover(url, resizedPng);
                }
            }

            rawCache.put(url, raw);
            coverAccents.put(url, extractAccentColor(raw));
            coverRetryAtMs.remove(url);
            coverAttempts.remove(url);
            if (loadedFromDisk) LOG.debug("Loaded temporary artwork from SSD cache: {}", url);
            // Publish completion only after the pixel cache is visible to readers.
            completedCoverUrls.add(url);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            scheduleCoverRetry(url, e, serverRetryDelayMs);
        } finally {
            coverLoading.remove(url);
        }
    }

    private static byte[] encodePng(int[] pixels) throws IOException {
        BufferedImage image = new BufferedImage(RAW, RAW, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, RAW, RAW, pixels, 0, RAW);
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "png", output)) throw new IOException("PNG encoder is unavailable");
            return output.toByteArray();
        }
    }

    /** Retry forever, but back off to at most once per minute for a persistently bad URL. */
    private void scheduleCoverRetry(String url, Exception failure, long serverDelayMs) {
        int attempt = coverAttempts.computeIfAbsent(url, ignored -> new AtomicInteger()).incrementAndGet();
        long exponentialDelay = Math.min(60_000L, 1_500L << Math.min(6, Math.max(0, attempt - 1)));
        long delay = Math.min(5 * 60_000L, Math.max(exponentialDelay, serverDelayMs));
        coverRetryAtMs.put(url, System.currentTimeMillis() + delay);

        // Avoid flooding the log while a CDN URL is unavailable for a long period.
        if (attempt == 1 || attempt % 5 == 0) {
            LOG.warn("Artwork load failed (attempt {}, retry in {} ms): {} ({})",
                    attempt, delay, url, failure.toString());
        } else {
            LOG.debug("Artwork load failed (attempt {}, retry in {} ms): {}",
                    attempt, delay, url, failure.toString());
        }

        try {
            coverExec.schedule(() -> {
                if (rawCache.containsKey(url) || !coverLoading.add(url)) return;
                try {
                    coverExec.execute(() -> loadRaw(url));
                } catch (RuntimeException rejected) {
                    coverLoading.remove(url);
                    LOG.debug("Artwork retry could not be queued: {}", url, rejected);
                }
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RuntimeException rejected) {
            LOG.debug("Artwork retry could not be scheduled: {}", url, rejected);
        }
    }

    private static int[] decodeNative(byte[] bytes) {
        try (NativeImage img = NativeImage.read(new ByteArrayInputStream(bytes))) {
            return downsample(img.getWidth(), img.getHeight(), img::getColorArgb, RAW);
        } catch (Exception e) {
            LOG.warn("NativeImage decode failed", e);
            return null;
        }
    }

    private static int[] decodeAwt(byte[] bytes) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
            if (img == null) return null;
            return downsample(img.getWidth(), img.getHeight(), img::getRGB, RAW);
        } catch (Exception e) {
            LOG.warn("ImageIO decode failed", e);
            return null;
        }
    }

    /** Усреднение по площади до n x n. */
    private static int[] downsample(int w, int h, IntBinaryOperator px, int n) {
        int[] out = new int[n * n];
        for (int ry = 0; ry < n; ry++) {
            for (int rx = 0; rx < n; rx++) {
                int x0 = rx * w / n, x1 = Math.max(x0 + 1, (rx + 1) * w / n);
                int y0 = ry * h / n, y1 = Math.max(y0 + 1, (ry + 1) * h / n);
                long r = 0, g = 0, b = 0, cnt = 0;
                for (int y = y0; y < Math.min(y1, h); y++) {
                    for (int x = x0; x < Math.min(x1, w); x++) {
                        int c = px.applyAsInt(x, y);
                        r += (c >> 16) & 0xFF;
                        g += (c >> 8) & 0xFF;
                        b += c & 0xFF;
                        cnt++;
                    }
                }
                if (cnt == 0) cnt = 1;
                out[ry * n + rx] = 0xFF000000 | ((int) (r / cnt) << 16) | ((int) (g / cnt) << 8) | (int) (b / cnt);
            }
        }
        return out;
    }


    public void clearRamCaches() {
        rawCache.clear();
        mosaics.clear();
        coverAccents.clear();
        coverRetryAtMs.clear();
        coverAttempts.clear();
        completedCoverUrls.clear();
    }

    public String ramCacheSummary() {
        double rawMb = rawCache.currentWeight() / (1024.0 * 1024.0);
        double mosaicMb = mosaics.currentWeight() / (1024.0 * 1024.0);
        return "Обложки: " + rawCache.size() + " основных / " + mosaics.size()
                + " уменьшенных, "
                + String.format(java.util.Locale.ROOT, "%.1f + %.1f МБ", rawMb, mosaicMb)
                + " из 64 + 24 МБ";
    }
}

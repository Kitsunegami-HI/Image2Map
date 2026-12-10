package space.essem.image2map.client;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.slf4j.Logger;
import space.essem.image2map.Image2Map;
import space.essem.image2map.network.FetchImageRequestPayload;
import space.essem.image2map.network.ImageChunkPayload;
import space.essem.image2map.network.ImageFetchErrorPayload;
import space.essem.image2map.network.OpenClientGuiPayload;
import space.essem.image2map.renderer.MapRenderer;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@Mod(value = Image2Map.MOD_ID, dist = Dist.CLIENT)
public class Image2MapClient {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final AtomicInteger THREAD_ID = new AtomicInteger(1);
    static final ExecutorService FETCH_EXECUTOR = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "Image2Map-Client-Fetch-" + THREAD_ID.getAndIncrement());
        thread.setDaemon(true);
        return thread;
    });
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private static final AtomicReference<UUID> ACTIVE_REQUEST_ID = new AtomicReference<>();

    public Image2MapClient(IEventBus modEventBus, ModContainer modContainer) {
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> ACTIVE_REQUEST_ID.set(null));
    }

    public static void handleOpenGui(OpenClientGuiPayload payload, IPayloadContext context) {
        context.enqueueWork(() ->
                Minecraft.getInstance().setScreen(new Image2MapScreen(payload.initialUrl(), payload.maxSize(), payload.maxUploadBytes()))
        );
    }

    public static void handleFetchRequest(FetchImageRequestPayload payload, IPayloadContext context) {
        UUID requestId = payload.requestId();
        ACTIVE_REQUEST_ID.set(requestId);
        Minecraft client = Minecraft.getInstance();

        URI uri = parseHttpUri(payload.url());
        if (uri == null) {
            sendError(client, requestId, "Only http:// and https:// URLs are allowed");
            return;
        }
        if (payload.maxSize() <= 0 || payload.maxUploadBytes() <= 0) {
            sendError(client, requestId, "Invalid server size limits");
            return;
        }

        FETCH_EXECUTOR.execute(() -> {
            try {
                if (!isStillActive(requestId)) {
                    return;
                }

                long maxDownloadBytes = Math.min(64L * 1024 * 1024, Math.max(32L * 1024 * 1024, payload.maxUploadBytes() * 4L));
                byte[] rawBytes = downloadImage(uri, maxDownloadBytes);

                if (!isStillActive(requestId)) {
                    return;
                }

                BufferedImage image = ImageIO.read(new ByteArrayInputStream(rawBytes));
                if (image == null) {
                    sendError(client, requestId, "Invalid or unsupported image format");
                    return;
                }

                byte[] uploadBytes = prepareUploadBytes(image, rawBytes, payload);
                if (uploadBytes.length > payload.maxUploadBytes()) {
                    sendError(client, requestId, "Image exceeds server upload limit (" + payload.maxUploadBytes() + " bytes)");
                    return;
                }

                sendChunks(client, requestId, uploadBytes);
            } catch (Throwable t) {
                LOGGER.warn("Client failed to fetch image from {}", payload.url(), t);
                String msg = t.getMessage();
                if (msg == null || msg.isBlank()) {
                    msg = t.getClass().getSimpleName();
                }
                sendError(client, requestId, msg);
            }
        });
    }

    static byte[] downloadImage(URI uri, long maxDownloadBytes) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .GET()
                .uri(uri)
                .timeout(Duration.ofSeconds(25))
                .setHeader("User-Agent", "Image2Map mod")
                .build();

        HttpResponse<InputStream> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        try (InputStream body = response.body()) {
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            long total = 0;
            int read;
            while ((read = body.read(buffer)) != -1) {
                total += read;
                if (total > maxDownloadBytes) {
                    throw new IOException("Remote image exceeds maximum download size (" + maxDownloadBytes + " bytes)");
                }
                out.write(buffer, 0, read);
            }
            if (total == 0) {
                throw new IOException("Downloaded image is empty");
            }
            return out.toByteArray();
        }
    }

    private static byte[] prepareUploadBytes(BufferedImage image, byte[] rawBytes, FetchImageRequestPayload payload) throws IOException {
        int srcWidth = image.getWidth();
        int srcHeight = image.getHeight();
        int maxSize = payload.maxSize();

        int outWidth;
        int outHeight;
        if (payload.targetWidth() > 0 && payload.targetHeight() > 0) {
            outWidth = Math.min(payload.targetWidth(), maxSize);
            outHeight = Math.min(payload.targetHeight(), maxSize);
        } else {
            outWidth = srcWidth;
            outHeight = srcHeight;
            if (outWidth > maxSize || outHeight > maxSize) {
                double scale = Math.min(maxSize / (double) outHeight, maxSize / (double) outWidth);
                outWidth = Math.max(1, (int) (outWidth * scale));
                outHeight = Math.max(1, (int) (outHeight * scale));
            }
        }

        boolean needsResize = outWidth != srcWidth || outHeight != srcHeight;
        if (!needsResize && rawBytes.length <= payload.maxUploadBytes()) {
            return rawBytes;
        }

        BufferedImage prepared = needsResize ? MapRenderer.resize(image, outWidth, outHeight) : image;
        return encodeForUpload(prepared, payload.maxUploadBytes());
    }

    static byte[] encodeForUpload(BufferedImage prepared, int maxUploadBytes) throws IOException {
        byte[] pngBytes = encodePng(prepared);
        if (pngBytes.length <= maxUploadBytes) {
            return pngBytes;
        }

        BufferedImage opaque = ensureOpaqueRgb(prepared);
        byte[] jpegHigh = encodeJpeg(opaque, 0.90f);
        if (jpegHigh != null && jpegHigh.length <= maxUploadBytes) {
            return jpegHigh;
        }

        byte[] jpegMedium = encodeJpeg(opaque, 0.75f);
        if (jpegMedium != null && jpegMedium.length <= maxUploadBytes) {
            return jpegMedium;
        }

        return jpegMedium != null ? jpegMedium : pngBytes;
    }

    private static BufferedImage ensureOpaqueRgb(BufferedImage source) {
        if (source.getType() == BufferedImage.TYPE_INT_RGB) {
            return source;
        }
        BufferedImage rgb = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = rgb.createGraphics();
        try {
            graphics.drawImage(source, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return rgb;
    }

    private static byte[] encodePng(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", out)) {
            throw new IOException("No PNG image writer available");
        }
        return out.toByteArray();
    }

    private static byte[] encodeJpeg(BufferedImage image, float quality) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            return null;
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
            }
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    private static void sendChunks(Minecraft client, UUID requestId, byte[] uploadBytes) {
        client.execute(() -> {
            var conn = client.getConnection();
            if (!isStillActive(requestId) || conn == null || !conn.hasChannel(ImageChunkPayload.TYPE)) {
                return;
            }
            sendChunksNow(requestId, uploadBytes);
        });
    }

    static void sendChunksNow(UUID requestId, byte[] uploadBytes) {
        int totalBytes = uploadBytes.length;
        int chunkSize = ImageChunkPayload.MAX_CHUNK_BYTES;
        int totalChunks = (totalBytes + chunkSize - 1) / chunkSize;
        for (int index = 0; index < totalChunks; index++) {
            int start = index * chunkSize;
            int end = Math.min(totalBytes, start + chunkSize);
            byte[] slice = Arrays.copyOfRange(uploadBytes, start, end);
            PacketDistributor.sendToServer(new ImageChunkPayload(requestId, index, totalChunks, totalBytes, slice));
        }
    }

    private static void sendError(Minecraft client, UUID requestId, String message) {
        String truncated = truncate(message, 500);
        client.execute(() -> {
            var conn = client.getConnection();
            if (!isStillActive(requestId) || conn == null || !conn.hasChannel(ImageFetchErrorPayload.TYPE)) {
                return;
            }
            PacketDistributor.sendToServer(new ImageFetchErrorPayload(requestId, truncated));
        });
    }

    private static boolean isStillActive(UUID requestId) {
        return requestId.equals(ACTIVE_REQUEST_ID.get());
    }

    static URI parseHttpUri(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(input.trim());
            String scheme = uri.getScheme();
            if (scheme == null) {
                return null;
            }
            String lower = scheme.toLowerCase(Locale.ROOT);
            if (!lower.equals("http") && !lower.equals("https")) {
                return null;
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            return uri;
        } catch (Exception e) {
            return null;
        }
    }

    private static String truncate(String text, int maxLength) {
        if (text == null) {
            return "Unknown error";
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}

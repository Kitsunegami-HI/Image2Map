package space.essem.image2map.network;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;
import space.essem.image2map.Image2Map;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class ServerImageFetchManager {
    private static final int MIN_UPLOAD_BYTES = 64 * 1024;
    private static final int MAX_UPLOAD_BYTES = 32 * 1024 * 1024;
    private static final int MIN_TIMEOUT_SECONDS = 5;
    private static final int MAX_TIMEOUT_SECONDS = 120;
    private static final long MAX_DECODED_PIXELS = 33_554_432L;

    private static final Object LOCK = new Object();
    private static final Map<UUID, PendingFetch> PENDING_BY_REQUEST_ID = new HashMap<>();
    private static final Map<UUID, UUID> ACTIVE_REQUEST_BY_PLAYER = new HashMap<>();
    private static int tickCounter = 0;

    private ServerImageFetchManager() {
    }

    public static int clampedMaxUploadBytes() {
        return clamp(Image2Map.CONFIG.maxClientUploadBytes, MIN_UPLOAD_BYTES, MAX_UPLOAD_BYTES);
    }

    public static CompletableFuture<BufferedImage> registerClientInitiatedUpload(
            ServerPlayer player,
            UUID requestId
    ) {
        int maxUploadBytes = clampedMaxUploadBytes();
        return registerPendingFetch(player.getUUID(), requestId, maxUploadBytes).future;
    }

    public static CompletableFuture<BufferedImage> requestFromClient(
            ServerPlayer player,
            String url,
            int targetWidth,
            int targetHeight
    ) {
        UUID playerUuid = player.getUUID();
        UUID requestId = UUID.randomUUID();
        int maxUploadBytes = clampedMaxUploadBytes();
        PendingFetch newFetch = registerPendingFetch(playerUuid, requestId, maxUploadBytes);

        try {
            ServerPlayNetworking.send(player, new FetchImageRequestPayload(
                    requestId,
                    url,
                    targetWidth,
                    targetHeight,
                    Image2Map.CONFIG.maxSize,
                    maxUploadBytes
            ));
        } catch (Throwable t) {
            removeIfMatch(requestId, playerUuid);
            newFetch.future.completeExceptionally(t);
        }

        return newFetch.future;
    }

    private static PendingFetch registerPendingFetch(UUID playerUuid, UUID requestId, int maxUploadBytes) {
        int timeoutSeconds = clamp(Image2Map.CONFIG.clientFetchTimeoutSeconds, MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS);
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);

        PendingFetch newFetch = new PendingFetch(requestId, playerUuid, maxUploadBytes, deadlineNanos);
        PendingFetch previousFetch = null;

        synchronized (LOCK) {
            UUID previousId = ACTIVE_REQUEST_BY_PLAYER.put(playerUuid, requestId);
            if (previousId != null) {
                previousFetch = PENDING_BY_REQUEST_ID.remove(previousId);
            }
            PENDING_BY_REQUEST_ID.put(requestId, newFetch);
        }

        if (previousFetch != null) {
            previousFetch.future.completeExceptionally(new IllegalStateException("Cancelled by a newer image request"));
        }

        return newFetch;
    }

    public static void handleChunk(ServerPlayer player, ImageChunkPayload payload) {
        PendingFetch pending;
        byte[] assembledBytes = null;
        String failureMessage = null;

        synchronized (LOCK) {
            pending = PENDING_BY_REQUEST_ID.get(payload.requestId());
            if (pending == null || !pending.playerUuid.equals(player.getUUID())) {
                return;
            }

            int totalBytes = payload.totalBytes();
            int totalChunks = payload.totalChunks();
            int chunkIndex = payload.chunkIndex();
            byte[] data = payload.data();

            int maxAllowedChunks = Math.max(1, (pending.maxUploadBytes + ImageChunkPayload.MAX_CHUNK_BYTES - 1) / ImageChunkPayload.MAX_CHUNK_BYTES) + 4;

            if (totalBytes <= 0 || totalBytes > pending.maxUploadBytes
                    || totalChunks < 1 || totalChunks > maxAllowedChunks
                    || chunkIndex < 0 || chunkIndex >= totalChunks
                    || data == null || data.length == 0 || data.length > ImageChunkPayload.MAX_CHUNK_BYTES) {
                failureMessage = "Invalid uploaded image chunk metadata";
            } else if (pending.chunks == null) {
                pending.expectedTotalChunks = totalChunks;
                pending.expectedTotalBytes = totalBytes;
                pending.chunks = new byte[totalChunks][];
            } else if (pending.expectedTotalChunks != totalChunks || pending.expectedTotalBytes != totalBytes) {
                failureMessage = "Inconsistent uploaded image chunk metadata";
            }

            if (failureMessage == null) {
                if (pending.chunks[chunkIndex] != null) {
                    failureMessage = "Duplicate uploaded image chunk";
                } else if (pending.receivedBytes + data.length > pending.expectedTotalBytes) {
                    failureMessage = "Uploaded image exceeded declared byte size";
                } else {
                    pending.chunks[chunkIndex] = data;
                    pending.receivedChunkCount++;
                    pending.receivedBytes += data.length;

                    if (pending.receivedChunkCount == pending.expectedTotalChunks) {
                        removeLocked(pending);
                        if (pending.receivedBytes != pending.expectedTotalBytes) {
                            failureMessage = "Uploaded image byte count mismatch";
                        } else {
                            assembledBytes = concatenate(pending.chunks, pending.expectedTotalBytes);
                        }
                    }
                }
            }

            if (failureMessage != null) {
                removeLocked(pending);
            }
        }

        if (failureMessage != null) {
            pending.future.completeExceptionally(new IOException(failureMessage));
            return;
        }

        if (assembledBytes != null) {
            final byte[] imageBytes = assembledBytes;
            final int maxDimension = Math.max(Image2Map.CONFIG.maxSize * 2, 4096);
            CompletableFuture.runAsync(() -> {
                try {
                    BufferedImage image = decodeImageSafely(imageBytes, maxDimension);
                    pending.future.complete(image);
                } catch (Throwable t) {
                    pending.future.completeExceptionally(t);
                }
            });
        }
    }

    public static void handleError(ServerPlayer player, ImageFetchErrorPayload payload) {
        PendingFetch pending;
        synchronized (LOCK) {
            pending = PENDING_BY_REQUEST_ID.get(payload.requestId());
            if (pending == null || !pending.playerUuid.equals(player.getUUID())) {
                return;
            }
            removeLocked(pending);
        }

        String msg = payload.message() == null || payload.message().isBlank()
                ? "Unknown client error"
                : payload.message();
        pending.future.completeExceptionally(new IOException("Client failed to fetch image: " + msg));
    }

    public static void handlePlayerDisconnect(UUID playerUuid) {
        PendingFetch removed = null;
        synchronized (LOCK) {
            UUID requestId = ACTIVE_REQUEST_BY_PLAYER.remove(playerUuid);
            if (requestId != null) {
                removed = PENDING_BY_REQUEST_ID.remove(requestId);
            }
        }

        if (removed != null) {
            removed.future.completeExceptionally(new IOException("Player disconnected during image upload"));
        }
    }

    public static void tick() {
        tickCounter++;
        if (tickCounter % 10 != 0) {
            return;
        }

        long now = System.nanoTime();
        Map<UUID, PendingFetch> expired = null;

        synchronized (LOCK) {
            if (PENDING_BY_REQUEST_ID.isEmpty()) {
                return;
            }
            Iterator<Map.Entry<UUID, PendingFetch>> it = PENDING_BY_REQUEST_ID.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, PendingFetch> entry = it.next();
                PendingFetch pending = entry.getValue();
                if (now > pending.deadlineNanos) {
                    it.remove();
                    ACTIVE_REQUEST_BY_PLAYER.remove(pending.playerUuid, pending.requestId);
                    if (expired == null) {
                        expired = new HashMap<>();
                    }
                    expired.put(entry.getKey(), pending);
                }
            }
        }

        if (expired != null) {
            for (PendingFetch pending : expired.values()) {
                pending.future.completeExceptionally(new TimeoutException("Timed out waiting for client image upload"));
            }
        }
    }

    public static void clearAll() {
        Map<UUID, PendingFetch> snapshot;
        synchronized (LOCK) {
            if (PENDING_BY_REQUEST_ID.isEmpty()) {
                return;
            }
            snapshot = new HashMap<>(PENDING_BY_REQUEST_ID);
            PENDING_BY_REQUEST_ID.clear();
            ACTIVE_REQUEST_BY_PLAYER.clear();
        }

        for (PendingFetch pending : snapshot.values()) {
            pending.future.completeExceptionally(new IOException("Server shutting down"));
        }
    }

    private static void removeIfMatch(UUID requestId, UUID playerUuid) {
        synchronized (LOCK) {
            PENDING_BY_REQUEST_ID.remove(requestId);
            ACTIVE_REQUEST_BY_PLAYER.remove(playerUuid, requestId);
        }
    }

    private static void removeLocked(PendingFetch pending) {
        PENDING_BY_REQUEST_ID.remove(pending.requestId);
        ACTIVE_REQUEST_BY_PLAYER.remove(pending.playerUuid, pending.requestId);
    }

    private static byte[] concatenate(byte[][] chunks, int totalBytes) {
        byte[] result = new byte[totalBytes];
        int offset = 0;
        for (byte[] chunk : chunks) {
            System.arraycopy(chunk, 0, result, offset, chunk.length);
            offset += chunk.length;
        }
        return result;
    }

    private static BufferedImage decodeImageSafely(byte[] bytes, int maxDimension) throws IOException {
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (iis == null) {
                throw new IOException("Unsupported uploaded image format");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new IOException("No image reader available for uploaded image");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0) {
                    throw new IOException("Invalid uploaded image dimensions: " + width + "x" + height);
                }
                if (width > maxDimension || height > maxDimension || (long) width * height > MAX_DECODED_PIXELS) {
                    throw new IOException("Uploaded image dimensions are too large: " + width + "x" + height);
                }
                BufferedImage image = reader.read(0);
                if (image == null) {
                    throw new IOException("Failed to decode uploaded image");
                }
                return image;
            } finally {
                reader.dispose();
            }
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static final class PendingFetch {
        final UUID requestId;
        final UUID playerUuid;
        final int maxUploadBytes;
        final long deadlineNanos;
        final CompletableFuture<BufferedImage> future = new CompletableFuture<>();

        int expectedTotalChunks;
        int expectedTotalBytes;
        int receivedChunkCount;
        int receivedBytes;
        byte[][] chunks;

        PendingFetch(UUID requestId, UUID playerUuid, int maxUploadBytes, long deadlineNanos) {
            this.requestId = requestId;
            this.playerUuid = playerUuid;
            this.maxUploadBytes = maxUploadBytes;
            this.deadlineNanos = deadlineNanos;
        }
    }
}

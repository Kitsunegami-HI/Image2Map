package space.essem.image2map.network;

import io.netty.buffer.ByteBuf;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.UUID;

public record ImageChunkPayload(
        UUID requestId,
        int chunkIndex,
        int totalChunks,
        int totalBytes,
        byte[] data
) implements CustomPacketPayload {
    public static final int MAX_CHUNK_BYTES = 24 * 1024;

    public static final Type<ImageChunkPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("image2map", "image_chunk"));

    public static final StreamCodec<ByteBuf, ImageChunkPayload> CODEC = StreamCodec.composite(
            UUIDUtil.STREAM_CODEC, ImageChunkPayload::requestId,
            ByteBufCodecs.VAR_INT, ImageChunkPayload::chunkIndex,
            ByteBufCodecs.VAR_INT, ImageChunkPayload::totalChunks,
            ByteBufCodecs.VAR_INT, ImageChunkPayload::totalBytes,
            ByteBufCodecs.byteArray(MAX_CHUNK_BYTES), ImageChunkPayload::data,
            ImageChunkPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}

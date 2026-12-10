package space.essem.image2map.network;

import io.netty.buffer.ByteBuf;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.UUID;

public record FetchImageRequestPayload(
        UUID requestId,
        String url,
        int targetWidth,
        int targetHeight,
        int maxSize,
        int maxUploadBytes
) implements CustomPacketPayload {
    public static final Type<FetchImageRequestPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("image2map", "fetch_image_request"));

    public static final StreamCodec<ByteBuf, FetchImageRequestPayload> CODEC = StreamCodec.composite(
            UUIDUtil.STREAM_CODEC, FetchImageRequestPayload::requestId,
            ByteBufCodecs.stringUtf8(4096), FetchImageRequestPayload::url,
            ByteBufCodecs.VAR_INT, FetchImageRequestPayload::targetWidth,
            ByteBufCodecs.VAR_INT, FetchImageRequestPayload::targetHeight,
            ByteBufCodecs.VAR_INT, FetchImageRequestPayload::maxSize,
            ByteBufCodecs.VAR_INT, FetchImageRequestPayload::maxUploadBytes,
            FetchImageRequestPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}

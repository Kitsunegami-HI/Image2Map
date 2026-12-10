package space.essem.image2map.network;

import io.netty.buffer.ByteBuf;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.UUID;

public record ImageFetchErrorPayload(
        UUID requestId,
        String message
) implements CustomPacketPayload {
    public static final Type<ImageFetchErrorPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("image2map", "image_fetch_error"));

    public static final StreamCodec<ByteBuf, ImageFetchErrorPayload> CODEC = StreamCodec.composite(
            UUIDUtil.STREAM_CODEC, ImageFetchErrorPayload::requestId,
            ByteBufCodecs.stringUtf8(512), ImageFetchErrorPayload::message,
            ImageFetchErrorPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}

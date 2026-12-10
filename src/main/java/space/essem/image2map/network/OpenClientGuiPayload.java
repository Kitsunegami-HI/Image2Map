package space.essem.image2map.network;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record OpenClientGuiPayload(
        String initialUrl,
        int maxSize,
        int maxUploadBytes
) implements CustomPacketPayload {
    public static final Type<OpenClientGuiPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("image2map", "open_client_gui"));

    public static final StreamCodec<ByteBuf, OpenClientGuiPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.stringUtf8(4096), OpenClientGuiPayload::initialUrl,
            ByteBufCodecs.VAR_INT, OpenClientGuiPayload::maxSize,
            ByteBufCodecs.VAR_INT, OpenClientGuiPayload::maxUploadBytes,
            OpenClientGuiPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}

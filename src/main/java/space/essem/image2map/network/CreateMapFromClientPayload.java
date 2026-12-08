package space.essem.image2map.network;

import io.netty.buffer.ByteBuf;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.UUID;

public record CreateMapFromClientPayload(
        UUID requestId,
        String label,
        int width,
        int height,
        boolean dither
) implements CustomPacketPayload {
    public static final Type<CreateMapFromClientPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("image2map", "create_map_from_client"));

    public static final StreamCodec<ByteBuf, CreateMapFromClientPayload> CODEC = StreamCodec.composite(
            UUIDUtil.STREAM_CODEC, CreateMapFromClientPayload::requestId,
            ByteBufCodecs.stringUtf8(512), CreateMapFromClientPayload::label,
            ByteBufCodecs.VAR_INT, CreateMapFromClientPayload::width,
            ByteBufCodecs.VAR_INT, CreateMapFromClientPayload::height,
            ByteBufCodecs.BOOL, CreateMapFromClientPayload::dither,
            CreateMapFromClientPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}

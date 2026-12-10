package space.essem.image2map.network;

import net.minecraft.server.level.ServerPlayer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import space.essem.image2map.Image2Map;
import space.essem.image2map.client.Image2MapClient;

public final class Image2MapNetworking {
    private Image2MapNetworking() {
    }

    public static void registerPayloads(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("1").optional();

        registrar.playToClient(
                FetchImageRequestPayload.TYPE,
                FetchImageRequestPayload.CODEC,
                (payload, context) -> {
                    if (FMLEnvironment.dist == Dist.CLIENT) {
                        Image2MapClient.handleFetchRequest(payload, context);
                    }
                }
        );
        registrar.playToClient(
                OpenClientGuiPayload.TYPE,
                OpenClientGuiPayload.CODEC,
                (payload, context) -> {
                    if (FMLEnvironment.dist == Dist.CLIENT) {
                        Image2MapClient.handleOpenGui(payload, context);
                    }
                }
        );

        registrar.playToServer(
                ImageChunkPayload.TYPE,
                ImageChunkPayload.CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof ServerPlayer player) {
                        ServerImageFetchManager.handleChunk(player, payload);
                    }
                })
        );
        registrar.playToServer(
                ImageFetchErrorPayload.TYPE,
                ImageFetchErrorPayload.CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof ServerPlayer player) {
                        ServerImageFetchManager.handleError(player, payload);
                    }
                })
        );
        registrar.playToServer(
                CreateMapFromClientPayload.TYPE,
                CreateMapFromClientPayload.CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof ServerPlayer player) {
                        Image2Map.handleClientGuiCreate(player, payload);
                    }
                })
        );
    }
}

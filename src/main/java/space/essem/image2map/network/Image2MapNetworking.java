package space.essem.image2map.network;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import space.essem.image2map.Image2Map;

public final class Image2MapNetworking {
    private Image2MapNetworking() {
    }

    public static void registerPayloads() {
        PayloadTypeRegistry.clientboundPlay().register(FetchImageRequestPayload.TYPE, FetchImageRequestPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(OpenClientGuiPayload.TYPE, OpenClientGuiPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(ImageChunkPayload.TYPE, ImageChunkPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(ImageFetchErrorPayload.TYPE, ImageFetchErrorPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(CreateMapFromClientPayload.TYPE, CreateMapFromClientPayload.CODEC);
    }

    public static void registerServerReceivers() {
        ServerPlayNetworking.registerGlobalReceiver(ImageChunkPayload.TYPE, (payload, context) ->
                context.server().execute(() -> ServerImageFetchManager.handleChunk(context.player(), payload))
        );
        ServerPlayNetworking.registerGlobalReceiver(ImageFetchErrorPayload.TYPE, (payload, context) ->
                context.server().execute(() -> ServerImageFetchManager.handleError(context.player(), payload))
        );
        ServerPlayNetworking.registerGlobalReceiver(CreateMapFromClientPayload.TYPE, (payload, context) ->
                context.server().execute(() -> Image2Map.handleClientGuiCreate(context.player(), payload))
        );

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                ServerImageFetchManager.handlePlayerDisconnect(handler.player.getUUID())
        );
        ServerTickEvents.END_SERVER_TICK.register(server -> ServerImageFetchManager.tick());
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> ServerImageFetchManager.clearAll());
    }
}

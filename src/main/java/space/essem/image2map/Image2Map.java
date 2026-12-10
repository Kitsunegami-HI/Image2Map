package space.essem.image2map;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.logging.LogUtils;
import eu.pb4.sgui.api.SguiUtils;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import space.essem.image2map.config.Image2MapConfig;
import space.essem.image2map.gui.PreviewGui;
import space.essem.image2map.network.CreateMapFromClientPayload;
import space.essem.image2map.network.FetchImageRequestPayload;
import space.essem.image2map.network.Image2MapNetworking;
import space.essem.image2map.network.OpenClientGuiPayload;
import space.essem.image2map.network.ServerImageFetchManager;
import space.essem.image2map.renderer.MapRenderer;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;


public class Image2Map implements ModInitializer {
    public static final Logger LOGGER = LogUtils.getLogger();

    public static Image2MapConfig CONFIG = Image2MapConfig.loadOrCreateConfig();

    @Override
    public void onInitialize() {
        Image2MapNetworking.registerPayloads();
        Image2MapNetworking.registerServerReceivers();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(literal("image2map")
                    .requires(FabricPermissionBridge.require(id("use"), PermissionLevel.byId(CONFIG.minPermLevel)))
                    .executes(this::openGuiOrHelp)
                    .then(literal("gui")
                            .requires(FabricPermissionBridge.require(id("create"), true))
                            .executes(this::openGuiOrHelp)
                    )
                    .then(literal("create")
                            .requires(FabricPermissionBridge.require(id("create"), true))
                            .then(argument("width", IntegerArgumentType.integer(1, CONFIG.maxSize))
                                    .then(argument("height", IntegerArgumentType.integer(1, CONFIG.maxSize))
                                            .then(argument("mode", StringArgumentType.word()).suggests(new DitherModeSuggestionProvider())
                                                    .then(argument("path", StringArgumentType.greedyString())
                                                            .executes(this::createMap))
                                            )
                                    )
                            )
                            .then(argument("mode", StringArgumentType.word()).suggests(new DitherModeSuggestionProvider())
                                    .then(argument("path", StringArgumentType.greedyString())
                                            .executes(this::createMap)
                                    )
                            )
                    )
                    .then(literal("create-folder")
                            .requires(FabricPermissionBridge.require(id("createfolder"), PermissionLevel.ADMINS).and(x -> CONFIG.allowLocalFiles))
                            .then(argument("width", IntegerArgumentType.integer(1, CONFIG.maxSize))
                                    .then(argument("height", IntegerArgumentType.integer(1, CONFIG.maxSize))
                                            .then(argument("mode", StringArgumentType.word()).suggests(new DitherModeSuggestionProvider())
                                                    .then(argument("path", StringArgumentType.greedyString())
                                                            .executes(this::createMapFromFolder))
                                            )
                                    )
                            )
                            .then(argument("mode", StringArgumentType.word()).suggests(new DitherModeSuggestionProvider())
                                    .then(argument("path", StringArgumentType.greedyString())
                                            .executes(this::createMapFromFolder)
                                    )
                            )
                    )
                    .then(literal("preview")
                            .requires(FabricPermissionBridge.require(id("preview"), true))
                            .executes(this::openGuiOrHelp)
                            .then(argument("path", StringArgumentType.greedyString())
                                    .executes(this::openPreview)
                            )
                    )
            );
        });

        ServerLifecycleEvents.SERVER_STARTED.register((s) -> CardboardWarning.checkAndAnnounce());
    }

    private static Identifier id(String use) {
        return Identifier.fromNamespaceAndPath("image2map", use);
    }

    private int openGuiOrHelp(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        CommandSourceStack source = context.getSource();
        ServerPlayer player = source.getPlayerOrException();

        if (ServerPlayNetworking.canSend(player, OpenClientGuiPayload.TYPE)) {
            ServerPlayNetworking.send(player, new OpenClientGuiPayload(
                    "",
                    CONFIG.maxSize,
                    ServerImageFetchManager.clampedMaxUploadBytes()
            ));
            return 1;
        }

        source.sendSuccess(() -> Component.literal("Usage: /image2map create [width height] <floyd|atkinson|ordered|none> <url> or /image2map preview <url> (install Image2Map client mod for the visual GUI).")
                .withStyle(ChatFormatting.YELLOW), false);
        return 1;
    }

    private int openPreview(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        CommandSourceStack source = context.getSource();
        ServerPlayer player = source.getPlayerOrException();
        String input = StringArgumentType.getString(context, "path");

        if (CONFIG.preferClientFetch && isHttpUrl(input) && ServerPlayNetworking.canSend(player, OpenClientGuiPayload.TYPE)) {
            ServerPlayNetworking.send(player, new OpenClientGuiPayload(
                    input,
                    CONFIG.maxSize,
                    ServerImageFetchManager.clampedMaxUploadBytes()
            ));
            return 1;
        }

        CompletableFuture<BufferedImage> future = resolveImage(source, input, 0, 0);
        if (future == null) {
            return 0;
        }

        future.handleAsync((image, ex) -> {
            Throwable unwrapped = unwrapException(ex);
            if (unwrapped instanceof TimeoutException) {
                source.sendSuccess(() -> Component.literal("Downloading or reading of the image took too long!"), false);
                return null;
            } else if (unwrapped != null) {
                sendInvalidImageError(source, unwrapped);
                return null;
            }

            if (image == null) {
                source.sendSuccess(() -> Component.literal("That doesn't seem to be a valid image (unknown reason)!"), false);
                return null;
            }

            if (SguiUtils.getCurrentGui(player) instanceof PreviewGui previewGui) {
                previewGui.close();
            }

            var width = image.getWidth();
            var height = image.getHeight();

            if (height > CONFIG.maxSize || width > CONFIG.maxSize) {
                var scaleDown = Math.min(CONFIG.maxSize / (double) height, CONFIG.maxSize / (double) width);
                width = Math.max(1, (int) (width * scaleDown));
                height = Math.max(1, (int) (height * scaleDown));
            }

            new PreviewGui(player, image, input, DitherMode.FLOYD, width, height);

            return null;
        }, source.getServer());

        return 1;
    }

    class DitherModeSuggestionProvider implements SuggestionProvider<CommandSourceStack> {

        @Override
        public CompletableFuture<Suggestions> getSuggestions(CommandContext<CommandSourceStack> context,
                                                             SuggestionsBuilder builder) throws CommandSyntaxException {
            builder.suggest("floyd");
            builder.suggest("atkinson");
            builder.suggest("ordered");
            builder.suggest("none");
            builder.suggest("dither");
            return builder.buildFuture();
        }

    }

    public enum DitherMode {
        NONE("None"),
        FLOYD("Floyd"),
        ATKINSON("Atkinson"),
        ORDERED("Ordered");

        private final String displayName;

        DitherMode(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return this.displayName;
        }

        public DitherMode next() {
            return switch (this) {
                case FLOYD -> ATKINSON;
                case ATKINSON -> ORDERED;
                case ORDERED -> NONE;
                case NONE -> FLOYD;
            };
        }

        public static DitherMode fromString(String string) {
            if (string.equalsIgnoreCase("NONE"))
                return DitherMode.NONE;
            else if (string.equalsIgnoreCase("DITHER") || string.equalsIgnoreCase("FLOYD"))
                return DitherMode.FLOYD;
            else if (string.equalsIgnoreCase("ATKINSON"))
                return DitherMode.ATKINSON;
            else if (string.equalsIgnoreCase("ORDERED") || string.equalsIgnoreCase("BAYER"))
                return DitherMode.ORDERED;
            throw new IllegalArgumentException("invalid dither mode");
        }
    }

    private @Nullable CompletableFuture<BufferedImage> resolveImage(
            CommandSourceStack source,
            String input,
            int targetWidth,
            int targetHeight
    ) {
        if (isHttpUrl(input)) {
            ServerPlayer player = source.getPlayer();
            boolean clientSupported = player != null && ServerPlayNetworking.canSend(player, FetchImageRequestPayload.TYPE);

            if (CONFIG.preferClientFetch && clientSupported) {
                source.sendSuccess(() -> Component.literal("Getting image from client..."), false);
                return ServerImageFetchManager.requestFromClient(player, input, targetWidth, targetHeight);
            } else if (CONFIG.allowServerFetchFallback) {
                source.sendSuccess(() -> Component.literal("Getting image..."), false);
                return getImageFromServer(input).orTimeout(30, TimeUnit.SECONDS);
            } else {
                String reason = clientSupported
                        ? "Server-side image fetching is disabled and preferClientFetch is off."
                        : "Server-side image fetching is disabled. Please install Image2Map on your client.";
                source.sendFailure(Component.literal(reason));
                return null;
            }
        } else if (CONFIG.allowLocalFiles) {
            source.sendSuccess(() -> Component.literal("Getting image..."), false);
            return getLocalImage(input).orTimeout(30, TimeUnit.SECONDS);
        } else {
            return CompletableFuture.completedFuture(null);
        }
    }

    private CompletableFuture<BufferedImage> getImageFromServer(String input) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                try (var client = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(15))
                        .build()) {
                    var req = HttpRequest.newBuilder()
                            .GET()
                            .uri(URI.create(input))
                            .timeout(Duration.ofSeconds(30))
                            .setHeader("User-Agent", "Image2Map mod")
                            .build();

                    var response = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
                    try (var body = response.body()) {
                        if (response.statusCode() < 200 || response.statusCode() >= 300) {
                            throw new IOException("HTTP " + response.statusCode());
                        }
                        return ImageIO.read(body);
                    }
                }
            } catch (Throwable e) {
                LOGGER.warn("Failed to load the image from server!", e);
                throw new RuntimeException(e);
            }
        });
    }

    private CompletableFuture<BufferedImage> getLocalImage(String input) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                var path = FabricLoader.getInstance().getGameDir().resolve(input);
                if (Files.exists(path)) {
                    try (var in = Files.newInputStream(path)) {
                        return ImageIO.read(in);
                    }
                }
                return null;
            } catch (Throwable e) {
                LOGGER.warn("Failed to load the local image!", e);
                throw new RuntimeException(e);
            }
        });
    }

    private List<BufferedImage> getImageFromFolder(String input) {
        if (CONFIG.allowLocalFiles) {
            try {
                var arr = new ArrayList<BufferedImage>();
                var path = FabricLoader.getInstance().getGameDir().resolve(input);
                if (Files.exists(path) && Files.isDirectory(path)) {
                    Files.walkFileTree(path, new FileVisitor<Path>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                            try {
                                var x = ImageIO.read(Files.newInputStream(file));
                                if (x != null) {
                                    arr.add(x);
                                }
                            }catch (Throwable e) {
                                e.printStackTrace();
                            }

                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                            return FileVisitResult.CONTINUE;
                        }
                    });
                }
                return arr;
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        }

        return List.of();
    }

    private int createMap(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        CommandSourceStack source = context.getSource();

        ServerPlayer player = source.getPlayerOrException();
        DitherMode mode;
        String modeStr = StringArgumentType.getString(context, "mode");
        try {
            mode = DitherMode.fromString(modeStr);
        } catch (IllegalArgumentException e) {
            throw new SimpleCommandExceptionType(() -> "Invalid dither mode '" + modeStr + "'").create();
        }

        Integer requestedWidth = null;
        Integer requestedHeight = null;
        try {
            requestedWidth = IntegerArgumentType.getInteger(context, "width");
            requestedHeight = IntegerArgumentType.getInteger(context, "height");
        } catch (IllegalArgumentException ignored) {
        }

        if (requestedWidth != null && requestedHeight != null
                && (requestedHeight > CONFIG.maxSize || requestedWidth > CONFIG.maxSize)) {
            int finalHeight = requestedHeight;
            int finalWidth = requestedWidth;
            source.sendSuccess(() -> Component.literal("Map size exceeds maximum allowed (" + CONFIG.maxSize + "x" + CONFIG.maxSize + "), was " + finalWidth + "x" + finalHeight), false);
            return 0;
        }

        String input = StringArgumentType.getString(context, "path");

        int targetWidth = requestedWidth != null ? requestedWidth : 0;
        int targetHeight = requestedHeight != null ? requestedHeight : 0;
        CompletableFuture<BufferedImage> future = resolveImage(source, input, targetWidth, targetHeight);
        if (future == null) {
            return 0;
        }

        final Integer explicitWidth = requestedWidth;
        final Integer explicitHeight = requestedHeight;

        future.handleAsync((image, ex) -> {
            Throwable unwrapped = unwrapException(ex);
            if (unwrapped instanceof TimeoutException) {
                source.sendSuccess(() -> Component.literal("Downloading or reading of the image took too long!"), false);
                return null;
            } else if (unwrapped != null) {
                sendInvalidImageError(source, unwrapped);
                return null;
            }

            if (image == null) {
                source.sendSuccess(() -> Component.literal("That doesn't seem to be a valid image (unknown reason)!"), false);
                return null;
            }

            int width;
            int height;

            if (explicitWidth != null && explicitHeight != null) {
                width = explicitWidth;
                height = explicitHeight;
            } else {
                width = image.getWidth();
                height = image.getHeight();

                if (height > CONFIG.maxSize || width > CONFIG.maxSize) {
                    var scaleDown = Math.min(CONFIG.maxSize / (double) height, CONFIG.maxSize / (double) width);
                    width = Math.max(1, (int) (width * scaleDown));
                    height = Math.max(1, (int) (height * scaleDown));
                }
            }

            int finalHeight = height;
            int finalWidth = width;

            renderAndGiveMap(source, player, image, mode, finalWidth, finalHeight, input);
            return null;
        }, source.getServer());

        return 1;
    }

    public static void handleClientGuiCreate(ServerPlayer player, CreateMapFromClientPayload payload) {
        CommandSourceStack source = player.createCommandSourceStack();
        boolean hasUsePerm = FabricPermissionBridge.require(id("use"), PermissionLevel.byId(CONFIG.minPermLevel)).test(source);
        boolean hasCreatePerm = FabricPermissionBridge.require(id("create"), true).test(source);
        if (!hasUsePerm || !hasCreatePerm) {
            source.sendFailure(Component.literal("You do not have permission to create maps."));
            return;
        }

        int width = payload.width();
        int height = payload.height();
        if (width < 1 || height < 1 || width > CONFIG.maxSize || height > CONFIG.maxSize) {
            source.sendFailure(Component.literal("Map size must be between 1 and " + CONFIG.maxSize + " pixels."));
            return;
        }

        String label = payload.label() == null || payload.label().isBlank() ? "client-upload" : payload.label().trim();
        DitherMode mode = payload.ditherMode();

        source.sendSuccess(() -> Component.literal("Receiving image from client..."), false);
        ServerImageFetchManager.registerClientInitiatedUpload(player, payload.requestId())
                .handleAsync((image, ex) -> {
                    Throwable unwrapped = unwrapException(ex);
                    if (unwrapped instanceof TimeoutException) {
                        source.sendSuccess(() -> Component.literal("Uploading of the image took too long!"), false);
                        return null;
                    } else if (unwrapped != null) {
                        sendInvalidImageError(source, unwrapped);
                        return null;
                    }

                    if (image == null) {
                        source.sendSuccess(() -> Component.literal("That doesn't seem to be a valid image (unknown reason)!"), false);
                        return null;
                    }

                    renderAndGiveMap(source, player, image, mode, width, height, label);
                    return null;
                }, source.getServer());
    }

    private static void renderAndGiveMap(
            CommandSourceStack source,
            ServerPlayer player,
            BufferedImage image,
            DitherMode mode,
            int width,
            int height,
            String label
    ) {
        source.sendSuccess(() -> Component.literal("Converting into maps..."), false);

        CompletableFuture.supplyAsync(() -> MapRenderer.render(image, mode, width, height)).thenAcceptAsync(mapImage -> {
            var items = MapRenderer.toVanillaItems(mapImage, source.getLevel(), label);
            giveToPlayer(player, items, label, width, height);
            source.sendSuccess(() -> Component.literal("Done!"), false);
        }, source.getServer());
    }

    private int createMapFromFolder(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        CommandSourceStack source = context.getSource();

        Player player = source.getPlayer();
        DitherMode mode;
        String modeStr = StringArgumentType.getString(context, "mode");
        try {
            mode = DitherMode.fromString(modeStr);
        } catch (IllegalArgumentException e) {
            throw new SimpleCommandExceptionType(() -> "Invalid dither mode '" + modeStr + "'").create();
        }

        String input = StringArgumentType.getString(context, "path");

        source.sendSuccess(() -> Component.literal("Getting image..."), false);

        var list = new ArrayList<ItemStackTemplate>();

        for (var image : getImageFromFolder(input)) {
            int width;
            int height;

            try {
                width = IntegerArgumentType.getInteger(context, "width");
                height = IntegerArgumentType.getInteger(context, "height");
            } catch (Throwable e) {
                width = image.getWidth();
                height = image.getHeight();
            }

            int finalHeight = height;
            int finalWidth = width;

            if (finalHeight > CONFIG.maxSize || finalWidth > CONFIG.maxSize) {
                throw new SimpleCommandExceptionType(() -> "Map size exceeds maximum allowed (1024x1024), was " + finalWidth + "x" + finalHeight).create();
            }
            source.sendSuccess(() -> Component.literal("Converting into maps..."), false);

            var mapImage = MapRenderer.render(image, mode, finalWidth, finalHeight);
            var items = MapRenderer.toVanillaItems(mapImage, source.getLevel(), input);
            list.add(toSingleStack(items, input, width, height));
        }
        var bundle = new ItemStack(Items.BUNDLE);
        bundle.set(DataComponents.BUNDLE_CONTENTS, new BundleContents(list));
        player.addItem(bundle);

        return 1;
    }

    public static void giveToPlayer(Player player, List<ItemStackTemplate> items, String input, int width, int height) {
        player.addItem(toSingleStack(items, input, width, height).create());
    }

    public static ItemStackTemplate toSingleStack(List<ItemStackTemplate> items, String input, int width, int height) {
        if (items.size() == 1) {
            return items.get(0);
        } else {
            var bundle = DataComponentPatch.builder();
            bundle.set(DataComponents.BUNDLE_CONTENTS, new BundleContents(items));
            bundle.set(DataComponents.CUSTOM_DATA, CustomData.of(ImageData.CODEC.codec().encodeStart(NbtOps.INSTANCE,
                    ImageData.ofBundle(Mth.ceil(width / 128d), Mth.ceil(height / 128d))).result().orElseThrow().asCompound().orElseThrow()));

            bundle.set(DataComponents.LORE, new ItemLore(List.of(Component.literal(input))));
            bundle.set(DataComponents.ITEM_NAME, Component.literal("Maps").withStyle(ChatFormatting.GOLD));

            return new ItemStackTemplate(Items.BUNDLE, bundle.build());
        }
    }

    public static boolean clickItemFrame(Player player, InteractionHand hand, ItemFrame itemFrameEntity) {
        var stack = player.getItemInHand(hand);
        var bundleData = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().read(ImageData.CODEC);

        if (stack.is(Items.BUNDLE) && bundleData.isPresent() && bundleData.orElseThrow().quickPlace()) {
            var world = itemFrameEntity.level();
            var start = itemFrameEntity.blockPosition();
            var width = bundleData.orElseThrow().width();
            var height = bundleData.orElseThrow().height();

            var frames = new ItemFrame[width * height];

            var facing = itemFrameEntity.getDirection();
            Direction right;
            Direction down;

            int rot;

            if (facing.getAxis() != Direction.Axis.Y) {
                right = facing.getCounterClockWise();
                down = Direction.DOWN;
                rot = 0;
            } else {
                right = player.getDirection().getClockWise();
                if (facing.getAxisDirection() == Direction.AxisDirection.POSITIVE) {
                    down = right.getClockWise();
                    rot = player.getDirection().getOpposite().get2DDataValue();
                } else {
                    down = right.getCounterClockWise();
                    rot = (right.getAxis() == Direction.Axis.Z ? player.getDirection() : player.getDirection().getOpposite()).get2DDataValue();
                }
            }

            var mut = start.mutable();

            for (var x = 0; x < width; x++) {
                for (var y = 0; y < height; y++) {
                    mut.set(start);
                    mut.move(right, x);
                    mut.move(down, y);
                    var entities = world.getEntitiesOfClass(ItemFrame.class, AABB.unitCubeFromLowerCorner(Vec3.atLowerCornerOf(mut)), (entity1) -> entity1.getDirection() == facing && entity1.blockPosition().equals(mut));
                    if (!entities.isEmpty()) {
                        frames[x + y * width] = entities.get(0);
                    }
                }
            }

            for (var map : stack.getOrDefault(DataComponents.BUNDLE_CONTENTS, BundleContents.EMPTY).items()) {
                var mapData = map.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().read(ImageData.CODEC);

                if (mapData.isPresent() && mapData.orElseThrow().isReal()) {
                    var s = map.create();
                    var newData = mapData.orElseThrow().withDirection(right, down, facing);
                    s.set(DataComponents.CUSTOM_DATA, CustomData.of(ImageData.CODEC.codec().encodeStart(NbtOps.INSTANCE, newData).result().orElseThrow().asCompound().orElseThrow()));

                    var frame = frames[mapData.orElseThrow().x() + mapData.orElseThrow().y() * width];

                    if (frame != null && frame.getItem().isEmpty()) {
                        frame.setItem(s);
                        frame.setRotation(rot);
                        frame.setInvisible(true);
                    }
                }
            }

            stack.shrink(1);

            return true;
        }

        return false;
    }

    public static boolean destroyItemFrame(Entity player, ItemFrame itemFrameEntity) {
        var stack = itemFrameEntity.getItem();
        var tag = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().read(ImageData.CODEC);


        if (stack.getItem() == Items.FILLED_MAP && tag.isPresent() && tag.orElseThrow().right().isPresent()
                && tag.orElseThrow().down().isPresent() && tag.orElseThrow().facing().isPresent()) {
            var xo = tag.orElseThrow().x();
            var yo = tag.orElseThrow().y();
            var width = tag.orElseThrow().width();
            var height = tag.orElseThrow().height();

            Direction right = tag.orElseThrow().right().get();
            Direction down = tag.orElseThrow().down().get();
            Direction facing = tag.orElseThrow().facing().get();

            var world = itemFrameEntity.level();
            var start = itemFrameEntity.blockPosition();

            var mut = start.mutable();

            mut.move(right, -xo);
            mut.move(down, -yo);

            start = mut.immutable();

            for (var x = 0; x < width; x++) {
                for (var y = 0; y < height; y++) {
                    mut.set(start);
                    mut.move(right, x);
                    mut.move(down, y);
                    var entities = world.getEntitiesOfClass(ItemFrame.class, AABB.unitCubeFromLowerCorner(Vec3.atLowerCornerOf(mut)),
                            (entity1) -> entity1.getDirection() == facing && entity1.blockPosition().equals(mut));
                    if (!entities.isEmpty()) {
                        var frame = entities.get(0);

                        // Only apply to frames that contain an image2map map
                        var frameStack = frame.getItem();
                        tag = frameStack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().read(ImageData.CODEC);

                        if (frameStack.getItem() == Items.FILLED_MAP && tag.isPresent() && tag.orElseThrow().right().isPresent()
                                && tag.orElseThrow().down().isPresent() && tag.orElseThrow().facing().isPresent()) {
                            frame.setItem(ItemStack.EMPTY, true);
                            frame.setInvisible(false);
                        }
                    }
                }
            }

            return true;
        }

        return false;
    }

    private static @Nullable Throwable unwrapException(@Nullable Throwable ex) {
        if (ex == null) {
            return null;
        }
        Throwable current = ex;
        while ((current instanceof CompletionException || current instanceof RuntimeException) && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static void sendInvalidImageError(CommandSourceStack source, Throwable ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            message = ex.getClass().getSimpleName();
        }
        String finalMessage = message;
        source.sendSuccess(() -> Component.literal("The image isn't valid (hover for more info)!")
                .setStyle(Style.EMPTY.withColor(ChatFormatting.RED).withHoverEvent(new HoverEvent.ShowText(Component.literal(finalMessage)))), false);
    }

    public static boolean isHttpUrl(String input) {
        if (input == null || input.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(input.trim());
            String scheme = uri.getScheme();
            if (scheme == null) {
                return false;
            }
            String lower = scheme.toLowerCase(Locale.ROOT);
            return (lower.equals("http") || lower.equals("https"))
                    && uri.getHost() != null
                    && !uri.getHost().isBlank();
        } catch (Exception e) {
            return false;
        }
    }
}

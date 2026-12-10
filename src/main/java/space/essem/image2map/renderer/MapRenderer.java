package space.essem.image2map.renderer;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import space.essem.image2map.Image2Map.DitherMode;
import space.essem.image2map.ImageData;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

public class MapRenderer {
    public static BufferedImage resize(BufferedImage image, int width, int height) {
        if (image.getWidth() == width && image.getHeight() == height && image.getType() == BufferedImage.TYPE_INT_ARGB) {
            return image;
        }
        BufferedImage current = image;
        int curW = current.getWidth();
        int curH = current.getHeight();

        while (curW != width || curH != height) {
            int nextW = curW > width * 2 ? Math.max(width, curW / 2) : width;
            int nextH = curH > height * 2 ? Math.max(height, curH / 2) : height;
            boolean isFinalStep = nextW == width && nextH == height;

            BufferedImage step = new BufferedImage(nextW, nextH, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = step.createGraphics();
            try {
                g.setRenderingHint(
                        RenderingHints.KEY_INTERPOLATION,
                        isFinalStep ? RenderingHints.VALUE_INTERPOLATION_BICUBIC : RenderingHints.VALUE_INTERPOLATION_BILINEAR
                );
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.drawImage(current, 0, 0, nextW, nextH, null);
            } finally {
                g.dispose();
            }
            current = step;
            curW = nextW;
            curH = nextH;
        }
        return current;
    }

    public static MapCanvas render(BufferedImage image, DitherMode mode, int width, int height) {
        return render(image, mode, width, height, ColorAdjustments.IDENTITY);
    }

    public static MapCanvas render(BufferedImage image, DitherMode mode, int width, int height, ColorAdjustments adjustments) {
        BufferedImage resized = resize(image, width, height);
        BufferedImage adjusted = adjustments != null ? adjustments.apply(resized) : resized;
        return MapColorMatcher.quantize(adjusted, mode);
    }

    public static List<ItemStack> toVanillaItems(MapCanvas image, ServerLevel world, String url) {
        var xSections = Mth.ceil(image.width() / 128d);
        var ySections = Mth.ceil(image.height() / 128d);

        var xDelta = (xSections * 128 - image.width()) / 2;
        var yDelta = (ySections * 128 - image.height()) / 2;

        var items = new ArrayList<ItemStack>();

        for (int ys = 0; ys < ySections; ys++) {
            for (int xs = 0; xs < xSections; xs++) {
                var id = world.getFreeMapId();
                var state = MapItemSavedData.createFresh(
                        0,
                        0,
                        (byte) 0,
                        false,
                        false,
                        ResourceKey.create(Registries.DIMENSION, ResourceLocation.fromNamespaceAndPath("image2map", "generated"))
                );

                for (int xl = 0; xl < 128; xl++) {
                    for (int yl = 0; yl < 128; yl++) {
                        var x = xl + xs * 128 - xDelta;
                        var y = yl + ys * 128 - yDelta;

                        if (x >= 0 && y >= 0 && x < image.width() && y < image.height()) {
                            state.colors[xl + yl * 128] = image.getRaw(x, y);
                        }
                    }
                }

                world.setMapData(id, state);

                var stack = new ItemStack(Items.FILLED_MAP);
                stack.set(DataComponents.MAP_ID, id);
                var data = ImageData.ofSimple(xs, ys, xSections, ySections);
                stack.set(DataComponents.CUSTOM_DATA, data.toCustomData());
                stack.set(DataComponents.LORE, new ItemLore(List.of(
                        Component.literal(xs + " / " + ys).withStyle(ChatFormatting.GRAY),
                        Component.literal(url)
                )));
                items.add(stack);
            }
        }

        return items;
    }
}

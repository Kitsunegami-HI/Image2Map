package space.essem.image2map.renderer;

import net.minecraft.world.level.material.MapColor;
import space.essem.image2map.Image2Map.DitherMode;

import java.awt.image.BufferedImage;
import java.util.ArrayList;

public final class MapColorMatcher {
    private static final float CHROMA_WEIGHT_DIRECT = 1.35f;
    private static final float CHROMA_WEIGHT_DIFFUSION = 1.20f;
    private static final float FLOYD_ERROR_DAMPING = 0.90f;
    private static final float ORDERED_SPREAD = 0.045f;
    private static final byte CLEAR_RAW = 0;

    private static final float[] SRGB_TO_LINEAR = new float[256];
    private static final float[][] BAYER_4X4 = {
            {-0.46875f, 0.03125f, -0.34375f, 0.15625f},
            {0.28125f, -0.21875f, 0.40625f, -0.09375f},
            {-0.28125f, 0.21875f, -0.40625f, 0.09375f},
            {0.46875f, -0.03125f, 0.34375f, -0.15625f}
    };

    static {
        for (int i = 0; i < 256; i++) {
            double c = i / 255.0;
            SRGB_TO_LINEAR[i] = (float) (c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4));
        }
    }

    private MapColorMatcher() {
    }

    private static final class PaletteHolder {
        static final byte[] PAL_RAW;
        static final float[] PAL_LIN_R;
        static final float[] PAL_LIN_G;
        static final float[] PAL_LIN_B;
        static final float[] PAL_L;
        static final float[] PAL_A;
        static final float[] PAL_B;

        static {
            record ShadeEntry(byte packedId, int rgb) {}
            var entries = new ArrayList<ShadeEntry>();
            for (int id = 1; id < 64; id++) {
                MapColor color = MapColor.byId(id);
                if (color == null || color == MapColor.NONE) {
                    continue;
                }
                for (MapColor.Brightness brightness : MapColor.Brightness.values()) {
                    byte packed = color.getPackedId(brightness);
                    int rgb = shadeRgb(color.col, brightness.modifier);
                    entries.add(new ShadeEntry(packed, rgb));
                }
            }

            int count = entries.size();
            PAL_RAW = new byte[count];
            PAL_LIN_R = new float[count];
            PAL_LIN_G = new float[count];
            PAL_LIN_B = new float[count];
            PAL_L = new float[count];
            PAL_A = new float[count];
            PAL_B = new float[count];

            for (int i = 0; i < count; i++) {
                ShadeEntry entry = entries.get(i);
                int rgb = entry.rgb();
                float lr = SRGB_TO_LINEAR[(rgb >>> 16) & 0xFF];
                float lg = SRGB_TO_LINEAR[(rgb >>> 8) & 0xFF];
                float lb = SRGB_TO_LINEAR[rgb & 0xFF];

                PAL_RAW[i] = entry.packedId();
                PAL_LIN_R[i] = lr;
                PAL_LIN_G[i] = lg;
                PAL_LIN_B[i] = lb;

                float l = 0.4122214708f * lr + 0.5363325363f * lg + 0.0514459929f * lb;
                float m = 0.2119034982f * lr + 0.6806995451f * lg + 0.1073969566f * lb;
                float s = 0.0883024619f * lr + 0.2817188376f * lg + 0.6299787005f * lb;

                float l_ = fastCbrt(l);
                float m_ = fastCbrt(m);
                float s_ = fastCbrt(s);

                PAL_L[i] = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_;
                PAL_A[i] = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_;
                PAL_B[i] = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_;
            }
        }
    }

    private static int shadeRgb(int baseRgb, int modifier) {
        int r = (((baseRgb >>> 16) & 0xFF) * modifier) / 255;
        int g = (((baseRgb >>> 8) & 0xFF) * modifier) / 255;
        int b = ((baseRgb & 0xFF) * modifier) / 255;
        return (r << 16) | (g << 8) | b;
    }

    public static int packedIdToArgb(byte raw) {
        int unsigned = Byte.toUnsignedInt(raw);
        if (unsigned < 4) {
            return 0;
        }
        MapColor color = MapColor.byId(unsigned >> 2);
        if (color == null || color == MapColor.NONE) {
            return 0;
        }
        MapColor.Brightness brightness = MapColor.Brightness.byId(unsigned & 3);
        return 0xFF000000 | shadeRgb(color.col, brightness.modifier);
    }

    public static MapCanvas quantize(BufferedImage image, DitherMode mode) {
        int width = image.getWidth();
        int height = image.getHeight();
        int total = width * height;
        int[] argbPixels = image.getRGB(0, 0, width, height, null, 0, width);
        MapCanvas canvas = new MapCanvas(width, height);

        if (mode == DitherMode.NONE) {
            quantizeDirect(argbPixels, width, height, canvas);
        } else if (mode == DitherMode.ORDERED) {
            quantizeOrdered(argbPixels, width, height, canvas);
        } else {
            boolean[] transparent = new boolean[total];
            float[] bufR = new float[total];
            float[] bufG = new float[total];
            float[] bufB = new float[total];
            for (int i = 0; i < total; i++) {
                int argb = argbPixels[i];
                if (((argb >>> 24) & 0xFF) < 128) {
                    transparent[i] = true;
                } else {
                    bufR[i] = SRGB_TO_LINEAR[(argb >>> 16) & 0xFF];
                    bufG[i] = SRGB_TO_LINEAR[(argb >>> 8) & 0xFF];
                    bufB[i] = SRGB_TO_LINEAR[argb & 0xFF];
                }
            }
            if (mode == DitherMode.ATKINSON) {
                quantizeAtkinson(bufR, bufG, bufB, transparent, width, height, canvas);
            } else {
                quantizeFloydSteinberg(bufR, bufG, bufB, transparent, width, height, canvas);
            }
        }

        return canvas;
    }

    private static void quantizeDirect(int[] argbPixels, int width, int height, MapCanvas canvas) {
        byte[] palRaw = PaletteHolder.PAL_RAW;

        for (int y = 0; y < height; y++) {
            int rowOffset = y * width;
            for (int x = 0; x < width; x++) {
                int argb = argbPixels[rowOffset + x];
                if (((argb >>> 24) & 0xFF) < 128) {
                    canvas.setRaw(x, y, CLEAR_RAW);
                    continue;
                }
                float lr = SRGB_TO_LINEAR[(argb >>> 16) & 0xFF];
                float lg = SRGB_TO_LINEAR[(argb >>> 8) & 0xFF];
                float lb = SRGB_TO_LINEAR[argb & 0xFF];
                int best = findNearestLinear(lr, lg, lb, CHROMA_WEIGHT_DIRECT);
                canvas.setRaw(x, y, palRaw[best]);
            }
        }
    }

    private static void quantizeOrdered(int[] argbPixels, int width, int height, MapCanvas canvas) {
        byte[] palRaw = PaletteHolder.PAL_RAW;

        for (int y = 0; y < height; y++) {
            int rowOffset = y * width;
            float[] bayerRow = BAYER_4X4[y & 3];
            for (int x = 0; x < width; x++) {
                int argb = argbPixels[rowOffset + x];
                if (((argb >>> 24) & 0xFF) < 128) {
                    canvas.setRaw(x, y, CLEAR_RAW);
                    continue;
                }
                float lr = SRGB_TO_LINEAR[(argb >>> 16) & 0xFF];
                float lg = SRGB_TO_LINEAR[(argb >>> 8) & 0xFF];
                float lb = SRGB_TO_LINEAR[argb & 0xFF];

                float l = 0.4122214708f * lr + 0.5363325363f * lg + 0.0514459929f * lb;
                float m = 0.2119034982f * lr + 0.6806995451f * lg + 0.1073969566f * lb;
                float s = 0.0883024619f * lr + 0.2817188376f * lg + 0.6299787005f * lb;

                float offset = bayerRow[x & 3] * ORDERED_SPREAD;
                float l_ = clamp01(fastCbrt(l) + offset);
                float m_ = clamp01(fastCbrt(m) + offset);
                float s_ = clamp01(fastCbrt(s) + offset);

                float okL = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_;
                float okA = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_;
                float okB = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_;

                int best = findNearestOklab(okL, okA, okB, CHROMA_WEIGHT_DIRECT);
                canvas.setRaw(x, y, palRaw[best]);
            }
        }
    }

    private static void quantizeFloydSteinberg(
            float[] bufR, float[] bufG, float[] bufB,
            boolean[] transparent, int width, int height, MapCanvas canvas
    ) {
        byte[] palRaw = PaletteHolder.PAL_RAW;
        float[] palLinR = PaletteHolder.PAL_LIN_R;
        float[] palLinG = PaletteHolder.PAL_LIN_G;
        float[] palLinB = PaletteHolder.PAL_LIN_B;

        for (int y = 0; y < height; y++) {
            boolean leftToRight = (y & 1) == 0;
            int dir = leftToRight ? 1 : -1;
            int startX = leftToRight ? 0 : width - 1;
            int rowOffset = y * width;
            boolean hasNextRow = y + 1 < height;

            for (int step = 0; step < width; step++) {
                int x = startX + step * dir;
                int idx = rowOffset + x;
                if (transparent[idx]) {
                    canvas.setRaw(x, y, CLEAR_RAW);
                    continue;
                }

                float lr = clamp01(bufR[idx]);
                float lg = clamp01(bufG[idx]);
                float lb = clamp01(bufB[idx]);

                int best = findNearestLinear(lr, lg, lb, CHROMA_WEIGHT_DIFFUSION);
                canvas.setRaw(x, y, palRaw[best]);

                float errR = (lr - palLinR[best]) * FLOYD_ERROR_DAMPING;
                float errG = (lg - palLinG[best]) * FLOYD_ERROR_DAMPING;
                float errB = (lb - palLinB[best]) * FLOYD_ERROR_DAMPING;

                int xFwd = x + dir;
                if (xFwd >= 0 && xFwd < width) {
                    diffuse(bufR, bufG, bufB, transparent, rowOffset + xFwd, errR, errG, errB, 7f / 16f);
                }
                if (hasNextRow) {
                    int nextRowOffset = rowOffset + width;
                    int xBack = x - dir;
                    if (xBack >= 0 && xBack < width) {
                        diffuse(bufR, bufG, bufB, transparent, nextRowOffset + xBack, errR, errG, errB, 3f / 16f);
                    }
                    diffuse(bufR, bufG, bufB, transparent, nextRowOffset + x, errR, errG, errB, 5f / 16f);
                    if (xFwd >= 0 && xFwd < width) {
                        diffuse(bufR, bufG, bufB, transparent, nextRowOffset + xFwd, errR, errG, errB, 1f / 16f);
                    }
                }
            }
        }
    }

    private static void quantizeAtkinson(
            float[] bufR, float[] bufG, float[] bufB,
            boolean[] transparent, int width, int height, MapCanvas canvas
    ) {
        byte[] palRaw = PaletteHolder.PAL_RAW;
        float[] palLinR = PaletteHolder.PAL_LIN_R;
        float[] palLinG = PaletteHolder.PAL_LIN_G;
        float[] palLinB = PaletteHolder.PAL_LIN_B;

        for (int y = 0; y < height; y++) {
            boolean leftToRight = (y & 1) == 0;
            int dir = leftToRight ? 1 : -1;
            int startX = leftToRight ? 0 : width - 1;
            int rowOffset = y * width;
            boolean hasNextRow = y + 1 < height;
            boolean hasTwoRows = y + 2 < height;

            for (int step = 0; step < width; step++) {
                int x = startX + step * dir;
                int idx = rowOffset + x;
                if (transparent[idx]) {
                    canvas.setRaw(x, y, CLEAR_RAW);
                    continue;
                }

                float lr = clamp01(bufR[idx]);
                float lg = clamp01(bufG[idx]);
                float lb = clamp01(bufB[idx]);

                int best = findNearestLinear(lr, lg, lb, CHROMA_WEIGHT_DIFFUSION);
                canvas.setRaw(x, y, palRaw[best]);

                float errR = lr - palLinR[best];
                float errG = lg - palLinG[best];
                float errB = lb - palLinB[best];
                final float w = 0.125f;

                int xFwd1 = x + dir;
                int xFwd2 = x + 2 * dir;
                if (xFwd1 >= 0 && xFwd1 < width) {
                    diffuse(bufR, bufG, bufB, transparent, rowOffset + xFwd1, errR, errG, errB, w);
                }
                if (xFwd2 >= 0 && xFwd2 < width) {
                    diffuse(bufR, bufG, bufB, transparent, rowOffset + xFwd2, errR, errG, errB, w);
                }
                if (hasNextRow) {
                    int nextRowOffset = rowOffset + width;
                    int xBack = x - dir;
                    if (xBack >= 0 && xBack < width) {
                        diffuse(bufR, bufG, bufB, transparent, nextRowOffset + xBack, errR, errG, errB, w);
                    }
                    diffuse(bufR, bufG, bufB, transparent, nextRowOffset + x, errR, errG, errB, w);
                    if (xFwd1 >= 0 && xFwd1 < width) {
                        diffuse(bufR, bufG, bufB, transparent, nextRowOffset + xFwd1, errR, errG, errB, w);
                    }
                }
                if (hasTwoRows) {
                    diffuse(bufR, bufG, bufB, transparent, rowOffset + width * 2 + x, errR, errG, errB, w);
                }
            }
        }
    }

    private static void diffuse(
            float[] bufR, float[] bufG, float[] bufB,
            boolean[] transparent, int nIdx,
            float errR, float errG, float errB, float weight
    ) {
        if (!transparent[nIdx]) {
            bufR[nIdx] += errR * weight;
            bufG[nIdx] += errG * weight;
            bufB[nIdx] += errB * weight;
        }
    }

    private static int findNearestLinear(float lr, float lg, float lb, float chromaWeight) {
        float l = 0.4122214708f * lr + 0.5363325363f * lg + 0.0514459929f * lb;
        float m = 0.2119034982f * lr + 0.6806995451f * lg + 0.1073969566f * lb;
        float s = 0.0883024619f * lr + 0.2817188376f * lg + 0.6299787005f * lb;

        float l_ = fastCbrt(l);
        float m_ = fastCbrt(m);
        float s_ = fastCbrt(s);

        float okL = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_;
        float okA = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_;
        float okB = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_;

        return findNearestOklab(okL, okA, okB, chromaWeight);
    }

    private static int findNearestOklab(float okL, float okA, float okB, float chromaWeight) {
        float[] palL = PaletteHolder.PAL_L;
        float[] palA = PaletteHolder.PAL_A;
        float[] palB = PaletteHolder.PAL_B;

        float bestDist = Float.MAX_VALUE;
        int bestIdx = 0;
        for (int i = 0; i < palL.length; i++) {
            float dL = okL - palL[i];
            float da = okA - palA[i];
            float db = okB - palB[i];
            float dist = dL * dL + chromaWeight * (da * da + db * db);
            if (dist < bestDist) {
                bestDist = dist;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static float fastCbrt(float x) {
        if (x <= 1e-12f) {
            return 0f;
        }
        int bits = Float.floatToRawIntBits(x);
        float y = Float.intBitsToFloat(0x2a5137a0 + bits / 3);
        y = (2f * y + x / (y * y)) * 0.33333334f;
        y = (2f * y + x / (y * y)) * 0.33333334f;
        return y;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}

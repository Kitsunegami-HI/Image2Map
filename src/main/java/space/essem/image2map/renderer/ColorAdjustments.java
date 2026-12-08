package space.essem.image2map.renderer;

import java.awt.image.BufferedImage;
import java.util.Locale;

public record ColorAdjustments(
        float brightness,
        float contrast,
        float saturation,
        float hue,
        float temperature
) {
    public static final ColorAdjustments IDENTITY = new ColorAdjustments(0f, 0f, 0f, 0f, 0f);

    public ColorAdjustments {
        brightness = clamp(brightness, -1f, 1f);
        contrast = clamp(contrast, -1f, 1f);
        saturation = clamp(saturation, -1f, 1f);
        hue = clamp(hue, -180f, 180f);
        temperature = clamp(temperature, -1f, 1f);
    }

    public boolean isIdentity() {
        return Math.abs(brightness) < 1e-4f
                && Math.abs(contrast) < 1e-4f
                && Math.abs(saturation) < 1e-4f
                && Math.abs(hue) < 1e-3f
                && Math.abs(temperature) < 1e-4f;
    }

    public ColorAdjustments withBrightness(float value) {
        return new ColorAdjustments(value, contrast, saturation, hue, temperature);
    }

    public ColorAdjustments withContrast(float value) {
        return new ColorAdjustments(brightness, value, saturation, hue, temperature);
    }

    public ColorAdjustments withSaturation(float value) {
        return new ColorAdjustments(brightness, contrast, value, hue, temperature);
    }

    public ColorAdjustments withHue(float value) {
        return new ColorAdjustments(brightness, contrast, saturation, value, temperature);
    }

    public ColorAdjustments withTemperature(float value) {
        return new ColorAdjustments(brightness, contrast, saturation, hue, value);
    }

    public String summary() {
        return String.format(
                Locale.ROOT,
                "Brightness: %+d, Contrast: %+d, Saturation: %+d, Hue: %+d°, Temp: %+d",
                Math.round(brightness * 100f),
                Math.round(contrast * 100f),
                Math.round(saturation * 100f),
                Math.round(hue),
                Math.round(temperature * 100f)
        );
    }

    public BufferedImage apply(BufferedImage source) {
        if (isIdentity()) {
            return source;
        }

        int width = source.getWidth();
        int height = source.getHeight();
        int[] pixels = source.getRGB(0, 0, width, height, null, 0, width);

        boolean adjustHs = Math.abs(hue) >= 1e-3f || Math.abs(saturation) >= 1e-4f;
        float hueShift = hue / 360f;
        float satScale = saturation >= 0f ? 1f + saturation * 1.5f : 1f + saturation;
        float contrastFactor = contrast >= 0f ? 1f + contrast * 2f : 1f + contrast * 0.9f;
        float brightnessOffset = brightness * 0.5f;
        float tempR = temperature * 0.18f;
        float tempG = temperature * 0.04f;
        float tempB = -temperature * 0.18f;

        for (int i = 0; i < pixels.length; i++) {
            int argb = pixels[i];
            int a = (argb >>> 24) & 0xFF;
            if (a == 0) {
                pixels[i] = 0;
                continue;
            }

            float r = ((argb >>> 16) & 0xFF) / 255f;
            float g = ((argb >>> 8) & 0xFF) / 255f;
            float b = (argb & 0xFF) / 255f;

            if (adjustHs) {
                float max = Math.max(r, Math.max(g, b));
                float min = Math.min(r, Math.min(g, b));
                float l = (max + min) * 0.5f;
                if (max == min) {
                    r = l;
                    g = l;
                    b = l;
                } else {
                    float d = max - min;
                    float s = l > 0.5f ? d / (2f - max - min) : d / (max + min);
                    float h;
                    if (max == r) {
                        h = (g - b) / d + (g < b ? 6f : 0f);
                    } else if (max == g) {
                        h = (b - r) / d + 2f;
                    } else {
                        h = (r - g) / d + 4f;
                    }
                    h = (h / 6f + hueShift) % 1f;
                    if (h < 0f) {
                        h += 1f;
                    }
                    s = clamp(s * satScale, 0f, 1f);
                    if (s == 0f) {
                        r = l;
                        g = l;
                        b = l;
                    } else {
                        float q = l < 0.5f ? l * (1f + s) : l + s - l * s;
                        float p = 2f * l - q;
                        r = hueToRgb(p, q, h + 1f / 3f);
                        g = hueToRgb(p, q, h);
                        b = hueToRgb(p, q, h - 1f / 3f);
                    }
                }
            }

            if (Math.abs(temperature) >= 1e-4f) {
                r += tempR;
                g += tempG;
                b += tempB;
            }

            r = clamp((r - 0.5f) * contrastFactor + 0.5f + brightnessOffset, 0f, 1f);
            g = clamp((g - 0.5f) * contrastFactor + 0.5f + brightnessOffset, 0f, 1f);
            b = clamp((b - 0.5f) * contrastFactor + 0.5f + brightnessOffset, 0f, 1f);

            int ri = Math.round(r * 255f);
            int gi = Math.round(g * 255f);
            int bi = Math.round(b * 255f);
            pixels[i] = (a << 24) | (ri << 16) | (gi << 8) | bi;
        }

        BufferedImage output = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        output.setRGB(0, 0, width, height, pixels, 0, width);
        return output;
    }

    private static float hueToRgb(float p, float q, float t) {
        float wrapped = t;
        if (wrapped < 0f) {
            wrapped += 1f;
        }
        if (wrapped > 1f) {
            wrapped -= 1f;
        }
        if (wrapped < 1f / 6f) {
            return p + (q - p) * 6f * wrapped;
        }
        if (wrapped < 0.5f) {
            return q;
        }
        if (wrapped < 2f / 3f) {
            return p + (q - p) * (2f / 3f - wrapped) * 6f;
        }
        return p;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}

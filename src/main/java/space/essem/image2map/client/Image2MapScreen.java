package space.essem.image2map.client;

import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.level.material.MapColor;
import org.lwjgl.glfw.GLFW;
import space.essem.image2map.Image2Map;
import space.essem.image2map.network.CreateMapFromClientPayload;
import space.essem.image2map.network.ImageChunkPayload;
import space.essem.image2map.renderer.ColorAdjustments;
import space.essem.image2map.renderer.MapRenderer;
import eu.pb4.mapcanvas.api.core.CanvasColor;
import eu.pb4.mapcanvas.api.core.CanvasImage;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public class Image2MapScreen extends Screen {
    private static final int MAX_INTERACTIVE_PREVIEW_DIM = 512;
    private static final long PREVIEW_DEBOUNCE_NANOS = 80_000_000L;
    private static final Identifier PREVIEW_TEXTURE_ID = Identifier.fromNamespaceAndPath("image2map", "gui_preview");

    private final int maxSize;
    private final int maxUploadBytes;

    private String currentUrl;
    private String imageLabel = "";
    private BufferedImage sourceImage;
    private int targetWidth = 128;
    private int targetHeight = 128;
    private boolean lockAspect = true;
    private Image2Map.DitherMode ditherMode = Image2Map.DitherMode.FLOYD;
    private boolean showMapPalette = true;
    private boolean showGrid = true;
    private ColorAdjustments adjustments = ColorAdjustments.IDENTITY;

    private String statusText = "Enter an HTTP/HTTPS URL or drag & drop an image file";
    private boolean statusError = false;
    private boolean loading = false;
    private boolean uploading = false;
    private boolean closed = false;
    private boolean initialLoadTriggered = false;
    private boolean updatingSizeFields = false;

    private boolean previewDirty = false;
    private long lastEditNanos = 0L;
    private final AtomicInteger loadGeneration = new AtomicInteger(0);
    private final AtomicInteger renderGeneration = new AtomicInteger(0);
    private DynamicTexture previewTexture;
    private int previewTexWidth = 0;
    private int previewTexHeight = 0;

    private EditBox urlBox;
    private EditBox widthBox;
    private EditBox heightBox;
    private Button loadButton;
    private Button lockButton;
    private Button ditherButton;
    private Button viewModeButton;
    private Button gridButton;
    private Button resetColorsButton;
    private Button createButton;
    private ToneSlider brightnessSlider;
    private ToneSlider contrastSlider;
    private ToneSlider saturationSlider;
    private ToneSlider hueSlider;
    private ToneSlider tempSlider;

    private int previewX;
    private int previewY;
    private int previewW;
    private int previewH;
    private int controlsX;
    private int controlsW;

    public Image2MapScreen(String initialUrl, int maxSize, int maxUploadBytes) {
        super(Component.literal("Image2Map"));
        this.currentUrl = initialUrl != null ? initialUrl : "";
        this.maxSize = Math.max(128, maxSize);
        this.maxUploadBytes = Math.max(64 * 1024, maxUploadBytes);
    }

    @Override
    protected void init() {
        this.clearWidgets();

        int margin = 12;
        int topY = 22;
        int bottomY = this.height - 26;
        int loadBtnW = 54;

        this.urlBox = new EditBox(this.font, margin, topY, Math.max(120, this.width - margin * 2 - loadBtnW - 6), 18, Component.literal("Image URL"));
        this.urlBox.setMaxLength(2048);
        this.urlBox.setValue(this.currentUrl);
        this.urlBox.setHint(Component.literal("https://... (or drag & drop a local image)"));
        this.urlBox.setResponder(value -> this.currentUrl = value);
        this.addRenderableWidget(this.urlBox);

        this.loadButton = Button.builder(Component.literal("Load"), btn -> this.loadFromUrl())
                .bounds(this.width - margin - loadBtnW, topY, loadBtnW, 18)
                .build();
        this.addRenderableWidget(this.loadButton);

        this.controlsW = Mth.clamp(this.width / 3, 176, 224);
        this.controlsX = this.width - margin - this.controlsW;
        int contentTop = topY + 24;
        int contentBottom = bottomY - 8;

        this.previewX = margin;
        this.previewY = contentTop;
        this.previewW = Math.max(120, this.controlsX - margin - 10);
        this.previewH = Math.max(100, contentBottom - contentTop - 16);

        int y = contentTop;
        int rowStep = 21;
        int lockW = 42;
        int dimW = (this.controlsW - lockW - 10) / 2;

        this.widthBox = new EditBox(this.font, this.controlsX, y, dimW, 18, Component.literal("Width"));
        this.widthBox.setMaxLength(5);
        this.widthBox.setResponder(text -> this.onDimensionChanged(true, text));
        this.addRenderableWidget(this.widthBox);

        this.heightBox = new EditBox(this.font, this.controlsX + dimW + 5, y, dimW, 18, Component.literal("Height"));
        this.heightBox.setMaxLength(5);
        this.heightBox.setResponder(text -> this.onDimensionChanged(false, text));
        this.addRenderableWidget(this.heightBox);

        this.lockButton = Button.builder(this.lockLabel(), btn -> {
            this.lockAspect = !this.lockAspect;
            btn.setMessage(this.lockLabel());
            if (this.lockAspect && this.sourceImage != null) {
                this.targetHeight = clampDim(Math.max(1, (int) Math.round(this.targetWidth * (this.sourceImage.getHeight() / (double) this.sourceImage.getWidth()))));
                this.syncDimensionBoxes();
                this.markPreviewDirty(true);
            }
        }).bounds(this.controlsX + dimW * 2 + 10, y, lockW, 18).build();
        this.addRenderableWidget(this.lockButton);

        y += rowStep;
        int halfW = (this.controlsW - 4) / 2;
        this.ditherButton = Button.builder(this.ditherLabel(), btn -> {
            this.ditherMode = this.ditherMode.next();
            btn.setMessage(this.ditherLabel());
            this.markPreviewDirty(true);
        }).bounds(this.controlsX, y, halfW, 18).build();
        this.addRenderableWidget(this.ditherButton);

        this.viewModeButton = Button.builder(this.viewModeLabel(), btn -> {
            this.showMapPalette = !this.showMapPalette;
            btn.setMessage(this.viewModeLabel());
            this.markPreviewDirty(true);
        }).bounds(this.controlsX + halfW + 4, y, this.controlsW - halfW - 4, 18).build();
        this.addRenderableWidget(this.viewModeButton);

        y += rowStep + 2;
        int sliderStep = 20;
        this.brightnessSlider = new ToneSlider(this.controlsX, y, this.controlsW, 18, "Bright", -100, 100,
                this.adjustments.brightness() * 100f, "", val -> {
            this.adjustments = this.adjustments.withBrightness(val / 100f);
            this.markPreviewDirty(false);
        });
        this.addRenderableWidget(this.brightnessSlider);

        y += sliderStep;
        this.contrastSlider = new ToneSlider(this.controlsX, y, this.controlsW, 18, "Contrast", -100, 100,
                this.adjustments.contrast() * 100f, "", val -> {
            this.adjustments = this.adjustments.withContrast(val / 100f);
            this.markPreviewDirty(false);
        });
        this.addRenderableWidget(this.contrastSlider);

        y += sliderStep;
        this.saturationSlider = new ToneSlider(this.controlsX, y, this.controlsW, 18, "Saturate", -100, 100,
                this.adjustments.saturation() * 100f, "", val -> {
            this.adjustments = this.adjustments.withSaturation(val / 100f);
            this.markPreviewDirty(false);
        });
        this.addRenderableWidget(this.saturationSlider);

        y += sliderStep;
        this.hueSlider = new ToneSlider(this.controlsX, y, this.controlsW, 18, "Hue", -180, 180,
                this.adjustments.hue(), "°", val -> {
            this.adjustments = this.adjustments.withHue(val);
            this.markPreviewDirty(false);
        });
        this.addRenderableWidget(this.hueSlider);

        y += sliderStep;
        this.tempSlider = new ToneSlider(this.controlsX, y, this.controlsW, 18, "Temp", -100, 100,
                this.adjustments.temperature() * 100f, "", val -> {
            this.adjustments = this.adjustments.withTemperature(val / 100f);
            this.markPreviewDirty(false);
        });
        this.addRenderableWidget(this.tempSlider);

        y += sliderStep + 2;
        this.resetColorsButton = Button.builder(Component.literal("Reset Colors"), btn -> this.resetToneSliders())
                .bounds(this.controlsX, y, halfW, 18)
                .build();
        this.addRenderableWidget(this.resetColorsButton);

        this.gridButton = Button.builder(this.gridLabel(), btn -> {
            this.showGrid = !this.showGrid;
            btn.setMessage(this.gridLabel());
        }).bounds(this.controlsX + halfW + 4, y, this.controlsW - halfW - 4, 18).build();
        this.addRenderableWidget(this.gridButton);

        int actionW = 106;
        int closeW = 72;
        this.createButton = Button.builder(Component.literal("Create Map"), btn -> this.createMapAndUpload())
                .bounds(this.width - margin - closeW - 6 - actionW, bottomY, actionW, 20)
                .build();
        this.addRenderableWidget(this.createButton);

        Button closeButton = Button.builder(Component.literal("Close"), btn -> this.onClose())
                .bounds(this.width - margin - closeW, bottomY, closeW, 20)
                .build();
        this.addRenderableWidget(closeButton);

        this.syncDimensionBoxes();
        this.updateWidgetStates();

        if (!this.initialLoadTriggered && !this.currentUrl.isBlank()) {
            this.initialLoadTriggered = true;
            this.loadFromUrl();
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (this.previewDirty && this.sourceImage != null && !this.loading) {
            long elapsed = System.nanoTime() - this.lastEditNanos;
            if (elapsed >= PREVIEW_DEBOUNCE_NANOS) {
                this.previewDirty = false;
                this.triggerPreviewRender();
            }
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (this.urlBox != null && this.urlBox.isFocused()
                && (event.key() == GLFW.GLFW_KEY_ENTER || event.key() == GLFW.GLFW_KEY_KP_ENTER)) {
            this.loadFromUrl();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onFilesDrop(List<Path> paths) {
        if (paths == null || paths.isEmpty() || this.uploading) {
            return;
        }
        Path file = paths.get(0);
        if (!Files.isRegularFile(file)) {
            this.setStatus("Dropped item is not a readable file.", true);
            return;
        }

        int gen = this.loadGeneration.incrementAndGet();
        this.loading = true;
        this.setStatus("Reading local image...", false);
        this.updateWidgetStates();

        Image2MapClient.FETCH_EXECUTOR.execute(() -> {
            try (InputStream in = Files.newInputStream(file)) {
                BufferedImage img = ImageIO.read(in);
                if (img == null) {
                    throw new IllegalArgumentException("Unsupported or invalid image file");
                }
                this.minecraft.execute(() -> {
                    if (this.closed || gen != this.loadGeneration.get()) {
                        return;
                    }
                    this.applyLoadedImage(img, file.getFileName().toString());
                });
            } catch (Throwable t) {
                this.minecraft.execute(() -> {
                    if (this.closed || gen != this.loadGeneration.get()) {
                        return;
                    }
                    this.loading = false;
                    this.setStatus("Failed to read file: " + safeErrorMessage(t), true);
                    this.updateWidgetStates();
                });
            }
        });
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);

        graphics.centeredText(this.font, this.title, this.width / 2, 7, 0xFFFFFFFF);

        // Preview frame
        graphics.fill(this.previewX, this.previewY, this.previewX + this.previewW, this.previewY + this.previewH, 0x90141414);
        graphics.outline(this.previewX, this.previewY, this.previewW, this.previewH, 0xFF555555);

        if (this.previewTexture != null && this.previewTexWidth > 0 && this.previewTexHeight > 0) {
            int pad = 6;
            int availW = Math.max(16, this.previewW - pad * 2);
            int availH = Math.max(16, this.previewH - pad * 2);
            double scale = Math.min(availW / (double) this.targetWidth, availH / (double) this.targetHeight);
            int drawW = Math.max(1, (int) Math.round(this.targetWidth * scale));
            int drawH = Math.max(1, (int) Math.round(this.targetHeight * scale));
            int drawX = this.previewX + (this.previewW - drawW) / 2;
            int drawY = this.previewY + (this.previewH - drawH) / 2;

            // Checkerboard backdrop for transparent regions
            graphics.fill(drawX, drawY, drawX + drawW, drawY + drawH, 0xFF2B2B2B);
            graphics.blit(
                    RenderPipelines.GUI_TEXTURED,
                    PREVIEW_TEXTURE_ID,
                    drawX,
                    drawY,
                    0f,
                    0f,
                    drawW,
                    drawH,
                    this.previewTexWidth,
                    this.previewTexHeight,
                    this.previewTexWidth,
                    this.previewTexHeight
            );

            if (this.showGrid) {
                this.drawMapTileGrid(graphics, drawX, drawY, drawW, drawH);
            }
        } else {
            String emptyMsg = this.loading ? "Loading..." : "No image loaded";
            graphics.centeredText(this.font, Component.literal(emptyMsg), this.previewX + this.previewW / 2, this.previewY + this.previewH / 2 - 4, 0xFFAAAAAA);
        }

        // Info & status text below preview
        int infoY = this.previewY + this.previewH + 5;
        if (this.sourceImage != null) {
            int tilesX = Mth.ceil(this.targetWidth / 128d);
            int tilesY = Mth.ceil(this.targetHeight / 128d);
            String dimInfo = String.format("%dx%d px (%dx%d maps)", this.targetWidth, this.targetHeight, tilesX, tilesY);
            graphics.text(this.font, Component.literal(dimInfo), this.previewX, infoY, 0xFFE0E0E0);
        }

        int statusY = this.height - 20;
        int maxStatusW = Math.max(80, this.width - 210);
        String trimmedStatus = this.font.plainSubstrByWidth(this.statusText, maxStatusW);
        graphics.text(this.font, Component.literal(trimmedStatus), 12, statusY, this.statusError ? 0xFFFF6666 : 0xFFB8FFB8);
    }

    private void drawMapTileGrid(GuiGraphicsExtractor graphics, int drawX, int drawY, int drawW, int drawH) {
        int xSections = Mth.ceil(this.targetWidth / 128d);
        int ySections = Mth.ceil(this.targetHeight / 128d);
        double xDelta = (xSections * 128d - this.targetWidth) / 2d;
        double yDelta = (ySections * 128d - this.targetHeight) / 2d;
        int gridColor = 0xAAFFFFFF;

        for (int xs = 1; xs < xSections; xs++) {
            double px = xs * 128d - xDelta;
            if (px > 0 && px < this.targetWidth) {
                int gx = drawX + (int) Math.round((px / this.targetWidth) * drawW);
                graphics.fill(gx, drawY, gx + 1, drawY + drawH, gridColor);
            }
        }
        for (int ys = 1; ys < ySections; ys++) {
            double py = ys * 128d - yDelta;
            if (py > 0 && py < this.targetHeight) {
                int gy = drawY + (int) Math.round((py / this.targetHeight) * drawH);
                graphics.fill(drawX, gy, drawX + drawW, gy + 1, gridColor);
            }
        }
    }

    @Override
    public void removed() {
        this.closed = true;
        this.loadGeneration.incrementAndGet();
        this.renderGeneration.incrementAndGet();
        this.releasePreviewTexture();
        super.removed();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void loadFromUrl() {
        if (this.uploading) {
            return;
        }
        String rawUrl = this.urlBox != null ? this.urlBox.getValue() : this.currentUrl;
        URI uri = Image2MapClient.parseHttpUri(rawUrl);
        if (uri == null) {
            this.setStatus("Please enter a valid http:// or https:// URL.", true);
            return;
        }

        int gen = this.loadGeneration.incrementAndGet();
        this.loading = true;
        this.setStatus("Downloading image...", false);
        this.updateWidgetStates();

        long maxDownloadBytes = Math.min(64L * 1024 * 1024, Math.max(32L * 1024 * 1024, this.maxUploadBytes * 4L));
        Image2MapClient.FETCH_EXECUTOR.execute(() -> {
            try {
                byte[] rawBytes = Image2MapClient.downloadImage(uri, maxDownloadBytes);
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(rawBytes));
                if (img == null) {
                    throw new IllegalArgumentException("Invalid or unsupported image format");
                }
                this.minecraft.execute(() -> {
                    if (this.closed || gen != this.loadGeneration.get()) {
                        return;
                    }
                    this.applyLoadedImage(img, uri.toString());
                });
            } catch (Throwable t) {
                this.minecraft.execute(() -> {
                    if (this.closed || gen != this.loadGeneration.get()) {
                        return;
                    }
                    this.loading = false;
                    this.setStatus("Download failed: " + safeErrorMessage(t), true);
                    this.updateWidgetStates();
                });
            }
        });
    }

    private void applyLoadedImage(BufferedImage img, String label) {
        this.sourceImage = img;
        this.imageLabel = label;
        this.loading = false;

        int w = img.getWidth();
        int h = img.getHeight();
        if (w > this.maxSize || h > this.maxSize) {
            double scale = Math.min(this.maxSize / (double) w, this.maxSize / (double) h);
            w = Math.max(1, (int) Math.round(w * scale));
            h = Math.max(1, (int) Math.round(h * scale));
        }
        this.targetWidth = w;
        this.targetHeight = h;
        this.syncDimensionBoxes();
        this.setStatus("Loaded " + img.getWidth() + "x" + img.getHeight() + ". Adjust tone/size and click Create Map.", false);
        this.updateWidgetStates();
        this.markPreviewDirty(true);
    }

    private void onDimensionChanged(boolean isWidth, String text) {
        if (this.updatingSizeFields) {
            return;
        }
        String digits = text.replaceAll("[^0-9]", "");
        if (!digits.equals(text)) {
            this.updatingSizeFields = true;
            try {
                EditBox targetBox = isWidth ? this.widthBox : this.heightBox;
                if (targetBox != null) {
                    targetBox.setValue(digits);
                }
            } finally {
                this.updatingSizeFields = false;
            }
        }
        if (digits.isEmpty()) {
            return;
        }

        int parsed;
        try {
            parsed = Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return;
        }
        int clamped = clampDim(parsed);

        if (isWidth) {
            this.targetWidth = clamped;
            if (this.lockAspect && this.sourceImage != null) {
                this.targetHeight = clampDim(Math.max(1, (int) Math.round(clamped * (this.sourceImage.getHeight() / (double) this.sourceImage.getWidth()))));
                this.updatingSizeFields = true;
                try {
                    if (this.heightBox != null) {
                        this.heightBox.setValue(Integer.toString(this.targetHeight));
                    }
                } finally {
                    this.updatingSizeFields = false;
                }
            }
        } else {
            this.targetHeight = clamped;
            if (this.lockAspect && this.sourceImage != null) {
                this.targetWidth = clampDim(Math.max(1, (int) Math.round(clamped * (this.sourceImage.getWidth() / (double) this.sourceImage.getHeight()))));
                this.updatingSizeFields = true;
                try {
                    if (this.widthBox != null) {
                        this.widthBox.setValue(Integer.toString(this.targetWidth));
                    }
                } finally {
                    this.updatingSizeFields = false;
                }
            }
        }
        this.markPreviewDirty(false);
    }

    private void syncDimensionBoxes() {
        this.updatingSizeFields = true;
        try {
            if (this.widthBox != null) {
                this.widthBox.setValue(Integer.toString(this.targetWidth));
            }
            if (this.heightBox != null) {
                this.heightBox.setValue(Integer.toString(this.targetHeight));
            }
        } finally {
            this.updatingSizeFields = false;
        }
    }

    private void resetToneSliders() {
        this.adjustments = ColorAdjustments.IDENTITY;
        if (this.brightnessSlider != null) this.brightnessSlider.setNormalizedValue(0.5);
        if (this.contrastSlider != null) this.contrastSlider.setNormalizedValue(0.5);
        if (this.saturationSlider != null) this.saturationSlider.setNormalizedValue(0.5);
        if (this.hueSlider != null) this.hueSlider.setNormalizedValue(0.5);
        if (this.tempSlider != null) this.tempSlider.setNormalizedValue(0.5);
        this.markPreviewDirty(true);
    }

    private void markPreviewDirty(boolean immediate) {
        if (this.sourceImage == null) {
            return;
        }
        if (immediate) {
            this.previewDirty = false;
            this.triggerPreviewRender();
        } else {
            this.lastEditNanos = System.nanoTime();
            this.previewDirty = true;
        }
    }

    private void triggerPreviewRender() {
        BufferedImage img = this.sourceImage;
        if (img == null) {
            return;
        }
        int gen = this.renderGeneration.incrementAndGet();
        int desiredW = this.targetWidth;
        int desiredH = this.targetHeight;
        Image2Map.DitherMode useDitherMode = this.ditherMode;
        boolean mapPalette = this.showMapPalette;
        ColorAdjustments adj = this.adjustments;

        int maxDim = Math.max(desiredW, desiredH);
        int prevW = desiredW;
        int prevH = desiredH;
        if (maxDim > MAX_INTERACTIVE_PREVIEW_DIM) {
            double scale = MAX_INTERACTIVE_PREVIEW_DIM / (double) maxDim;
            prevW = Math.max(1, (int) Math.round(desiredW * scale));
            prevH = Math.max(1, (int) Math.round(desiredH * scale));
        }

        final int renderW = prevW;
        final int renderH = prevH;

        Image2MapClient.FETCH_EXECUTOR.execute(() -> {
            NativeImage nativeImage = null;
            try {
                nativeImage = new NativeImage(renderW, renderH, false);
                if (mapPalette) {
                    CanvasImage canvas = MapRenderer.render(
                            img,
                            useDitherMode,
                            renderW,
                            renderH,
                            adj
                    );
                    for (int y = 0; y < renderH; y++) {
                        for (int x = 0; x < renderW; x++) {
                            CanvasColor color = CanvasColor.getFromRaw(canvas.getRaw(x, y));
                            int argb = color.getColor() == MapColor.NONE ? 0 : (0xFF000000 | color.getRgbColor());
                            nativeImage.setPixel(x, y, argb);
                        }
                    }
                } else {
                    BufferedImage resized = MapRenderer.resize(img, renderW, renderH);
                    BufferedImage adjusted = adj.apply(resized);
                    int[] rgb = adjusted.getRGB(0, 0, renderW, renderH, null, 0, renderW);
                    for (int y = 0; y < renderH; y++) {
                        int rowOffset = y * renderW;
                        for (int x = 0; x < renderW; x++) {
                            nativeImage.setPixel(x, y, rgb[rowOffset + x]);
                        }
                    }
                }

                final NativeImage readyImage = nativeImage;
                nativeImage = null;
                this.minecraft.execute(() -> {
                    if (this.closed || gen != this.renderGeneration.get()) {
                        readyImage.close();
                        return;
                    }
                    this.releasePreviewTexture();
                    this.previewTexture = new DynamicTexture(() -> "image2map_gui_preview", readyImage);
                    this.previewTexture.upload();
                    this.minecraft.getTextureManager().register(PREVIEW_TEXTURE_ID, this.previewTexture);
                    this.previewTexWidth = renderW;
                    this.previewTexHeight = renderH;
                });
            } catch (Throwable t) {
                if (nativeImage != null) {
                    nativeImage.close();
                }
            }
        });
    }

    private void releasePreviewTexture() {
        if (this.previewTexture != null) {
            if (this.minecraft != null) {
                this.minecraft.getTextureManager().release(PREVIEW_TEXTURE_ID);
            }
            this.previewTexture.close();
            this.previewTexture = null;
            this.previewTexWidth = 0;
            this.previewTexHeight = 0;
        }
    }

    private void createMapAndUpload() {
        BufferedImage img = this.sourceImage;
        if (img == null || this.loading || this.uploading) {
            return;
        }

        int finalW = clampDim(this.targetWidth);
        int finalH = clampDim(this.targetHeight);
        Image2Map.DitherMode useDitherMode = this.ditherMode;
        ColorAdjustments adj = this.adjustments;
        String label = this.imageLabel == null || this.imageLabel.isBlank() ? "client-upload" : truncate(this.imageLabel, 500);

        this.uploading = true;
        this.setStatus("Preparing & uploading image to server...", false);
        this.updateWidgetStates();

        Image2MapClient.FETCH_EXECUTOR.execute(() -> {
            try {
                BufferedImage resized = MapRenderer.resize(img, finalW, finalH);
                BufferedImage prepared = adj.apply(resized);
                byte[] uploadBytes = Image2MapClient.encodeForUpload(prepared, this.maxUploadBytes);
                if (uploadBytes.length > this.maxUploadBytes) {
                    throw new IllegalStateException("Encoded image exceeds server upload limit (" + this.maxUploadBytes + " bytes)");
                }

                this.minecraft.execute(() -> {
                    if (this.closed) {
                        return;
                    }
                    if (!ClientPlayNetworking.canSend(CreateMapFromClientPayload.TYPE)
                            || !ClientPlayNetworking.canSend(ImageChunkPayload.TYPE)) {
                        this.uploading = false;
                        this.setStatus("Server does not support Image2Map client uploads.", true);
                        this.updateWidgetStates();
                        return;
                    }

                    UUID requestId = UUID.randomUUID();
                    ClientPlayNetworking.send(new CreateMapFromClientPayload(requestId, label, finalW, finalH, useDitherMode.ordinal()));
                    Image2MapClient.sendChunksNow(requestId, uploadBytes);
                    this.onClose();
                });
            } catch (Throwable t) {
                this.minecraft.execute(() -> {
                    if (this.closed) {
                        return;
                    }
                    this.uploading = false;
                    this.setStatus("Upload failed: " + safeErrorMessage(t), true);
                    this.updateWidgetStates();
                });
            }
        });
    }

    private void updateWidgetStates() {
        boolean busy = this.loading || this.uploading;
        if (this.loadButton != null) this.loadButton.active = !busy;
        if (this.createButton != null) this.createButton.active = this.sourceImage != null && !busy;
        if (this.urlBox != null) this.urlBox.setEditable(!this.uploading);
    }

    private void setStatus(String text, boolean error) {
        this.statusText = text;
        this.statusError = error;
    }

    private int clampDim(int value) {
        return Mth.clamp(value, 1, this.maxSize);
    }

    private Component lockLabel() {
        return Component.literal(this.lockAspect ? "Lock" : "Free");
    }

    private Component ditherLabel() {
        return Component.literal("Dither: " + this.ditherMode.displayName());
    }

    private Component viewModeLabel() {
        return Component.literal("View: " + (this.showMapPalette ? "Map" : "RGB"));
    }

    private Component gridLabel() {
        return Component.literal("Grid: " + (this.showGrid ? "ON" : "OFF"));
    }

    private static String safeErrorMessage(Throwable t) {
        String msg = t.getMessage();
        return (msg == null || msg.isBlank()) ? t.getClass().getSimpleName() : msg;
    }

    private static String truncate(String text, int maxLen) {
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }

    private static final class ToneSlider extends AbstractSliderButton {
        private final String label;
        private final float min;
        private final float max;
        private final String suffix;
        private final Consumer<Float> onChange;

        ToneSlider(int x, int y, int width, int height, String label, float min, float max, float initial, String suffix, Consumer<Float> onChange) {
            super(x, y, width, height, Component.empty(), Mth.clamp((initial - min) / (max - min), 0f, 1f));
            this.label = label;
            this.min = min;
            this.max = max;
            this.suffix = suffix;
            this.onChange = onChange;
            this.updateMessage();
        }

        void setNormalizedValue(double normalized) {
            this.setValue(normalized);
        }

        @Override
        protected void updateMessage() {
            int val = Math.round(Mth.lerp((float) this.value, this.min, this.max));
            String sign = val > 0 ? "+" : "";
            this.setMessage(Component.literal(this.label + ": " + sign + val + this.suffix));
        }

        @Override
        protected void applyValue() {
            float val = Math.round(Mth.lerp((float) this.value, this.min, this.max));
            this.onChange.accept(val);
        }
    }
}

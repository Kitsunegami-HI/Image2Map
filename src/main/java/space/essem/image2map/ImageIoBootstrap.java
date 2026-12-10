package space.essem.image2map;

import javax.imageio.ImageIO;

public final class ImageIoBootstrap {
    private static volatile boolean initialized = false;

    private ImageIoBootstrap() {
    }

    public static void init() {
        if (initialized) {
            return;
        }
        synchronized (ImageIoBootstrap.class) {
            if (initialized) {
                return;
            }
            try {
                ImageIO.scanForPlugins();
                initialized = true;
            } catch (Throwable e) {
                Image2Map.LOGGER.warn("Failed to scan ImageIO plugins", e);
            }
        }
    }
}

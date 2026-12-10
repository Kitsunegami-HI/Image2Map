package space.essem.image2map.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.neoforged.fml.loading.FMLPaths;
import org.apache.commons.io.IOUtils;
import space.essem.image2map.Image2Map;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

public class Image2MapConfig {
  private static final Gson GSON = new GsonBuilder()
          .disableHtmlEscaping().setLenient().setPrettyPrinting()
          .create();

  public boolean allowLocalFiles = false;
  public boolean preferClientFetch = true;
  public boolean allowServerFetchFallback = true;

  public int minPermLevel = 2;
  public int maxSize = 2048;
  public int maxClientUploadBytes = 8 * 1024 * 1024;
  public int clientFetchTimeoutSeconds = 30;

  public static Image2MapConfig loadOrCreateConfig() {
    try {
      Image2MapConfig config;
      File configFile = new File(FMLPaths.CONFIGDIR.get().toFile(), "image2map.json");

      if (configFile.exists()) {
        try (var reader = new InputStreamReader(new FileInputStream(configFile), StandardCharsets.UTF_8)) {
          String json = IOUtils.toString(reader);
          config = GSON.fromJson(json, Image2MapConfig.class);
        }
        if (config == null) {
          config = new Image2MapConfig();
        }
      } else {
        config = new Image2MapConfig();
      }

      if (config.maxClientUploadBytes < 64 * 1024) {
        config.maxClientUploadBytes = 64 * 1024;
      } else if (config.maxClientUploadBytes > 32 * 1024 * 1024) {
        config.maxClientUploadBytes = 32 * 1024 * 1024;
      }

      if (config.clientFetchTimeoutSeconds < 5) {
        config.clientFetchTimeoutSeconds = 5;
      } else if (config.clientFetchTimeoutSeconds > 120) {
        config.clientFetchTimeoutSeconds = 120;
      }

      if (config.maxSize <= 0) {
        config.maxSize = 2048;
      }

      saveConfig(config);
      return config;
    } catch (IOException exception) {
      Image2Map.LOGGER.error("Something went wrong while reading config!", exception);
      return new Image2MapConfig();
    }
  }

  public static void saveConfig(Image2MapConfig config) {
    File configFile = new File(FMLPaths.CONFIGDIR.get().toFile(), "image2map.json");
    try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(configFile), StandardCharsets.UTF_8))) {
      writer.write(GSON.toJson(config));
    } catch (Exception e) {
      Image2Map.LOGGER.error("Something went wrong while saving config!", e);
    }
  }
}

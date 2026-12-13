package com.serverbrowser.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * ServerBrowser Configuration
 * Stored at config/serverbrowser.json
 */
public class ServerBrowserConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServerBrowserConfig.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("serverbrowser.json");

    public static final int CURRENT_CONFIG_VERSION = 2;

    private static volatile ServerBrowserConfig INSTANCE;

    // Config options (defaults to 0 so legacy JSON files without configVersion trigger one-time migration)
    public int configVersion = 0;
    public String customChromePath = "";
    public String defaultUrl = "https://www.google.com";
    public int maxDisplayWidth = 100;
    public int maxDisplayHeight = 100;
    public int maxTotalScreens = 100;
    public boolean requireOpToCreate = false;
    public int liveRefreshIntervalMs = 100;
    public double maxInteractionDistance = 96.0;
    public boolean enableStealthMode = true;
    public boolean persistBrowserData = true;
    public List<String> blockedDomains = new ArrayList<>();

    // サーバー全体の最大FPS / 品質 / 解像度スケール上限 (OP設定可能)
    public int maxFps = 60;
    public int defaultFps = 60;
    public int maxQuality = 100;
    public int defaultQuality = 75;
    public double maxScale = 50.0;
    public double defaultScale = 1.0;

    // 音声連携設定 (Simple Voice Chat 導入時のみ有効、未導入時は映像のみ正常動作)
    public boolean enableAudio = true;
    public int defaultVolume = 100;
    public float defaultAudioDistance = 32.0f;
    public float maxAudioDistance = 128.0f;

    public static ServerBrowserConfig get() {
        ServerBrowserConfig current = INSTANCE;
        if (current == null) {
            synchronized (ServerBrowserConfig.class) {
                current = INSTANCE;
                if (current == null) {
                    load();
                    current = INSTANCE;
                }
            }
        }
        return current;
    }

    public static synchronized void load() {
        if (Files.exists(CONFIG_PATH)) {
            try (Reader reader = Files.newBufferedReader(CONFIG_PATH, StandardCharsets.UTF_8)) {
                ServerBrowserConfig loaded = GSON.fromJson(reader, ServerBrowserConfig.class);
                if (loaded != null) {
                    boolean modified = loaded.sanitize();
                    INSTANCE = loaded;
                    if (modified) {
                        save();
                    }
                    LOGGER.info("[ServerBrowser] Configuration loaded successfully.");
                    return;
                }
            } catch (Exception e) {
                LOGGER.error("[ServerBrowser] Failed to load config, generating defaults: {}", e.getMessage());
            }
        }

        // Generate default config
        INSTANCE = createDefault();
        save();
    }

    private static ServerBrowserConfig createDefault() {
        ServerBrowserConfig config = new ServerBrowserConfig();
        config.configVersion = CURRENT_CONFIG_VERSION;
        return config;
    }

    /**
     * 不正な値（0以下やNaN、nullなど）だけを安全にデフォルトへ補正し、
     * サーバー管理者が意図して設定した有効な上限値は上書きしない。
     */
    private boolean sanitize() {
        boolean modified = false;
        if (configVersion < CURRENT_CONFIG_VERSION) {
            if (maxFps == 30) {
                maxFps = 60;
            }
            if (defaultFps == 14) {
                defaultFps = Math.min(60, Math.max(1, maxFps));
            }
            configVersion = CURRENT_CONFIG_VERSION;
            modified = true;
            LOGGER.info("[ServerBrowser] Migrated legacy config to version {} (maxFps={}, defaultFps={}).",
                CURRENT_CONFIG_VERSION, maxFps, defaultFps);
        }
        if (customChromePath == null) {
            customChromePath = "";
            modified = true;
        }
        if (defaultUrl == null || defaultUrl.isBlank()) {
            defaultUrl = "https://www.google.com";
            modified = true;
        }
        if (maxDisplayWidth <= 0) {
            maxDisplayWidth = 100;
            modified = true;
        }
        if (maxDisplayHeight <= 0) {
            maxDisplayHeight = 100;
            modified = true;
        }
        if (maxTotalScreens <= 0) {
            maxTotalScreens = 100;
            modified = true;
        }
        if (liveRefreshIntervalMs < 50) {
            liveRefreshIntervalMs = 100;
            modified = true;
        }
        if (!Double.isFinite(maxInteractionDistance) || maxInteractionDistance <= 0.0) {
            maxInteractionDistance = 96.0;
            modified = true;
        }
        if (blockedDomains == null) {
            blockedDomains = new ArrayList<>();
            modified = true;
        }
        if (maxFps <= 0 || maxFps > 120) {
            maxFps = Math.max(1, Math.min(120, maxFps <= 0 ? 60 : maxFps));
            modified = true;
        }
        if (defaultFps <= 0 || defaultFps > maxFps) {
            defaultFps = Math.max(1, Math.min(maxFps, defaultFps <= 0 ? 60 : defaultFps));
            modified = true;
        }
        if (maxQuality <= 0 || maxQuality > 100) {
            maxQuality = Math.max(1, Math.min(100, maxQuality <= 0 ? 100 : maxQuality));
            modified = true;
        }
        if (defaultQuality <= 0 || defaultQuality > maxQuality) {
            defaultQuality = Math.max(1, Math.min(maxQuality, defaultQuality <= 0 ? 75 : defaultQuality));
            modified = true;
        }
        if (!Double.isFinite(maxScale) || maxScale < 0.001) {
            maxScale = 50.0;
            modified = true;
        }
        if (!Double.isFinite(defaultScale) || defaultScale < 0.001 || defaultScale > maxScale) {
            defaultScale = Math.max(0.001, Math.min(maxScale, (!Double.isFinite(defaultScale) || defaultScale < 0.001) ? 1.0 : defaultScale));
            modified = true;
        }
        if (defaultVolume < 0 || defaultVolume > 200) {
            defaultVolume = Math.max(0, Math.min(200, defaultVolume < 0 ? 100 : defaultVolume));
            modified = true;
        }
        if (!Float.isFinite(maxAudioDistance) || maxAudioDistance < 1.0f) {
            maxAudioDistance = 128.0f;
            modified = true;
        }
        if (!Float.isFinite(defaultAudioDistance) || defaultAudioDistance < 1.0f || defaultAudioDistance > maxAudioDistance) {
            float fallback = Math.min(32.0f, maxAudioDistance);
            defaultAudioDistance = !Float.isFinite(defaultAudioDistance) || defaultAudioDistance < 1.0f
                ? fallback
                : Math.min(maxAudioDistance, defaultAudioDistance);
            modified = true;
        }
        return modified;
    }

    public static synchronized void save() {
        try {
            if (INSTANCE == null) {
                INSTANCE = createDefault();
            }
            Path parent = CONFIG_PATH.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (Writer writer = Files.newBufferedWriter(CONFIG_PATH, StandardCharsets.UTF_8)) {
                GSON.toJson(INSTANCE, writer);
            }
            LOGGER.info("[ServerBrowser] Configuration saved to {}", CONFIG_PATH);
        } catch (Exception e) {
            LOGGER.error("[ServerBrowser] Failed to save config: {}", e.getMessage());
        }
    }

    public boolean isDomainBlocked(String url) {
        if (url == null || blockedDomains == null || blockedDomains.isEmpty()) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        for (String blocked : blockedDomains) {
            if (blocked != null && !blocked.trim().isEmpty() && lower.contains(blocked.toLowerCase(Locale.ROOT).trim())) {
                return true;
            }
        }
        return false;
    }
}

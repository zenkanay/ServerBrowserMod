package com.serverbrowser.i18n;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;

/**
 * サーバーサイド専用 Mod のための多言語翻訳ヘルパー。
 * Mod 未導入のバニラクライアントでも生の翻訳キーが表示されないよう、
 * プレイヤーのクライアント言語設定に応じたフォールバック文字列を
 * Component.translatableWithFallback で自動付与する。
 */
public final class ServerBrowserI18n {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServerBrowserI18n.class);
    private static final Map<String, String> EN_US = loadLang("assets/serverbrowser/lang/en_us.json");
    private static final Map<String, String> JA_JP = loadLang("assets/serverbrowser/lang/ja_jp.json");

    private ServerBrowserI18n() {}

    private static Map<String, String> loadLang(String resourcePath) {
        try (InputStream is = ServerBrowserI18n.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (is == null) {
                LOGGER.warn("Language resource not found: {}", resourcePath);
                return Collections.emptyMap();
            }
            try (InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                Type type = new TypeToken<Map<String, String>>() {}.getType();
                Map<String, String> parsed = new Gson().fromJson(reader, type);
                return parsed != null ? Collections.unmodifiableMap(parsed) : Collections.emptyMap();
            }
        } catch (Exception e) {
            LOGGER.error("Failed to load language resource {}: {}", resourcePath, e.getMessage());
            return Collections.emptyMap();
        }
    }

    private static boolean isJapanese(ServerPlayer player) {
        if (player == null) {
            return Locale.getDefault().getLanguage().equalsIgnoreCase("ja");
        }
        try {
            String lang = player.clientInformation().language();
            return lang != null && lang.toLowerCase(Locale.ROOT).startsWith("ja");
        } catch (Exception e) {
            return false;
        }
    }

    public static String getFallbackTemplate(boolean japanese, String key) {
        if (japanese) {
            String ja = JA_JP.get(key);
            if (ja != null) return ja;
        }
        String en = EN_US.get(key);
        if (en != null) return en;
        return key;
    }

    public static MutableComponent tr(ServerPlayer player, String key, Object... args) {
        String fallback = getFallbackTemplate(isJapanese(player), key);
        return Component.translatableWithFallback(key, fallback, args);
    }

    public static MutableComponent tr(CommandSourceStack source, String key, Object... args) {
        ServerPlayer player = source != null ? source.getPlayer() : null;
        return tr(player, key, args);
    }

    public static MutableComponent tr(String key, Object... args) {
        String fallback = getFallbackTemplate(false, key);
        return Component.translatableWithFallback(key, fallback, args);
    }
}

package com.serverbrowser.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.serverbrowser.audio.AudioBridge;
import com.serverbrowser.audio.PcmRingBuffer;
import com.serverbrowser.config.ServerBrowserConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 常駐型 マルチプロセス Chrome DevTools Protocol (CDP) エンジン
 * ディスプレイごとに独立した Chromium プロフィールと専用タブプロセスを維持し、
 * Cookie / ログインセッション / localStorage 等をディスプレイ単位で永続化・完全隔離する。
 */
public class CdpBrowserEngine implements IBrowserEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger(CdpBrowserEngine.class);

    static {
        // ディスクキャッシュを使わずピュアメモリ内で高速に JPEG デコードを実行（ディスク I/O 削減 & 高速化）
        ImageIO.setUseCache(false);
    }

    private final String executablePath;
    private final String engineName;

    private final AtomicBoolean shutdownHookRegistered = new AtomicBoolean(false);

    // 共有 HttpClient（タブ生成ごとのスレッド・ソケットプール増殖を防止）
    private volatile HttpClient sharedHttpClient = HttpClient.newHttpClient();

    private volatile Path profilesRootDir;
    private volatile boolean stopping = false;
    private final AtomicLong lifecycleGeneration = new AtomicLong(0);

    // スクリーンIDごとの独立した Chromium インスタンス / タブセッション / 同期ロック / 削除タスク
    private final Map<Integer, ScreenBrowser> screenBrowsers = new ConcurrentHashMap<>();
    private final Map<Integer, TabSession> screenTabs = new ConcurrentHashMap<>();
    private final Map<Integer, Object> screenLocks = new ConcurrentHashMap<>();
    private final Map<Integer, CompletableFuture<Void>> pendingCleanups = new ConcurrentHashMap<>();
    private final ExecutorService screencastExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "ServerBrowser-Screencast");
        t.setDaemon(true);
        return t;
    });
    private volatile BiConsumer<Integer, BufferedImage> globalFrameConsumer;
    private volatile BiConsumer<Integer, short[]> globalAudioConsumer;

    public void setGlobalFrameConsumer(BiConsumer<Integer, BufferedImage> consumer) {
        this.globalFrameConsumer = consumer;
    }

    public void setGlobalAudioConsumer(BiConsumer<Integer, short[]> consumer) {
        this.globalAudioConsumer = consumer;
    }

    public void setScreenAudioEnabled(int screenId, boolean enabled) {
        TabSession session = screenTabs.get(screenId);
        if (session != null) {
            session.setAudioCaptureEnabled(enabled);
        }
    }

    public void setAllScreensAudioEnabled(boolean enabled) {
        for (TabSession session : screenTabs.values()) {
            session.setAudioCaptureEnabled(enabled);
        }
    }

    public boolean isScreencastActive(int screenId) {
        TabSession session = screenTabs.get(screenId);
        return session != null && session.isScreencastActive();
    }

    public boolean isReceivingScreencast(int screenId) {
        TabSession session = screenTabs.get(screenId);
        return session != null && session.isReceivingScreencast();
    }

    public CdpBrowserEngine(String executablePath, String name) {
        this.executablePath = executablePath;
        this.engineName = name;
    }

    public static CdpBrowserEngine findAndCreate() {
        // 1. Check custom path from server config
        String customPath = ServerBrowserConfig.get().customChromePath;
        if (customPath != null && !customPath.trim().isEmpty()) {
            File customFile = new File(customPath.trim());
            if (customFile.exists() && customFile.canExecute()) {
                LOGGER.info("[ServerBrowser] Using custom browser executable: {}", customPath);
                return new CdpBrowserEngine(customPath.trim(), "Custom Chromium (CDP)");
            } else {
                LOGGER.warn("[ServerBrowser] Custom browser path not found or not executable: {}", customPath);
            }
        }

        String localAppData = System.getenv("LOCALAPPDATA");

        // 2. Known default OS paths (Windows, Linux, macOS)
        List<String> candidates = new ArrayList<>(List.of(
            // Windows
            "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
            "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
            "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe",
            "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
            "C:\\Program Files\\BraveSoftware\\Brave-Browser\\Application\\brave.exe",
            // Linux
            "/usr/bin/google-chrome",
            "/usr/bin/google-chrome-stable",
            "/usr/bin/chromium",
            "/usr/bin/chromium-browser",
            "/snap/bin/chromium",
            "/usr/bin/brave-browser",
            "/usr/bin/microsoft-edge",
            // macOS
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
            "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
            "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser",
            "/Applications/Chromium.app/Contents/MacOS/Chromium"
        ));
        if (localAppData != null && !localAppData.isEmpty()) {
            candidates.add(4, localAppData + "\\Google\\Chrome\\Application\\chrome.exe");
            candidates.add(5, localAppData + "\\Microsoft\\Edge\\Application\\msedge.exe");
        }

        for (String path : candidates) {
            if (path != null) {
                File file = new File(path);
                if (file.exists() && file.canExecute()) {
                    String lower = path.toLowerCase(Locale.ROOT);
                    String name = lower.contains("chrome") ? "Google Chrome (CDP)" :
                                 lower.contains("edge") ? "Microsoft Edge (CDP)" :
                                 lower.contains("brave") ? "Brave Browser (CDP)" : "Chromium (CDP)";
                    LOGGER.info("[ServerBrowser] Detected Chromium browser for CDP: {} ({})", path, name);
                    return new CdpBrowserEngine(path, name);
                }
            }
        }

        // 3. Fallback: Search PATH on Linux/macOS via 'which'
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("win")) {
            String[] binNames = { "google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "brave-browser" };
            for (String bin : binNames) {
                try {
                    Process p = new ProcessBuilder("which", bin).start();
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line = reader.readLine();
                        if (line != null && !line.trim().isEmpty()) {
                            File f = new File(line.trim());
                            if (f.exists() && f.canExecute()) {
                                LOGGER.info("[ServerBrowser] Found browser in PATH: {}", line.trim());
                                return new CdpBrowserEngine(line.trim(), "Chromium (CDP)");
                            }
                        }
                    }
                    p.waitFor(2, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }
        }

        LOGGER.warn("[ServerBrowser] No Chromium-based browser found on the host machine. Falling back to Builtin Search Engine.");
        return null;
    }

    public void setProfilesRootDir(Path profilesRootDir) {
        this.profilesRootDir = profilesRootDir;
    }

    public Path getProfileDir(int screenId) {
        Path root = this.profilesRootDir;
        return root != null ? root.resolve("screen_" + screenId) : null;
    }

    public void awaitPendingCleanup(int screenId) {
        CompletableFuture<Void> cleanup = pendingCleanups.get(screenId);
        if (cleanup != null && !cleanup.isDone()) {
            try {
                cleanup.get(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {}
        }
    }

    private static String httpGet(String urlStr) throws Exception {
        URL url = URI.create(urlStr).toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        try (BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line);
            }
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private record TargetEndpoint(String targetId, String wsUrl) {}

    /**
     * ディスプレイ 1 台に対応する独立した Chromium プロセスと専用プロフィール。
     */
    private final class ScreenBrowser {
        private final int screenId;
        private final Path profileDir;
        private final boolean persistent;

        private volatile int activePort = 0;
        private volatile Process process;
        private volatile WebSocket browserControlWs;
        private final Object browserSendLock = new Object();
        private CompletableFuture<WebSocket> browserSendChain = CompletableFuture.completedFuture(null);
        private final AtomicInteger browserMsgId = new AtomicInteger(1000);
        private final Map<Integer, CompletableFuture<String>> browserPendingResponses = new ConcurrentHashMap<>();
        private final StringBuilder browserMsgBuffer = new StringBuilder();

        ScreenBrowser(int screenId, Path profileDir, boolean persistent) {
            this.screenId = screenId;
            this.profileDir = profileDir;
            this.persistent = persistent;
        }

        boolean isAlive() {
            Process proc = this.process;
            return proc != null && proc.isAlive() && this.activePort > 0 && this.browserControlWs != null;
        }

        void start() throws Exception {
            try {
                if (this.persistent) {
                    Files.createDirectories(this.profileDir);
                }
                Path portFile = this.profileDir.resolve("DevToolsActivePort");
                // 前回終了時の古い DevToolsActivePort を誤読しないよう起動前に必ず削除
                Files.deleteIfExists(portFile);

                boolean stealth = ServerBrowserConfig.get().enableStealthMode;
                List<String> command = new ArrayList<>();
                command.add(executablePath);
                command.add("--headless=new");
                command.add("--enable-gpu-rasterization");
                command.add("--enable-zero-copy");
                command.add("--ignore-gpu-blocklist");
                command.add("--no-sandbox");
                command.add("--no-first-run");
                command.add("--no-default-browser-check");
                command.add("--disable-extensions");
                command.add("--disable-component-extensions-with-background-pages");
                command.add("--disable-default-apps");
                command.add("--autoplay-policy=no-user-gesture-required");
                command.add("--mute-audio");
                command.add("--disable-background-networking");
                command.add("--disable-dev-shm-usage");
                command.add("--disable-background-timer-throttling");
                command.add("--disable-backgrounding-occluded-windows");
                command.add("--disable-renderer-backgrounding");
                command.add("--force-color-profile=srgb");
                command.add("--window-size=3840,2160");
                command.add("--disable-session-crashed-bubble");

                if (stealth) {
                    command.add("--disable-blink-features=AutomationControlled");
                    command.add("--user-agent=Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36");
                }
                command.add("--lang=ja-JP");
                command.add("--remote-debugging-port=0");
                if (!this.persistent) {
                    command.add("--incognito");
                }
                command.add("--user-data-dir=" + this.profileDir.toAbsolutePath());
                command.add("about:blank");

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                this.process = pb.start();

                if (shutdownHookRegistered.compareAndSet(false, true)) {
                    Runtime.getRuntime().addShutdownHook(new Thread(CdpBrowserEngine.this::stop, "CDP-ShutdownHook"));
                }

                long start = System.currentTimeMillis();
                while (System.currentTimeMillis() - start < 8000) {
                    if (!this.process.isAlive()) {
                        throw new RuntimeException("Chromium process exited prematurely with code " + this.process.exitValue());
                    }
                    if (Files.exists(portFile)) {
                        try {
                            List<String> lines = Files.readAllLines(portFile, StandardCharsets.UTF_8);
                            if (!lines.isEmpty() && !lines.get(0).trim().isEmpty()) {
                                this.activePort = Integer.parseInt(lines.get(0).trim());
                                LOGGER.info("Detected dynamic CDP port for screen #{}: {} (persistent={})",
                                    this.screenId, this.activePort, this.persistent);
                                break;
                            }
                        } catch (Exception ignored) {}
                    }
                    Thread.sleep(100);
                }

                if (this.activePort <= 0) {
                    throw new RuntimeException("Failed to detect DevToolsActivePort after 8s for screen #" + this.screenId);
                }

                connectBrowserControl();
            } catch (Exception e) {
                stop(false);
                throw e;
            }
        }

        private void connectBrowserControl() throws Exception {
            String browserWsUrl = null;
            Exception lastErr = null;
            for (int attempt = 0; attempt < 5; attempt++) {
                try {
                    String versionJson = httpGet("http://127.0.0.1:" + this.activePort + "/json/version");
                    JsonObject obj = JsonParser.parseString(versionJson).getAsJsonObject();
                    if (obj.has("webSocketDebuggerUrl") && !obj.get("webSocketDebuggerUrl").isJsonNull()) {
                        browserWsUrl = obj.get("webSocketDebuggerUrl").getAsString();
                        break;
                    }
                } catch (Exception e) {
                    lastErr = e;
                }
                Thread.sleep(100);
            }

            if (browserWsUrl == null || browserWsUrl.isEmpty()) {
                throw new RuntimeException("webSocketDebuggerUrl not found in /json/version for screen #" + this.screenId, lastErr);
            }

            this.browserMsgBuffer.setLength(0);
            synchronized (this.browserSendLock) {
                this.browserSendChain = CompletableFuture.completedFuture(null);
            }

            this.browserControlWs = sharedHttpClient.newWebSocketBuilder()
                .buildAsync(URI.create(browserWsUrl), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket ws) {
                        ws.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                        browserMsgBuffer.append(data);
                        if (last) {
                            String full = browserMsgBuffer.toString();
                            browserMsgBuffer.setLength(0);
                            Integer responseId = extractRootResponseId(full);
                            if (responseId != null) {
                                CompletableFuture<String> f = browserPendingResponses.remove(responseId);
                                if (f != null) f.complete(full);
                            } else if (full.contains("\"method\":")) {
                                handleBrowserControlEvent(full);
                            }
                        }
                        ws.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                        browserControlWs = null;
                        cancelPendingBrowserResponses();
                        return null;
                    }

                    @Override
                    public void onError(WebSocket ws, Throwable error) {
                        browserControlWs = null;
                        cancelPendingBrowserResponses();
                    }
                }).get(5, TimeUnit.SECONDS);

            LOGGER.info("Connected to Chromium Browser Control WebSocket for screen #{}: {}", this.screenId, browserWsUrl);
            sendBrowserCommand("Target.setDiscoverTargets", Map.of("discover", true)).get(3, TimeUnit.SECONDS);
        }

        private void cancelPendingBrowserResponses() {
            for (CompletableFuture<String> f : browserPendingResponses.values()) {
                f.cancel(true);
            }
            browserPendingResponses.clear();
        }

        CompletableFuture<String> sendBrowserCommand(String method, Map<String, Object> params) {
            int id = browserMsgId.getAndIncrement();
            CompletableFuture<String> future = new CompletableFuture<>();
            browserPendingResponses.put(id, future);
            String payload = buildCommandJson(id, method, params);

            WebSocket ws = this.browserControlWs;
            if (ws == null) {
                browserPendingResponses.remove(id);
                future.completeExceptionally(new IllegalStateException("Browser control WebSocket is not connected for screen #" + this.screenId));
                return future;
            }

            synchronized (browserSendLock) {
                browserSendChain = browserSendChain.handle((ignored, err) -> null)
                    .thenCompose(ignored -> {
                        WebSocket current = browserControlWs;
                        if (current == null) {
                            browserPendingResponses.remove(id);
                            future.completeExceptionally(new IllegalStateException("Browser control WebSocket closed for screen #" + screenId));
                            return CompletableFuture.completedFuture(null);
                        }
                        return current.sendText(payload, true).whenComplete((sentWs, sendErr) -> {
                            if (sendErr != null) {
                                browserPendingResponses.remove(id);
                                future.completeExceptionally(sendErr);
                            }
                        });
                    });
            }

            return future;
        }

        TargetEndpoint acquirePageTarget(int renderW, int renderH) throws Exception {
            List<TargetEndpoint> pages = new ArrayList<>();
            for (int attempt = 0; attempt < 10; attempt++) {
                pages.clear();
                try {
                    String listJson = httpGet("http://127.0.0.1:" + this.activePort + "/json/list");
                    JsonElement parsed = JsonParser.parseString(listJson);
                    if (parsed.isJsonArray()) {
                        JsonArray arr = parsed.getAsJsonArray();
                        for (JsonElement elem : arr) {
                            if (!elem.isJsonObject()) continue;
                            JsonObject obj = elem.getAsJsonObject();
                            String type = obj.has("type") && !obj.get("type").isJsonNull() ? obj.get("type").getAsString() : "";
                            String tid = obj.has("id") && !obj.get("id").isJsonNull() ? obj.get("id").getAsString() : "";
                            String wsUrl = obj.has("webSocketDebuggerUrl") && !obj.get("webSocketDebuggerUrl").isJsonNull()
                                ? obj.get("webSocketDebuggerUrl").getAsString() : "";
                            if ("page".equalsIgnoreCase(type) && !tid.isEmpty() && !wsUrl.isEmpty()) {
                                pages.add(new TargetEndpoint(tid, wsUrl));
                            }
                        }
                    }
                } catch (Exception ignored) {}

                if (!pages.isEmpty()) {
                    break;
                }
                Thread.sleep(100);
            }

            if (!pages.isEmpty()) {
                for (int i = 1; i < pages.size(); i++) {
                    sendBrowserCommand("Target.closeTarget", Map.of("targetId", pages.get(i).targetId()));
                }
                return pages.get(0);
            }

            String targetRes = sendBrowserCommand("Target.createTarget", Map.of(
                "url", "about:blank",
                "width", Math.max(128, renderW),
                "height", Math.max(128, renderH)
            )).get(3, TimeUnit.SECONDS);

            JsonObject obj = JsonParser.parseString(targetRes).getAsJsonObject();
            JsonObject result = obj.has("result") && obj.get("result").isJsonObject()
                ? obj.getAsJsonObject("result") : null;
            String targetId = (result != null && result.has("targetId") && !result.get("targetId").isJsonNull())
                ? result.get("targetId").getAsString() : null;
            if (targetId == null || targetId.isEmpty()) {
                throw new RuntimeException("Failed to acquire page target for screen #" + this.screenId + ": " + targetRes);
            }
            return new TargetEndpoint(targetId, "ws://127.0.0.1:" + this.activePort + "/devtools/page/" + targetId);
        }

        private void handleBrowserControlEvent(String json) {
            try {
                if (json.contains("\"Target.targetCreated\"") || json.contains("\"Target.targetInfoChanged\"")) {
                    handleTargetEvent(json);
                }
            } catch (Exception e) {
                LOGGER.debug("Error handling browser control event for screen #{}: {}", this.screenId, e.getMessage());
            }
        }

        private void handleTargetEvent(String json) {
            JsonElement parsed = JsonParser.parseString(json);
            if (!parsed.isJsonObject()) return;
            JsonObject root = parsed.getAsJsonObject();
            if (!root.has("params") || !root.get("params").isJsonObject()) return;
            JsonObject params = root.getAsJsonObject("params");
            if (!params.has("targetInfo") || !params.get("targetInfo").isJsonObject()) return;
            JsonObject info = params.getAsJsonObject("targetInfo");

            String type = info.has("type") && !info.get("type").isJsonNull() ? info.get("type").getAsString() : "";
            if (!"page".equalsIgnoreCase(type)) return;

            String newTargetId = info.has("targetId") && !info.get("targetId").isJsonNull() ? info.get("targetId").getAsString() : "";
            if (newTargetId.isEmpty()) return;

            TabSession parentSession = screenTabs.get(this.screenId);
            if (parentSession == null || newTargetId.equals(parentSession.getTargetId())) {
                return;
            }

            String url = info.has("url") && !info.get("url").isJsonNull() ? info.get("url").getAsString() : null;
            if (url != null && !url.isEmpty() && !"about:blank".equals(url)) {
                sendBrowserCommand("Target.closeTarget", Map.of("targetId", newTargetId));
                if (ServerBrowserConfig.get().isDomainBlocked(url)) {
                    return;
                }
                LOGGER.info("[ServerBrowser] Intercepted new tab from screen #{}: url={}, closing new target {}",
                    this.screenId, url, newTargetId);
                final String targetUrl = url;
                CompletableFuture.runAsync(() -> {
                    try {
                        parentSession.navigateAndCapture(targetUrl, parentSession.getCurrentWidth(), parentSession.getCurrentHeight());
                    } catch (Exception e) {
                        LOGGER.warn("Failed to navigate parent session for screen #{}: {}", this.screenId, e.getMessage());
                    }
                });
            }
        }

        void stop(boolean deleteProfileDir) {
            WebSocket ws = this.browserControlWs;
            Process proc = this.process;

            if (proc != null && proc.isAlive() && ws != null) {
                try {
                    sendBrowserCommand("Browser.close", Map.of()).get(1500, TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {}
            }

            this.browserControlWs = null;
            if (ws != null) {
                try {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "Stopping").get(500, TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {}
            }
            cancelPendingBrowserResponses();

            if (proc != null) {
                try {
                    if (!proc.waitFor(3000, TimeUnit.MILLISECONDS)) {
                        proc.destroy();
                        if (!proc.waitFor(1000, TimeUnit.MILLISECONDS)) {
                            proc.destroyForcibly();
                            proc.waitFor(1000, TimeUnit.MILLISECONDS);
                        }
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    proc.destroyForcibly();
                }
                this.process = null;
            }
            this.activePort = 0;

            if ((deleteProfileDir || !this.persistent) && this.profileDir != null) {
                deleteDirWithRetry(this.profileDir);
            }
        }
    }

    /**
     * スクリーン専用のタブセッションを取得（ディスプレイごとの独立 Chromium プロセス・専用プロフィール）
     */
    public TabSession getOrCreateSession(int screenId, String initialUrl, int width, int height) throws Exception {
        ServerBrowserConfig config = ServerBrowserConfig.get();
        return getOrCreateSession(screenId, initialUrl, width, height, config.defaultQuality, config.defaultFps, config.defaultScale);
    }

    public TabSession getOrCreateSession(int screenId, String initialUrl, int width, int height, int quality, int fps, double scale) throws Exception {
        return getOrCreateSessionInternal(screenId, initialUrl, width, height, quality, fps, scale, true);
    }

    private TabSession getOrCreateSessionInternal(
            int screenId,
            String initialUrl,
            int width,
            int height,
            int quality,
            int fps,
            double scale,
            boolean navigateAfterConnect) throws Exception {
        if (this.stopping) {
            throw new IllegalStateException("CdpBrowserEngine is stopping");
        }
        awaitPendingCleanup(screenId);
        if (this.stopping) {
            throw new IllegalStateException("CdpBrowserEngine is stopping");
        }

        Object lock = screenLocks.computeIfAbsent(screenId, k -> new Object());
        String targetUrl = (initialUrl != null && !initialUrl.isEmpty()) ? formatUrl(initialUrl) : "https://www.google.com";
        double safeScale = Math.max(0.001, scale);
        int renderW = Math.max(16, Math.min(16384, (int) Math.round(width * safeScale)));
        int renderH = Math.max(16, Math.min(16384, (int) Math.round(height * safeScale)));

        synchronized (lock) {
            if (this.stopping) {
                throw new IllegalStateException("CdpBrowserEngine is stopping");
            }
            long gen = lifecycleGeneration.get();

            TabSession existingSession = screenTabs.get(screenId);
            ScreenBrowser existingBrowser = screenBrowsers.get(screenId);
            if (existingSession != null && existingSession.isAlive() && existingBrowser != null && existingBrowser.isAlive()) {
                return existingSession;
            }

            if (existingSession != null) {
                screenTabs.remove(screenId, existingSession);
                existingSession.close();
            }

            ScreenBrowser browser = existingBrowser;
            if (browser == null || !browser.isAlive()) {
                if (browser != null) {
                    screenBrowsers.remove(screenId, browser);
                    browser.stop(false);
                }
                Path root = this.profilesRootDir;
                boolean persistent = ServerBrowserConfig.get().persistBrowserData && root != null;
                Path profileDir = persistent
                    ? root.resolve("screen_" + screenId)
                    : Files.createTempDirectory("mc_chrome_cdp_screen_" + screenId + "_");
                browser = new ScreenBrowser(screenId, profileDir, persistent);
                browser.start();
                screenBrowsers.put(screenId, browser);
                if (this.stopping || lifecycleGeneration.get() != gen) {
                    screenBrowsers.remove(screenId, browser);
                    browser.stop(false);
                    throw new IllegalStateException("CdpBrowserEngine stopped during launch");
                }
            }

            TargetEndpoint endpoint = browser.acquirePageTarget(renderW, renderH);
            LOGGER.info("Created isolated session for screen #{} (persistent={}): targetId={}, ws={}",
                screenId, browser.persistent, endpoint.targetId(), endpoint.wsUrl());

            TabSession newSession = new TabSession(screenId, null, endpoint.targetId(), endpoint.wsUrl(), targetUrl, quality, fps, safeScale);
            newSession.connect(width, height);
            screenTabs.put(screenId, newSession);
            if (this.stopping || lifecycleGeneration.get() != gen) {
                screenTabs.remove(screenId, newSession);
                newSession.close();
                screenBrowsers.remove(screenId, browser);
                browser.stop(false);
                throw new IllegalStateException("CdpBrowserEngine stopped during connect");
            }

            if (navigateAfterConnect && targetUrl != null && !targetUrl.isEmpty()) {
                newSession.navigateAndCapture(targetUrl, width, height);
            }
            return newSession;
        }
    }

    public void closeTab(int screenId) {
        Object lock = screenLocks.computeIfAbsent(screenId, k -> new Object());
        synchronized (lock) {
            TabSession session = screenTabs.remove(screenId);
            if (session != null) {
                session.close();
            }
            ScreenBrowser browser = screenBrowsers.remove(screenId);
            if (browser != null) {
                browser.stop(false);
            }
        }
    }

    public void closeTabAndDeleteProfile(int screenId) {
        final TabSession session;
        final ScreenBrowser browser;
        final Path profileDir;
        Object lock = screenLocks.computeIfAbsent(screenId, k -> new Object());
        synchronized (lock) {
            session = screenTabs.remove(screenId);
            browser = screenBrowsers.remove(screenId);
            profileDir = browser != null ? browser.profileDir : getProfileDir(screenId);
        }
        if (session != null) {
            session.close();
        }

        pendingCleanups.compute(screenId, (id, existing) -> {
            CompletableFuture<Void> prev = existing != null ? existing : CompletableFuture.completedFuture(null);
            return prev.handle((ignored, err) -> null).thenRunAsync(() -> {
                try {
                    if (browser != null) {
                        browser.stop(true);
                    }
                    if (profileDir != null) {
                        deleteDirWithRetry(profileDir);
                    }
                } catch (Exception e) {
                    LOGGER.warn("Failed to delete profile directory for screen #{}: {}", screenId, e.getMessage());
                }
            });
        });
    }

    public void deleteScreenProfile(int screenId) {
        awaitPendingCleanup(screenId);
        Object lock = screenLocks.computeIfAbsent(screenId, k -> new Object());
        synchronized (lock) {
            TabSession session = screenTabs.remove(screenId);
            if (session != null) {
                session.close();
            }
            ScreenBrowser browser = screenBrowsers.remove(screenId);
            if (browser != null) {
                browser.stop(true);
            }
            Path profileDir = getProfileDir(screenId);
            if (profileDir != null && Files.exists(profileDir)) {
                deleteDirWithRetry(profileDir);
            }
        }
    }

    /**
     * ブラウザ側で現在実際に開いている最新 URL（window.location.href）を取得
     */
    public String getActiveUrl(int screenId) {
        TabSession session = screenTabs.get(screenId);
        if (session != null && session.isAlive()) {
            return session.fetchCurrentLocationUrl();
        }
        return null;
    }

    public void updateScreenSettings(int screenId, int baseWidth, int baseHeight, int quality, int fps, double scale) {
        TabSession session = screenTabs.get(screenId);
        if (session != null && session.isAlive()) {
            session.updateSettings(baseWidth, baseHeight, quality, fps, scale);
        }
    }

    public void dispatchMouseMove(int screenId, int x, int y) {
        TabSession session = screenTabs.get(screenId);
        if (session != null && session.isAlive()) {
            session.dispatchMouseMove(x, y);
        }
    }

    public void dispatchMouseDrag(int screenId, int x, int y) {
        TabSession session = screenTabs.get(screenId);
        if (session != null && session.isAlive()) {
            session.dispatchMouseDrag(x, y);
        }
    }

    public void dispatchMousePress(int screenId, int x, int y) {
        TabSession session = screenTabs.get(screenId);
        if (session != null && session.isAlive()) {
            session.dispatchMousePress(x, y);
        }
    }

    public void dispatchMouseRelease(int screenId, int x, int y) {
        TabSession session = screenTabs.get(screenId);
        if (session != null && session.isAlive()) {
            session.dispatchMouseRelease(x, y);
        }
    }

    @Override
    public BufferedImage renderPage(String target, int width, int height, int scrollY) throws Exception {
        return renderPageForScreen(1, target, width, height, scrollY);
    }

    public BufferedImage renderPageForScreen(int screenId, String target, int width, int height, int scrollY) throws Exception {
        ServerBrowserConfig config = ServerBrowserConfig.get();
        TabSession session = getOrCreateSessionInternal(
            screenId, target, width, height, config.defaultQuality, config.defaultFps, config.defaultScale, false
        );
        return session.navigateAndCapture(target, width, height);
    }

    public BufferedImage renderPageForScreen(int screenId, String target, int width, int height, int quality, int fps, double scale, int scrollY) throws Exception {
        TabSession session = getOrCreateSessionInternal(screenId, target, width, height, quality, fps, scale, false);
        session.updateSettings(width, height, quality, fps, scale);
        return session.navigateAndCapture(target, width, height);
    }

    public void openTab(int screenId, String initialUrl, int width, int height, int quality, int fps, double scale) {
        try {
            TabSession session = getOrCreateSessionInternal(screenId, initialUrl, width, height, quality, fps, scale, false);
            session.updateSettings(width, height, quality, fps, scale);
            if (initialUrl != null && !initialUrl.isEmpty()) {
                session.navigateAndCapture(initialUrl, width, height);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to open tab for screen #{}: {}", screenId, e.getMessage());
        }
    }

    public BufferedImage performClickForScreen(int screenId, int x, int y, int clickCount, int width, int height) throws Exception {
        TabSession session = getOrCreateSession(screenId, null, width, height);
        return session.performClick(x, y, clickCount, width, height);
    }

    public BufferedImage performClickForScreen(int screenId, int x, int y, int clickCount, int width, int height, int quality, int fps, double scale, String fallbackUrl) throws Exception {
        TabSession session = getOrCreateSession(screenId, fallbackUrl, width, height, quality, fps, scale);
        return session.performClick(x, y, clickCount, width, height);
    }

    public BufferedImage performRightClickForScreen(int screenId, int x, int y, int width, int height) throws Exception {
        TabSession session = getOrCreateSession(screenId, null, width, height);
        return session.performRightClick(x, y, width, height);
    }

    public BufferedImage performRightClickForScreen(int screenId, int x, int y, int width, int height, int quality, int fps, double scale, String fallbackUrl) throws Exception {
        TabSession session = getOrCreateSession(screenId, fallbackUrl, width, height, quality, fps, scale);
        return session.performRightClick(x, y, width, height);
    }

    public BufferedImage performTextInputForScreen(int screenId, String text, boolean pressEnter, int width, int height) throws Exception {
        TabSession session = getOrCreateSession(screenId, null, width, height);
        return session.performTextInput(text, pressEnter, width, height);
    }

    public BufferedImage performTextInputForScreen(int screenId, String text, boolean pressEnter, int width, int height, int quality, int fps, double scale, String fallbackUrl) throws Exception {
        TabSession session = getOrCreateSession(screenId, fallbackUrl, width, height, quality, fps, scale);
        return session.performTextInput(text, pressEnter, width, height);
    }

    public BufferedImage performKeyPressForScreen(int screenId, String key, int keyCode, int width, int height) throws Exception {
        TabSession session = getOrCreateSession(screenId, null, width, height);
        return session.performKeyPress(key, keyCode, width, height);
    }

    public BufferedImage performKeyPressForScreen(int screenId, String key, int keyCode, int width, int height, int quality, int fps, double scale, String fallbackUrl) throws Exception {
        TabSession session = getOrCreateSession(screenId, fallbackUrl, width, height, quality, fps, scale);
        return session.performKeyPress(key, keyCode, width, height);
    }

    public BufferedImage performBackspaceForScreen(int screenId, int count, int width, int height) throws Exception {
        TabSession session = getOrCreateSession(screenId, null, width, height);
        return session.performBackspace(count, width, height);
    }

    public BufferedImage performBackspaceForScreen(int screenId, int count, int width, int height, int quality, int fps, double scale, String fallbackUrl) throws Exception {
        TabSession session = getOrCreateSession(screenId, fallbackUrl, width, height, quality, fps, scale);
        return session.performBackspace(count, width, height);
    }

    public BufferedImage performScrollForScreen(int screenId, int x, int y, int deltaY, int width, int height) throws Exception {
        TabSession session = getOrCreateSession(screenId, null, width, height);
        return session.performScroll(x, y, deltaY, width, height);
    }

    public BufferedImage performScrollForScreen(int screenId, int x, int y, int deltaY, int width, int height, int quality, int fps, double scale, String fallbackUrl) throws Exception {
        TabSession session = getOrCreateSession(screenId, fallbackUrl, width, height, quality, fps, scale);
        return session.performScroll(x, y, deltaY, width, height);
    }

    public BufferedImage performScrollForScreen(int screenId, int deltaY, int width, int height) throws Exception {
        return performScrollForScreen(screenId, width / 2, height / 2, deltaY, width, height);
    }

    public BufferedImage performBackForScreen(int screenId, int width, int height) throws Exception {
        TabSession session = getOrCreateSession(screenId, null, width, height);
        return session.performBack(width, height);
    }

    public BufferedImage performForwardForScreen(int screenId, int width, int height) throws Exception {
        TabSession session = getOrCreateSession(screenId, null, width, height);
        return session.performForward(width, height);
    }

    public BufferedImage performReloadForScreen(int screenId, int width, int height) throws Exception {
        TabSession session = getOrCreateSession(screenId, null, width, height);
        return session.performReload(width, height);
    }

    public BufferedImage captureScreenshotForScreen(int screenId, int width, int height) throws Exception {
        TabSession session = screenTabs.get(screenId);
        if (session != null && session.isAlive()) {
            return session.captureScreenshot(width, height);
        }
        return null;
    }

    public void stop() {
        this.stopping = true;
        this.lifecycleGeneration.incrementAndGet();
        try {
            List<TabSession> tabs = new ArrayList<>();
            for (Integer sid : new ArrayList<>(screenTabs.keySet())) {
                TabSession session = screenTabs.remove(sid);
                if (session != null) {
                    tabs.add(session);
                }
            }
            for (TabSession session : tabs) {
                session.close();
            }

            List<ScreenBrowser> browsers = new ArrayList<>();
            for (Integer sid : new ArrayList<>(screenBrowsers.keySet())) {
                ScreenBrowser browser = screenBrowsers.remove(sid);
                if (browser != null) {
                    browsers.add(browser);
                }
            }

            if (!browsers.isEmpty()) {
                List<CompletableFuture<Void>> stopFutures = new ArrayList<>(browsers.size());
                for (ScreenBrowser browser : browsers) {
                    stopFutures.add(CompletableFuture.runAsync(() -> browser.stop(false)));
                }
                try {
                    CompletableFuture.allOf(stopFutures.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }

            List<CompletableFuture<Void>> cleanups = new ArrayList<>(pendingCleanups.values());
            if (!cleanups.isEmpty()) {
                try {
                    CompletableFuture.allOf(cleanups.toArray(CompletableFuture[]::new)).get(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }
            pendingCleanups.clear();
            this.profilesRootDir = null;
        } finally {
            this.stopping = false;
        }
    }

    private static void deleteDirWithRetry(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            deleteDirRecursively(dir.toFile());
            if (!Files.exists(dir)) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static void deleteDirRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteDirRecursively(child);
                }
            }
        }
        file.delete();
    }

    public static boolean isUrl(String input) {
        if (input == null) return false;
        String trimmed = input.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("about:") || trimmed.startsWith("chrome://")) {
            return true;
        }
        return trimmed.contains(".") && !trimmed.contains(" ") && !trimmed.startsWith("?");
    }

    public static String formatUrl(String input) {
        if (input == null || input.trim().isEmpty()) {
            return "https://www.google.com";
        }
        String trimmed = input.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("about:") || trimmed.startsWith("chrome://")) {
            return trimmed;
        }
        if (trimmed.contains(".") && !trimmed.contains(" ") && !trimmed.startsWith("?")) {
            return "https://" + trimmed;
        }
        // 日本語正規 Google 検索 (hl=ja を付与してボット判定を回避)
        return "https://www.google.co.jp/search?hl=ja&q=" + java.net.URLEncoder.encode(trimmed, StandardCharsets.UTF_8);
    }

    @Override
    public String getEngineName() {
        return engineName != null ? engineName : "Chromium (Multi-Tab CDP Real Browser)";
    }

    @Override
    public boolean isAvailable() {
        return executablePath != null && new File(executablePath).exists();
    }

    private static String buildCommandJson(int id, String method, Map<String, Object> params) {
        StringBuilder json = new StringBuilder(128);
        json.append("{\"id\":").append(id).append(",\"method\":\"").append(escapeJson(method)).append("\"");
        if (params != null && !params.isEmpty()) {
            json.append(",\"params\":{");
            boolean first = true;
            for (Map.Entry<String, Object> entry : params.entrySet()) {
                if (!first) json.append(",");
                json.append("\"").append(escapeJson(entry.getKey())).append("\":");
                Object val = entry.getValue();
                if (val instanceof String s) {
                    json.append("\"").append(escapeJson(s)).append("\"");
                } else if (val instanceof Number || val instanceof Boolean) {
                    json.append(val);
                } else if (val == null) {
                    json.append("null");
                } else {
                    json.append("\"").append(escapeJson(String.valueOf(val))).append("\"");
                }
                first = false;
            }
            json.append("}");
        }
        json.append("}");
        return json.toString();
    }

    /**
     * CDP レスポンスのルートレベル "id" のみを正確に取得（イベント内のネスト id 誤爆を防止）
     */
    private static Integer extractRootResponseId(String json) {
        if (json == null || json.isEmpty()) return null;
        // イベントメッセージは "method" を持ち、ルート "id" を持たない
        if (json.startsWith("{\"method\":")) {
            return null;
        }
        try {
            // 巨大データ（captureScreenshot 等）の高速パース: 先頭付近に {"id":123, が来る標準形式を先にチェック
            if (json.startsWith("{\"id\":")) {
                int i = 6;
                while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
                int start = i;
                while (i < json.length() && Character.isDigit(json.charAt(i))) i++;
                if (i > start) {
                    return Integer.parseInt(json.substring(start, i));
                }
            }
            JsonElement parsed = JsonParser.parseString(json);
            if (parsed.isJsonObject()) {
                JsonObject obj = parsed.getAsJsonObject();
                if (obj.has("id") && obj.get("id").isJsonPrimitive()) {
                    return obj.get("id").getAsInt();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * スクリーン専用の独立したタブセッション（専用メモリ空間 / 独立 BrowserContext）
     */
    public class TabSession {
        private final int screenId;
        private final String browserContextId;
        private final String targetId;
        private final String wsUrl;
        private volatile String currentUrl;

        private volatile WebSocket webSocket;
        private final Object sendLock = new Object();
        private CompletableFuture<WebSocket> sendChain = CompletableFuture.completedFuture(null);
        private final AtomicInteger nextId = new AtomicInteger(1);
        private final Map<Integer, CompletableFuture<String>> pendingResponses = new ConcurrentHashMap<>();
        private final StringBuilder messageBuffer = new StringBuilder();
        private volatile boolean connected = false;
        private volatile boolean screencastActive = false;
        private volatile long lastScreencastFrameTime = 0;
        private final AtomicBoolean isProcessingFrame = new AtomicBoolean(false);
        private record PendingFrame(int sessionId, String base64) {}
        private final AtomicReference<PendingFrame> latestPendingFrame = new AtomicReference<>(null);

        // 画面個別設定（FPS、JPEG品質、解像度スケール）
        private volatile int currentWidth = 128;
        private volatile int currentHeight = 128;
        private volatile int targetFps = 60;
        private volatile int targetQuality = 75;
        private volatile double scale = 1.0;
        private volatile boolean audioCaptureEnabled = false;

        public TabSession(int screenId, String browserContextId, String targetId, String wsUrl, String currentUrl) {
            this(screenId, browserContextId, targetId, wsUrl, currentUrl, 75, 60, 1.0);
        }

        public TabSession(int screenId, String browserContextId, String targetId, String wsUrl, String currentUrl, int quality, int fps, double scale) {
            this.screenId = screenId;
            this.browserContextId = browserContextId;
            this.targetId = targetId;
            this.wsUrl = wsUrl;
            this.currentUrl = currentUrl;
            this.targetQuality = Math.max(1, Math.min(100, quality));
            this.targetFps = Math.max(1, Math.min(120, fps));
            this.scale = Math.max(0.001, scale);
        }

        public int getScreenId() { return screenId; }
        public String getBrowserContextId() { return browserContextId; }
        public String getTargetId() { return targetId; }
        public int getCurrentWidth() { return currentWidth; }
        public int getCurrentHeight() { return currentHeight; }
        public boolean isAlive() { return connected && webSocket != null; }

        public void connect(int width, int height) throws Exception {
            messageBuffer.setLength(0);
            synchronized (sendLock) {
                sendChain = CompletableFuture.completedFuture(null);
            }

            webSocket = sharedHttpClient.newWebSocketBuilder()
                .buildAsync(URI.create(wsUrl), new WebSocketListener())
                .get(5, TimeUnit.SECONDS);

            sendCommand("Page.enable", Map.of()).get(3, TimeUnit.SECONDS);
            sendCommand("Runtime.enable", Map.of()).get(3, TimeUnit.SECONDS);
            sendCommand("Runtime.addBinding", Map.of("name", "__sbAudioChunk")).get(2, TimeUnit.SECONDS);
            boolean initialAudioEnabled = AudioBridge.isAvailable() && ServerBrowserConfig.get().enableAudio;
            this.audioCaptureEnabled = initialAudioEnabled;

            // ステルススクリプト & フルスクリーン/新規タブ横取りスクリプト注入
            StringBuilder scriptBuilder = new StringBuilder();
            if (ServerBrowserConfig.get().enableStealthMode) {
                scriptBuilder.append("Object.defineProperty(navigator, 'webdriver', { get: () => false });\n")
                    .append("window.chrome = { runtime: {}, app: {}, csi: () => {}, loadTimes: () => {} };\n")
                    .append("Object.defineProperty(navigator, 'languages', { get: () => ['ja-JP', 'ja', 'en-US', 'en'] });\n")
                    .append("Object.defineProperty(navigator, 'plugins', { get: () => [1, 2, 3, 4, 5] });\n");
            }
            scriptBuilder.append("(function() {\n")
                .append("    let currentFsElem = null;\n")
                .append("    const fsStyle = document.createElement('style');\n")
                .append("    fsStyle.id = '__sb_fs__';\n")
                .append("    fsStyle.textContent = '.__sb_fullscreen__ { position: fixed !important; top: 0 !important; left: 0 !important; width: 100vw !important; height: 100vh !important; max-width: 100vw !important; max-height: 100vh !important; z-index: 2147483647 !important; margin: 0 !important; padding: 0 !important; background: #000 !important; } ' +\n")
                .append("        '.__sb_fullscreen__ video { position: absolute !important; top: 0 !important; left: 0 !important; width: 100vw !important; height: 100vh !important; max-width: 100vw !important; max-height: 100vh !important; object-fit: contain !important; }';\n")
                .append("    function ensureStyle() { if (!document.getElementById('__sb_fs__') && document.head) document.head.appendChild(fsStyle); }\n")
                .append("    const notifyFs = function() {\n")
                .append("        document.dispatchEvent(new Event('fullscreenchange', { bubbles: true }));\n")
                .append("        document.dispatchEvent(new Event('webkitfullscreenchange', { bubbles: true }));\n")
                .append("        window.dispatchEvent(new Event('resize'));\n")
                .append("        setTimeout(() => window.dispatchEvent(new Event('resize')), 100);\n")
                .append("    };\n")
                .append("    const exitFs = function() {\n")
                .append("        if (currentFsElem) {\n")
                .append("            currentFsElem.classList.remove('__sb_fullscreen__');\n")
                .append("            currentFsElem = null;\n")
                .append("            notifyFs();\n")
                .append("        }\n")
                .append("        return Promise.resolve();\n")
                .append("    };\n")
                .append("    Element.prototype.requestFullscreen = function() {\n")
                .append("        ensureStyle();\n")
                .append("        if (currentFsElem) currentFsElem.classList.remove('__sb_fullscreen__');\n")
                .append("        currentFsElem = this;\n")
                .append("        this.classList.add('__sb_fullscreen__');\n")
                .append("        notifyFs();\n")
                .append("        return Promise.resolve();\n")
                .append("    };\n")
                .append("    Element.prototype.webkitRequestFullscreen = Element.prototype.requestFullscreen;\n")
                .append("    document.exitFullscreen = exitFs;\n")
                .append("    document.webkitExitFullscreen = exitFs;\n")
                .append("    try {\n")
                .append("        Object.defineProperty(document, 'fullscreenElement', { get: () => currentFsElem, configurable: true });\n")
                .append("        Object.defineProperty(document, 'webkitFullscreenElement', { get: () => currentFsElem, configurable: true });\n")
                .append("        Object.defineProperty(document, 'fullscreenEnabled', { get: () => true, configurable: true });\n")
                .append("        Object.defineProperty(document, 'webkitFullscreenEnabled', { get: () => true, configurable: true });\n")
                .append("    } catch(e) {}\n")
                .append("    window.addEventListener('keydown', (e) => { if (e.key === 'Escape' && currentFsElem) exitFs(); }, true);\n")
                .append("    window.open = function(url, target, features) {\n")
                .append("        if (url && typeof url === 'string') {\n")
                .append("            const trimmed = url.trim();\n")
                .append("            if (trimmed && trimmed !== 'about:blank' && !trimmed.startsWith('javascript:')) {\n")
                .append("                window.location.href = trimmed;\n")
                .append("                return window;\n")
                .append("            }\n")
                .append("        }\n")
                .append("        return window;\n")
                .append("    };\n")
                .append("    function fixTarget(el) {\n")
                .append("        if (!el) return;\n")
                .append("        const t = el.getAttribute('target');\n")
                .append("        if (t && t.toLowerCase() !== '_self') {\n")
                .append("            el.setAttribute('target', '_self');\n")
                .append("        }\n")
                .append("        if (el.target && el.target.toLowerCase() !== '_self') {\n")
                .append("            el.target = '_self';\n")
                .append("        }\n")
                .append("    }\n")
                .append("    document.addEventListener('click', function(e) {\n")
                .append("        let el = e.target;\n")
                .append("        while (el && el !== document) {\n")
                .append("            if (el.tagName === 'A' || el.tagName === 'AREA' || el.tagName === 'FORM') {\n")
                .append("                fixTarget(el);\n")
                .append("                break;\n")
                .append("            }\n")
                .append("            el = el.parentElement;\n")
                .append("        }\n")
                .append("    }, true);\n")
                .append("    document.addEventListener('auxclick', function(e) {\n")
                .append("        let el = e.target;\n")
                .append("        while (el && el !== document) {\n")
                .append("            if (el.tagName === 'A' && el.href) {\n")
                .append("                e.preventDefault();\n")
                .append("                fixTarget(el);\n")
                .append("                window.location.href = el.href;\n")
                .append("                break;\n")
                .append("            }\n")
                .append("            el = el.parentElement;\n")
                .append("        }\n")
                .append("    }, true);\n")
                .append("    document.addEventListener('submit', function(e) {\n")
                .append("        if (e.target && e.target.tagName === 'FORM') {\n")
                .append("            fixTarget(e.target);\n")
                .append("        }\n")
                .append("    }, true);\n")
                .append("    const tabObserver = new MutationObserver(function(mutations) {\n")
                .append("        for (let i = 0; i < mutations.length; i++) {\n")
                .append("            const m = mutations[i];\n")
                .append("            if (m.type === 'attributes' && m.attributeName === 'target') {\n")
                .append("                fixTarget(m.target);\n")
                .append("            } else if (m.type === 'childList') {\n")
                .append("                for (let j = 0; j < m.addedNodes.length; j++) {\n")
                .append("                    const node = m.addedNodes[j];\n")
                .append("                    if (node.nodeType === 1) {\n")
                .append("                        if (node.tagName === 'A' || node.tagName === 'FORM') fixTarget(node);\n")
                .append("                        if (node.querySelectorAll) {\n")
                .append("                            const targets = node.querySelectorAll('a[target], form[target]');\n")
                .append("                            for (let k = 0; k < targets.length; k++) fixTarget(targets[k]);\n")
                .append("                        }\n")
                .append("                    }\n")
                .append("                }\n")
                .append("            }\n")
                .append("        }\n")
                .append("    });\n")
                .append("    function initTabObserver() {\n")
                .append("        if (document.documentElement) {\n")
                .append("            tabObserver.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['target'] });\n")
                .append("            const existing = document.querySelectorAll('a[target], form[target]');\n")
                .append("            for (let i = 0; i < existing.length; i++) fixTarget(existing[i]);\n")
                .append("        }\n")
                .append("    }\n")
                .append("    if (document.readyState === 'loading') {\n")
                .append("        document.addEventListener('DOMContentLoaded', initTabObserver);\n")
                .append("    } else {\n")
                .append("        initTabObserver();\n")
                .append("    }\n")
                .append("})();\n")
                // Web Audio API リアルタイム音声キャプチャ (CSP非依存 Runtime.addBinding 経由、サイト例外を完全隔離)
                .append("try {\n")
                .append("(function() {\n")
                .append("    if (typeof window.__sbAudioEnabled === 'undefined') {\n")
                .append("        window.__sbAudioEnabled = ").append(initialAudioEnabled).append(";\n")
                .append("    }\n")
                .append("    let ctx = null;\n")
                .append("    let proc = null;\n")
                .append("    let zero = null;\n")
                .append("    const hooked = new WeakSet();\n")
                .append("    let silentChunks = 0;\n")
                .append("    let monoScratch = null;\n")
                .append("    let resampledScratch = null;\n")
                .append("    function ensureGraph() {\n")
                .append("        if (ctx) return;\n")
                .append("        const AudioCtx = window.AudioContext || window.webkitAudioContext;\n")
                .append("        if (!AudioCtx) return;\n")
                .append("        ctx = new AudioCtx({ sampleRate: 48000 });\n")
                .append("        proc = ctx.createScriptProcessor(2048, 2, 1);\n")
                .append("        zero = ctx.createGain();\n")
                .append("        zero.gain.value = 0;\n")
                .append("        proc.onaudioprocess = function(ev) {\n")
                .append("            if (!window.__sbAudioEnabled || typeof window.__sbAudioChunk !== 'function') return;\n")
                .append("            const inBuf = ev.inputBuffer;\n")
                .append("            const len = inBuf.length;\n")
                .append("            if (!len) return;\n")
                .append("            if (!monoScratch || monoScratch.length !== len) monoScratch = new Float32Array(len);\n")
                .append("            const ch0 = inBuf.getChannelData(0);\n")
                .append("            if (inBuf.numberOfChannels >= 2) {\n")
                .append("                const ch1 = inBuf.getChannelData(1);\n")
                .append("                for (let i = 0; i < len; i++) monoScratch[i] = 0.5 * (ch0[i] + ch1[i]);\n")
                .append("            } else {\n")
                .append("                monoScratch.set(ch0);\n")
                .append("            }\n")
                .append("            let maxAbs = 0;\n")
                .append("            for (let i = 0; i < len; i++) {\n")
                .append("                const a = monoScratch[i] < 0 ? -monoScratch[i] : monoScratch[i];\n")
                .append("                if (a > maxAbs) maxAbs = a;\n")
                .append("            }\n")
                .append("            if (maxAbs < 0.0005) {\n")
                .append("                silentChunks++;\n")
                .append("                if (silentChunks > 6) return;\n")
                .append("            } else {\n")
                .append("                silentChunks = 0;\n")
                .append("            }\n")
                .append("            let srcSamples = monoScratch;\n")
                .append("            let outLen = len;\n")
                .append("            const actualSr = ctx.sampleRate || 48000;\n")
                .append("            if (actualSr !== 48000) {\n")
                .append("                outLen = Math.max(1, Math.round(len * 48000 / actualSr));\n")
                .append("                if (!resampledScratch || resampledScratch.length !== outLen) resampledScratch = new Float32Array(outLen);\n")
                .append("                const ratio = (len - 1) / Math.max(1, outLen - 1);\n")
                .append("                for (let i = 0; i < outLen; i++) {\n")
                .append("                    const pos = i * ratio;\n")
                .append("                    const idx = Math.floor(pos);\n")
                .append("                    const frac = pos - idx;\n")
                .append("                    const s0 = monoScratch[idx];\n")
                .append("                    const s1 = (idx + 1 < len) ? monoScratch[idx + 1] : s0;\n")
                .append("                    resampledScratch[i] = s0 + (s1 - s0) * frac;\n")
                .append("                }\n")
                .append("                srcSamples = resampledScratch;\n")
                .append("            }\n")
                .append("            const bytes = new Uint8Array(outLen * 2);\n")
                .append("            for (let i = 0; i < outLen; i++) {\n")
                .append("                let v = srcSamples[i];\n")
                .append("                if (v > 1) v = 1;\n")
                .append("                else if (v < -1) v = -1;\n")
                .append("                const s = v < 0 ? Math.round(v * 32768) : Math.round(v * 32767);\n")
                .append("                bytes[i * 2] = s & 0xff;\n")
                .append("                bytes[i * 2 + 1] = (s >> 8) & 0xff;\n")
                .append("            }\n")
                .append("            let bin = '';\n")
                .append("            const chunk = 0x8000;\n")
                .append("            for (let i = 0; i < bytes.length; i += chunk) {\n")
                .append("                bin += String.fromCharCode.apply(null, bytes.subarray(i, Math.min(i + chunk, bytes.length)));\n")
                .append("            }\n")
                .append("            window.__sbAudioChunk(btoa(bin));\n")
                .append("        };\n")
                .append("        proc.connect(zero);\n")
                .append("        zero.connect(ctx.destination);\n")
                .append("    }\n")
                .append("    function hookMedia(el) {\n")
                .append("        if (!el || hooked.has(el)) return;\n")
                .append("        const src = el.currentSrc || el.src || '';\n")
                .append("        if (!src && !el.srcObject) return;\n")
                .append("        ensureGraph();\n")
                .append("        if (!ctx || !proc) return;\n")
                .append("        if (ctx.state === 'suspended') {\n")
                .append("            ctx.resume().catch(function() {});\n")
                .append("        }\n")
                .append("        let sameOrigin = src.startsWith('blob:') || src.startsWith('data:') || Boolean(el.crossOrigin) || Boolean(el.srcObject);\n")
                .append("        if (!sameOrigin && src) {\n")
                .append("            try { sameOrigin = new URL(src, window.location.href).origin === window.location.origin; } catch (_) {}\n")
                .append("        }\n")
                .append("        if (sameOrigin && !el.srcObject) {\n")
                .append("            try {\n")
                .append("                const node = ctx.createMediaElementSource(el);\n")
                .append("                node.connect(proc);\n")
                .append("                hooked.add(el);\n")
                .append("                return;\n")
                .append("            } catch (_) {}\n")
                .append("        }\n")
                .append("        try {\n")
                .append("            const stream = el.captureStream ? el.captureStream() : (el.mozCaptureStream ? el.mozCaptureStream() : null);\n")
                .append("            if (stream && stream.getAudioTracks && stream.getAudioTracks().length > 0) {\n")
                .append("                const node = ctx.createMediaStreamSource(stream);\n")
                .append("                node.connect(proc);\n")
                .append("                hooked.add(el);\n")
                .append("            }\n")
                .append("        } catch (_) {}\n")
                .append("    }\n")
                .append("    function scanMedia() {\n")
                .append("        try {\n")
                .append("            if (!window.__sbAudioEnabled) return;\n")
                .append("            const list = document.querySelectorAll('video, audio');\n")
                .append("            for (let i = 0; i < list.length; i++) {\n")
                .append("                if (!list[i].paused) hookMedia(list[i]);\n")
                .append("            }\n")
                .append("        } catch (_) {}\n")
                .append("    }\n")
                .append("    window.__sbScanAudio = scanMedia;\n")
                .append("    const origPlay = HTMLMediaElement.prototype.play;\n")
                .append("    if (origPlay) {\n")
                .append("        HTMLMediaElement.prototype.play = function() {\n")
                .append("            try {\n")
                .append("                if (window.__sbAudioEnabled) {\n")
                .append("                    hookMedia(this);\n")
                .append("                    if (ctx && ctx.state === 'suspended') ctx.resume().catch(function() {});\n")
                .append("                }\n")
                .append("            } catch (_) {}\n")
                .append("            return origPlay.apply(this, arguments);\n")
                .append("        };\n")
                .append("    }\n")
                .append("    ['play', 'playing', 'loadeddata'].forEach(function(evt) {\n")
                .append("        document.addEventListener(evt, function(e) {\n")
                .append("            try {\n")
                .append("                if (window.__sbAudioEnabled && e.target && typeof HTMLMediaElement !== 'undefined' && e.target instanceof HTMLMediaElement) {\n")
                .append("                    hookMedia(e.target);\n")
                .append("                }\n")
                .append("            } catch (_) {}\n")
                .append("        }, true);\n")
                .append("    });\n")
                .append("    setInterval(scanMedia, 1500);\n")
                .append("})();\n")
                .append("} catch(e) {}");
            sendCommand("Page.addScriptToEvaluateOnNewDocument", Map.of("source", scriptBuilder.toString())).get(2, TimeUnit.SECONDS);

            // 解像度設定（指定された解像度スケールを初期から正確に反映）
            int renderW = Math.max(16, Math.min(16384, (int) Math.round(width * this.scale)));
            int renderH = Math.max(16, Math.min(16384, (int) Math.round(height * this.scale)));
            this.currentWidth = renderW;
            this.currentHeight = renderH;

            Map<String, Object> metrics = new HashMap<>();
            metrics.put("width", renderW);
            metrics.put("height", renderH);
            metrics.put("deviceScaleFactor", 1);
            metrics.put("mobile", false);
            sendCommand("Emulation.setDeviceMetricsOverride", metrics).get(2, TimeUnit.SECONDS);

            connected = true;

            // 超高速 GPU Screencast ストリーミング開始
            startScreencast(renderW, renderH, this.targetQuality, this.targetFps);
        }

        public CompletableFuture<String> sendCommand(String method, Map<String, Object> params) {
            int id = nextId.getAndIncrement();
            CompletableFuture<String> future = new CompletableFuture<>();
            pendingResponses.put(id, future);
            String payload = buildCommandJson(id, method, params);

            WebSocket ws = webSocket;
            if (ws == null) {
                pendingResponses.remove(id);
                future.completeExceptionally(new IllegalStateException("WebSocket for screen #" + screenId + " is not connected"));
                return future;
            }

            // 重要: Java HttpClient WebSocket の Send pending 例外を防ぐため送信を直列化
            synchronized (sendLock) {
                sendChain = sendChain.handle((ignored, err) -> null)
                    .thenCompose(ignored -> {
                        WebSocket current = webSocket;
                        if (current == null) {
                            pendingResponses.remove(id);
                            future.completeExceptionally(new IllegalStateException("WebSocket for screen #" + screenId + " closed"));
                            return CompletableFuture.completedFuture(null);
                        }
                        return current.sendText(payload, true).whenComplete((sentWs, sendErr) -> {
                            if (sendErr != null) {
                                pendingResponses.remove(id);
                                future.completeExceptionally(sendErr);
                            }
                        });
                    });
            }

            return future;
        }

        private void restartScreencastIfActive() {
            if (screencastActive) {
                try {
                    stopScreencast();
                    startScreencast(this.currentWidth, this.currentHeight, this.targetQuality, this.targetFps);
                } catch (Exception ignored) {}
            }
        }

        public BufferedImage navigateAndCapture(String target, int width, int height) throws Exception {
            String formatted = formatUrl(target);
            this.currentUrl = formatted;
            sendCommand("Page.navigate", Map.of("url", formatted)).get(5, TimeUnit.SECONDS);
            Thread.sleep(600);
            restartScreencastIfActive();
            return captureScreenshot(width, height);
        }

        public String fetchCurrentLocationUrl() {
            try {
                String res = sendCommand("Runtime.evaluate", Map.of("expression", "window.location.href", "returnByValue", true)).get(1, TimeUnit.SECONDS);
                Matcher m = Pattern.compile("\"value\":\\s*\"([^\"]+)\"").matcher(res);
                if (m.find()) {
                    String url = m.group(1).replace("\\/", "/");
                    this.currentUrl = url;
                    return url;
                }
            } catch (Exception ignored) {}
            return currentUrl;
        }

        private long lastMouseMoveTime = 0;
        private int lastSentMouseX = -9999;
        private int lastSentMouseY = -9999;

        public void dispatchMouseMove(int x, int y) {
            long now = System.currentTimeMillis();
            if (x == lastSentMouseX && y == lastSentMouseY) {
                return;
            }
            if (x >= 0 && y >= 0 && (now - lastMouseMoveTime < 40)) {
                return;
            }
            lastMouseMoveTime = now;
            lastSentMouseX = x;
            lastSentMouseY = y;

            int sx = (x < 0) ? x : (int) Math.round(x * scale);
            int sy = (y < 0) ? y : (int) Math.round(y * scale);

            try {
                Map<String, Object> moveParams = new HashMap<>();
                moveParams.put("type", "mouseMoved");
                moveParams.put("x", Math.max(-100, sx));
                moveParams.put("y", Math.max(-100, sy));
                moveParams.put("pointerType", "mouse");
                sendCommand("Input.dispatchMouseEvent", moveParams);
            } catch (Exception ignored) {}
        }

        public void dispatchMouseDrag(int x, int y) {
            long now = System.currentTimeMillis();
            if (x == lastSentMouseX && y == lastSentMouseY) {
                return;
            }
            if (x >= 0 && y >= 0 && (now - lastMouseMoveTime < 40)) {
                return;
            }
            lastMouseMoveTime = now;
            lastSentMouseX = x;
            lastSentMouseY = y;

            int sx = (x < 0) ? x : (int) Math.round(x * scale);
            int sy = (y < 0) ? y : (int) Math.round(y * scale);

            try {
                Map<String, Object> moveParams = new HashMap<>();
                moveParams.put("type", "mouseMoved");
                moveParams.put("x", Math.max(-100, sx));
                moveParams.put("y", Math.max(-100, sy));
                moveParams.put("button", "left");
                moveParams.put("buttons", 1);
                moveParams.put("pointerType", "mouse");
                sendCommand("Input.dispatchMouseEvent", moveParams);
            } catch (Exception ignored) {}
        }

        public void dispatchMousePress(int x, int y) {
            int sx = (x < 0) ? x : (int) Math.round(x * scale);
            int sy = (y < 0) ? y : (int) Math.round(y * scale);
            try {
                Map<String, Object> pressParams = new HashMap<>();
                pressParams.put("type", "mousePressed");
                pressParams.put("x", Math.max(0, sx));
                pressParams.put("y", Math.max(0, sy));
                pressParams.put("button", "left");
                pressParams.put("buttons", 1);
                pressParams.put("clickCount", 1);
                pressParams.put("pointerType", "mouse");
                sendCommand("Input.dispatchMouseEvent", pressParams);
            } catch (Exception ignored) {}
        }

        public void dispatchMouseRelease(int x, int y) {
            int sx = (x < 0) ? x : (int) Math.round(x * scale);
            int sy = (y < 0) ? y : (int) Math.round(y * scale);
            try {
                Map<String, Object> releaseParams = new HashMap<>();
                releaseParams.put("type", "mouseReleased");
                releaseParams.put("x", Math.max(0, sx));
                releaseParams.put("y", Math.max(0, sy));
                releaseParams.put("button", "left");
                releaseParams.put("buttons", 0);
                releaseParams.put("clickCount", 1);
                releaseParams.put("pointerType", "mouse");
                sendCommand("Input.dispatchMouseEvent", releaseParams);
            } catch (Exception ignored) {}
        }

        public BufferedImage performClick(int x, int y, int clickCount, int width, int height) throws Exception {
            int sx = (int) Math.round(x * scale);
            int sy = (int) Math.round(y * scale);
            if (clickCount >= 2) {
                Map<String, Object> p1 = new HashMap<>();
                p1.put("type", "mousePressed");
                p1.put("x", sx);
                p1.put("y", sy);
                p1.put("button", "left");
                p1.put("clickCount", 1);
                sendCommand("Input.dispatchMouseEvent", p1).get(1, TimeUnit.SECONDS);

                Map<String, Object> r1 = new HashMap<>();
                r1.put("type", "mouseReleased");
                r1.put("x", sx);
                r1.put("y", sy);
                r1.put("button", "left");
                r1.put("clickCount", 1);
                sendCommand("Input.dispatchMouseEvent", r1).get(1, TimeUnit.SECONDS);

                Thread.sleep(40);

                Map<String, Object> p2 = new HashMap<>();
                p2.put("type", "mousePressed");
                p2.put("x", sx);
                p2.put("y", sy);
                p2.put("button", "left");
                p2.put("clickCount", 2);
                sendCommand("Input.dispatchMouseEvent", p2).get(1, TimeUnit.SECONDS);

                Map<String, Object> r2 = new HashMap<>();
                r2.put("type", "mouseReleased");
                r2.put("x", sx);
                r2.put("y", sy);
                r2.put("button", "left");
                r2.put("clickCount", 2);
                sendCommand("Input.dispatchMouseEvent", r2).get(1, TimeUnit.SECONDS);
            } else {
                Map<String, Object> pressParams = new HashMap<>();
                pressParams.put("type", "mousePressed");
                pressParams.put("x", sx);
                pressParams.put("y", sy);
                pressParams.put("button", "left");
                pressParams.put("clickCount", 1);
                sendCommand("Input.dispatchMouseEvent", pressParams).get(1, TimeUnit.SECONDS);

                Map<String, Object> releaseParams = new HashMap<>();
                releaseParams.put("type", "mouseReleased");
                releaseParams.put("x", sx);
                releaseParams.put("y", sy);
                releaseParams.put("button", "left");
                releaseParams.put("clickCount", 1);
                sendCommand("Input.dispatchMouseEvent", releaseParams).get(1, TimeUnit.SECONDS);
            }

            Thread.sleep(250);
            String previousUrl = this.currentUrl;
            String newUrl = fetchCurrentLocationUrl();
            if (newUrl != null && previousUrl != null && !newUrl.equalsIgnoreCase(previousUrl)) {
                restartScreencastIfActive();
            }
            return captureScreenshot(width, height);
        }

        public BufferedImage performRightClick(int x, int y, int width, int height) throws Exception {
            int sx = (int) Math.round(x * scale);
            int sy = (int) Math.round(y * scale);
            Map<String, Object> pressParams = new HashMap<>();
            pressParams.put("type", "mousePressed");
            pressParams.put("x", sx);
            pressParams.put("y", sy);
            pressParams.put("button", "right");
            pressParams.put("clickCount", 1);
            sendCommand("Input.dispatchMouseEvent", pressParams).get(2, TimeUnit.SECONDS);

            Map<String, Object> releaseParams = new HashMap<>();
            releaseParams.put("type", "mouseReleased");
            releaseParams.put("x", sx);
            releaseParams.put("y", sy);
            releaseParams.put("button", "right");
            releaseParams.put("clickCount", 1);
            sendCommand("Input.dispatchMouseEvent", releaseParams).get(2, TimeUnit.SECONDS);

            Thread.sleep(350);
            fetchCurrentLocationUrl();
            return captureScreenshot(width, height);
        }

        public BufferedImage performTextInput(String text, boolean pressEnter, int width, int height) throws Exception {
            sendCommand("Input.insertText", Map.of("text", text)).get(2, TimeUnit.SECONDS);

            if (pressEnter) {
                return performKeyPress("Enter", 13, width, height);
            } else {
                Thread.sleep(200);
            }

            return captureScreenshot(width, height);
        }

        public BufferedImage performKeyPress(String key, int keyCode, int width, int height) throws Exception {
            Map<String, Object> keyDown = new HashMap<>();
            keyDown.put("type", "rawKeyDown");
            keyDown.put("windowsVirtualKeyCode", keyCode);
            keyDown.put("key", key);
            keyDown.put("code", key);
            sendCommand("Input.dispatchKeyEvent", keyDown).get(1, TimeUnit.SECONDS);

            Map<String, Object> keyUp = new HashMap<>();
            keyUp.put("type", "keyUp");
            keyUp.put("windowsVirtualKeyCode", keyCode);
            keyUp.put("key", key);
            keyUp.put("code", key);
            sendCommand("Input.dispatchKeyEvent", keyUp).get(1, TimeUnit.SECONDS);

            Thread.sleep(600);
            if (keyCode == 13) {
                String previousUrl = this.currentUrl;
                String newUrl = fetchCurrentLocationUrl();
                if (newUrl != null && previousUrl != null && !newUrl.equalsIgnoreCase(previousUrl)) {
                    restartScreencastIfActive();
                }
            }
            return captureScreenshot(width, height);
        }

        public BufferedImage performBackspace(int count, int width, int height) throws Exception {
            int actualCount = Math.max(1, Math.min(100, count));
            for (int i = 0; i < actualCount; i++) {
                Map<String, Object> keyDown = new HashMap<>();
                keyDown.put("type", "rawKeyDown");
                keyDown.put("windowsVirtualKeyCode", 8);
                keyDown.put("key", "Backspace");
                keyDown.put("code", "Backspace");
                sendCommand("Input.dispatchKeyEvent", keyDown).get(500, TimeUnit.MILLISECONDS);

                Map<String, Object> keyUp = new HashMap<>();
                keyUp.put("type", "keyUp");
                keyUp.put("windowsVirtualKeyCode", 8);
                keyUp.put("key", "Backspace");
                keyUp.put("code", "Backspace");
                sendCommand("Input.dispatchKeyEvent", keyUp).get(500, TimeUnit.MILLISECONDS);

                if (i < actualCount - 1) {
                    Thread.sleep(15);
                }
            }
            Thread.sleep(200);
            return captureScreenshot(width, height);
        }

        public BufferedImage performScroll(int deltaY, int width, int height) throws Exception {
            return performScroll(width / 2, height / 2, deltaY, width, height);
        }

        public BufferedImage performScroll(int cursorX, int cursorY, int deltaY, int width, int height) throws Exception {
            final int sx = (int) Math.round(((cursorX >= 0 && cursorX < width) ? cursorX : width / 2) * scale);
            final int sy = (int) Math.round(((cursorY >= 0 && cursorY < height) ? cursorY : height / 2) * scale);

            String js = "(function(x, y, delta) { " +
                "var el = document.elementFromPoint(x, y); " +
                "while (el && el !== document.documentElement && el !== document.body) { " +
                "    var style = window.getComputedStyle(el); " +
                "    var overflowY = style.overflowY || style.overflow; " +
                "    if ((overflowY === 'auto' || overflowY === 'scroll' || overflowY === 'overlay') && (el.scrollHeight > el.clientHeight)) { " +
                "        var prev = el.scrollTop; " +
                "        el.scrollTop += delta; " +
                "        if (el.scrollTop !== prev) return true; " +
                "    } " +
                "    el = el.parentElement; " +
                "} " +
                "return false; " +
                "})(" + sx + ", " + sy + ", " + deltaY + ");";

            boolean containerScrolled = false;
            try {
                String res = sendCommand("Runtime.evaluate", Map.of("expression", js, "returnByValue", true)).get(1, TimeUnit.SECONDS);
                if (res != null && res.contains("\"value\":true")) {
                    containerScrolled = true;
                }
            } catch (Exception ignored) {}

            if (!containerScrolled) {
                try {
                    Map<String, Object> wheelParams = new HashMap<>();
                    wheelParams.put("type", "mouseWheel");
                    wheelParams.put("x", sx);
                    wheelParams.put("y", sy);
                    wheelParams.put("deltaX", 0);
                    wheelParams.put("deltaY", deltaY);
                    wheelParams.put("pointerType", "mouse");
                    sendCommand("Input.dispatchMouseEvent", wheelParams).get(1, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }

            Thread.sleep(80);
            return captureScreenshot(width, height);
        }

        public BufferedImage performBack(int width, int height) throws Exception {
            sendCommand("Runtime.evaluate", Map.of("expression", "window.history.back();")).get(1, TimeUnit.SECONDS);
            Thread.sleep(600);
            fetchCurrentLocationUrl();
            restartScreencastIfActive();
            return captureScreenshot(width, height);
        }

        public BufferedImage performForward(int width, int height) throws Exception {
            sendCommand("Runtime.evaluate", Map.of("expression", "window.history.forward();")).get(1, TimeUnit.SECONDS);
            Thread.sleep(600);
            fetchCurrentLocationUrl();
            restartScreencastIfActive();
            return captureScreenshot(width, height);
        }

        public BufferedImage performReload(int width, int height) throws Exception {
            try {
                sendCommand("Page.reload", Map.of()).get(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                sendCommand("Runtime.evaluate", Map.of("expression", "window.location.reload();")).get(1, TimeUnit.SECONDS);
            }
            Thread.sleep(800);
            fetchCurrentLocationUrl();
            restartScreencastIfActive();
            return captureScreenshot(width, height);
        }

        public BufferedImage captureScreenshot(int width, int height) throws Exception {
            int qual = Math.max(1, Math.min(100, this.targetQuality));
            CompletableFuture<String> future = sendCommand("Page.captureScreenshot", Map.of("format", "jpeg", "quality", qual));
            String response = future.get(5, TimeUnit.SECONDS);

            int dataIdx = response.indexOf("\"data\":");
            if (dataIdx == -1) {
                throw new RuntimeException("Screenshot data not found in response for screen #" + screenId);
            }
            int quoteStart = response.indexOf("\"", dataIdx + 7);
            int quoteEnd = (quoteStart != -1) ? response.indexOf("\"", quoteStart + 1) : -1;
            if (quoteStart == -1 || quoteEnd <= quoteStart) {
                throw new RuntimeException("Failed to parse base64 for screen #" + screenId);
            }

            String base64Data = response.substring(quoteStart + 1, quoteEnd);
            byte[] imageBytes = Base64.getDecoder().decode(base64Data);
            try (ByteArrayInputStream bais = new ByteArrayInputStream(imageBytes)) {
                BufferedImage img = ImageIO.read(bais);
                if (img == null) {
                    throw new RuntimeException("ImageIO failed to decode screenshot for screen #" + screenId);
                }
                return img;
            }
        }

        public void close() {
            connected = false;
            stopScreencast();
            latestPendingFrame.set(null);
            for (CompletableFuture<String> future : pendingResponses.values()) {
                future.cancel(true);
            }
            pendingResponses.clear();
            WebSocket ws = webSocket;
            webSocket = null;
            if (ws != null) {
                try {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "Close tab").get(1, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }
        }

        public void clearSessionData() {
            try {
                sendCommand("Network.enable", Map.of());
                sendCommand("Network.clearBrowserCookies", Map.of());
                sendCommand("Network.clearBrowserCache", Map.of());
                sendCommand("Storage.clearDataForOrigin", Map.of("origin", "*", "storageTypes", "all"));
            } catch (Exception ignored) {}
        }

        public boolean isScreencastActive() {
            return screencastActive;
        }

        public boolean isReceivingScreencast() {
            return screencastActive && (System.currentTimeMillis() - lastScreencastFrameTime < 600);
        }

        public void startScreencast(int width, int height) {
            startScreencast(width, height, this.targetQuality, this.targetFps);
        }

        public void startScreencast(int width, int height, int quality, int fps) {
            try {
                this.currentWidth = width;
                this.currentHeight = height;
                this.targetQuality = Math.max(1, Math.min(100, quality));
                this.targetFps = Math.max(1, Math.min(120, fps));

                Map<String, Object> params = new HashMap<>();
                params.put("format", "jpeg");
                params.put("quality", this.targetQuality);
                params.put("maxWidth", Math.max(128, width));
                params.put("maxHeight", Math.max(128, height));
                params.put("everyNthFrame", 1);
                sendCommand("Page.startScreencast", params);
                this.screencastActive = true;
                LOGGER.info("Started high-speed CDP Page.startScreencast for screen #{} ({}x{}, {} FPS, {}% quality)",
                    screenId, width, height, this.targetFps, this.targetQuality);
            } catch (Exception e) {
                LOGGER.warn("Failed to start screencast for screen #{}: {}", screenId, e.getMessage());
            }
        }

        public void updateSettings(int baseWidth, int baseHeight, int quality, int fps, double scale) {
            try {
                this.targetQuality = Math.max(1, Math.min(100, quality));
                this.targetFps = Math.max(1, Math.min(120, fps));
                this.scale = Math.max(0.001, scale);

                int renderW = Math.max(16, Math.min(16384, (int) Math.round(baseWidth * this.scale)));
                int renderH = Math.max(16, Math.min(16384, (int) Math.round(baseHeight * this.scale)));
                this.currentWidth = renderW;
                this.currentHeight = renderH;

                Map<String, Object> metrics = new HashMap<>();
                metrics.put("width", renderW);
                metrics.put("height", renderH);
                metrics.put("deviceScaleFactor", 1);
                metrics.put("mobile", false);
                sendCommand("Emulation.setDeviceMetricsOverride", metrics);

                stopScreencast();
                startScreencast(renderW, renderH, this.targetQuality, this.targetFps);
                LOGGER.info("Updated screen #{} settings: {}x{} (scale: {}x), {} FPS, {}% quality",
                    screenId, renderW, renderH, this.scale, this.targetFps, this.targetQuality);
            } catch (Exception e) {
                LOGGER.warn("Failed to update settings for screen #{}: {}", screenId, e.getMessage());
            }
        }

        public void stopScreencast() {
            try {
                if (webSocket != null) {
                    sendCommand("Page.stopScreencast", Map.of());
                }
                this.screencastActive = false;
            } catch (Exception ignored) {}
        }

        private void handleScreencastFrame(String msg) {
            try {
                this.lastScreencastFrameTime = System.currentTimeMillis();

                // 1. sessionId 抽出
                int sessionIdx = msg.indexOf("\"sessionId\":");
                if (sessionIdx == -1) return;
                int sessionStart = sessionIdx + 12;
                while (sessionStart < msg.length() && (msg.charAt(sessionStart) == ' ' || msg.charAt(sessionStart) == '\t')) sessionStart++;
                int sessionEnd = sessionStart;
                while (sessionEnd < msg.length() && Character.isDigit(msg.charAt(sessionEnd))) sessionEnd++;
                if (sessionStart >= sessionEnd) return;
                final int sessionId = Integer.parseInt(msg.substring(sessionStart, sessionEnd));

                // 2. data (Base64 JPEG) 抽出
                int dataIdx = msg.indexOf("\"data\":");
                if (dataIdx == -1) {
                    ackScreencastFrame(sessionId);
                    return;
                }
                int quoteStart = msg.indexOf("\"", dataIdx + 7);
                int quoteEnd = (quoteStart != -1) ? msg.indexOf("\"", quoteStart + 1) : -1;
                if (quoteStart == -1 || quoteEnd <= quoteStart) {
                    ackScreencastFrame(sessionId);
                    return;
                }

                final String base64 = msg.substring(quoteStart + 1, quoteEnd);

                // Coalescing: 常に最新フレームのみ保持し、古い未処理フレームは即 ACK
                PendingFrame previous = latestPendingFrame.getAndSet(new PendingFrame(sessionId, base64));
                if (previous != null) {
                    ackScreencastFrame(previous.sessionId());
                }

                tryStartFrameProcessing();
            } catch (Exception e) {
                LOGGER.warn("Error processing screencastFrame for screen #{}: {}", screenId, e.getMessage());
            }
        }

        private void tryStartFrameProcessing() {
            if (isProcessingFrame.compareAndSet(false, true)) {
                screencastExecutor.submit(this::processPendingFramesLoop);
            }
        }

        private void processPendingFramesLoop() {
            try {
                while (connected && screencastActive) {
                    PendingFrame frame = latestPendingFrame.getAndSet(null);
                    if (frame == null) {
                        break;
                    }

                    long startTime = System.currentTimeMillis();
                    try {
                        byte[] bytes = Base64.getDecoder().decode(frame.base64());
                        try (ByteArrayInputStream bais = new ByteArrayInputStream(bytes)) {
                            BufferedImage img = ImageIO.read(bais);
                            BiConsumer<Integer, BufferedImage> consumer = globalFrameConsumer;
                            if (img != null && consumer != null) {
                                consumer.accept(screenId, img);
                            }
                        }
                    } catch (Exception e) {
                        LOGGER.warn("Failed to decode screencast frame for screen #{}: {}", screenId, e.getMessage());
                    } finally {
                        ackScreencastFrame(frame.sessionId());
                    }

                    long targetInterval = Math.max(8, 1000L / Math.max(1, targetFps));
                    long elapsed = System.currentTimeMillis() - startTime;
                    long delay = Math.max(0, targetInterval - elapsed);
                    if (delay > 0) {
                        try {
                            Thread.sleep(delay);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            } finally {
                isProcessingFrame.set(false);
                if (connected && screencastActive && latestPendingFrame.get() != null) {
                    tryStartFrameProcessing();
                }
            }
        }

        private void ackScreencastFrame(int sessionId) {
            try {
                if (!connected || webSocket == null) return;
                Map<String, Object> params = new HashMap<>();
                params.put("sessionId", sessionId);
                sendCommand("Page.screencastFrameAck", params);
            } catch (Exception ignored) {}
        }

        public void setAudioCaptureEnabled(boolean enabled) {
            this.audioCaptureEnabled = enabled;
            if (!connected || webSocket == null) {
                return;
            }
            try {
                String expr = "window.__sbAudioEnabled = " + enabled + ";"
                    + (enabled ? " if (typeof window.__sbScanAudio === 'function') window.__sbScanAudio();" : "");
                sendCommand("Runtime.evaluate", Map.of("expression", expr));
            } catch (Exception ignored) {}
        }

        private void handleAudioBindingEvent(String msg) {
            if (!audioCaptureEnabled) {
                return;
            }
            BiConsumer<Integer, short[]> consumer = globalAudioConsumer;
            if (consumer == null) {
                return;
            }
            try {
                int pIdx = msg.indexOf("\"payload\":");
                if (pIdx == -1) return;
                int quoteStart = msg.indexOf("\"", pIdx + 10);
                int quoteEnd = (quoteStart != -1) ? msg.indexOf("\"", quoteStart + 1) : -1;
                if (quoteStart == -1 || quoteEnd <= quoteStart) return;

                String base64 = msg.substring(quoteStart + 1, quoteEnd);
                if (base64.isEmpty()) return;

                byte[] bytes = Base64.getDecoder().decode(base64);
                short[] pcm = PcmRingBuffer.decodeLePcm16(bytes);
                if (pcm.length > 0) {
                    consumer.accept(screenId, pcm);
                }
            } catch (Exception e) {
                LOGGER.debug("Failed to handle audio binding event for screen #{}: {}", screenId, e.getMessage());
            }
        }

        private class WebSocketListener implements WebSocket.Listener {
            @Override
            public void onOpen(WebSocket ws) {
                ws.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                messageBuffer.append(data);
                if (last) {
                    String fullMsg = messageBuffer.toString();
                    messageBuffer.setLength(0);

                    // ScreencastFrame イベントの優先処理
                    if (fullMsg.contains("\"Page.screencastFrame\"")) {
                        handleScreencastFrame(fullMsg);
                        ws.request(1);
                        return null;
                    }

                    // リアルタイム音声チャンクイベントの処理
                    if (fullMsg.contains("\"Runtime.bindingCalled\"") && fullMsg.contains("\"__sbAudioChunk\"")) {
                        handleAudioBindingEvent(fullMsg);
                        ws.request(1);
                        return null;
                    }

                    // ページ遷移後も現在のミュート・音声有効状態を維持
                    if (fullMsg.contains("\"Page.domContentEventFired\"") || fullMsg.contains("\"Page.loadEventFired\"")) {
                        setAudioCaptureEnabled(audioCaptureEnabled);
                    }

                    Integer id = extractRootResponseId(fullMsg);
                    if (id != null) {
                        CompletableFuture<String> future = pendingResponses.remove(id);
                        if (future != null) {
                            future.complete(fullMsg);
                        }
                    }
                }
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                LOGGER.info("CDP Tab for screen #{} closed: {} ({})", screenId, statusCode, reason);
                connected = false;
                return null;
            }

            @Override
            public void onError(WebSocket ws, Throwable error) {
                LOGGER.error("CDP Tab for screen #{} error: {}", screenId, error != null ? error.getMessage() : "unknown");
                connected = false;
            }
        }
    }

    public static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"'  -> sb.append("\\\"");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20 || c == '\u2028' || c == '\u2029') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}

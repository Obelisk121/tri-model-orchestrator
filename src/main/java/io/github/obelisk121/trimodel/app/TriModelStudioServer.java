package io.github.obelisk121.trimodel.app;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.obelisk121.trimodel.auth.OAuthPkceService;
import io.github.obelisk121.trimodel.auth.OAuthSessionStore;
import io.github.obelisk121.trimodel.auth.OAuthToken;
import io.github.obelisk121.trimodel.ide.WorkspacePathService;
import io.github.obelisk121.trimodel.model.AgentSkill;
import io.github.obelisk121.trimodel.model.AgentSkillConfig;
import io.github.obelisk121.trimodel.model.ChatMessage;
import io.github.obelisk121.trimodel.model.ConnectionMode;
import io.github.obelisk121.trimodel.model.ContextAttachment;
import io.github.obelisk121.trimodel.model.GeminiApiStyle;
import io.github.obelisk121.trimodel.model.ModelProviderType;
import io.github.obelisk121.trimodel.model.ModelRequest;
import io.github.obelisk121.trimodel.model.ModelResponse;
import io.github.obelisk121.trimodel.model.OpenAiApiStyle;
import io.github.obelisk121.trimodel.model.OrchestrationListener;
import io.github.obelisk121.trimodel.model.OrchestrationMode;
import io.github.obelisk121.trimodel.model.OrchestrationResult;
import io.github.obelisk121.trimodel.model.ProposedFileChange;
import io.github.obelisk121.trimodel.model.RoleAssignment;
import io.github.obelisk121.trimodel.model.StageResult;
import io.github.obelisk121.trimodel.orchestration.OrchestrationEngine;
import io.github.obelisk121.trimodel.provider.CliModelClient;
import io.github.obelisk121.trimodel.provider.EnvironmentAutoDetector;
import io.github.obelisk121.trimodel.provider.HttpTransport;
import io.github.obelisk121.trimodel.provider.ModelClient;
import io.github.obelisk121.trimodel.provider.ModelClientFactory;
import io.github.obelisk121.trimodel.provider.ModelDiscoveryService;
import io.github.obelisk121.trimodel.settings.ProviderConfig;
import io.github.obelisk121.trimodel.settings.SecretStorageService;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Embedded HTTP + Server-Sent Events (SSE) local web server powering Tri-Model AI Studio.
 * Binds to localhost by default and enforces per-session CSRF token authentication on all API endpoints.
 */
public final class TriModelStudioServer implements AutoCloseable {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int MAX_CONVERSATION_TURNS = 16;

    private final String host;
    private final int requestedPort;
    private final StudioConfigStore configStore;
    private final StudioWorkspaceService workspaceService;
    private final Supplier<Map<ModelProviderType, ModelClient>> customClientSupplier;
    private final String csrfToken;
    private final Path devWebRoot;

    private HttpServer server;
    private ExecutorService executor;
    private final List<ChatMessage> conversationHistory = Collections.synchronizedList(new ArrayList<>());

    private final Object runLock = new Object();
    private volatile RunSession activeRun = null;

    private static final class RunSession {
        final String runId;
        final OrchestrationMode mode;
        final String prompt;
        final long startedAtMillis;
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        final List<String> sseHistory = new CopyOnWriteArrayList<>();
        final List<OutputStream> subscribers = new CopyOnWriteArrayList<>();
        volatile boolean finished = false;

        RunSession(String runId, OrchestrationMode mode, String prompt) {
            this.runId = runId;
            this.mode = mode;
            this.prompt = prompt;
            this.startedAtMillis = System.currentTimeMillis();
        }

        synchronized void publish(String eventType, JsonObject payload) {
            JsonObject envelope = new JsonObject();
            envelope.addProperty("runId", runId);
            envelope.addProperty("type", eventType);
            envelope.addProperty("timestamp", System.currentTimeMillis());
            envelope.add("data", payload);
            String frame = "event: " + eventType + "\ndata: " + GSON.toJson(envelope) + "\n\n";
            sseHistory.add(frame);

            byte[] bytes = frame.getBytes(StandardCharsets.UTF_8);
            for (OutputStream out : subscribers) {
                try {
                    out.write(bytes);
                    out.flush();
                } catch (IOException dead) {
                    subscribers.remove(out);
                }
            }
        }

        synchronized void addSubscriberAndReplay(OutputStream out) throws IOException {
            for (String past : sseHistory) {
                out.write(past.getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
            if (!finished) {
                subscribers.add(out);
            }
        }

        synchronized void markFinished() {
            this.finished = true;
            for (OutputStream out : subscribers) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            subscribers.clear();
        }
    }

    public TriModelStudioServer(
            String host,
            int requestedPort,
            StudioConfigStore configStore,
            StudioWorkspaceService workspaceService
    ) {
        this(host, requestedPort, configStore, workspaceService, null, null);
    }

    public TriModelStudioServer(
            String host,
            int requestedPort,
            StudioConfigStore configStore,
            StudioWorkspaceService workspaceService,
            Supplier<Map<ModelProviderType, ModelClient>> customClientSupplier,
            Path devWebRoot
    ) {
        this.host = (host == null || host.isBlank()) ? "127.0.0.1" : host.trim();
        this.requestedPort = Math.max(0, requestedPort);
        this.configStore = configStore;
        this.workspaceService = workspaceService;
        this.customClientSupplier = customClientSupplier;
        this.devWebRoot = devWebRoot;

        byte[] tokenBytes = new byte[32];
        new SecureRandom().nextBytes(tokenBytes);
        this.csrfToken = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
    }

    public void start() throws IOException {
        InetAddress addr = InetAddress.getByName(host);
        this.server = HttpServer.create(new InetSocketAddress(addr, requestedPort), 0);
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "TriModelStudio-HTTP");
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(this.executor);

        this.server.createContext("/api/", this::handleApi);
        this.server.createContext("/", this::handleStatic);
        this.server.start();
    }

    public int getBoundPort() {
        return server == null ? -1 : server.getAddress().getPort();
    }

    public String getBaseUrl() {
        String displayHost = ("0.0.0.0".equals(host) || "127.0.0.1".equals(host)) ? "localhost" : host;
        return "http://" + displayHost + ":" + getBoundPort();
    }

    public String getLaunchUrl() {
        return getBaseUrl() + "/?token=" + csrfToken;
    }

    public String getCsrfToken() {
        return csrfToken;
    }

    @Override
    public void close() {
        RunSession run = activeRun;
        if (run != null) {
            run.cancelFlag.set(true);
            run.markFinished();
        }
        if (server != null) {
            server.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        if (!isAllowedHostHeader(ex)) {
            sendJsonError(ex, 403, "Forbidden: local web server accepts only localhost / 127.0.0.1 Host headers.");
            return;
        }
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod()) && !"HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJsonError(ex, 405, "Method not allowed");
            return;
        }
        String rawPath = ex.getRequestURI().getPath();
        String rel = switch (rawPath == null ? "/" : rawPath) {
            case "/", "/index.html" -> "index.html";
            case "/styles.css" -> "styles.css";
            case "/app.js" -> "app.js";
            case "/icon.svg", "/favicon.svg" -> "icon.svg";
            default -> null;
        };
        if (rel == null) {
            sendJsonError(ex, 404, "Not found: " + rawPath);
            return;
        }

        byte[] content = loadWebAsset(rel);
        if (content == null) {
            sendJsonError(ex, 404, "Missing web asset: " + rel);
            return;
        }

        if ("index.html".equals(rel)) {
            boolean validLaunchToken = hasValidBootstrapToken(ex);
            if (validLaunchToken) {
                ex.getResponseHeaders().add("Set-Cookie",
                        "trimodel_session=" + csrfToken + "; Path=/; HttpOnly; SameSite=Strict");
            }
            String html = new String(content, StandardCharsets.UTF_8)
                    .replace("__TRIMODEL_CSRF_TOKEN__", validLaunchToken ? csrfToken : "");
            content = html.getBytes(StandardCharsets.UTF_8);
        }

        String contentType = switch (rel) {
            case "index.html" -> "text/html; charset=utf-8";
            case "styles.css" -> "text/css; charset=utf-8";
            case "app.js" -> "application/javascript; charset=utf-8";
            case "icon.svg" -> "image/svg+xml";
            default -> "application/octet-stream";
        };
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.getResponseHeaders().set("X-Frame-Options", "DENY");

        if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(200, -1);
            ex.close();
            return;
        }
        ex.sendResponseHeaders(200, content.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(content);
        }
    }

    private byte[] loadWebAsset(String fileName) throws IOException {
        if (devWebRoot != null) {
            Path candidate = devWebRoot.resolve(fileName).normalize();
            if (candidate.startsWith(devWebRoot) && Files.isRegularFile(candidate)) {
                return Files.readAllBytes(candidate);
            }
        }
        try (InputStream is = TriModelStudioServer.class.getResourceAsStream("/webapp/" + fileName)) {
            if (is != null) {
                return is.readAllBytes();
            }
        }
        return null;
    }

    private void handleApi(HttpExchange ex) throws IOException {
        try {
            if (!isAuthorizedRequest(ex)) {
                drainRequestBodyQuietly(ex);
                sendJsonError(ex, 403, "Forbidden: missing or invalid local Studio session token.");
                return;
            }
            String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
            String path = ex.getRequestURI().getPath();

            if ("GET".equals(method) && "/api/bootstrap".equals(path)) {
                sendJson(ex, 200, buildBootstrapPayload());
                return;
            }
            if ("POST".equals(method) && "/api/settings".equals(path)) {
                handleUpdateSettings(ex);
                return;
            }
            if ("POST".equals(method) && "/api/providers/auto-detect".equals(path)) {
                handleAutoDetect(ex);
                return;
            }
            if ("POST".equals(method) && "/api/providers/models".equals(path)) {
                handleDiscoverModels(ex);
                return;
            }
            if ("POST".equals(method) && "/api/providers/test".equals(path)) {
                handleTestProvider(ex);
                return;
            }
            if ("POST".equals(method) && "/api/providers/cli-login".equals(path)) {
                handleCliLogin(ex);
                return;
            }
            if ("POST".equals(method) && "/api/providers/cli-logout".equals(path)) {
                handleCliLogout(ex);
                return;
            }
            if ("POST".equals(method) && "/api/providers/oauth-login".equals(path)) {
                handleOAuthLogin(ex);
                return;
            }
            if ("POST".equals(method) && "/api/providers/oauth-logout".equals(path)) {
                handleOAuthLogout(ex);
                return;
            }
            if ("GET".equals(method) && "/api/workspace/browse".equals(path)) {
                Map<String, String> q = parseQuery(ex.getRequestURI());
                String target = q.getOrDefault("path", configStore.getWorkspaceRoot());
                StudioWorkspaceService.BrowseResult res = workspaceService.browseDirectories(target);
                sendJson(ex, 200, GSON.toJsonTree(res).getAsJsonObject());
                return;
            }
            if ("POST".equals(method) && "/api/workspace/select".equals(path)) {
                handleSelectWorkspace(ex);
                return;
            }
            if ("GET".equals(method) && "/api/workspace/files".equals(path)) {
                String root = configStore.getWorkspaceRoot();
                var files = workspaceService.listWorkspaceFiles(root, 400);
                JsonObject out = new JsonObject();
                out.addProperty("workspaceRoot", root);
                out.add("files", GSON.toJsonTree(files));
                sendJson(ex, 200, out);
                return;
            }
            if ("GET".equals(method) && "/api/workspace/file".equals(path)) {
                handleReadWorkspaceFile(ex);
                return;
            }
            if ("POST".equals(method) && "/api/orchestrate/start".equals(path)) {
                handleStartOrchestration(ex);
                return;
            }
            if ("GET".equals(method) && "/api/orchestrate/events".equals(path)) {
                handleOrchestrationSse(ex);
                return;
            }
            if ("POST".equals(method) && "/api/orchestrate/cancel".equals(path)) {
                handleCancelOrchestration(ex);
                return;
            }
            if ("POST".equals(method) && "/api/session/clear".equals(path)) {
                drainRequestBodyQuietly(ex);
                conversationHistory.clear();
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("sessionTurns", 0);
                sendJson(ex, 200, res);
                return;
            }
            if ("POST".equals(method) && "/api/changes/diff".equals(path)) {
                handleComputeDiff(ex);
                return;
            }
            if ("POST".equals(method) && "/api/changes/apply".equals(path)) {
                handleApplyChanges(ex);
                return;
            }
            if ("POST".equals(method) && "/api/changes/undo".equals(path)) {
                drainRequestBodyQuietly(ex);
                StudioWorkspaceService.UndoOutcome outcome = workspaceService.undoLastApply();
                sendJson(ex, outcome.success() ? 200 : 400, GSON.toJsonTree(outcome).getAsJsonObject());
                return;
            }

            drainRequestBodyQuietly(ex);
            sendJsonError(ex, 404, "Unknown API endpoint: " + method + " " + path);
        } catch (SecurityException se) {
            drainRequestBodyQuietly(ex);
            sendJsonError(ex, 403, se.getMessage());
        } catch (Exception e) {
            drainRequestBodyQuietly(ex);
            sendJsonError(ex, 500, "Internal Studio server error: " + e.getMessage());
        }
    }

    private static void drainRequestBodyQuietly(HttpExchange ex) {
        try (InputStream is = ex.getRequestBody()) {
            while (is.readNBytes(4096).length > 0) {
                // Drain remaining bytes so HTTP/1.1 keep-alive connections remain clean
            }
        } catch (Exception ignored) {
        }
    }

    private boolean isAuthorizedRequest(HttpExchange ex) {
        if (!isAllowedHostHeader(ex) || !isAllowedOrigin(ex)) {
            return false;
        }
        String headerToken = ex.getRequestHeaders().getFirst("X-TriModel-Token");
        if (constantTimeEquals(csrfToken, headerToken)) {
            return true;
        }
        Map<String, String> query = parseQuery(ex.getRequestURI());
        return constantTimeEquals(csrfToken, query.get("token"));
    }

    private boolean hasValidBootstrapToken(HttpExchange ex) {
        if (!isAllowedHostHeader(ex)) {
            return false;
        }
        String headerToken = ex.getRequestHeaders().getFirst("X-TriModel-Token");
        if (constantTimeEquals(csrfToken, headerToken)) {
            return true;
        }
        Map<String, String> query = parseQuery(ex.getRequestURI());
        if (constantTimeEquals(csrfToken, query.get("token"))) {
            return true;
        }
        List<String> cookies = ex.getRequestHeaders().get("Cookie");
        if (cookies != null) {
            for (String cookieHeader : cookies) {
                if (cookieHeader == null) continue;
                for (String part : cookieHeader.split(";")) {
                    String kv = part.trim();
                    if (kv.startsWith("trimodel_session=")) {
                        String val = kv.substring("trimodel_session=".length()).trim();
                        if (constantTimeEquals(csrfToken, val)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean constantTimeEquals(String expected, String provided) {
        if (expected == null || provided == null || provided.isBlank()) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    private static boolean isAllowedHostHeader(HttpExchange ex) {
        String rawHost = ex.getRequestHeaders().getFirst("Host");
        String hostOnly = stripPort(rawHost);
        return HttpTransport.isLoopbackHost(hostOnly);
    }

    private static boolean isAllowedOrigin(HttpExchange ex) {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin == null || origin.isBlank()) {
            return true;
        }
        // Sandboxed cross-site iframes send "Origin: null" — never trust it
        if ("null".equalsIgnoreCase(origin.trim())) {
            return false;
        }
        try {
            URI u = URI.create(origin.trim());
            return HttpTransport.isLoopbackHost(u.getHost());
        } catch (Exception e) {
            return false;
        }
    }

    private static String stripPort(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            return "";
        }
        String trimmed = rawHost.trim();
        int comma = trimmed.indexOf(',');
        if (comma > 0) {
            trimmed = trimmed.substring(0, comma).trim();
        }
        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            return close > 0 ? trimmed.substring(0, close + 1) : trimmed;
        }
        int colon = trimmed.indexOf(':');
        return colon > 0 ? trimmed.substring(0, colon) : trimmed;
    }

    private JsonObject buildBootstrapPayload() {
        StudioConfigStore.StudioState snap = configStore.snapshot();
        JsonObject root = new JsonObject();
        root.addProperty("version", "1.6.3");
        root.addProperty("osLabel", new EnvironmentAutoDetector().currentOsLabel());
        root.addProperty("workspaceRoot", snap.workspaceRoot);
        root.addProperty("workspaceName", workspaceDisplayName(snap.workspaceRoot));
        root.addProperty("authorizeWorkspaceByDefault", snap.authorizeWorkspaceByDefault);
        root.addProperty("undoDepth", workspaceService.getUndoDepth());
        root.addProperty("sessionTurns", conversationHistory.size() / 2);

        RunSession run = activeRun;
        root.addProperty("isRunning", run != null && !run.finished);
        root.addProperty("activeRunId", (run != null && !run.finished) ? run.runId : "");

        JsonObject settings = new JsonObject();
        settings.addProperty("defaultMode", snap.defaultMode.name());
        settings.addProperty("architectRole", snap.architectRole.name());
        settings.addProperty("coderRole", snap.coderRole.name());
        settings.addProperty("reviewerRole", snap.reviewerRole.name());
        settings.addProperty("synthesizerRole", snap.synthesizerRole.name());
        settings.addProperty("maxReviewRounds", snap.maxReviewRounds);
        settings.addProperty("councilCrossCritique", snap.councilCrossCritique);
        settings.addProperty("skillPreset", snap.agentSkills.detectPreset().name());
        settings.add("agentSkills", GSON.toJsonTree(snap.agentSkills));
        settings.addProperty("requestTimeoutSeconds", snap.requestTimeoutSeconds);
        settings.addProperty("maxOutputTokens", snap.maxOutputTokens);
        settings.addProperty("customSystemInstructions", snap.customSystemInstructions);
        root.add("settings", settings);

        JsonObject providers = new JsonObject();
        for (ModelProviderType type : ModelProviderType.values()) {
            ProviderConfig cfg = configStore.getProviderConfig(type);
            providers.add(type.name(), serializeProviderState(type, cfg));
        }
        root.add("providers", providers);

        JsonArray modesArr = new JsonArray();
        for (OrchestrationMode m : OrchestrationMode.values()) {
            JsonObject mo = new JsonObject();
            mo.addProperty("id", m.name());
            mo.addProperty("displayName", m.getDisplayName());
            mo.addProperty("description", m.getDescription());
            modesArr.add(mo);
        }
        root.add("modes", modesArr);

        JsonArray presetsArr = new JsonArray();
        for (AgentSkillConfig.Preset p : AgentSkillConfig.Preset.values()) {
            JsonObject po = new JsonObject();
            po.addProperty("id", p.name());
            po.addProperty("displayName", p.getDisplayName());
            po.addProperty("description", p.getDescription());
            presetsArr.add(po);
        }
        root.add("skillPresets", presetsArr);

        JsonArray skillsArr = new JsonArray();
        for (AgentSkill sk : AgentSkill.values()) {
            JsonObject so = new JsonObject();
            so.addProperty("id", sk.name());
            so.addProperty("field", skillFieldName(sk));
            so.addProperty("displayName", sk.getDisplayName());
            so.addProperty("description", sk.getDescription());
            skillsArr.add(so);
        }
        root.add("skillCatalog", skillsArr);
        return root;
    }

    private JsonObject serializeProviderState(ModelProviderType type, ProviderConfig cfg) {
        JsonObject o = new JsonObject();
        o.addProperty("id", type.name());
        o.addProperty("shortName", type.getShortName());
        o.addProperty("fullName", type.getFullName());
        o.addProperty("enabled", cfg.enabled);
        o.addProperty("connectionMode", cfg.connectionMode.name());
        o.addProperty("modelId", cfg.effectiveModelId(type));
        o.addProperty("baseUrl", cfg.effectiveBaseUrl(type));
        o.addProperty("openAiApiStyle", cfg.openAiApiStyle.name());
        o.addProperty("geminiApiStyle", cfg.geminiApiStyle.name());
        o.addProperty("anthropicVersion", cfg.effectiveAnthropicVersion());
        o.addProperty("cliExecutable", cfg.effectiveCliExecutable(type));
        o.addProperty("cliArgs", cfg.effectiveCliArgs(type));
        o.addProperty("oauthClientId", cfg.effectiveOAuthClientId());
        o.addProperty("oauthAuthorizeUrl", cfg.effectiveOAuthAuthorizeUrl(type));
        o.addProperty("oauthTokenUrl", cfg.effectiveOAuthTokenUrl(type));
        o.addProperty("oauthScopes", cfg.effectiveOAuthScopes(type));
        o.addProperty("oauthCallbackPort", cfg.effectiveOAuthCallbackPort());
        o.addProperty("oauthTemporaryOnly", cfg.oauthTemporaryOnly);

        boolean customReady = customClientSupplier != null && customClientSupplier.get().containsKey(type);
        boolean ready = customReady || ModelClientFactory.isReady(type, cfg);
        String storedKey = SecretStorageService.getStoredApiKey(type);
        boolean hasEnvKey = SecretStorageService.hasEnvironmentKey(type);
        String cliBin = cfg.effectiveCliExecutable(type);
        boolean cliInstalled = CliModelClient.isCliInstalled(type, cliBin);
        OAuthToken oauthToken = OAuthSessionStore.getToken(type);

        o.addProperty("ready", ready);
        o.addProperty("readinessLabel", customReady ? "Ready" : ModelClientFactory.readinessLabel(type, cfg));
        o.addProperty("hasStoredApiKey", !storedKey.isBlank());
        o.addProperty("maskedApiKey", maskSecret(storedKey));
        o.addProperty("hasEnvApiKey", hasEnvKey);
        o.addProperty("envVarName", type.getEnvVarName());
        o.addProperty("apiKeyConsoleUrl", type.getApiKeyConsoleUrl());
        o.addProperty("oauthConsoleUrl", type.getOAuthConsoleUrl());
        o.addProperty("cliInstalled", cliInstalled);
        o.addProperty("supportsCliLogout", CliModelClient.supportsCliLogout(type, cliBin));
        o.addProperty("cliInstallHint", type.getCliInstallHint());
        o.addProperty("hasOAuthSession", OAuthSessionStore.hasUsableSession(type));
        o.addProperty("oauthStatus", oauthToken != null && oauthToken.hasAccessToken()
                ? oauthToken.statusSummary() : "Not authorized");
        o.addProperty("hasOAuthClientSecret", !SecretStorageService.getOAuthClientSecret(type).isBlank());
        o.addProperty("lightAccentHex", type.getLightAccentHex());
        o.addProperty("darkAccentHex", type.getDarkAccentHex());
        return o;
    }

    private void handleUpdateSettings(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);

        if (body.has("providers") && body.get("providers").isJsonObject()) {
            JsonObject providersObj = body.getAsJsonObject("providers");
            for (ModelProviderType type : ModelProviderType.values()) {
                if (!providersObj.has(type.name()) || !providersObj.get(type.name()).isJsonObject()) {
                    continue;
                }
                JsonObject po = providersObj.getAsJsonObject(type.name());
                ProviderConfig updated = mergeProviderConfig(type, configStore.getProviderConfig(type), po);
                configStore.setProviderConfig(type, updated);

                if (po.has("apiKey") && !po.get("apiKey").isJsonNull()) {
                    String rawKey = po.get("apiKey").getAsString();
                    if ("__CLEAR__".equals(rawKey)) {
                        SecretStorageService.saveApiKey(type, "");
                    } else if (!rawKey.isBlank()) {
                        SecretStorageService.saveApiKey(type, rawKey.trim());
                    }
                }
                if (po.has("oauthClientSecret") && !po.get("oauthClientSecret").isJsonNull()) {
                    String sec = po.get("oauthClientSecret").getAsString();
                    if ("__CLEAR__".equals(sec)) {
                        SecretStorageService.saveOAuthClientSecret(type, "");
                    } else if (!sec.isBlank()) {
                        SecretStorageService.saveOAuthClientSecret(type, sec.trim());
                    }
                }
            }
        }

        if (body.has("settings") && body.get("settings").isJsonObject()) {
            JsonObject s = body.getAsJsonObject("settings");
            if (s.has("defaultMode")) {
                configStore.setDefaultMode(parseEnum(OrchestrationMode.class, HttpTransport.getString(s, "defaultMode"), configStore.getDefaultMode()));
            }
            RoleAssignment curRoles = configStore.getRoleAssignment();
            ModelProviderType arch = parseEnum(ModelProviderType.class, HttpTransport.getString(s, "architectRole"), curRoles.getArchitect());
            ModelProviderType coder = parseEnum(ModelProviderType.class, HttpTransport.getString(s, "coderRole"), curRoles.getCoder());
            ModelProviderType rev = parseEnum(ModelProviderType.class, HttpTransport.getString(s, "reviewerRole"), curRoles.getReviewer());
            ModelProviderType chair = parseEnum(ModelProviderType.class, HttpTransport.getString(s, "synthesizerRole"), curRoles.getSynthesizer());
            configStore.setRoleAssignment(new RoleAssignment(arch, coder, rev, chair));

            if (s.has("maxReviewRounds")) {
                configStore.setMaxReviewRounds((int) HttpTransport.getLong(s, "maxReviewRounds"));
            }
            if (s.has("councilCrossCritique") && s.get("councilCrossCritique").isJsonPrimitive()) {
                configStore.setCouncilCrossCritique(s.get("councilCrossCritique").getAsBoolean());
            }
            if (s.has("skillPreset")) {
                AgentSkillConfig.Preset preset = parseEnum(
                        AgentSkillConfig.Preset.class,
                        HttpTransport.getString(s, "skillPreset"),
                        AgentSkillConfig.Preset.CUSTOM
                );
                if (preset != AgentSkillConfig.Preset.CUSTOM) {
                    configStore.setAgentSkills(AgentSkillConfig.forPreset(preset));
                }
            }
            if (s.has("agentSkills") && s.get("agentSkills").isJsonObject()) {
                AgentSkillConfig parsedSkills = GSON.fromJson(s.getAsJsonObject("agentSkills"), AgentSkillConfig.class);
                if (parsedSkills != null) {
                    configStore.setAgentSkills(parsedSkills);
                }
            }
            if (s.has("requestTimeoutSeconds")) {
                configStore.setRequestTimeoutSeconds((int) HttpTransport.getLong(s, "requestTimeoutSeconds"));
            }
            if (s.has("maxOutputTokens")) {
                configStore.setMaxOutputTokens((int) HttpTransport.getLong(s, "maxOutputTokens"));
            }
            if (s.has("customSystemInstructions")) {
                configStore.setCustomSystemInstructions(HttpTransport.getString(s, "customSystemInstructions"));
            }
        }
        if (body.has("authorizeWorkspaceByDefault") && body.get("authorizeWorkspaceByDefault").isJsonPrimitive()) {
            configStore.setAuthorizeWorkspaceByDefault(body.get("authorizeWorkspaceByDefault").getAsBoolean());
        }

        configStore.saveToDisk();
        sendJson(ex, 200, buildBootstrapPayload());
    }

    private void handleAutoDetect(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        boolean applyAll = body.has("applyAll") && body.get("applyAll").isJsonPrimitive()
                && body.get("applyAll").getAsBoolean();

        EnvironmentAutoDetector detector = new EnvironmentAutoDetector();
        EnvironmentAutoDetector.EnvironmentReport report;
        if (applyAll) {
            Map<ModelProviderType, ProviderConfig> cur = new LinkedHashMap<>();
            for (ModelProviderType t : ModelProviderType.values()) {
                cur.put(t, configStore.getProviderConfig(t));
            }
            report = detector.detectAll(cur, Map.of(), true, () -> false);
            for (ModelProviderType t : ModelProviderType.values()) {
                var det = report.providers().get(t);
                if (det != null) {
                    configStore.setProviderConfig(t, det.suggestedConfig());
                }
            }
            configStore.setAutoDetectedOnce(true);
            configStore.saveToDisk();
        } else {
            report = detector.applyFirstRunAutoDetect(configStore, () -> false);
        }

        JsonObject res = buildBootstrapPayload();
        res.addProperty("detectionSummary", report.summary());
        sendJson(ex, 200, res);
    }

    private void handleDiscoverModels(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        ModelProviderType type = parseEnum(ModelProviderType.class, HttpTransport.getString(body, "provider"), null);
        if (type == null) {
            sendJsonError(ex, 400, "Missing or invalid 'provider'");
            return;
        }
        ProviderConfig cfg = configStore.getProviderConfig(type);
        if (body.has("config") && body.get("config").isJsonObject()) {
            cfg = mergeProviderConfig(type, cfg, body.getAsJsonObject("config"));
        }
        String draftKey = HttpTransport.getString(body, "apiKey");
        boolean forceRefresh = !body.has("forceRefresh") || body.get("forceRefresh").getAsBoolean();

        ModelDiscoveryService discovery = new ModelDiscoveryService();
        ModelDiscoveryService.DiscoveryResult res = discovery.fetchAvailableModels(
                type, cfg, draftKey.isBlank() ? null : draftKey, forceRefresh, () -> false);

        JsonObject out = new JsonObject();
        out.addProperty("success", res.success());
        out.addProperty("sourceLabel", res.source());
        out.addProperty("errorMessage", res.errorMessage());
        JsonArray models = new JsonArray();
        for (var m : res.models()) {
            JsonObject mo = new JsonObject();
            mo.addProperty("id", m.id());
            mo.addProperty("displayName", m.displayName());
            models.add(mo);
        }
        out.add("models", models);
        sendJson(ex, 200, out);
    }

    private void handleTestProvider(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        ModelProviderType type = parseEnum(ModelProviderType.class, HttpTransport.getString(body, "provider"), null);
        if (type == null) {
            sendJsonError(ex, 400, "Missing or invalid 'provider'");
            return;
        }
        ProviderConfig cfg = configStore.getProviderConfig(type);
        if (body.has("config") && body.get("config").isJsonObject()) {
            cfg = mergeProviderConfig(type, cfg, body.getAsJsonObject("config"));
        }
        String draftKey = HttpTransport.getString(body, "apiKey");

        ModelClient client;
        if (customClientSupplier != null && customClientSupplier.get().containsKey(type)) {
            client = customClientSupplier.get().get(type);
        } else {
            client = ModelClientFactory.createClient(type, cfg, draftKey.isBlank() ? null : draftKey);
        }

        ModelRequest ping = new ModelRequest(
                "You are a health check responder.",
                "Reply with the single word OK.",
                List.of(),
                1024,
                30
        );
        ModelResponse resp = client.generate(ping, () -> false);
        JsonObject out = new JsonObject();
        out.addProperty("success", resp.success());
        out.addProperty("provider", type.name());
        out.addProperty("modelId", resp.modelId().isBlank() ? client.getModelId() : resp.modelId());
        out.addProperty("latencyMs", resp.latencyMs());
        out.addProperty("content", resp.content());
        out.addProperty("errorMessage", resp.errorMessage());
        sendJson(ex, 200, out);
    }

    private void handleCliLogin(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        ModelProviderType type = parseEnum(ModelProviderType.class, HttpTransport.getString(body, "provider"), null);
        if (type == null) {
            sendJsonError(ex, 400, "Missing or invalid 'provider'");
            return;
        }
        ProviderConfig cfg = configStore.getProviderConfig(type);
        String exe = HttpTransport.getString(body, "cliExecutable");
        if (exe.isBlank()) {
            exe = cfg.effectiveCliExecutable(type);
        }
        List<String> statusNotes = new CopyOnWriteArrayList<>();
        String outcome = CliModelClient.launchOfficialCliLogin(type, exe, statusNotes::add);
        JsonObject out = new JsonObject();
        out.addProperty("message", outcome);
        out.add("statusNotes", GSON.toJsonTree(statusNotes));
        out.add("bootstrap", buildBootstrapPayload());
        sendJson(ex, 200, out);
    }

    private void handleCliLogout(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        ModelProviderType type = parseEnum(ModelProviderType.class, HttpTransport.getString(body, "provider"), null);
        if (type == null) {
            sendJsonError(ex, 400, "Missing or invalid 'provider'");
            return;
        }
        ProviderConfig cfg = configStore.getProviderConfig(type);
        String exe = HttpTransport.getString(body, "cliExecutable");
        if (exe.isBlank()) {
            exe = cfg.effectiveCliExecutable(type);
        }
        String outcome = CliModelClient.launchOfficialCliLogout(type, exe);
        JsonObject out = new JsonObject();
        out.addProperty("message", outcome);
        out.add("bootstrap", buildBootstrapPayload());
        sendJson(ex, 200, out);
    }

    private void handleOAuthLogin(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        ModelProviderType type = parseEnum(ModelProviderType.class, HttpTransport.getString(body, "provider"), null);
        if (type == null) {
            sendJsonError(ex, 400, "Missing or invalid 'provider'");
            return;
        }
        ProviderConfig cfg = configStore.getProviderConfig(type);
        if (body.has("config") && body.get("config").isJsonObject()) {
            cfg = mergeProviderConfig(type, cfg, body.getAsJsonObject("config"));
            configStore.setProviderConfig(type, cfg);
            configStore.saveToDisk();
        }
        String secret = HttpTransport.getString(body, "oauthClientSecret");
        if (secret.isBlank()) {
            secret = SecretStorageService.getOAuthClientSecret(type);
        } else {
            SecretStorageService.saveOAuthClientSecret(type, secret);
        }

        OAuthPkceService pkce = new OAuthPkceService();
        OAuthPkceService.AuthResult res = pkce.authorizeInBrowser(type, cfg, secret, null, s -> {}, () -> false);
        if (res.success() && res.token() != null) {
            OAuthSessionStore.saveToken(type, res.token());
        }
        JsonObject out = new JsonObject();
        out.addProperty("success", res.success());
        out.addProperty("errorMessage", res.errorMessage());
        out.add("bootstrap", buildBootstrapPayload());
        sendJson(ex, 200, out);
    }

    private void handleOAuthLogout(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        ModelProviderType type = parseEnum(ModelProviderType.class, HttpTransport.getString(body, "provider"), null);
        if (type == null) {
            sendJsonError(ex, 400, "Missing or invalid 'provider'");
            return;
        }
        OAuthSessionStore.clearSession(type);
        JsonObject out = new JsonObject();
        out.addProperty("success", true);
        out.add("bootstrap", buildBootstrapPayload());
        sendJson(ex, 200, out);
    }

    private void handleSelectWorkspace(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        String rawPath = HttpTransport.getString(body, "path");
        if (rawPath.isBlank()) {
            configStore.setWorkspaceRoot("");
            configStore.saveToDisk();
            sendJson(ex, 200, buildBootstrapPayload());
            return;
        }
        String validationErr = workspaceService.validateWorkspaceRoot(rawPath);
        if (validationErr != null) {
            sendJsonError(ex, 400, validationErr);
            return;
        }
        Path real = workspaceService.resolveRealWorkspaceRoot(rawPath);
        configStore.setWorkspaceRoot(real.toString());
        configStore.saveToDisk();
        sendJson(ex, 200, buildBootstrapPayload());
    }

    private void handleReadWorkspaceFile(HttpExchange ex) throws IOException {
        Map<String, String> q = parseQuery(ex.getRequestURI());
        String relPath = q.getOrDefault("path", "");
        String root = configStore.getWorkspaceRoot();
        if (root.isBlank()) {
            sendJsonError(ex, 400, "No workspace folder selected.");
            return;
        }
        try {
            String content = workspaceService.readWorkspaceFile(root, relPath, 100_000);
            JsonObject out = new JsonObject();
            out.addProperty("path", relPath);
            out.addProperty("language", detectLanguageFromPath(relPath));
            out.addProperty("content", content);
            sendJson(ex, 200, out);
        } catch (IOException e) {
            sendJsonError(ex, 400, e.getMessage());
        }
    }

    private void handleStartOrchestration(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        String prompt = HttpTransport.getString(body, "prompt").trim();
        if (prompt.isEmpty()) {
            sendJsonError(ex, 400, "Enter a task or prompt before running orchestration.");
            return;
        }

        OrchestrationMode mode = parseEnum(
                OrchestrationMode.class,
                HttpTransport.getString(body, "mode"),
                configStore.getDefaultMode()
        );
        RoleAssignment curRoles = configStore.getRoleAssignment();
        RoleAssignment roles = new RoleAssignment(
                parseEnum(ModelProviderType.class, HttpTransport.getString(body, "architectRole"), curRoles.getArchitect()),
                parseEnum(ModelProviderType.class, HttpTransport.getString(body, "coderRole"), curRoles.getCoder()),
                parseEnum(ModelProviderType.class, HttpTransport.getString(body, "reviewerRole"), curRoles.getReviewer()),
                parseEnum(ModelProviderType.class, HttpTransport.getString(body, "synthesizerRole"), curRoles.getSynthesizer())
        );

        AgentSkillConfig skills = configStore.getAgentSkills();
        if (body.has("skillPreset")) {
            AgentSkillConfig.Preset preset = parseEnum(
                    AgentSkillConfig.Preset.class,
                    HttpTransport.getString(body, "skillPreset"),
                    AgentSkillConfig.Preset.CUSTOM
            );
            if (preset != AgentSkillConfig.Preset.CUSTOM) {
                skills = AgentSkillConfig.forPreset(preset);
            }
        }
        if (body.has("agentSkills") && body.get("agentSkills").isJsonObject()) {
            AgentSkillConfig custom = GSON.fromJson(body.getAsJsonObject("agentSkills"), AgentSkillConfig.class);
            if (custom != null) {
                skills = custom;
            }
        }

        boolean authorizeWorkspace = body.has("authorizeWorkspace") && body.get("authorizeWorkspace").isJsonPrimitive()
                ? body.get("authorizeWorkspace").getAsBoolean()
                : configStore.isAuthorizeWorkspaceByDefault();

        Map<ModelProviderType, ModelClient> clients = customClientSupplier != null
                ? new LinkedHashMap<>(customClientSupplier.get())
                : ModelClientFactory.createConfiguredClients(configStore);
        if (clients.isEmpty()) {
            sendJsonError(ex, 400,
                    "No AI models are connected yet. Click any provider pill in the top bar (Claude, ChatGPT, or Gemini) to sign in or paste an API key.");
            return;
        }

        // Build attachments from explicitly attached workspace files & inline snippets
        String workspaceRoot = configStore.getWorkspaceRoot();
        List<ContextAttachment> attachments = new ArrayList<>();
        Set<String> explicitRelPaths = new LinkedHashSet<>();

        if (body.has("attachedFiles") && body.get("attachedFiles").isJsonArray() && !workspaceRoot.isBlank()) {
            for (JsonElement el : body.getAsJsonArray("attachedFiles")) {
                if (!el.isJsonPrimitive()) continue;
                String rel = el.getAsString().trim();
                if (rel.isEmpty() || !explicitRelPaths.add(rel)) continue;
                try {
                    String content = workspaceService.readWorkspaceFile(workspaceRoot, rel, 60_000);
                    attachments.add(new ContextAttachment(rel, detectLanguageFromPath(rel), content, false, 0, 0, List.of()));
                } catch (IOException ignored) {
                }
            }
        }

        if (body.has("inlineSnippets") && body.get("inlineSnippets").isJsonArray()) {
            for (JsonElement el : body.getAsJsonArray("inlineSnippets")) {
                if (!el.isJsonObject()) continue;
                JsonObject sn = el.getAsJsonObject();
                String name = HttpTransport.getString(sn, "name");
                String code = HttpTransport.getString(sn, "content");
                if (!code.isBlank()) {
                    String label = name.isBlank() ? "snippet.txt" : name;
                    attachments.add(new ContextAttachment(label, detectLanguageFromPath(label), code, false, 0, 0, List.of()));
                }
            }
        }

        // Resolve authorized directories & workspace directory snapshot
        List<String> authDirs = new ArrayList<>();
        String primaryWorkDir = "";
        if (authorizeWorkspace && !workspaceRoot.isBlank() && workspaceService.validateWorkspaceRoot(workspaceRoot) == null) {
            primaryWorkDir = workspaceRoot;
            authDirs.add(workspaceRoot);
        }

        // Also include prompt-referenced subdirectories already covered by authorized workspace
        String userHome = System.getProperty("user.home", "");
        for (var det : WorkspacePathService.detectPromptPaths(prompt, userHome)) {
            if (!authDirs.isEmpty() && WorkspacePathService.isPathCoveredBy(det.canonicalPath(), authDirs)) {
                if (!det.isDirectory() && explicitRelPaths.size() < 20) {
                    try {
                        Path rootPath = Path.of(primaryWorkDir).toRealPath();
                        Path filePath = Path.of(det.canonicalPath()).toRealPath();
                        if (filePath.startsWith(rootPath)) {
                            String rel = rootPath.relativize(filePath).toString().replace('\\', '/');
                            if (explicitRelPaths.add(rel)) {
                                String content = workspaceService.readWorkspaceFile(primaryWorkDir, rel, 50_000);
                                attachments.add(new ContextAttachment(rel, detectLanguageFromPath(rel), content, false, 0, 0, List.of()));
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        String workspaceTreeMd = "";
        if (!primaryWorkDir.isBlank()) {
            boolean anyRestClient = clients.values().stream().anyMatch(c -> !(c instanceof CliModelClient));
            int maxSnapFiles = (anyRestClient && attachments.isEmpty()) ? 14 : 0;
            int maxSnapChars = (anyRestClient && attachments.isEmpty()) ? 80_000 : 0;
            WorkspacePathService.DirectorySnapshot snap = WorkspacePathService.collectDirectorySnapshot(
                    Path.of(primaryWorkDir), maxSnapFiles, maxSnapChars);
            workspaceTreeMd = snap.treeMarkdown();
            for (ContextAttachment att : snap.attachments()) {
                if (explicitRelPaths.add(att.relativePath())) {
                    attachments.add(att);
                }
            }
        }

        RunSession session;
        synchronized (runLock) {
            if (activeRun != null && !activeRun.finished) {
                sendJsonError(ex, 409, "An orchestration run is already in progress. Stop it first or wait for completion.");
                return;
            }
            String runId = "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            session = new RunSession(runId, mode, prompt);
            activeRun = session;
        }

        List<ChatMessage> historySnapshot;
        synchronized (conversationHistory) {
            historySnapshot = new ArrayList<>(conversationHistory);
        }

        OrchestrationEngine.RunOptions options = new OrchestrationEngine.RunOptions(
                mode,
                roles,
                attachments,
                historySnapshot,
                configStore.getMaxReviewRounds(),
                configStore.isCouncilCrossCritique(),
                configStore.getMaxOutputTokens(),
                configStore.getRequestTimeoutSeconds(),
                configStore.getCustomSystemInstructions(),
                skills,
                primaryWorkDir,
                authDirs,
                workspaceTreeMd
        );

        JsonObject startedPayload = new JsonObject();
        startedPayload.addProperty("mode", mode.name());
        startedPayload.addProperty("modeDisplayName", mode.getDisplayName());
        startedPayload.addProperty("prompt", prompt);
        startedPayload.addProperty("attachedCount", attachments.size());
        startedPayload.addProperty("workspaceRoot", primaryWorkDir);
        session.publish("run_started", startedPayload);

        final String runWorkspaceForDiff = workspaceRoot;
        executor.submit(() -> executeRunAsync(session, clients, prompt, options, runWorkspaceForDiff));

        JsonObject resp = new JsonObject();
        resp.addProperty("runId", session.runId);
        resp.addProperty("mode", mode.name());
        sendJson(ex, 200, resp);
    }

    private void executeRunAsync(
            RunSession session,
            Map<ModelProviderType, ModelClient> clients,
            String prompt,
            OrchestrationEngine.RunOptions options,
            String workspaceRoot
    ) {
        try {
            OrchestrationEngine engine = new OrchestrationEngine(clients);
            OrchestrationResult result = engine.execute(prompt, options, new OrchestrationListener() {
                @Override
                public void onStageStarted(String stageId, String stageName, ModelProviderType provider, String modelId) {
                    JsonObject ev = new JsonObject();
                    ev.addProperty("stageId", stageId);
                    ev.addProperty("stageName", stageName);
                    ev.addProperty("provider", provider.name());
                    ev.addProperty("providerShortName", provider.getShortName());
                    ev.addProperty("modelId", modelId == null ? "" : modelId);
                    session.publish("stage_started", ev);
                }

                @Override
                public void onStageCompleted(StageResult stageResult) {
                    session.publish("stage_completed", serializeStageResult(stageResult));
                }

                @Override
                public void onLog(String message) {
                    JsonObject ev = new JsonObject();
                    ev.addProperty("message", message);
                    session.publish("log", ev);
                }

                @Override
                public void onFailed(String errorMessage) {
                    JsonObject ev = new JsonObject();
                    ev.addProperty("errorMessage", errorMessage);
                    session.publish("log_error", ev);
                }
            }, session.cancelFlag::get);

            if (!result.cancelled() && !result.finalOutput().isBlank()) {
                synchronized (conversationHistory) {
                    conversationHistory.add(ChatMessage.user(prompt));
                    String summaryReply = result.finalOutput().length() > 16_000
                            ? result.finalOutput().substring(0, 16_000) + "\n...[truncated]"
                            : result.finalOutput();
                    conversationHistory.add(ChatMessage.assistant(summaryReply));
                    while (conversationHistory.size() > MAX_CONVERSATION_TURNS * 2) {
                        conversationHistory.remove(0);
                    }
                }
            }

            session.publish("run_completed", serializeOrchestrationResult(result, workspaceRoot));
        } catch (Throwable t) {
            JsonObject err = new JsonObject();
            err.addProperty("errorMessage", t.getMessage() == null ? t.toString() : t.getMessage());
            session.publish("run_failed", err);
        } finally {
            session.markFinished();
        }
    }

    private JsonObject serializeStageResult(StageResult sr) {
        JsonObject o = new JsonObject();
        o.addProperty("stageId", sr.stageId());
        o.addProperty("stageName", sr.stageName());
        o.addProperty("roleDescription", sr.roleDescription());
        o.addProperty("provider", sr.provider() != null ? sr.provider().name() : "");
        o.addProperty("providerShortName", sr.provider() != null ? sr.provider().getShortName() : "");
        o.addProperty("modelId", sr.modelId());
        o.addProperty("status", sr.status().name());
        o.addProperty("verdict", sr.verdict());
        ModelResponse resp = sr.response();
        if (resp != null) {
            o.addProperty("success", resp.success());
            o.addProperty("content", resp.content());
            o.addProperty("thinking", resp.thinking());
            o.addProperty("inputTokens", resp.inputTokens());
            o.addProperty("outputTokens", resp.outputTokens());
            o.addProperty("latencyMs", resp.latencyMs());
            o.addProperty("errorMessage", resp.errorMessage());
        } else {
            o.addProperty("success", false);
            o.addProperty("content", "");
            o.addProperty("thinking", "");
            o.addProperty("inputTokens", 0L);
            o.addProperty("outputTokens", 0L);
            o.addProperty("latencyMs", 0L);
            o.addProperty("errorMessage", "");
        }
        return o;
    }

    private JsonObject serializeOrchestrationResult(OrchestrationResult res, String workspaceRoot) {
        JsonObject o = new JsonObject();
        o.addProperty("mode", res.mode().name());
        o.addProperty("finalOutput", res.finalOutput());
        o.addProperty("totalLatencyMs", res.totalLatencyMs());
        o.addProperty("totalInputTokens", res.totalInputTokens());
        o.addProperty("totalOutputTokens", res.totalOutputTokens());
        o.addProperty("totalCachedInputTokens", res.totalCachedInputTokens());
        o.addProperty("estimatedCostUsd", res.estimatedCostUsd());
        o.addProperty("formattedCost", res.formattedCostSummary());
        o.addProperty("cancelled", res.cancelled());
        o.addProperty("errorSummary", res.errorSummary());
        o.addProperty("sessionTurns", conversationHistory.size() / 2);

        JsonArray stagesArr = new JsonArray();
        for (StageResult sr : res.stages()) {
            stagesArr.add(serializeStageResult(sr));
        }
        o.add("stages", stagesArr);

        JsonObject perProvider = new JsonObject();
        for (ModelProviderType p : ModelProviderType.values()) {
            StringBuilder pb = new StringBuilder();
            for (StageResult sr : res.stagesForProvider(p)) {
                if (pb.length() > 0) pb.append("\n\n---\n\n");
                pb.append("### ").append(sr.stageName());
                if (!sr.modelId().isBlank()) {
                    pb.append(" (`").append(sr.modelId()).append("`)");
                }
                pb.append("\n\n");
                if (sr.response() != null && sr.response().success()) {
                    pb.append(sr.response().content());
                } else if (sr.response() != null) {
                    pb.append("> **Error:** ").append(sr.response().errorMessage());
                }
            }
            perProvider.addProperty(p.name(), pb.toString());
        }
        o.add("providerOutputs", perProvider);

        JsonArray changesArr = new JsonArray();
        for (ProposedFileChange ch : res.proposedChanges()) {
            JsonObject co = new JsonObject();
            co.addProperty("filePath", ch.filePath());
            co.addProperty("displayName", ch.displayName());
            co.addProperty("language", ch.language());
            co.addProperty("code", ch.code());
            co.addProperty("hasExplicitPath", ch.hasExplicitPath());
            co.addProperty("sourceLabel", ch.sourceLabel());
            if (ch.hasExplicitPath() && !ch.filePath().isBlank()) {
                StudioWorkspaceService.FileDiffResult diff =
                        workspaceService.computeDiff(workspaceRoot, ch.filePath(), ch.code());
                co.add("diff", GSON.toJsonTree(diff));
            }
            changesArr.add(co);
        }
        o.add("proposedChanges", changesArr);
        return o;
    }

    private void handleOrchestrationSse(HttpExchange ex) throws IOException {
        Map<String, String> q = parseQuery(ex.getRequestURI());
        String runId = q.getOrDefault("runId", "");
        RunSession session = activeRun;
        if (session == null || (!runId.isBlank() && !session.runId.equals(runId))) {
            sendJsonError(ex, 404, "Orchestration run not found: " + runId);
            return;
        }

        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection", "keep-alive");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);

        OutputStream os = ex.getResponseBody();
        try {
            session.addSubscriberAndReplay(os);
            while (!session.finished) {
                Thread.sleep(5000);
                if (!session.finished) {
                    synchronized (session) {
                        os.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                }
            }
        } catch (IOException | InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            session.subscribers.remove(os);
            try {
                os.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void handleCancelOrchestration(HttpExchange ex) throws IOException {
        RunSession session = activeRun;
        boolean cancelled = false;
        if (session != null && !session.finished) {
            session.cancelFlag.set(true);
            cancelled = true;
        }
        JsonObject out = new JsonObject();
        out.addProperty("cancelled", cancelled);
        sendJson(ex, 200, out);
    }

    private void handleComputeDiff(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        String relPath = HttpTransport.getString(body, "filePath");
        String code = HttpTransport.getString(body, "code");
        StudioWorkspaceService.FileDiffResult diff =
                workspaceService.computeDiff(configStore.getWorkspaceRoot(), relPath, code);
        sendJson(ex, 200, GSON.toJsonTree(diff).getAsJsonObject());
    }

    private void handleApplyChanges(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        String root = configStore.getWorkspaceRoot();
        if (root.isBlank()) {
            sendJsonError(ex, 400, "Select a workspace folder in the top bar before applying file changes.");
            return;
        }
        List<StudioWorkspaceService.FileWriteRequest> items = new ArrayList<>();
        if (body.has("files") && body.get("files").isJsonArray()) {
            for (JsonElement el : body.getAsJsonArray("files")) {
                if (!el.isJsonObject()) continue;
                JsonObject fo = el.getAsJsonObject();
                String path = HttpTransport.getString(fo, "filePath");
                String content = fo.has("code") && !fo.get("code").isJsonNull()
                        ? fo.get("code").getAsString()
                        : HttpTransport.getString(fo, "content");
                items.add(new StudioWorkspaceService.FileWriteRequest(path, content));
            }
        }
        StudioWorkspaceService.ApplyOutcome outcome = workspaceService.applyChanges(root, items);
        sendJson(ex, outcome.success() ? 200 : 400, GSON.toJsonTree(outcome).getAsJsonObject());
    }

    private static ProviderConfig mergeProviderConfig(ModelProviderType type, ProviderConfig base, JsonObject po) {
        ProviderConfig cfg = base == null ? ProviderConfig.defaultsFor(type) : base.copy();
        if (po.has("enabled") && po.get("enabled").isJsonPrimitive()) {
            cfg.enabled = po.get("enabled").getAsBoolean();
        }
        if (po.has("connectionMode")) {
            cfg.connectionMode = parseEnum(ConnectionMode.class, HttpTransport.getString(po, "connectionMode"), cfg.connectionMode);
        }
        if (po.has("modelId") && !po.get("modelId").isJsonNull()) {
            cfg.modelId = po.get("modelId").getAsString().trim();
        }
        if (po.has("baseUrl") && !po.get("baseUrl").isJsonNull()) {
            String url = po.get("baseUrl").getAsString().trim();
            cfg.baseUrl = url.isBlank() ? type.getDefaultBaseUrl() : url;
        }
        if (po.has("openAiApiStyle")) {
            cfg.openAiApiStyle = parseEnum(OpenAiApiStyle.class, HttpTransport.getString(po, "openAiApiStyle"), cfg.openAiApiStyle);
        }
        if (po.has("geminiApiStyle")) {
            cfg.geminiApiStyle = parseEnum(GeminiApiStyle.class, HttpTransport.getString(po, "geminiApiStyle"), cfg.geminiApiStyle);
        }
        if (po.has("anthropicVersion") && !po.get("anthropicVersion").isJsonNull()) {
            String ver = po.get("anthropicVersion").getAsString().trim();
            if (!ver.isBlank()) cfg.anthropicVersion = ver;
        }
        if (po.has("cliExecutable") && !po.get("cliExecutable").isJsonNull()) {
            String requestedExe = po.get("cliExecutable").getAsString().trim();
            String currentExe = cfg.cliExecutable == null ? "" : cfg.cliExecutable.trim();
            if (!requestedExe.isEmpty() && !requestedExe.equals(currentExe)
                    && !requestedExe.equals(type.getDefaultCliExecutable())) {
                throw new SecurityException(
                        "Changing CLI executable paths is disabled in --web mode for security. Configure custom executables in the desktop app or studio-config.json.");
            }
        }
        if (po.has("cliArgs") && !po.get("cliArgs").isJsonNull()) {
            String requestedArgs = po.get("cliArgs").getAsString().trim();
            String currentArgs = cfg.cliArgs == null ? "" : cfg.cliArgs.trim();
            if (!requestedArgs.isEmpty() && !requestedArgs.equals(currentArgs)
                    && !requestedArgs.equals(type.getDefaultCliArgs())) {
                throw new SecurityException(
                        "Changing CLI argument templates is disabled in --web mode for security.");
            }
        }
        if (po.has("oauthClientId") && !po.get("oauthClientId").isJsonNull()) {
            cfg.oauthClientId = po.get("oauthClientId").getAsString().trim();
        }
        if (po.has("oauthAuthorizeUrl") && !po.get("oauthAuthorizeUrl").isJsonNull()) {
            String u = po.get("oauthAuthorizeUrl").getAsString().trim();
            cfg.oauthAuthorizeUrl = u.isBlank() ? type.getDefaultOAuthAuthorizeUrl() : u;
        }
        if (po.has("oauthTokenUrl") && !po.get("oauthTokenUrl").isJsonNull()) {
            String u = po.get("oauthTokenUrl").getAsString().trim();
            cfg.oauthTokenUrl = u.isBlank() ? type.getDefaultOAuthTokenUrl() : u;
        }
        if (po.has("oauthScopes") && !po.get("oauthScopes").isJsonNull()) {
            String sc = po.get("oauthScopes").getAsString().trim();
            cfg.oauthScopes = sc.isBlank() ? type.getDefaultOAuthScopes() : sc;
        }
        if (po.has("oauthCallbackPort") && po.get("oauthCallbackPort").isJsonPrimitive()) {
            cfg.oauthCallbackPort = (int) HttpTransport.getLong(po, "oauthCallbackPort");
        }
        if (po.has("oauthTemporaryOnly") && po.get("oauthTemporaryOnly").isJsonPrimitive()) {
            cfg.oauthTemporaryOnly = po.get("oauthTemporaryOnly").getAsBoolean();
        }
        return cfg;
    }

    private static String skillFieldName(AgentSkill skill) {
        return switch (skill) {
            case NO_BLIND_AGREEMENT -> "noBlindAgreement";
            case TOPIC_BY_TOPIC_AUDIT -> "topicByTopicAudit";
            case DETAIL_PRECISION -> "detailPrecision";
            case ANONYMIZED_BLIND_REVIEW -> "anonymizedBlindReview";
            case DEVILS_ADVOCATE -> "devilsAdvocate";
            case SURGICAL_MINIMAL_DIFF -> "surgicalMinimalDiff";
            case SECURITY_THREAT_GUARD -> "securityThreatGuard";
            case REGRESSION_TEST_PROOF -> "regressionTestProof";
        };
    }

    private static String workspaceDisplayName(String root) {
        if (root == null || root.isBlank()) {
            return "No workspace selected";
        }
        try {
            Path p = Path.of(root);
            Path fn = p.getFileName();
            return fn != null ? fn.toString() : root;
        } catch (Exception e) {
            return root;
        }
    }

    private static String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return "";
        }
        String t = secret.trim();
        if (t.length() <= 8) {
            return "••••••••";
        }
        return t.substring(0, 4) + "••••" + t.substring(t.length() - 4);
    }

    private static String detectLanguageFromPath(String relPath) {
        if (relPath == null) return "";
        String lower = relPath.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String ext = dot >= 0 ? lower.substring(dot + 1) : "";
        return switch (ext) {
            case "py" -> "python";
            case "java" -> "java";
            case "kt", "kts" -> "kotlin";
            case "ts", "tsx" -> "typescript";
            case "js", "jsx", "mjs" -> "javascript";
            case "go" -> "go";
            case "rs" -> "rust";
            case "rb" -> "ruby";
            case "c", "h" -> "c";
            case "cpp", "cc", "cxx", "hpp" -> "cpp";
            case "cs" -> "csharp";
            case "json" -> "json";
            case "yml", "yaml" -> "yaml";
            case "toml" -> "toml";
            case "xml" -> "xml";
            case "html" -> "html";
            case "css" -> "css";
            case "sql" -> "sql";
            case "sh", "bash", "zsh" -> "bash";
            case "md" -> "markdown";
            default -> ext;
        };
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> enumClass, String raw, E fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(enumClass, raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private static JsonObject readJsonBody(HttpExchange ex) throws IOException {
        byte[] bytes = ex.getRequestBody().readAllBytes();
        if (bytes.length == 0) {
            return new JsonObject();
        }
        String text = new String(bytes, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return new JsonObject();
        }
        JsonElement el = JsonParser.parseString(text);
        return el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
    }

    private static Map<String, String> parseQuery(URI uri) {
        Map<String, String> map = new LinkedHashMap<>();
        String raw = uri == null ? null : uri.getRawQuery();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            if (eq < 0) {
                map.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            } else {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static void sendJsonError(HttpExchange ex, int status, String message) throws IOException {
        JsonObject err = new JsonObject();
        err.addProperty("error", message == null ? "Error" : message);
        sendJson(ex, status, err);
    }

    private static void sendJson(HttpExchange ex, int status, JsonObject obj) throws IOException {
        byte[] bytes = GSON.toJson(obj).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}

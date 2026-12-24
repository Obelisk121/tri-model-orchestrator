package io.github.obelisk121.trimodel.settings;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.obelisk121.trimodel.model.ModelProviderType;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Secure storage for API keys, optional OAuth client secrets, and optionally persisted OAuth tokens.
 * Uses JetBrains PasswordSafe automatically when running inside PyCharm/IntelliJ, an owner-only (0600)
 * local file store when running in the standalone Web Studio App, or an in-memory store during tests,
 * with standard environment variable fallbacks.
 */
public final class SecretStorageService {
    private static final String SUBSYSTEM = "TriModelAiOrchestrator";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<String, String> CACHE = new ConcurrentHashMap<>();
    private static final AtomicBoolean CACHE_LOADED = new AtomicBoolean(false);
    private static final Object FILE_LOCK = new Object();
    private static volatile Path standaloneSecretsFile = null;

    private SecretStorageService() {
    }

    /**
     * Enables persistent owner-only (0600) credential storage for the standalone desktop/web application.
     */
    public static void enableStandaloneFileStore(Path secretsFile) {
        synchronized (FILE_LOCK) {
            standaloneSecretsFile = secretsFile;
            if (secretsFile != null && Files.isRegularFile(secretsFile)) {
                try {
                    String raw = Files.readString(secretsFile, StandardCharsets.UTF_8);
                    JsonElement parsed = JsonParser.parseString(raw);
                    if (parsed.isJsonObject()) {
                        JsonObject obj = parsed.getAsJsonObject();
                        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
                            if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                                CACHE.put(entry.getKey(), entry.getValue().getAsString().trim());
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            CACHE_LOADED.set(true);
        }
    }

    /**
     * Loads credentials from PasswordSafe on a pooled thread so UI badges never block the EDT.
     */
    public static void warmCacheAsync(Runnable onLoaded) {
        Object app = getIntelliJApplication();
        if (app == null) {
            CACHE_LOADED.set(true);
            if (onLoaded != null) onLoaded.run();
            return;
        }
        Runnable loader = () -> {
            for (ModelProviderType type : ModelProviderType.values()) {
                readKeyFromSafe(apiKeySlot(type));
                readKeyFromSafe(oauthSecretSlot(type));
                readKeyFromSafe(oauthTokenSlot(type));
            }
            CACHE_LOADED.set(true);
            if (onLoaded != null) {
                onLoaded.run();
            }
        };
        if (!executeOnIntelliJPooledThread(app, loader)) {
            Thread t = new Thread(loader, "TriModel-SecretWarmup");
            t.setDaemon(true);
            t.start();
        }
    }

    // ---- API Keys ----

    public static String getStoredApiKey(ModelProviderType provider) {
        return getSlot(apiKeySlot(provider));
    }

    public static void saveApiKey(ModelProviderType provider, String apiKey) {
        saveSlot(apiKeySlot(provider), apiKey);
    }

    /**
     * Resolves an API key from PasswordSafe / local store first, then falls back to standard environment variables.
     */
    public static String resolveApiKey(ModelProviderType provider) {
        String stored = getStoredApiKey(provider);
        if (!stored.isBlank()) {
            return stored;
        }
        String envVal = System.getenv(provider.getEnvVarName());
        if (envVal != null && !envVal.isBlank()) {
            return envVal.trim();
        }
        if (provider == ModelProviderType.GEMINI) {
            String googleKey = System.getenv("GOOGLE_API_KEY");
            if (googleKey != null && !googleKey.isBlank()) {
                return googleKey.trim();
            }
        }
        return "";
    }

    public static boolean hasEnvironmentKey(ModelProviderType provider) {
        String envVal = System.getenv(provider.getEnvVarName());
        if (envVal != null && !envVal.isBlank()) {
            return true;
        }
        if (provider == ModelProviderType.GEMINI) {
            String googleKey = System.getenv("GOOGLE_API_KEY");
            return googleKey != null && !googleKey.isBlank();
        }
        return false;
    }

    // ---- Optional OAuth Client Secret (e.g., Google Desktop OAuth apps) ----

    public static String getOAuthClientSecret(ModelProviderType provider) {
        return getSlot(oauthSecretSlot(provider));
    }

    public static void saveOAuthClientSecret(ModelProviderType provider, String clientSecret) {
        saveSlot(oauthSecretSlot(provider), clientSecret);
    }

    // ---- Optional Persistent OAuth Token (only written when temporaryOnly == false) ----

    public static String getPersistedOAuthTokenJson(ModelProviderType provider) {
        return getSlot(oauthTokenSlot(provider));
    }

    public static void savePersistedOAuthTokenJson(ModelProviderType provider, String tokenJson) {
        saveSlot(oauthTokenSlot(provider), tokenJson);
    }

    // ---- Shared Slot Helpers ----

    private static String getSlot(String slot) {
        if (CACHE.containsKey(slot)) {
            return CACHE.getOrDefault(slot, "");
        }
        Object app = getIntelliJApplication();
        if (app == null) {
            return "";
        }
        if (isIntelliJDispatchThread(app) && !CACHE_LOADED.get()) {
            return "";
        }
        return readKeyFromSafe(slot);
    }

    private static String readKeyFromSafe(String slot) {
        try {
            Class<?> psClass = Class.forName("com.intellij.ide.passwordSafe.PasswordSafe");
            Object psInstance = psClass.getMethod("getInstance").invoke(null);
            Class<?> attrClass = Class.forName("com.intellij.credentialStore.CredentialAttributes");
            Object attrs = createCredentialAttributes(attrClass, slot);
            Method getPassword = psClass.getMethod("getPassword", attrClass);
            Object pwdObj = getPassword.invoke(psInstance, attrs);
            String normalized = pwdObj == null ? "" : pwdObj.toString().trim();
            CACHE.put(slot, normalized);
            return normalized;
        } catch (Throwable ignored) {
            return CACHE.getOrDefault(slot, "");
        }
    }

    private static void saveSlot(String slot, String value) {
        String normalized = value == null ? "" : value.trim();
        CACHE.put(slot, normalized);
        CACHE_LOADED.set(true);

        Path targetFile = standaloneSecretsFile;
        if (targetFile != null) {
            persistStandaloneSecretsFile(targetFile);
        }

        Object app = getIntelliJApplication();
        if (app == null) {
            return;
        }
        Runnable writer = () -> {
            try {
                Class<?> psClass = Class.forName("com.intellij.ide.passwordSafe.PasswordSafe");
                Object psInstance = psClass.getMethod("getInstance").invoke(null);
                Class<?> attrClass = Class.forName("com.intellij.credentialStore.CredentialAttributes");
                Class<?> credClass = Class.forName("com.intellij.credentialStore.Credentials");
                Object attrs = createCredentialAttributes(attrClass, slot);
                Object creds = null;
                if (!normalized.isEmpty()) {
                    Constructor<?> ctor = credClass.getConstructor(String.class, CharSequence.class);
                    creds = ctor.newInstance(slot, normalized);
                }
                Method setMethod = psClass.getMethod("set", attrClass, credClass);
                setMethod.invoke(psInstance, attrs, creds);
            } catch (Throwable ignored) {
            }
        };
        if (!executeOnIntelliJPooledThread(app, writer)) {
            writer.run();
        }
    }

    private static void persistStandaloneSecretsFile(Path targetFile) {
        synchronized (FILE_LOCK) {
            try {
                Path parent = targetFile.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                    restrictOwnerOnlyPermissions(parent, true);
                }
                JsonObject obj = new JsonObject();
                for (Map.Entry<String, String> e : CACHE.entrySet()) {
                    if (e.getValue() != null && !e.getValue().isBlank()) {
                        obj.addProperty(e.getKey(), e.getValue());
                    }
                }
                Path tmp = targetFile.resolveSibling(targetFile.getFileName() + ".tmp");
                Files.writeString(tmp, GSON.toJson(obj) + "\n", StandardCharsets.UTF_8);
                restrictOwnerOnlyPermissions(tmp, false);
                Files.move(tmp, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                restrictOwnerOnlyPermissions(targetFile, false);
            } catch (IOException ignored) {
                try {
                    JsonObject obj = new JsonObject();
                    for (Map.Entry<String, String> e : CACHE.entrySet()) {
                        if (e.getValue() != null && !e.getValue().isBlank()) {
                            obj.addProperty(e.getKey(), e.getValue());
                        }
                    }
                    Files.writeString(targetFile, GSON.toJson(obj) + "\n", StandardCharsets.UTF_8);
                    restrictOwnerOnlyPermissions(targetFile, false);
                } catch (IOException ignoredFallback) {
                }
            }
        }
    }

    public static void restrictOwnerOnlyPermissions(Path path, boolean directory) {
        try {
            Set<PosixFilePermission> perms = directory
                    ? EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
                    : EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(path, perms);
        } catch (Throwable ignored) {
            // Non-POSIX filesystem (e.g. Windows NTFS)
        }
    }

    private static Object createCredentialAttributes(Class<?> attrClass, String slot) throws Exception {
        Class<?> ktClass = Class.forName("com.intellij.credentialStore.CredentialAttributesKt");
        Method genName = ktClass.getMethod("generateServiceName", String.class, String.class);
        String serviceName = (String) genName.invoke(null, SUBSYSTEM, slot);
        return attrClass.getConstructor(String.class, String.class).newInstance(serviceName, slot);
    }

    private static Object getIntelliJApplication() {
        try {
            Class<?> appMgr = Class.forName("com.intellij.openapi.application.ApplicationManager");
            return appMgr.getMethod("getApplication").invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isIntelliJDispatchThread(Object app) {
        try {
            Object res = app.getClass().getMethod("isDispatchThread").invoke(app);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean executeOnIntelliJPooledThread(Object app, Runnable task) {
        try {
            app.getClass().getMethod("executeOnPooledThread", Runnable.class).invoke(app, task);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String apiKeySlot(ModelProviderType provider) {
        return provider.name();
    }

    private static String oauthSecretSlot(ModelProviderType provider) {
        return provider.name() + "_OAUTH_CLIENT_SECRET";
    }

    private static String oauthTokenSlot(ModelProviderType provider) {
        return provider.name() + "_OAUTH_TOKEN";
    }
}

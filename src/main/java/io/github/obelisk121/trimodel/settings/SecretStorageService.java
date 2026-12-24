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
import java.util.List;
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
    private static volatile boolean standaloneKeychainActive = false;

    private SecretStorageService() {
    }

    public static boolean isUsingOsKeychain() {
        return getIntelliJApplication() != null || standaloneKeychainActive;
    }

    /**
     * Enables persistent credential storage for the standalone desktop/web application,
     * preferring the native OS Keychain (macOS Keychain, Linux Secret Service, or Windows Credential Vault)
     * and migrating any legacy 0600 secrets.json entries automatically.
     */
    public static void enableStandaloneFileStore(Path secretsFile) {
        synchronized (FILE_LOCK) {
            standaloneSecretsFile = secretsFile;
            boolean keychainReady = probeOsKeychainAvailable();
            standaloneKeychainActive = keychainReady;

            if (keychainReady) {
                for (ModelProviderType type : ModelProviderType.values()) {
                    for (String slot : new String[]{apiKeySlot(type), oauthSecretSlot(type), oauthTokenSlot(type)}) {
                        String kcVal = readFromOsKeychain(slot);
                        if (kcVal != null && !kcVal.isBlank()) {
                            CACHE.put(slot, kcVal.trim());
                        }
                    }
                }
            }

            if (secretsFile != null && Files.isRegularFile(secretsFile)) {
                boolean migratedAll = keychainReady;
                try {
                    String raw = Files.readString(secretsFile, StandardCharsets.UTF_8);
                    JsonElement parsed = JsonParser.parseString(raw);
                    if (parsed.isJsonObject()) {
                        JsonObject obj = parsed.getAsJsonObject();
                        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
                            if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                                String val = entry.getValue().getAsString().trim();
                                if (!val.isEmpty()) {
                                    CACHE.put(entry.getKey(), val);
                                    if (keychainReady && !writeToOsKeychain(entry.getKey(), val)) {
                                        migratedAll = false;
                                    }
                                }
                            }
                        }
                    }
                    if (keychainReady && migratedAll) {
                        Files.deleteIfExists(secretsFile);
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
     * Resolves an API key from PasswordSafe / OS Keychain first, then falls back to standard environment variables.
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
        if (standaloneKeychainActive) {
            String kc = readFromOsKeychain(slot);
            if (kc != null && !kc.isBlank()) {
                CACHE.put(slot, kc.trim());
                return kc.trim();
            }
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
            boolean savedInKeychain = standaloneKeychainActive && writeToOsKeychain(slot, normalized);
            if (!savedInKeychain) {
                persistStandaloneSecretsFile(targetFile);
            } else {
                try {
                    Files.deleteIfExists(targetFile);
                } catch (IOException ignored) {
                }
            }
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

    private static boolean probeOsKeychainAvailable() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (os.contains("mac") || os.contains("darwin")) {
            return Files.isExecutable(Path.of("/usr/bin/security"));
        }
        if (os.contains("linux")) {
            String dbus = System.getenv("DBUS_SESSION_BUS_ADDRESS");
            if (dbus == null || dbus.isBlank()) {
                return false;
            }
            return Files.isExecutable(Path.of("/usr/bin/secret-tool"))
                    || io.github.obelisk121.trimodel.provider.CliModelClient.resolveExecutable("secret-tool") != null;
        }
        if (os.contains("win")) {
            return io.github.obelisk121.trimodel.provider.CliModelClient.resolveExecutable("powershell.exe") != null;
        }
        return false;
    }

    private static String readFromOsKeychain(String slot) {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        try {
            if (os.contains("mac") || os.contains("darwin")) {
                ProcessResult r = runKeychainCmd(
                        List.of("/usr/bin/security", "find-generic-password", "-s", SUBSYSTEM, "-a", slot, "-w"),
                        null, Map.of());
                return r.exitCode == 0 ? r.stdout.trim() : "";
            }
            if (os.contains("linux")) {
                String bin = io.github.obelisk121.trimodel.provider.CliModelClient.resolveExecutable("secret-tool");
                if (bin == null) bin = "/usr/bin/secret-tool";
                ProcessResult r = runKeychainCmd(
                        List.of(bin, "lookup", "service", SUBSYSTEM, "account", slot),
                        null, Map.of());
                return r.exitCode == 0 ? r.stdout.trim() : "";
            }
            if (os.contains("win")) {
                String ps = "$ErrorActionPreference='Stop'; "
                        + "[void][Windows.Security.Credentials.PasswordVault,Windows.Security.Credentials,ContentType=WindowsRuntime]; "
                        + "$v=New-Object Windows.Security.Credentials.PasswordVault; "
                        + "try { $c=$v.Retrieve('" + SUBSYSTEM + "',$env:TRIMODEL_SLOT); $c.RetrievePassword(); Write-Output $c.Password } catch { exit 1 }";
                ProcessResult r = runKeychainCmd(
                        List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", ps),
                        null, Map.of("TRIMODEL_SLOT", slot));
                return r.exitCode == 0 ? r.stdout.trim() : "";
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static boolean writeToOsKeychain(String slot, String value) {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        try {
            if (os.contains("mac") || os.contains("darwin")) {
                if (value == null || value.isEmpty()) {
                    runKeychainCmd(List.of("/usr/bin/security", "delete-generic-password", "-s", SUBSYSTEM, "-a", slot),
                            null, Map.of());
                    return true;
                }
                // Pipe subcommand via `security -i` stdin so the API key never appears in `ps` process argv
                String cmdLine = "add-generic-password -U -s \"" + escapeQuotes(SUBSYSTEM)
                        + "\" -a \"" + escapeQuotes(slot)
                        + "\" -w \"" + escapeQuotes(value) + "\"\n";
                ProcessResult r = runKeychainCmd(List.of("/usr/bin/security", "-i"), cmdLine, Map.of());
                return r.exitCode == 0;
            }
            if (os.contains("linux")) {
                String bin = io.github.obelisk121.trimodel.provider.CliModelClient.resolveExecutable("secret-tool");
                if (bin == null) bin = "/usr/bin/secret-tool";
                if (value == null || value.isEmpty()) {
                    runKeychainCmd(List.of(bin, "clear", "service", SUBSYSTEM, "account", slot), null, Map.of());
                    return true;
                }
                ProcessResult r = runKeychainCmd(
                        List.of(bin, "store", "--label=Tri-Model AI Orchestrator", "service", SUBSYSTEM, "account", slot),
                        value, Map.of());
                return r.exitCode == 0;
            }
            if (os.contains("win")) {
                if (value == null || value.isEmpty()) {
                    String delPs = "[void][Windows.Security.Credentials.PasswordVault,Windows.Security.Credentials,ContentType=WindowsRuntime]; "
                            + "$v=New-Object Windows.Security.Credentials.PasswordVault; "
                            + "try { $c=$v.Retrieve('" + SUBSYSTEM + "',$env:TRIMODEL_SLOT); $v.Remove($c) } catch {}";
                    runKeychainCmd(List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", delPs),
                            null, Map.of("TRIMODEL_SLOT", slot));
                    return true;
                }
                String addPs = "$ErrorActionPreference='Stop'; "
                        + "$sec=[Console]::In.ReadToEnd(); "
                        + "[void][Windows.Security.Credentials.PasswordVault,Windows.Security.Credentials,ContentType=WindowsRuntime]; "
                        + "$v=New-Object Windows.Security.Credentials.PasswordVault; "
                        + "try { $old=$v.Retrieve('" + SUBSYSTEM + "',$env:TRIMODEL_SLOT); $v.Remove($old) } catch {}; "
                        + "$v.Add((New-Object Windows.Security.Credentials.PasswordCredential('" + SUBSYSTEM + "',$env:TRIMODEL_SLOT,$sec)))";
                ProcessResult r = runKeychainCmd(
                        List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", addPs),
                        value, Map.of("TRIMODEL_SLOT", slot));
                return r.exitCode == 0;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String escapeQuotes(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private record ProcessResult(int exitCode, String stdout) {
    }

    private static ProcessResult runKeychainCmd(List<String> cmd, String stdinPayload, Map<String, String> extraEnv)
            throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        if (extraEnv != null && !extraEnv.isEmpty()) {
            pb.environment().putAll(extraEnv);
        }
        Process p = pb.start();
        if (stdinPayload != null) {
            try (var os = p.getOutputStream()) {
                os.write(stdinPayload.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } else {
            p.getOutputStream().close();
        }
        byte[] outBytes = p.getInputStream().readAllBytes();
        p.getErrorStream().readAllBytes();
        boolean done = p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            return new ProcessResult(-1, "");
        }
        return new ProcessResult(p.exitValue(), new String(outBytes, StandardCharsets.UTF_8));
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

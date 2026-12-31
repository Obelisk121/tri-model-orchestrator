package io.github.obelisk121.trimodel.provider;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.obelisk121.trimodel.auth.BrowserOpener;
import io.github.obelisk121.trimodel.model.ChatMessage;
import io.github.obelisk121.trimodel.model.ModelProgressEvent;
import io.github.obelisk121.trimodel.model.ModelProviderType;
import io.github.obelisk121.trimodel.model.ModelRequest;
import io.github.obelisk121.trimodel.model.ModelResponse;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Executes a local AI CLI tool (claude, codex, or Google Antigravity agy) without shell interpolation.
 * Automatically resolves macOS, Linux, and Windows executable paths, normalizes per-CLI arguments
 * and live-selected model flags, streams live tool/file progress events, checks authentication status,
 * and runs browser sign-in/sign-out.
 */
public final class CliModelClient implements ModelClient {
    private static final Gson GSON = new Gson();
    private static final Pattern URL_PATTERN = Pattern.compile("https://[^\\s\"'<>\\])]+");
    private static final Pattern ANSI_ESCAPE_PATTERN = Pattern.compile(
            "\\u001B\\[[;?\\d]*[ -/]*[@-~]|\\u001B\\](?:[^\\u0007\\u001B]|\\u001B[^\\\\])*(?:\\u0007|\\u001B\\\\)");
    private static final Pattern FILE_HEADER_PROGRESS_PATTERN =
            Pattern.compile("###\\s*FILE:\\s*([^\\r\\n`]+)");
    public static final String CLAUDE_READONLY_ALLOWED_TOOLS =
            "Read(*),Glob,Grep,Bash(ls *),Bash(find *),Bash(git status *),Bash(git diff *),Bash(git log *)";
    public static final String CLAUDE_WORKTREE_WRITE_ALLOWED_TOOLS =
            "Read(*),Glob,Grep,Edit(*),Write(*),MultiEdit,Bash(ls *),Bash(find *),Bash(git status *),Bash(git diff *),Bash(git log *)";
    public static final String CLAUDE_SECRET_READ_DENY_RULES =
            "Read(./.env),Read(./.env.*),Read(**/.env),Read(**/.env.*),Read(**/*.pem),Read(**/*.key),Read(**/*id_rsa*),Read(**/*id_ed25519*)";
    public static final String CLAUDE_DISALLOWED_WRITE_TOOLS =
            "Write,Edit,NotebookEdit," + CLAUDE_SECRET_READ_DENY_RULES;
    public static final String CLAUDE_SANDBOX_SETTINGS_JSON =
            "{\"permissions\":{\"blockReadsOutsideWorkingDirectories\":true,"
                    + "\"deny\":[\"Read(./.env)\",\"Read(./.env.*)\",\"Read(**/.env)\",\"Read(**/.env.*)\","
                    + "\"Read(**/*.pem)\",\"Read(**/*.key)\",\"Read(**/*id_rsa*)\",\"Read(**/*id_ed25519*)\"]}}";
    public static final String AGY_READONLY_SETTINGS_JSON =
            "{\"toolPermission\":\"proceed-in-sandbox\",\"enableTerminalSandbox\":true,"
                    + "\"artifactReviewPolicy\":\"always-proceed\",\"allowNonWorkspaceAccess\":false,"
                    + "\"permissions\":{\"deny\":[\"write_file(*)\",\"read_file(.env)\"]}}";
    public static final String AGY_WORKTREE_WRITE_SETTINGS_JSON =
            "{\"toolPermission\":\"proceed-in-sandbox\",\"enableTerminalSandbox\":true,"
                    + "\"artifactReviewPolicy\":\"always-proceed\"}";
    public static final int MIN_WORKSPACE_CLI_TIMEOUT_SECONDS = 360;
    public static final int MAX_SAFE_AGY_CLI_ARG_CHARS = 24_000;
    public static final int DEFAULT_STARTUP_ACK_TIMEOUT_SECONDS = 55;
    private static final int ACTIVITY_HEARTBEAT_WINDOW_SECONDS = 240;
    private static final long PATH_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final String MISSING_EXE_SENTINEL = "__MISSING__";

    private static volatile List<String> cachedBinDirectories = null;
    private static volatile long cachedBinDirectoriesNanos = 0L;
    private static final Map<String, String> RESOLVED_EXECUTABLE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> CLAUDE_PARTIAL_MSG_SUPPORT_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, String> CLI_HELP_TEXT_CACHE = new ConcurrentHashMap<>();
    private static volatile long resolvedExecutableCacheNanos = 0L;

    public enum AuthState {
        NOT_INSTALLED,
        SIGNED_IN,
        SIGNED_OUT,
        UNKNOWN
    }

    public record CliAuthStatus(boolean installed, String resolvedPath, AuthState state, String detail) {
    }

    public record CliCommandResult(
            int exitCode,
            String stdout,
            String stderr,
            boolean timedOut,
            boolean cancelled,
            String launchError
    ) {
    }

    public record CliExecutionPlan(
            List<String> args,
            String stdinPayload
    ) {
    }

    public record ParsedCliOutput(
            String content,
            String thinking,
            long inputTokens,
            long cachedInputTokens,
            long outputTokens,
            String errorMessage
    ) {
        public ParsedCliOutput {
            content = content == null ? "" : content;
            thinking = thinking == null ? "" : thinking;
            inputTokens = Math.max(0L, inputTokens);
            cachedInputTokens = Math.max(0L, Math.min(inputTokens, cachedInputTokens));
            outputTokens = Math.max(0L, outputTokens);
        }

        public ParsedCliOutput(String content, String thinking, long inputTokens, long outputTokens, String errorMessage) {
            this(content, thinking, inputTokens, 0L, outputTokens, errorMessage);
        }

        public ParsedCliOutput(String content, long inputTokens, long outputTokens, String errorMessage) {
            this(content, "", inputTokens, 0L, outputTokens, errorMessage);
        }
    }

    private final ModelProviderType providerType;
    private final String executable;
    private final String argsTemplate;
    private final String selectedModelId;
    private final String modelLabel;
    private final int customStartupAckTimeoutSeconds;

    public CliModelClient(ModelProviderType providerType, String executable, String argsTemplate, String modelLabel) {
        this(providerType, executable, argsTemplate, "", modelLabel, 0);
    }

    public CliModelClient(
            ModelProviderType providerType,
            String executable,
            String argsTemplate,
            String selectedModelId,
            String modelLabel
    ) {
        this(providerType, executable, argsTemplate, selectedModelId, modelLabel, 0);
    }

    public CliModelClient(
            ModelProviderType providerType,
            String executable,
            String argsTemplate,
            String selectedModelId,
            String modelLabel,
            int customStartupAckTimeoutSeconds
    ) {
        this.providerType = providerType;
        this.executable = (executable == null || executable.isBlank())
                ? providerType.getDefaultCliExecutable() : executable.trim();
        this.argsTemplate = argsTemplate == null ? providerType.getDefaultCliArgs() : argsTemplate.trim();
        this.selectedModelId = selectedModelId == null ? "" : selectedModelId.trim();
        if (modelLabel != null && !modelLabel.isBlank()) {
            this.modelLabel = modelLabel.trim();
        } else {
            String base = "cli:" + canonicalCliName(this.executable);
            this.modelLabel = isConcreteModelId(this.selectedModelId) ? base + "/" + this.selectedModelId : base;
        }
        this.customStartupAckTimeoutSeconds = Math.max(0, customStartupAckTimeoutSeconds);
    }

    public CliModelClient withStartupAckTimeoutSeconds(int seconds) {
        return new CliModelClient(providerType, executable, argsTemplate, selectedModelId, modelLabel, seconds);
    }

    @Override
    public ModelProviderType getProviderType() {
        return providerType;
    }

    @Override
    public String getModelId() {
        return modelLabel;
    }

    @Override
    public ModelResponse generate(ModelRequest request, BooleanSupplier isCancelled) {
        long startNanos = System.nanoTime();
        if (isCancelled != null && isCancelled.getAsBoolean()) {
            return ModelResponse.error(providerType, modelLabel, "Cancelled", 0);
        }

        String resolvedExe = resolveExecutable(executable);
        if (resolvedExe == null) {
            return ModelResponse.error(providerType, modelLabel,
                    "CLI '" + executable + "' was not found. Install it with: " + providerType.getCliInstallHint(),
                    elapsedMs(startNanos));
        }

        String combinedPrompt = formatCombinedPrompt(request);
        List<String> command = new ArrayList<>();
        command.add(resolvedExe);

        List<String> validAuthorizedDirs = resolveExistingDirectories(request.authorizedDirectories());
        File effectiveWorkDir = resolveWorkingDirectory(request.workingDirectory(), validAuthorizedDirs);

        String canonicalExe = canonicalCliName(executable);
        List<String> parsedArgs = new ArrayList<>(normalizeArgsForExecution(
                providerType,
                executable,
                tokenizeArgs(argsTemplate),
                selectedModelId,
                validAuthorizedDirs,
                request.allowDirectWorkspaceEdits()
        ));
        if ("claude".equals(canonicalExe)
                && "stream-json".equalsIgnoreCase(getFlagValue(parsedArgs, "--output-format"))
                && !parsedArgs.contains("--include-partial-messages")
                && supportsClaudePartialMessages(resolvedExe)) {
            int verboseIdx = parsedArgs.indexOf("--verbose");
            int insertIdx = verboseIdx >= 0 ? verboseIdx + 1 : parsedArgs.size();
            parsedArgs.add(insertIdx, "--include-partial-messages");
        }
        filterUnsupportedCliFlags(canonicalExe, resolvedExe, parsedArgs);
        CliExecutionPlan execPlan = prepareProcessArgsAndStdin(canonicalExe, parsedArgs, combinedPrompt);
        command.addAll(execPlan.args());

        ProcessBuilder pb = new ProcessBuilder(command);
        if (effectiveWorkDir != null && effectiveWorkDir.isDirectory()) {
            pb.directory(effectiveWorkDir);
        }
        enrichPathForGuiApps(pb.environment());
        sanitizeNonInteractiveCliEnv(pb.environment());

        Consumer<ModelProgressEvent> progressListener = request.progressListener();
        String workDirPath = effectiveWorkDir != null ? effectiveWorkDir.getAbsolutePath() : "";
        emitProgressSafe(progressListener, ModelProgressEvent.of(
                ModelProgressEvent.Kind.CONNECTED,
                "Launching " + canonicalExe + " CLI"
                        + (request.allowDirectWorkspaceEdits() ? " (isolated worktree edit mode)" : "")
                        + "...",
                "",
                0L
        ));

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            return ModelResponse.error(providerType, modelLabel,
                    "Failed to launch CLI '" + resolvedExe + "': " + e.getMessage(),
                    elapsedMs(startNanos));
        }

        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        AtomicLong lastActivityNanos = new AtomicLong(startNanos);
        AtomicLong totalCharsReceived = new AtomicLong(0L);
        AtomicBoolean acknowledged = new AtomicBoolean(false);
        AtomicBoolean sawPartialStreamEvents = new AtomicBoolean(false);

        Runnable markAcked = () -> {
            if (acknowledged.compareAndSet(false, true)) {
                emitProgressSafe(progressListener, ModelProgressEvent.of(
                        ModelProgressEvent.Kind.ACKNOWLEDGED,
                        canonicalExe + " acknowledged request (session active)",
                        "",
                        totalCharsReceived.get()
                ));
            }
        };

        boolean filterClaudeNdjsonNoise = "claude".equals(canonicalExe)
                && "stream-json".equalsIgnoreCase(getFlagValue(parsedArgs, "--output-format"));
        Set<Integer> emittedAgyToolSteps = ConcurrentHashMap.newKeySet();

        Thread outThread = startReaderThread(
                process.getInputStream(),
                stdout,
                lastActivityNanos,
                totalCharsReceived,
                markAcked,
                progressListener == null ? null
                        : line -> observeCliStreamLine(
                        canonicalExe, line, false, workDirPath, totalCharsReceived.get(),
                        sawPartialStreamEvents, emittedAgyToolSteps, progressListener),
                progressListener,
                filterClaudeNdjsonNoise
        );
        Thread errThread = startReaderThread(
                process.getErrorStream(),
                stderr,
                lastActivityNanos,
                totalCharsReceived,
                markAcked,
                progressListener == null ? null
                        : line -> observeCliStreamLine(
                        canonicalExe, line, true, workDirPath, totalCharsReceived.get(),
                        sawPartialStreamEvents, emittedAgyToolSteps, progressListener),
                null,
                false
        );

        try {
            int payloadChars = combinedPrompt.length();
            if (execPlan.stdinPayload() != null) {
                byte[] stdinBytes = execPlan.stdinPayload().getBytes(StandardCharsets.UTF_8);
                payloadChars = execPlan.stdinPayload().length();
                try (OutputStream stdin = process.getOutputStream()) {
                    stdin.write(stdinBytes);
                    stdin.flush();
                } catch (IOException ignored) {
                }
            } else {
                try {
                    process.getOutputStream().close();
                } catch (IOException ignored) {
                }
            }
            long deliveredNanos = System.nanoTime();
            emitProgressSafe(progressListener, ModelProgressEvent.of(
                    ModelProgressEvent.Kind.DELIVERED,
                    String.format(Locale.US, "Request delivered to %s (%.1f KB) — checking response heartbeat...",
                            canonicalExe, payloadChars / 1024.0),
                    "",
                    0L
            ));

            int baseTimeoutSec = computeEffectiveCliTimeoutSeconds(
                    request.timeoutSeconds(), !validAuthorizedDirs.isEmpty());
            long baseDeadlineNanos = startNanos + TimeUnit.SECONDS.toNanos(baseTimeoutSec);
            long hardCeilingNanos = startNanos + TimeUnit.SECONDS.toNanos(Math.max(baseTimeoutSec * 3L, 1200L));
            long heartbeatWindowNanos = TimeUnit.SECONDS.toNanos(ACTIVITY_HEARTBEAT_WINDOW_SECONDS);

            boolean enforcesImmediateAck = customStartupAckTimeoutSeconds > 0
                    || "claude".equals(canonicalExe)
                    || "agy".equals(canonicalExe)
                    || "codex".equals(canonicalExe);
            int startupAckSec = customStartupAckTimeoutSeconds > 0
                    ? customStartupAckTimeoutSeconds
                    : Math.min(baseTimeoutSec, DEFAULT_STARTUP_ACK_TIMEOUT_SECONDS);
            long startupAckDeadlineNanos = deliveredNanos + TimeUnit.SECONDS.toNanos(startupAckSec);

            while (process.isAlive()) {
                if (isCancelled != null && isCancelled.getAsBoolean()) {
                    destroyProcessTree(process);
                    return ModelResponse.error(providerType, modelLabel, "Cancelled", elapsedMs(startNanos));
                }
                long now = System.nanoTime();
                if (enforcesImmediateAck && !acknowledged.get() && now > startupAckDeadlineNanos) {
                    destroyProcessTree(process);
                    return ModelResponse.error(providerType, modelLabel,
                            "CLI '" + executable + "' startup stalled (no acknowledgment within "
                                    + startupAckSec + "s after request delivery)",
                            elapsedMs(startNanos));
                }
                boolean pastBaseDeadline = now > baseDeadlineNanos;
                boolean recentlyActive = (now - lastActivityNanos.get()) <= heartbeatWindowNanos;
                if ((pastBaseDeadline && !recentlyActive) || now > hardCeilingNanos) {
                    destroyProcessTree(process);
                    outThread.join(500);
                    String capturedSoFar;
                    synchronized (stdout) {
                        capturedSoFar = stdout.toString();
                    }
                    ParsedCliOutput partialParsed = parseCliStdout(
                            canonicalExe, stripAnsiAndControl(capturedSoFar).trim());
                    String partialOut = partialParsed.content().trim();
                    if (partialOut.length() > 160) {
                        return ModelResponse.ok(
                                providerType,
                                modelLabel,
                                partialOut + "\n\n> *[Note: CLI reached time limit after "
                                        + (elapsedMs(startNanos) / 1000) + "s; showing partial output captured so far.]*",
                                partialParsed.thinking(),
                                partialParsed.inputTokens(),
                                partialParsed.outputTokens(),
                                partialParsed.cachedInputTokens(),
                                elapsedMs(startNanos)
                        );
                    }
                    long waitedSec = Math.max(baseTimeoutSec, elapsedMs(startNanos) / 1000);
                    return ModelResponse.error(providerType, modelLabel,
                            "CLI '" + executable + "' timed out after " + waitedSec + "s",
                            elapsedMs(startNanos));
                }
                process.waitFor(120, TimeUnit.MILLISECONDS);
            }

            outThread.join(2000);
            errThread.join(2000);

            int exitCode = process.exitValue();
            String capturedStdout;
            synchronized (stdout) {
                capturedStdout = stdout.toString();
                stdout.setLength(0);
                stdout.trimToSize();
            }
            String capturedStderr;
            synchronized (stderr) {
                capturedStderr = stderr.toString();
                stderr.setLength(0);
                stderr.trimToSize();
            }
            String rawOutput = stripAnsiAndControl(capturedStdout).trim();
            String errText = stripAnsiAndControl(capturedStderr).trim();
            ParsedCliOutput parsed = parseCliStdout(canonicalExe, rawOutput);
            String outputText = parsed.content().trim();

            if (exitCode != 0) {
                String detail = (parsed.errorMessage() != null && !parsed.errorMessage().isBlank())
                        ? parsed.errorMessage()
                        : extractCliErrorDetail(providerType, executable, errText, outputText.isBlank() ? rawOutput : outputText);
                if (detail.length() > 500) {
                    detail = detail.substring(0, 500) + "...";
                }
                return ModelResponse.error(providerType, modelLabel,
                        "CLI '" + executable + "' exited with code " + exitCode + (detail.isBlank() ? "" : ": " + detail),
                        elapsedMs(startNanos));
            }
            if (outputText.isBlank() && parsed.errorMessage() != null && !parsed.errorMessage().isBlank()) {
                return ModelResponse.error(providerType, modelLabel,
                        "CLI '" + executable + "' failed: " + parsed.errorMessage(),
                        elapsedMs(startNanos));
            }
            if (outputText.isBlank()) {
                String detail = extractCliErrorDetail(providerType, executable, errText, "");
                return ModelResponse.error(providerType, modelLabel,
                        "CLI '" + executable + "' produced no output." + (detail.isBlank() ? "" : " " + detail),
                        elapsedMs(startNanos));
            }

            return ModelResponse.ok(
                    providerType,
                    modelLabel,
                    outputText,
                    parsed.thinking(),
                    parsed.inputTokens(),
                    parsed.outputTokens(),
                    parsed.cachedInputTokens(),
                    elapsedMs(startNanos)
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyProcessTree(process);
            return ModelResponse.error(providerType, modelLabel, "Interrupted", elapsedMs(startNanos));
        }
    }

    /**
     * Prepares process arguments and optional stdin payload.
     * For Antigravity (agy), when a multi-file or multi-agent handoff prompt exceeds MAX_SAFE_AGY_CLI_ARG_CHARS
     * (or --input-format stream-json is requested), switches from -p "{prompt}" to --input-format stream-json
     * + --output-format stream-json and streams the user message via stdin NDJSON to avoid Windows CreateProcess
     * 32KB and POSIX MAX_ARG_STRLEN 128KB command-line errors.
     */
    public static CliExecutionPlan prepareProcessArgsAndStdin(
            String canonicalCli,
            List<String> normalizedArgs,
            String combinedPrompt
    ) {
        String prompt = combinedPrompt == null ? "" : combinedPrompt;
        List<String> args = normalizedArgs == null ? List.of() : normalizedArgs;

        if ("agy".equals(canonicalCli)) {
            String existingInputFormat = getFlagValue(args, "--input-format");
            boolean streamStdin = "stream-json".equalsIgnoreCase(existingInputFormat)
                    || prompt.length() > MAX_SAFE_AGY_CLI_ARG_CHARS;
            if (streamStdin) {
                List<String> streamArgs = new ArrayList<>();
                for (int i = 0; i < args.size(); i++) {
                    String tok = args.get(i);
                    if ("-p".equals(tok) || "--print".equals(tok) || "--prompt".equals(tok)) {
                        if (i + 1 < args.size() && args.get(i + 1).contains("{prompt}")) {
                            i++;
                        }
                        continue;
                    }
                    if (tok.startsWith("--prompt=") || tok.startsWith("--print=") || tok.contains("{prompt}")) {
                        continue;
                    }
                    if ("--output-format".equals(tok) && i + 1 < args.size()) {
                        streamArgs.add("--output-format");
                        streamArgs.add("stream-json");
                        i++;
                        continue;
                    }
                    if (tok.startsWith("--output-format=")) {
                        streamArgs.add("--output-format=stream-json");
                        continue;
                    }
                    streamArgs.add(tok);
                }
                if (!containsFlag(streamArgs, "--output-format")) {
                    streamArgs.add(0, "stream-json");
                    streamArgs.add(0, "--output-format");
                }
                if (!containsFlag(streamArgs, "--input-format")) {
                    int fmtIdx = streamArgs.indexOf("--output-format");
                    int insertAt = (fmtIdx >= 0 && fmtIdx + 2 <= streamArgs.size()) ? fmtIdx + 2 : 0;
                    streamArgs.add(insertAt, "--input-format");
                    streamArgs.add(insertAt + 1, "stream-json");
                }
                JsonObject userEvent = new JsonObject();
                userEvent.addProperty("event", "user");
                JsonObject message = new JsonObject();
                message.addProperty("content", prompt);
                userEvent.add("message", message);
                return new CliExecutionPlan(streamArgs, GSON.toJson(userEvent) + "\n");
            }
        }

        List<String> finalArgs = new ArrayList<>(args.size());
        boolean injectedViaArg = false;
        for (String token : args) {
            if (token.contains("{prompt}")) {
                finalArgs.add(token.replace("{prompt}", prompt));
                injectedViaArg = true;
            } else {
                finalArgs.add(token);
            }
        }
        return new CliExecutionPlan(finalArgs, injectedViaArg ? null : prompt);
    }

    /**
     * Runs a short-lived non-interactive utility command (e.g., listing models or checking auth status).
     */
    public static CliCommandResult runUtilityCommand(
            String resolvedExe,
            List<String> args,
            int timeoutSeconds,
            BooleanSupplier isCancelled
    ) {
        if (isCancelled != null && isCancelled.getAsBoolean()) {
            return new CliCommandResult(-1, "", "", false, true, "Cancelled");
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(resolvedExe);
        if (args != null) {
            cmd.addAll(args);
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        String userHome = System.getProperty("user.home", "");
        if (!userHome.isBlank() && new File(userHome).isDirectory()) {
            pb.directory(new File(userHome));
        }
        enrichPathForGuiApps(pb.environment());

        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            return new CliCommandResult(-1, "", "", false, false, "Could not run '" + resolvedExe + "': " + e.getMessage());
        }
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
        }

        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outThread = startReaderThread(p.getInputStream(), stdout);
        Thread errThread = startReaderThread(p.getErrorStream(), stderr);

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(3, timeoutSeconds));
        try {
            while (p.isAlive()) {
                if (isCancelled != null && isCancelled.getAsBoolean()) {
                    p.destroyForcibly();
                    return new CliCommandResult(-1, stdout.toString(), stderr.toString(), false, true, "Cancelled");
                }
                if (System.nanoTime() > deadlineNanos) {
                    p.destroyForcibly();
                    return new CliCommandResult(-1, stdout.toString(), stderr.toString(), true, false,
                            "Command timed out after " + timeoutSeconds + "s");
                }
                p.waitFor(80, TimeUnit.MILLISECONDS);
            }
            outThread.join(1000);
            errThread.join(1000);
            return new CliCommandResult(p.exitValue(), stdout.toString(), stderr.toString(), false, false, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            return new CliCommandResult(-1, stdout.toString(), stderr.toString(), false, true, "Interrupted");
        }
    }

    /**
     * Checks whether the configured CLI binary is installed and signed in.
     */
    public static CliAuthStatus checkCliAuthStatus(ModelProviderType type, String executable) {
        String binName = (executable == null || executable.isBlank())
                ? type.getDefaultCliExecutable() : executable.trim();
        String resolved = resolveExecutable(binName);
        if (resolved != null && !Files.isExecutable(Path.of(resolved))) {
            invalidatePathCache();
            resolved = resolveExecutable(binName);
        }
        if (resolved == null) {
            return new CliAuthStatus(false, "", AuthState.NOT_INSTALLED,
                    binName + " CLI not installed");
        }

        String canonical = canonicalCliName(binName);
        if ("claude".equals(canonical)) {
            CliCommandResult res = runAuthProbeWithSelfHealing(binName, resolved, List.of("auth", "status", "--json"), 6, 12);
            if (res.launchError() == null && !res.stdout().isBlank()) {
                try {
                    String cleaned = stripAnsiAndControl(res.stdout()).trim();
                    int start = cleaned.indexOf('{');
                    int end = cleaned.lastIndexOf('}');
                    if (start >= 0 && end > start) {
                        JsonObject obj = JsonParser.parseString(cleaned.substring(start, end + 1)).getAsJsonObject();
                        boolean loggedIn = obj.has("loggedIn") && !obj.get("loggedIn").isJsonNull()
                                && obj.get("loggedIn").getAsBoolean();
                        if (loggedIn) {
                            String method = HttpTransport.getString(obj, "authMethod");
                            String email = HttpTransport.getString(obj, "email");
                            String detail = !email.isBlank()
                                    ? "claude CLI signed in (" + email + ")"
                                    : (!method.isBlank() ? "claude CLI signed in (" + method + ")" : "claude CLI signed in");
                            return new CliAuthStatus(true, resolved, AuthState.SIGNED_IN, detail);
                        }
                        return new CliAuthStatus(true, resolved, AuthState.SIGNED_OUT,
                                "claude CLI installed — sign in required");
                    }
                } catch (Exception ignored) {
                }
            }
            return new CliAuthStatus(true, resolved, AuthState.UNKNOWN, "claude CLI ready");
        }

        if ("codex".equals(canonical)) {
            CliCommandResult res = runAuthProbeWithSelfHealing(binName, resolved, List.of("login", "status"), 6, 12);
            if (res.launchError() == null) {
                String combined = stripAnsiAndControl((res.stdout() + "\n" + res.stderr())).trim();
                if (res.exitCode() == 0 && combined.toLowerCase(Locale.ROOT).contains("logged in")) {
                    String line = firstNonEmptyLine(combined);
                    return new CliAuthStatus(true, resolved, AuthState.SIGNED_IN,
                            "codex CLI — " + line);
                }
                if (res.exitCode() != 0 || combined.toLowerCase(Locale.ROOT).contains("not logged in")) {
                    return new CliAuthStatus(true, resolved, AuthState.SIGNED_OUT,
                            "codex CLI installed — sign in required");
                }
            }
            return new CliAuthStatus(true, resolved, AuthState.UNKNOWN, "codex CLI ready");
        }

        if ("agy".equals(canonical)) {
            CliCommandResult res = runAuthProbeWithSelfHealing(binName, resolved, List.of("models"), 10, 16);
            if (res.launchError() == null && res.exitCode() == 0) {
                List<ModelDiscoveryService.DiscoveredModel> models =
                        ModelDiscoveryService.parseAgyCliModelsText(res.stdout(), type);
                if (!models.isEmpty()) {
                    return new CliAuthStatus(true, resolved, AuthState.SIGNED_IN,
                            "Antigravity (agy) signed in (" + models.size() + " " + type.getShortName() + " models)");
                }
            }
            if (res.launchError() == null && res.exitCode() != 0) {
                String errLower = stripAnsiAndControl(res.stderr() + " " + res.stdout()).toLowerCase(Locale.ROOT);
                if (errLower.contains("auth") || errLower.contains("login") || errLower.contains("sign in")
                        || errLower.contains("unauthorized") || errLower.contains("unauthenticated")) {
                    return new CliAuthStatus(true, resolved, AuthState.SIGNED_OUT,
                            "Antigravity (agy) installed — sign in required");
                }
            }
            return new CliAuthStatus(true, resolved, AuthState.UNKNOWN, "Antigravity (agy) CLI ready");
        }

        return new CliAuthStatus(true, resolved, AuthState.UNKNOWN, binName + " CLI ready");
    }

    private static CliCommandResult runAuthProbeWithSelfHealing(
            String binName,
            String resolvedExe,
            List<String> args,
            int initialTimeoutSeconds,
            int retryTimeoutSeconds
    ) {
        CliCommandResult first = runUtilityCommand(resolvedExe, args, initialTimeoutSeconds, () -> false);
        if (!first.timedOut() && first.launchError() == null) {
            return first;
        }
        invalidatePathCache();
        String refreshed = resolveExecutable(binName);
        String targetExe = (refreshed != null && !refreshed.isBlank()) ? refreshed : resolvedExe;
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return first;
        }
        return runUtilityCommand(targetExe, args, retryTimeoutSeconds, () -> false);
    }

    public static boolean supportsCliLogout(ModelProviderType type, String executable) {
        String binName = (executable == null || executable.isBlank())
                ? type.getDefaultCliExecutable() : executable.trim();
        String canonical = canonicalCliName(binName);
        if ("agy".equals(canonical)) {
            return false;
        }
        return !type.getDefaultCliLogoutArgs().isBlank();
    }

    public static int computeEffectiveCliTimeoutSeconds(int requestedTimeoutSeconds, boolean hasWorkspaceAccess) {
        int base = Math.max(15, requestedTimeoutSeconds);
        return hasWorkspaceAccess ? Math.max(base, MIN_WORKSPACE_CLI_TIMEOUT_SECONDS) : base;
    }

    public static void invalidatePathCache() {
        cachedBinDirectories = null;
        cachedBinDirectoriesNanos = 0L;
        RESOLVED_EXECUTABLE_CACHE.clear();
        resolvedExecutableCacheNanos = 0L;
    }

    /**
     * Resolves an executable name (claude, codex, or agy) to an absolute path
     * across PATH and OS-specific macOS, Linux, and Windows install directories. Returns null if not found.
     * Uses a lightweight 30s TTL cache to avoid repeated filesystem scans on the Swing EDT.
     */
    public static String resolveExecutable(String executable) {
        if (executable == null || executable.isBlank()) {
            return null;
        }
        String key = executable.trim();
        long now = System.nanoTime();
        if (now - resolvedExecutableCacheNanos > PATH_CACHE_TTL_NANOS) {
            RESOLVED_EXECUTABLE_CACHE.clear();
            resolvedExecutableCacheNanos = now;
        } else {
            String cached = RESOLVED_EXECUTABLE_CACHE.get(key);
            if (cached != null) {
                return MISSING_EXE_SENTINEL.equals(cached) ? null : cached;
            }
        }
        String resolved = resolveExecutable(
                key,
                System.getProperty("os.name", ""),
                candidateBinDirectories(),
                System.getenv()
        );
        RESOLVED_EXECUTABLE_CACHE.put(key, resolved == null ? MISSING_EXE_SENTINEL : resolved);
        return resolved;
    }

    public static String resolveExecutable(
            String executable,
            String osName,
            List<String> searchDirs,
            Map<String, String> env
    ) {
        if (executable == null || executable.isBlank()) {
            return null;
        }
        String trimmed = executable.trim();
        boolean isWindows = isWindowsOs(osName);

        File direct = new File(trimmed);
        if (direct.isAbsolute() || trimmed.contains("/") || trimmed.contains("\\")) {
            if (isWindows) {
                String winDirect = resolveWindowsInFileOrParent(direct);
                if (winDirect != null) return winDirect;
            }
            return (direct.isFile() && direct.canExecute()) ? direct.getAbsolutePath() : null;
        }

        List<String> dirs = searchDirs == null ? List.of() : searchDirs;
        if (isWindows) {
            List<String> exts = windowsExecutableExtensions(env);
            boolean hasExt = trimmed.contains(".");
            for (String dir : dirs) {
                if (dir == null || dir.isBlank()) continue;
                // On Windows, prefer .exe/.cmd/.bat over extensionless POSIX shell shims created by npm
                if (!hasExt) {
                    for (String ext : exts) {
                        Path winCand = Path.of(dir, trimmed + ext);
                        if (Files.isRegularFile(winCand)) {
                            return winCand.toAbsolutePath().toString();
                        }
                    }
                }
                Path directCand = Path.of(dir, trimmed);
                if (Files.isRegularFile(directCand) && hasExt) {
                    return directCand.toAbsolutePath().toString();
                }
            }
            return null;
        }

        for (String dir : dirs) {
            if (dir == null || dir.isBlank()) continue;
            Path candidate = Path.of(dir, trimmed);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return candidate.toAbsolutePath().toString();
            }
        }
        return null;
    }

    private static String resolveWindowsInFileOrParent(File direct) {
        String name = direct.getName().toLowerCase(Locale.ROOT);
        if (name.endsWith(".exe") || name.endsWith(".cmd") || name.endsWith(".bat")) {
            return direct.isFile() ? direct.getAbsolutePath() : null;
        }
        File parent = direct.getParentFile();
        if (parent != null && parent.isDirectory()) {
            for (String ext : List.of(".exe", ".cmd", ".bat")) {
                File withExt = new File(parent, direct.getName() + ext);
                if (withExt.isFile()) {
                    return withExt.getAbsolutePath();
                }
            }
        }
        return direct.isFile() ? direct.getAbsolutePath() : null;
    }

    static List<String> windowsExecutableExtensions(Map<String, String> env) {
        LinkedHashSet<String> exts = new LinkedHashSet<>();
        exts.add(".exe");
        exts.add(".cmd");
        exts.add(".bat");
        String pathExt = getEnvCaseInsensitive(env, "PATHEXT");
        if (pathExt != null && !pathExt.isBlank()) {
            for (String raw : pathExt.split(";")) {
                String e = raw.trim().toLowerCase(Locale.ROOT);
                if (e.equals(".com")) {
                    exts.add(e);
                }
            }
        }
        return new ArrayList<>(exts);
    }

    public static boolean isWindowsOs(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).contains("win");
    }

    public static boolean isMacOs(String osName) {
        if (osName == null) return false;
        String lower = osName.toLowerCase(Locale.ROOT);
        return lower.contains("mac") || lower.contains("darwin") || lower.contains("osx");
    }

    public static boolean isLinuxOs(String osName) {
        if (osName == null) return false;
        String lower = osName.toLowerCase(Locale.ROOT);
        return lower.contains("linux") || lower.contains("nix") || lower.contains("nux");
    }

    public static boolean isCliInstalled(ModelProviderType type, String customExecutable) {
        String exe = (customExecutable == null || customExecutable.isBlank())
                ? type.getDefaultCliExecutable() : customExecutable.trim();
        return resolveExecutable(exe) != null;
    }

    /**
     * Launches the vendor's official CLI browser login command (claude auth login, codex login, or agy).
     * Lets CLIs open the default browser natively (avoiding duplicate tabs) and falls back to
     * BrowserUtil.browse() only if a CLI explicitly fails to launch the browser.
     */
    public static String launchOfficialCliLogin(ModelProviderType type, String executable, Consumer<String> statusOut) {
        Consumer<String> status = statusOut == null ? s -> {} : statusOut;
        String binName = (executable == null || executable.isBlank()) ? type.getDefaultCliExecutable() : executable.trim();
        String resolved = resolveExecutable(binName);
        if (resolved == null) {
            return "CLI '" + binName + "' is not installed. Run: " + type.getCliInstallHint();
        }

        String canonical = canonicalCliName(binName);
        List<String> cmd = new ArrayList<>();
        cmd.add(resolved);

        if ("agy".equals(canonical)) {
            cmd.addAll(List.of("--output-format", "text", "--disable-slash-commands", "-p", "Reply OK"));
        } else if ("claude".equals(canonical)) {
            cmd.addAll(List.of("auth", "login"));
        } else if ("codex".equals(canonical)) {
            cmd.add("login");
        } else {
            cmd.addAll(tokenizeArgs(type.getDefaultCliLoginArgs()));
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        String userHome = System.getProperty("user.home", "");
        if (!userHome.isBlank() && new File(userHome).isDirectory()) {
            pb.directory(new File(userHome));
        }
        enrichPathForGuiApps(pb.environment());

        try {
            status.accept("Starting browser sign-in for " + type.getShortName() + " (" + canonical + ")...");
            Process p = pb.start();
            AtomicBoolean openedBrowser = new AtomicBoolean(false);
            AtomicBoolean browserNotified = new AtomicBoolean(false);
            StringBuilder output = new StringBuilder();

            Thread watcher = new Thread(() -> {
                try (InputStreamReader isr = new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)) {
                    char[] buf = new char[1024];
                    int n;
                    while ((n = isr.read(buf)) != -1) {
                        synchronized (output) {
                            output.append(buf, 0, n);
                        }
                        String snapshot;
                        synchronized (output) {
                            snapshot = stripAnsiAndControl(output.toString());
                        }

                        String authUrl = extractAuthUrl(snapshot);
                        if (!browserNotified.get() && (authUrl != null
                                || snapshot.toLowerCase(Locale.ROOT).contains("opening browser")
                                || snapshot.toLowerCase(Locale.ROOT).contains("starting local login server"))) {
                            if (browserNotified.compareAndSet(false, true)) {
                                status.accept("Browser opened for " + type.getShortName() + " — complete sign-in in your browser...");
                            }
                        }

                        if (authUrl != null && !openedBrowser.get()
                                && shouldAutoOpenPrintedUrl(canonical, snapshot, authUrl)
                                && openedBrowser.compareAndSet(false, true)) {
                            status.accept("Opening browser to complete " + type.getShortName() + " sign-in...");
                            try {
                                BrowserOpener.open(authUrl);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "TriModel-CliLogin-" + type.name());
            watcher.setDaemon(true);
            watcher.start();

            if (p.waitFor(180, TimeUnit.SECONDS)) {
                watcher.join(1500);
                int code = p.exitValue();
                if (code == 0) {
                    ModelDiscoveryService.invalidateCache(type);
                    return "Signed in to " + type.getFullName() + " successfully!";
                }
                String fullOut;
                synchronized (output) {
                    fullOut = stripAnsiAndControl(output.toString());
                }
                String detail = extractCliErrorDetail(type, binName, fullOut, "");
                return "CLI exited (code " + code + ")" + (detail.isBlank() ? "" : ": " + detail);
            }
            return "Browser sign-in window is open for " + type.getShortName()
                    + ". Finish authorizing in your browser, then click Test.";
        } catch (IOException e) {
            return "Could not start '" + binName + "': " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Sign-in interrupted.";
        }
    }

    public static String launchOfficialCliLogout(ModelProviderType type, String executable) {
        String binName = (executable == null || executable.isBlank()) ? type.getDefaultCliExecutable() : executable.trim();
        String canonical = canonicalCliName(binName);

        if ("agy".equals(canonical)) {
            return "To sign out of Antigravity (agy) CLI, run 'agy' in Terminal and enter /logout.";
        }

        String logoutArgs = type.getDefaultCliLogoutArgs();
        if (logoutArgs == null || logoutArgs.isBlank()) {
            return "To sign out of " + type.getShortName() + " CLI, run '" + binName + "' in Terminal.";
        }
        String resolved = resolveExecutable(binName);
        if (resolved == null) {
            return "CLI '" + binName + "' is not installed.";
        }
        CliCommandResult res = runUtilityCommand(resolved, tokenizeArgs(logoutArgs), 15, () -> false);
        if (res.launchError() != null) {
            return "Sign-out failed: " + res.launchError();
        }
        if (res.exitCode() == 0) {
            ModelDiscoveryService.invalidateCache(type);
            return "Signed out of " + type.getShortName() + " CLI.";
        }
        String detail = extractCliErrorDetail(type, binName, res.stderr(), res.stdout());
        return "Sign-out exited with code " + res.exitCode() + (detail.isBlank() ? "" : ": " + detail);
    }

    public static String canonicalCliName(String executable) {
        if (executable == null || executable.isBlank()) {
            return "";
        }
        String name = new File(executable.trim()).getName().toLowerCase(Locale.ROOT);
        for (String ext : List.of(".exe", ".cmd", ".bat")) {
            if (name.endsWith(ext)) {
                name = name.substring(0, name.length() - ext.length());
                break;
            }
        }
        return name;
    }

    public static boolean isConcreteModelId(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return false;
        }
        String trimmed = modelId.trim();
        return !trimmed.equalsIgnoreCase(ModelDiscoveryService.AUTO_MODEL_ID)
                && !trimmed.equalsIgnoreCase("default");
    }

    /**
     * Backward-compatible provider-level normalization (delegates to executable-aware normalization).
     */
    public static List<String> normalizeArgsForProvider(ModelProviderType provider, List<String> args) {
        return normalizeArgsForExecution(provider, provider.getDefaultCliExecutable(), args, "");
    }

    /**
     * Normalizes CLI arguments for claude, codex, and Google Antigravity (agy)
     * without additional directory authorizations.
     */
    public static List<String> normalizeArgsForExecution(
            ModelProviderType provider,
            String executable,
            List<String> args,
            String selectedModelId
    ) {
        return normalizeArgsForExecution(provider, executable, args, selectedModelId, List.of());
    }

    /**
     * Normalizes CLI arguments for claude, codex, and Google Antigravity (agy),
     * injecting the dynamically selected model flag (-m / --model) and user-authorized
     * workspace directory flags (--add-dir / -C / read-only tool permissions).
     */
    public static List<String> normalizeArgsForExecution(
            ModelProviderType provider,
            String executable,
            List<String> args,
            String selectedModelId,
            List<String> authorizedDirs
    ) {
        return normalizeArgsForExecution(provider, executable, args, selectedModelId, authorizedDirs, false);
    }

    /**
     * Normalizes CLI arguments for claude, codex, and Google Antigravity (agy),
     * optionally granting direct file-edit tool access when operating inside an isolated Git worktree.
     */
    public static List<String> normalizeArgsForExecution(
            ModelProviderType provider,
            String executable,
            List<String> args,
            String selectedModelId,
            List<String> authorizedDirs,
            boolean allowDirectWorkspaceEdits
    ) {
        String canonical = canonicalCliName(executable == null || executable.isBlank()
                ? provider.getDefaultCliExecutable() : executable);
        List<String> out = new ArrayList<>(args == null ? List.of() : args);
        boolean concreteModel = isConcreteModelId(selectedModelId);
        List<String> cleanDirs = sanitizeDirectoryArgs(authorizedDirs);

        if ("codex".equals(canonical)) {
            if (out.isEmpty()) {
                out.addAll(tokenizeArgs(ModelProviderType.CHATGPT.getDefaultCliArgs()));
            }
            if (!out.isEmpty() && "exec".equals(out.get(0))) {
                if (!out.contains("--skip-git-repo-check")) {
                    out.add(1, "--skip-git-repo-check");
                }
                if (!out.contains("--color")) {
                    out.add(1, "never");
                    out.add(1, "--color");
                }
                if (!out.contains("--ephemeral")) {
                    out.add(1, "--ephemeral");
                }
                if (concreteModel && !containsFlag(out, "-m", "--model")) {
                    out.add(1, selectedModelId.trim());
                    out.add(1, "-m");
                }
                if (allowDirectWorkspaceEdits) {
                    boolean upgradedSandbox = false;
                    for (int i = 0; i < out.size(); i++) {
                        String tok = out.get(i);
                        if (("-s".equals(tok) || "--sandbox".equals(tok)) && i + 1 < out.size()) {
                            if ("read-only".equalsIgnoreCase(out.get(i + 1))) {
                                out.set(i + 1, "workspace-write");
                            }
                            upgradedSandbox = true;
                        } else if (tok.regionMatches(true, 0, "--sandbox=", 0, "--sandbox=".length())) {
                            String val = tok.substring("--sandbox=".length()).trim();
                            if ("read-only".equalsIgnoreCase(val)) {
                                out.set(i, "--sandbox=workspace-write");
                            }
                            upgradedSandbox = true;
                        }
                    }
                    if (!upgradedSandbox) {
                        int sbPos = findCodexOptionInsertIndex(out);
                        out.add(sbPos++, "-s");
                        out.add(sbPos, "workspace-write");
                    }
                }
                if (!cleanDirs.isEmpty()) {
                    int insertPos = findCodexOptionInsertIndex(out);
                    String activeCd = getFlagValue(out, "-C", "--cd");
                    if (activeCd == null) {
                        activeCd = cleanDirs.get(0);
                        out.add(insertPos++, "-C");
                        out.add(insertPos++, activeCd);
                    }
                    Set<String> existingAddDirs = getFlagValues(out, "--add-dir");
                    for (String dir : cleanDirs) {
                        if (!dir.equals(activeCd) && !existingAddDirs.contains(dir)) {
                            out.add(insertPos++, "--add-dir");
                            out.add(insertPos++, dir);
                            existingAddDirs.add(dir);
                        }
                    }
                }
            }
            return out;
        }

        if ("claude".equals(canonical)) {
            if (out.isEmpty()) {
                out.addAll(tokenizeArgs(ModelProviderType.CLAUDE.getDefaultCliArgs()));
            }
            // Upgrade --output-format text to stream-json so every tool/thought/turn flushes live NDJSON
            // heartbeats to stdout (preventing 360s silent stdout timeouts during multi-file generation).
            boolean isPrintMode = out.contains("-p") || out.contains("--print");
            boolean sawOutputFormat = false;
            for (int i = 0; i < out.size(); i++) {
                String tok = out.get(i);
                if ("--output-format".equals(tok) && i + 1 < out.size()) {
                    sawOutputFormat = true;
                    if ("text".equalsIgnoreCase(out.get(i + 1))) {
                        out.set(i + 1, "stream-json");
                    }
                } else if (tok.regionMatches(true, 0, "--output-format=", 0, "--output-format=".length())) {
                    sawOutputFormat = true;
                    String fmtVal = tok.substring("--output-format=".length()).trim();
                    if ("text".equalsIgnoreCase(fmtVal) || fmtVal.isEmpty()) {
                        out.set(i, "--output-format=stream-json");
                    }
                }
            }
            int insertPos = findStandalonePromptPlaceholderIndex(out);
            if (insertPos < 0) {
                insertPos = out.size();
            }
            if (isPrintMode && !sawOutputFormat) {
                out.add(insertPos++, "--output-format");
                out.add(insertPos++, "stream-json");
            }
            String effectiveFmt = getFlagValue(out, "--output-format");
            if (isPrintMode && "stream-json".equalsIgnoreCase(effectiveFmt) && !out.contains("--verbose")) {
                // Claude Code CLI requires --verbose whenever -p/--print is combined with --output-format stream-json
                out.add(insertPos++, "--verbose");
            }
            if (isPrintMode && !out.contains("--no-session-persistence")) {
                out.add(insertPos++, "--no-session-persistence");
            }
            if (isPrintMode && !containsFlag(out, "--setting-sources", "--bare")) {
                // Prevent untrusted opened repositories from executing project-defined .claude/ hooks or .mcp.json servers
                out.add(insertPos++, "--setting-sources");
                out.add(insertPos++, "user");
            }
            if (concreteModel && !containsFlag(out, "--model", "-m")) {
                out.add(insertPos++, "--model");
                out.add(insertPos++, selectedModelId.trim());
            }
            if (!cleanDirs.isEmpty()) {
                if (!out.contains("--disable-slash-commands")) {
                    out.add(insertPos++, "--disable-slash-commands");
                }
                if (!containsFlag(out, "--settings", "--dangerously-skip-permissions")) {
                    out.add(insertPos++, "--settings");
                    out.add(insertPos++, CLAUDE_SANDBOX_SETTINGS_JSON);
                }
                Set<String> existingAddDirs = getFlagValues(out, "--add-dir");
                for (String dir : cleanDirs) {
                    if (!existingAddDirs.contains(dir)) {
                        out.add(insertPos++, "--add-dir");
                        out.add(insertPos++, dir);
                        existingAddDirs.add(dir);
                    }
                }
                if (allowDirectWorkspaceEdits) {
                    if (!containsFlag(out, "--allowedTools", "--allowed-tools", "--tools",
                            "--dangerously-skip-permissions")) {
                        out.add(insertPos++, "--allowedTools");
                        out.add(insertPos++, CLAUDE_WORKTREE_WRITE_ALLOWED_TOOLS);
                    }
                    if (!containsFlag(out, "--permission-mode", "--dangerously-skip-permissions")) {
                        out.add(insertPos++, "--permission-mode");
                        out.add(insertPos++, "acceptEdits");
                    }
                } else {
                    if (!containsFlag(out, "--allowedTools", "--allowed-tools", "--tools",
                            "--permission-mode", "--dangerously-skip-permissions")) {
                        out.add(insertPos++, "--allowedTools");
                        out.add(insertPos++, CLAUDE_READONLY_ALLOWED_TOOLS);
                    }
                    if (!containsFlag(out, "--disallowedTools", "--disallowed-tools",
                            "--permission-mode", "--dangerously-skip-permissions")) {
                        out.add(insertPos++, "--disallowedTools");
                        out.add(insertPos++, CLAUDE_DISALLOWED_WRITE_TOOLS);
                    }
                }
                // Guard standalone positional {prompt} against variadic --add-dir / --allowedTools consumption
                if (insertPos < out.size() && !"--".equals(out.get(insertPos))
                        && (insertPos == 0 || !"--".equals(out.get(insertPos - 1)))) {
                    out.add(insertPos, "--");
                }
            }
            return out;
        }

        if ("agy".equals(canonical)) {
            // Antigravity CLI uses -p "{prompt}" (or --input-format stream-json over stdin for large prompts)
            // and rejects -o and empty -p "".
            // Note: agy model slugs already encode their effort tier (e.g. gemini-4-neon-high, gemini-4-neon-medium),
            // so --effort MUST NOT be combined with --model (agy rejects "--model <m> --effort <e>" with exit code 1).
            // Default all agy runs to --output-format stream-json so every thought/tool/response step streams NDJSON
            // heartbeats to stdout, reports token usage, and separates thinking summaries cleanly.
            String targetAgyMode = allowDirectWorkspaceEdits ? "auto" : "plan";
            String targetAgySettings = allowDirectWorkspaceEdits
                    ? AGY_WORKTREE_WRITE_SETTINGS_JSON
                    : AGY_READONLY_SETTINGS_JSON;
            boolean hasPromptPlaceholder = out.stream().anyMatch(t -> t.contains("{prompt}"));
            boolean hasStreamJsonInput = "stream-json".equalsIgnoreCase(getFlagValue(out, "--input-format"));
            if (out.isEmpty() || (!hasPromptPlaceholder && !hasStreamJsonInput)) {
                List<String> agyArgs = new ArrayList<>();
                agyArgs.add("--output-format");
                agyArgs.add("stream-json");
                agyArgs.add("--disable-slash-commands");
                agyArgs.add("--mode");
                agyArgs.add(targetAgyMode);
                if (!allowDirectWorkspaceEdits) {
                    agyArgs.add("--sandbox");
                }
                agyArgs.add("--settings");
                agyArgs.add(targetAgySettings);
                if (concreteModel) {
                    agyArgs.add("--model");
                    agyArgs.add(selectedModelId.trim());
                }
                for (String dir : cleanDirs) {
                    agyArgs.add("--add-dir");
                    agyArgs.add(dir);
                }
                agyArgs.add("-p");
                agyArgs.add("{prompt}");
                return agyArgs;
            }
            for (int i = 0; i < out.size(); i++) {
                String tok = out.get(i);
                if ("-o".equals(tok)) {
                    out.set(i, "--output-format");
                } else if (tok.startsWith("-o=")) {
                    out.set(i, "--output-format=" + tok.substring(3));
                }
            }
            boolean sawOutputFormat = false;
            for (int i = 0; i < out.size(); i++) {
                String tok = out.get(i);
                if ("--output-format".equals(tok)) {
                    sawOutputFormat = true;
                    if (i + 1 < out.size() && "text".equalsIgnoreCase(out.get(i + 1))) {
                        out.set(i + 1, "stream-json");
                    }
                } else if (tok.regionMatches(true, 0, "--output-format=", 0, "--output-format=".length())) {
                    sawOutputFormat = true;
                    String fmtVal = tok.substring("--output-format=".length()).trim();
                    if ("text".equalsIgnoreCase(fmtVal) || fmtVal.isEmpty()) {
                        out.set(i, "--output-format=stream-json");
                    }
                }
            }
            if (!sawOutputFormat) {
                out.add(0, "stream-json");
                out.add(0, "--output-format");
            }
            if (!out.contains("--disable-slash-commands")) {
                int slashInsertPos = findAgyFlagInsertIndex(out);
                out.add(slashInsertPos, "--disable-slash-commands");
            }
            if (!containsFlag(out, "--mode", "--dangerously-skip-permissions")) {
                int modeInsertPos = findAgyFlagInsertIndex(out);
                out.add(modeInsertPos++, "--mode");
                out.add(modeInsertPos, targetAgyMode);
            }
            if (!allowDirectWorkspaceEdits && !out.contains("--sandbox")
                    && !containsFlag(out, "--dangerously-skip-permissions")) {
                int sbInsertPos = findAgyFlagInsertIndex(out);
                out.add(sbInsertPos, "--sandbox");
            }
            if (!containsFlag(out, "--settings", "--dangerously-skip-permissions")) {
                int settingsInsertPos = findAgyFlagInsertIndex(out);
                out.add(settingsInsertPos++, "--settings");
                out.add(settingsInsertPos, targetAgySettings);
            }
            if (!cleanDirs.isEmpty()) {
                Set<String> existingAddDirs = getFlagValues(out, "--add-dir");
                int insertPos = findAgyFlagInsertIndex(out);
                for (String dir : cleanDirs) {
                    if (!existingAddDirs.contains(dir)) {
                        out.add(insertPos++, "--add-dir");
                        out.add(insertPos++, dir);
                        existingAddDirs.add(dir);
                    }
                }
            }
            if (concreteModel && !containsFlag(out, "--model", "-m")) {
                out.add(0, selectedModelId.trim());
                out.add(0, "--model");
            }
            // Strip any --effort flag when --model is present so agy never fails with "--model X conflicts with --effort=Y"
            if (containsFlag(out, "--model", "-m")) {
                for (int i = 0; i < out.size(); ) {
                    String tok = out.get(i);
                    if ("--effort".equals(tok)) {
                        out.remove(i);
                        if (i < out.size() && !out.get(i).startsWith("-")) {
                            out.remove(i);
                        }
                    } else if (tok.startsWith("--effort=")) {
                        out.remove(i);
                    } else {
                        i++;
                    }
                }
            }
            return out;
        }

        return out;
    }

    private static List<String> sanitizeDirectoryArgs(List<String> dirs) {
        if (dirs == null || dirs.isEmpty()) {
            return List.of();
        }
        Set<String> clean = new LinkedHashSet<>();
        for (String d : dirs) {
            if (d != null && !d.isBlank()) {
                clean.add(d.trim());
            }
        }
        return new ArrayList<>(clean);
    }

    static List<String> resolveExistingDirectories(List<String> dirs) {
        if (dirs == null || dirs.isEmpty()) {
            return List.of();
        }
        Set<String> valid = new LinkedHashSet<>();
        for (String raw : dirs) {
            if (raw == null || raw.isBlank()) continue;
            File f = new File(raw.trim());
            if (f.isDirectory()) {
                valid.add(canonicalOrAbsolutePath(f));
            }
        }
        return new ArrayList<>(valid);
    }

    static File resolveWorkingDirectory(String primaryDir, List<String> validDirs) {
        if (primaryDir != null && !primaryDir.isBlank()) {
            File f = new File(primaryDir.trim());
            if (f.isDirectory()) {
                return new File(canonicalOrAbsolutePath(f));
            }
        }
        if (validDirs != null && !validDirs.isEmpty()) {
            File first = new File(validDirs.get(0));
            if (first.isDirectory()) {
                return first;
            }
        }
        String userHome = System.getProperty("user.home", "");
        if (!userHome.isBlank()) {
            File home = new File(userHome);
            if (home.isDirectory()) {
                return home;
            }
        }
        return null;
    }

    private static String canonicalOrAbsolutePath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return file.getAbsolutePath();
        }
    }

    private static int findCodexOptionInsertIndex(List<String> args) {
        if (args.isEmpty()) return 0;
        String last = args.get(args.size() - 1);
        if ("-".equals(last) || last.contains("{prompt}")) {
            return args.size() - 1;
        }
        return args.size();
    }

    private static int findStandalonePromptPlaceholderIndex(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            if (tok.contains("{prompt}") && !tok.startsWith("-")) {
                if (i > 0 && ("-p".equals(args.get(i - 1)) || "--print".equals(args.get(i - 1)))) {
                    // In claude CLI, -p/--print is boolean, so "{prompt}" right after -p is still positional!
                    return i;
                }
                if (i == 0 || !args.get(i - 1).startsWith("-")) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int findAgyFlagInsertIndex(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            if ("-p".equals(tok) || "--print".equals(tok) || "--prompt".equals(tok) || tok.contains("{prompt}")) {
                return i;
            }
        }
        return args.size();
    }

    private static String getFlagValue(List<String> args, String... flags) {
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            for (String f : flags) {
                if (tok.equals(f) && i + 1 < args.size()) {
                    return args.get(i + 1);
                }
                if (tok.startsWith(f + "=")) {
                    return tok.substring(f.length() + 1);
                }
            }
        }
        return null;
    }

    private static Set<String> getFlagValues(List<String> args, String... flags) {
        Set<String> values = new LinkedHashSet<>();
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            for (String f : flags) {
                if (tok.equals(f) && i + 1 < args.size()) {
                    values.add(args.get(i + 1));
                } else if (tok.startsWith(f + "=")) {
                    values.add(tok.substring(f.length() + 1));
                }
            }
        }
        return values;
    }

    /**
     * Extracts the most actionable error detail from CLI stderr/stdout, stripping ANSI codes,
     * spinner progress lines, and verbose startup banners (e.g., Codex CLI's metadata header).
     */
    public static String extractCliErrorDetail(
            ModelProviderType provider,
            String executable,
            String stderr,
            String stdout
    ) {
        String raw = (stderr != null && !stderr.isBlank()) ? stderr : (stdout == null ? "" : stdout);
        String cleaned = stripAnsiAndControl(raw).trim();
        if (cleaned.isBlank()) {
            return "";
        }

        String canonical = canonicalCliName(executable == null || executable.isBlank()
                ? provider.getDefaultCliExecutable() : executable);

        List<String> lines = new ArrayList<>();
        for (String line : cleaned.split("\\R")) {
            int lastCr = line.lastIndexOf('\r');
            String t = (lastCr >= 0 ? line.substring(lastCr + 1) : line).trim();
            if (!t.isBlank() && !t.contains("Fetching available models")) {
                lines.add(t);
            }
        }
        if (lines.isEmpty()) {
            return "";
        }

        if ("codex".equals(canonical)) {
            List<String> nonBanner = new ArrayList<>();
            for (String line : lines) {
                if (isCodexBannerLine(line)) continue;
                nonBanner.add(line);
            }
            if (!nonBanner.isEmpty()) {
                lines = nonBanner;
            }
        }

        List<String> prioritized = new ArrayList<>();
        for (String line : lines) {
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.contains("error") || lower.contains("failed") || lower.contains("unauthorized")
                    || lower.contains("forbidden") || lower.contains("expired") || lower.contains("not defined")
                    || lower.contains("not found") || lower.contains("invalid") || lower.contains("denied")
                    || lower.contains("authenticate") || lower.contains("login") || lower.contains("sign in")) {
                prioritized.add(line);
            }
        }
        List<String> chosen = prioritized.isEmpty() ? lines : prioritized;
        return String.join(" | ", chosen.subList(0, Math.min(3, chosen.size())));
    }

    private static boolean isCodexBannerLine(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return lower.startsWith("openai codex ")
                || line.matches("^-+$")
                || lower.startsWith("workdir:")
                || lower.startsWith("model:")
                || lower.startsWith("provider:")
                || lower.startsWith("approval:")
                || lower.startsWith("sandbox:")
                || lower.startsWith("reasoning effort:")
                || lower.startsWith("reasoning summaries:")
                || lower.startsWith("session id:")
                || lower.startsWith("mcp startup:")
                || lower.equals("user")
                || lower.equals("thinking...");
    }

    public static String stripAnsiAndControl(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        if (s.indexOf('\u001B') < 0) {
            return s;
        }
        return ANSI_ESCAPE_PATTERN.matcher(s).replaceAll("");
    }

    public static boolean shouldAutoOpenPrintedUrl(String canonicalCli, String cliOutput, String authUrl) {
        if (authUrl == null || authUrl.isBlank()) {
            return false;
        }
        String lowerUrl = authUrl.toLowerCase(Locale.ROOT);
        // Claude's printed fallback URL uses platform.claude.com/oauth/code/callback (often URL-encoded as %2F),
        // which is a manual paste-code flow, while claude auth login already opened the real localhost loopback callback.
        if (lowerUrl.contains("/oauth/code/callback") || lowerUrl.contains("%2foauth%2fcode%2fcallback")) {
            return false;
        }
        String lowerOut = cliOutput == null ? "" : cliOutput.toLowerCase(Locale.ROOT);
        boolean cliReportedOpenFailure = lowerOut.contains("failed to open browser")
                || lowerOut.contains("could not open browser")
                || lowerOut.contains("unable to open browser")
                || lowerOut.contains("cannot open browser")
                || lowerOut.contains("error opening browser");
        if (cliReportedOpenFailure) {
            return true;
        }
        // claude and codex open the OS default browser natively; opening a second time creates duplicate tabs.
        if ("claude".equals(canonicalCli) || "codex".equals(canonicalCli)) {
            return false;
        }
        // For agy or custom CLIs, only open if they did not already report opening the browser themselves.
        return !lowerOut.contains("opening browser") && !lowerOut.contains("attempting to open");
    }

    static String extractAuthUrl(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String fallbackUrl = null;
        Matcher m = URL_PATTERN.matcher(text);
        while (m.find()) {
            String url = trimUrlPunctuation(m.group());
            String lower = url.toLowerCase(Locale.ROOT);
            if (lower.contains("youtube.com") || lower.contains("youtu.be")
                    || lower.contains("/docs/") || lower.contains("release-notes")
                    || lower.contains("changelog") || lower.contains("auth_success")
                    || lower.contains("auth_failure")) {
                continue;
            }
            if (lower.contains("oauth") || lower.contains("authorize") || lower.contains("accounts.google.com")
                    || lower.contains("auth.openai.com") || lower.contains("claude.ai")
                    || lower.contains("console.anthropic.com") || lower.contains("antigravity.google")
                    || lower.contains("client_id=") || lower.contains("redirect_uri=")
                    || lower.contains("/login") || lower.contains("/signin") || lower.contains("/auth")) {
                return url;
            }
            if (fallbackUrl == null) {
                fallbackUrl = url;
            }
        }
        return fallbackUrl;
    }

    private static String trimUrlPunctuation(String url) {
        String res = url;
        while (!res.isEmpty()) {
            char last = res.charAt(res.length() - 1);
            if (last == '.' || last == ',' || last == ';' || last == ')' || last == ']') {
                res = res.substring(0, res.length() - 1);
            } else {
                break;
            }
        }
        return res;
    }

    private static boolean containsFlag(List<String> args, String... flags) {
        for (String token : args) {
            for (String f : flags) {
                if (token.equals(f) || token.startsWith(f + "=")) {
                    return true;
                }
            }
        }
        return false;
    }

    public static List<String> candidateBinDirectories() {
        List<String> cached = cachedBinDirectories;
        long now = System.nanoTime();
        if (cached != null && (now - cachedBinDirectoriesNanos) <= PATH_CACHE_TTL_NANOS) {
            return cached;
        }
        List<String> fresh = List.copyOf(candidateBinDirectories(
                System.getProperty("os.name", ""),
                System.getProperty("user.home", ""),
                System.getenv()
        ));
        cachedBinDirectories = fresh;
        cachedBinDirectoriesNanos = now;
        return fresh;
    }

    /**
     * Builds an ordered list of candidate executable directories for macOS, Linux, and Windows,
     * covering PATH, Homebrew/Linuxbrew/MacPorts, Antigravity, npm/pnpm/yarn/bun, nvm/fnm/volta/asdf/mise,
     * WinGet/Scoop/Chocolatey, Snap/Flatpak, Cargo, and user-local CLI directories.
     */
    public static List<String> candidateBinDirectories(String osName, String homeDir, Map<String, String> env) {
        Set<String> dirs = new LinkedHashSet<>();
        boolean isWindows = isWindowsOs(osName);
        boolean isMac = isMacOs(osName);
        String pathSep = isWindows ? ";" : ":";
        String home = homeDir == null ? "" : homeDir.trim();

        String envPath = getEnvCaseInsensitive(env, "PATH");
        if (envPath != null && !envPath.isBlank()) {
            for (String p : envPath.split(Pattern.quote(pathSep))) {
                if (!p.isBlank()) dirs.add(p.trim());
            }
        }

        // Custom npm global prefix from env or ~/.npmrc
        String npmPrefix = getEnvCaseInsensitive(env, "npm_config_prefix");
        if ((npmPrefix == null || npmPrefix.isBlank()) && !home.isBlank()) {
            npmPrefix = readNpmrcPrefix(Path.of(home, ".npmrc"));
        }
        if (npmPrefix != null && !npmPrefix.isBlank()) {
            String p = expandHomePrefix(npmPrefix.trim(), home);
            dirs.add(isWindows ? p : p + "/bin");
            if (isWindows) {
                dirs.add(p + "\\bin");
            }
        }

        if (isWindows) {
            String systemRoot = getEnvCaseInsensitive(env, "SystemRoot");
            if (systemRoot == null || systemRoot.isBlank()) {
                systemRoot = getEnvCaseInsensitive(env, "WINDIR");
            }
            addChildIfNotBlank(dirs, systemRoot, "System32");
            addChildIfNotBlank(dirs, systemRoot, "System32\\WindowsPowerShell\\v1.0");
            String appData = getEnvCaseInsensitive(env, "APPDATA");
            String localAppData = getEnvCaseInsensitive(env, "LOCALAPPDATA");
            String programFiles = getEnvCaseInsensitive(env, "ProgramFiles");
            String programFilesX86 = getEnvCaseInsensitive(env, "ProgramFiles(x86)");
            String programData = getEnvCaseInsensitive(env, "ProgramData");
            String nvmSymlink = getEnvCaseInsensitive(env, "NVM_SYMLINK");
            String nvmHome = getEnvCaseInsensitive(env, "NVM_HOME");
            String pnpmHome = getEnvCaseInsensitive(env, "PNPM_HOME");
            String voltaHome = getEnvCaseInsensitive(env, "VOLTA_HOME");
            String bunInstall = getEnvCaseInsensitive(env, "BUN_INSTALL");
            String scoop = getEnvCaseInsensitive(env, "SCOOP");

            addIfNotBlank(dirs, pnpmHome);
            addChildIfNotBlank(dirs, appData, "npm");
            addChildIfNotBlank(dirs, appData, "pnpm");
            addChildIfNotBlank(dirs, localAppData, "pnpm");
            addChildIfNotBlank(dirs, localAppData, "Yarn\\bin");
            addChildIfNotBlank(dirs, localAppData, "Microsoft\\WinGet\\Links");
            addChildIfNotBlank(dirs, localAppData, "Programs\\claude-code");
            addChildIfNotBlank(dirs, localAppData, "Programs\\Claude");
            addChildIfNotBlank(dirs, localAppData, "Programs\\Antigravity\\bin");
            addChildIfNotBlank(dirs, localAppData, "Antigravity\\bin");
            addChildIfNotBlank(dirs, localAppData, "Volta\\bin");
            addChildIfNotBlank(dirs, localAppData, "mise\\shims");
            addChildIfNotBlank(dirs, voltaHome, "bin");
            addChildIfNotBlank(dirs, bunInstall, "bin");
            addIfNotBlank(dirs, nvmSymlink);
            addChildIfNotBlank(dirs, programFiles, "nodejs");
            addChildIfNotBlank(dirs, programFilesX86, "nodejs");
            addChildIfNotBlank(dirs, programData, "chocolatey\\bin");
            if (scoop != null && !scoop.isBlank()) {
                dirs.add(scoop.trim() + "\\shims");
            }
            if (!home.isBlank()) {
                dirs.add(home + "\\.local\\bin");
                dirs.add(home + "\\.claude\\local");
                dirs.add(home + "\\.claude\\bin");
                dirs.add(home + "\\.antigravity\\bin");
                dirs.add(home + "\\scoop\\shims");
                dirs.add(home + "\\.bun\\bin");
                dirs.add(home + "\\.cargo\\bin");
                dirs.add(home + "\\.volta\\bin");
                dirs.add(home + "\\.mise\\shims");
                addVersionedSubdirs(dirs, new File(home + "\\AppData\\Roaming\\nvm"), "");
                addVersionedSubdirs(dirs, new File(home + "\\.fnm\\node-versions"), "installation");
            }
            if (nvmHome != null && !nvmHome.isBlank()) {
                addVersionedSubdirs(dirs, new File(nvmHome.trim()), "");
            }
            return new ArrayList<>(dirs);
        }

        // macOS & Linux common system and user directories
        if (isMac) {
            dirs.add("/opt/homebrew/bin");
            dirs.add("/opt/homebrew/sbin");
            dirs.add("/opt/local/bin");
            dirs.add("/Applications/Antigravity.app/Contents/Resources/app/bin");
        } else {
            dirs.add("/home/linuxbrew/.linuxbrew/bin");
            dirs.add("/snap/bin");
            dirs.add("/var/lib/flatpak/exports/bin");
            dirs.add("/opt/antigravity/bin");
            dirs.add("/nix/var/nix/profiles/default/bin");
        }
        dirs.add("/usr/local/bin");
        dirs.add("/usr/bin");
        dirs.add("/bin");

        String xdgBinHome = getEnvCaseInsensitive(env, "XDG_BIN_HOME");
        String pnpmHome = getEnvCaseInsensitive(env, "PNPM_HOME");
        String voltaHome = getEnvCaseInsensitive(env, "VOLTA_HOME");
        String bunInstall = getEnvCaseInsensitive(env, "BUN_INSTALL");
        String nvmDir = getEnvCaseInsensitive(env, "NVM_DIR");

        addIfNotBlank(dirs, xdgBinHome);
        addIfNotBlank(dirs, pnpmHome);
        addChildIfNotBlank(dirs, voltaHome, "bin");
        addChildIfNotBlank(dirs, bunInstall, "bin");

        if (!home.isBlank()) {
            dirs.add(home + "/.local/bin");
            dirs.add(home + "/.claude/local");
            dirs.add(home + "/.claude/bin");
            dirs.add(home + "/.antigravity/bin");
            dirs.add(home + "/bin");
            dirs.add(home + "/.npm-global/bin");
            dirs.add(home + "/.npm/bin");
            dirs.add(home + "/.yarn/bin");
            dirs.add(home + "/.config/yarn/global/node_modules/.bin");
            dirs.add(home + "/.bun/bin");
            dirs.add(home + "/.cargo/bin");
            dirs.add(home + "/.volta/bin");
            dirs.add(home + "/.asdf/shims");
            dirs.add(home + "/.mise/shims");
            dirs.add(home + "/.local/share/mise/shims");
            dirs.add(home + "/.nodenv/shims");
            dirs.add(home + "/.nix-profile/bin");
            if (isMac) {
                dirs.add(home + "/Library/pnpm");
                dirs.add(home + "/Applications/Antigravity.app/Contents/Resources/app/bin");
                addVersionedSubdirs(dirs, new File(home + "/Library/Application Support/fnm/node-versions"), "installation/bin");
            } else {
                dirs.add(home + "/.linuxbrew/bin");
                dirs.add(home + "/.local/share/pnpm");
                dirs.add(home + "/.local/share/flatpak/exports/bin");
                addVersionedSubdirs(dirs, new File(home + "/.local/share/fnm/node-versions"), "installation/bin");
            }
            addVersionedSubdirs(dirs, new File(home + "/.fnm/node-versions"), "installation/bin");
            addVersionedSubdirs(dirs, new File(home + "/.nvm/versions/node"), "bin");
        }
        if (nvmDir != null && !nvmDir.isBlank()) {
            addVersionedSubdirs(dirs, new File(nvmDir.trim(), "versions/node"), "bin");
        }
        return new ArrayList<>(dirs);
    }

    private static void addIfNotBlank(Set<String> dirs, String value) {
        if (value != null && !value.isBlank()) {
            dirs.add(value.trim());
        }
    }

    private static void addChildIfNotBlank(Set<String> dirs, String base, String child) {
        if (base != null && !base.isBlank()) {
            String b = base.trim();
            String sep = (b.contains("\\") || child.contains("\\")) ? "\\" : "/";
            while (b.endsWith("/") || b.endsWith("\\")) {
                b = b.substring(0, b.length() - 1);
            }
            dirs.add(b + sep + child);
        }
    }

    private static void addVersionedSubdirs(Set<String> dirs, File parent, String relativeBin) {
        if (parent == null || !parent.isDirectory()) return;
        File[] children = parent.listFiles();
        if (children == null || children.length == 0) return;
        Arrays.sort(children, Comparator.comparing(File::getName, CliModelClient::compareSemverDescending));
        for (File child : children) {
            if (!child.isDirectory()) continue;
            File target = (relativeBin == null || relativeBin.isBlank()) ? child : new File(child, relativeBin);
            if (target.isDirectory()) {
                dirs.add(target.getAbsolutePath());
            }
        }
    }

    private static int compareSemverDescending(String a, String b) {
        String[] pa = a.replaceFirst("^[vV]", "").split("\\.");
        String[] pb = b.replaceFirst("^[vV]", "").split("\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int na = i < pa.length ? parseLeadingInt(pa[i]) : 0;
            int nb = i < pb.length ? parseLeadingInt(pb[i]) : 0;
            if (na != nb) return Integer.compare(nb, na);
        }
        return b.compareToIgnoreCase(a);
    }

    private static int parseLeadingInt(String s) {
        int i = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        if (i == 0) return 0;
        try {
            return Integer.parseInt(s.substring(0, i));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String readNpmrcPrefix(Path npmrcPath) {
        if (npmrcPath == null || !Files.isRegularFile(npmrcPath)) {
            return null;
        }
        try {
            for (String line : Files.readAllLines(npmrcPath, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) continue;
                int eq = trimmed.indexOf('=');
                if (eq > 0 && "prefix".equalsIgnoreCase(trimmed.substring(0, eq).trim())) {
                    String val = trimmed.substring(eq + 1).trim();
                    if ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'"))) {
                        val = val.substring(1, val.length() - 1);
                    }
                    return val;
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static String expandHomePrefix(String path, String home) {
        if (home == null || home.isBlank()) return path;
        if (path.startsWith("~/") || path.startsWith("~\\")) {
            return home + path.substring(1);
        }
        return path;
    }

    static String getEnvCaseInsensitive(Map<String, String> env, String key) {
        if (env == null || key == null) return null;
        String direct = env.get(key);
        if (direct != null) return direct;
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String formatCombinedPrompt(ModelRequest request) {
        StringBuilder sb = new StringBuilder();
        if (!request.systemPrompt().isBlank()) {
            sb.append("[SYSTEM INSTRUCTIONS]\n").append(request.systemPrompt().trim()).append("\n\n");
        }
        if (!request.history().isEmpty()) {
            sb.append("[CONVERSATION HISTORY]\n");
            for (ChatMessage msg : request.history()) {
                sb.append(msg.role().toUpperCase()).append(": ").append(msg.content()).append("\n\n");
            }
        }
        sb.append("[TASK]\n").append(request.userPrompt());
        return sb.toString();
    }

    static List<String> tokenizeArgs(String args) {
        List<String> tokens = new ArrayList<>();
        if (args == null || args.isBlank()) {
            return tokens;
        }
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean hasToken = false;
        for (int i = 0; i < args.length(); i++) {
            char c = args.charAt(i);
            if (c == '\\' && !inSingle && i + 1 < args.length()) {
                current.append(args.charAt(++i));
                hasToken = true;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                hasToken = true;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                hasToken = true;
            } else if (Character.isWhitespace(c) && !inSingle && !inDouble) {
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
            } else {
                current.append(c);
                hasToken = true;
            }
        }
        if (hasToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static Thread startReaderThread(InputStream stream, StringBuilder target) {
        return startReaderThread(stream, target, null, null, null, null, null, false);
    }

    private static Thread startReaderThread(InputStream stream, StringBuilder target, AtomicLong lastActivityNanos) {
        return startReaderThread(stream, target, lastActivityNanos, null, null, null, null, false);
    }

    private static Thread startReaderThread(
            InputStream stream,
            StringBuilder target,
            AtomicLong lastActivityNanos,
            AtomicLong totalCharsCounter,
            Runnable onFirstByteAck,
            Consumer<String> lineObserver,
            Consumer<ModelProgressEvent> heartbeatListener,
            boolean filterClaudeNdjsonNoise
    ) {
        Thread t = new Thread(() -> {
            boolean needLines = lineObserver != null || filterClaudeNdjsonNoise;
            StringBuilder lineBuf = needLines ? new StringBuilder(512) : null;
            StringBuilder partialStreamTail = filterClaudeNdjsonNoise ? new StringBuilder(1024) : null;
            long lastHeartbeatNanos = 0L;
            boolean notifiedFirstByte = false;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                char[] buf = new char[4096];
                int n;
                while ((n = reader.read(buf)) != -1) {
                    if (!filterClaudeNdjsonNoise) {
                        synchronized (target) {
                            target.append(buf, 0, n);
                        }
                    }
                    long now = System.nanoTime();
                    if (n > 0) {
                        if (lastActivityNanos != null) {
                            lastActivityNanos.set(now);
                        }
                        if (!notifiedFirstByte && onFirstByteAck != null) {
                            notifiedFirstByte = true;
                            try {
                                onFirstByteAck.run();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                    long totalChars = totalCharsCounter != null ? totalCharsCounter.addAndGet(n) : target.length();
                    if (heartbeatListener != null && now - lastHeartbeatNanos >= TimeUnit.MILLISECONDS.toNanos(450)) {
                        lastHeartbeatNanos = now;
                        emitProgressSafe(heartbeatListener, ModelProgressEvent.heartbeat(totalChars));
                    }
                    if (lineBuf != null) {
                        for (int i = 0; i < n; i++) {
                            char c = buf[i];
                            if (c == '\n' || c == '\r') {
                                if (lineBuf.length() > 0) {
                                    String completedLine = lineBuf.toString();
                                    lineBuf.setLength(0);
                                    if (lineBuf.capacity() > 32_768) {
                                        lineBuf.trimToSize();
                                    }
                                    if (filterClaudeNdjsonNoise) {
                                        retainFilteredClaudeStdoutLine(completedLine, target, partialStreamTail);
                                    }
                                    if (lineObserver != null) {
                                        try {
                                            lineObserver.accept(completedLine);
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                }
                            } else if (lineBuf.length() < 512_000) {
                                lineBuf.append(c);
                            }
                        }
                    }
                }
                if (lineBuf != null && lineBuf.length() > 0) {
                    String trailingLine = lineBuf.toString();
                    lineBuf.setLength(0);
                    if (filterClaudeNdjsonNoise) {
                        retainFilteredClaudeStdoutLine(trailingLine, target, partialStreamTail);
                    }
                    if (lineObserver != null) {
                        try {
                            lineObserver.accept(trailingLine);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (IOException ignored) {
            } finally {
                if (filterClaudeNdjsonNoise && partialStreamTail != null && partialStreamTail.length() > 0) {
                    synchronized (target) {
                        target.append(partialStreamTail);
                    }
                    partialStreamTail.setLength(0);
                    partialStreamTail.trimToSize();
                }
            }
        }, "TriModel-CLI-Reader");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void retainFilteredClaudeStdoutLine(
            String line,
            StringBuilder target,
            StringBuilder partialStreamTail
    ) {
        if (line == null || line.isEmpty()) {
            return;
        }
        String trimmed = line.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            // 1. Never retain multi-kilobyte "type":"user" tool_result payloads (full file Read dumps)
            if (isClaudeUserToolResultLine(trimmed)) {
                return;
            }
            // 2. Keep active-turn stream_event delta lines only in a compact rolling fallback buffer
            //    that is cleared as soon as the completed "assistant" or "result" message arrives.
            if (isClaudeStreamEventLine(trimmed)) {
                if (partialStreamTail != null
                        && (trimmed.contains("\"text_delta\"") || trimmed.contains("\"thinking_delta\""))
                        && partialStreamTail.length() < 128_000) {
                    partialStreamTail.append(trimmed).append('\n');
                }
                return;
            }
            if (partialStreamTail != null && partialStreamTail.length() > 0
                    && (isClaudeTypeLine(trimmed, "assistant") || isClaudeTypeLine(trimmed, "result"))) {
                partialStreamTail.setLength(0);
            }
        }
        synchronized (target) {
            target.append(line).append('\n');
        }
    }

    private static boolean isClaudeUserToolResultLine(String trimmedJson) {
        return isClaudeTypeLine(trimmedJson, "user");
    }

    private static boolean isClaudeStreamEventLine(String trimmedJson) {
        return isClaudeTypeLine(trimmedJson, "stream_event");
    }

    private static boolean isClaudeTypeLine(String trimmedJson, String expectedType) {
        int limit = Math.min(trimmedJson.length(), 96);
        String head = trimmedJson.substring(0, limit);
        return head.contains("\"type\":\"" + expectedType + "\"")
                || head.contains("\"type\": \"" + expectedType + "\"");
    }

    static void sanitizeNonInteractiveCliEnv(Map<String, String> env) {
        if (env == null) return;
        env.remove("CLAUDECODE");
        env.remove("CLAUDE_CODE_ENTRYPOINT");
        env.put("CI", "1");
        env.put("TERM", "dumb");
        env.put("NO_COLOR", "1");
        env.put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1");
        env.put("DISABLE_AUTOUPDATER", "1");
    }

    static String getCachedCliHelpText(String resolvedExe) {
        if (resolvedExe == null || resolvedExe.isBlank()) {
            return "";
        }
        String cached = CLI_HELP_TEXT_CACHE.get(resolvedExe);
        if (cached != null) {
            return cached;
        }
        String combined = "";
        try {
            CliCommandResult res = runUtilityCommand(resolvedExe, List.of("--help"), 3, () -> false);
            combined = (res.stdout() + "\n" + res.stderr());
        } catch (Throwable ignored) {
        }
        CLI_HELP_TEXT_CACHE.put(resolvedExe, combined);
        return combined;
    }

    static boolean supportsClaudePartialMessages(String resolvedExe) {
        if (resolvedExe == null || resolvedExe.isBlank()) {
            return false;
        }
        Boolean cached = CLAUDE_PARTIAL_MSG_SUPPORT_CACHE.get(resolvedExe);
        if (cached != null) {
            return cached;
        }
        boolean supported = getCachedCliHelpText(resolvedExe).contains("--include-partial-messages");
        CLAUDE_PARTIAL_MSG_SUPPORT_CACHE.put(resolvedExe, supported);
        return supported;
    }

    static void filterUnsupportedCliFlags(String canonicalExe, String resolvedExe, List<String> args) {
        if (args == null || args.isEmpty() || resolvedExe == null || resolvedExe.isBlank()) {
            return;
        }
        if (!"claude".equals(canonicalExe) && !"agy".equals(canonicalExe)) {
            return;
        }
        String help = getCachedCliHelpText(resolvedExe);
        // Only treat --help output as authoritative if it is an actual CLI usage/options banner
        // (avoids stripping flags on mock test scripts that ignore --help).
        boolean authoritativeHelp = help.contains("--output-format")
                || help.contains("--model")
                || help.contains("Usage:")
                || help.contains("Options:");
        if (!authoritativeHelp) {
            return;
        }
        if ("claude".equals(canonicalExe)) {
            if (!help.contains("--setting-sources")) {
                removeFlagWithValue(args, "--setting-sources");
            }
            if (!help.contains("--settings")) {
                removeFlagWithValue(args, "--settings");
            }
        } else if ("agy".equals(canonicalExe)) {
            if (!help.contains("--mode")) {
                removeFlagWithValue(args, "--mode");
            }
            if (!help.contains("--sandbox")) {
                args.removeIf("--sandbox"::equals);
            }
            if (!help.contains("--settings")) {
                removeFlagWithValue(args, "--settings");
            }
        }
    }

    private static void removeFlagWithValue(List<String> args, String flag) {
        for (int i = 0; i < args.size(); ) {
            String tok = args.get(i);
            if (flag.equals(tok)) {
                args.remove(i);
                if (i < args.size() && !args.get(i).startsWith("-")) {
                    args.remove(i);
                }
            } else if (tok.startsWith(flag + "=")) {
                args.remove(i);
            } else {
                i++;
            }
        }
    }

    private static void emitProgressSafe(Consumer<ModelProgressEvent> listener, ModelProgressEvent event) {
        if (listener == null || event == null) {
            return;
        }
        try {
            listener.accept(event);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Inspects a single streamed stdout/stderr line from claude, agy, or codex and dispatches
     * structured {@link ModelProgressEvent} notifications in real time.
     */
    public static void observeCliStreamLine(
            String canonicalCli,
            String rawLine,
            boolean isStderr,
            String workDirPath,
            long totalChars,
            Consumer<ModelProgressEvent> listener
    ) {
        observeCliStreamLine(canonicalCli, rawLine, isStderr, workDirPath, totalChars, null, null, listener);
    }

    public static void observeCliStreamLine(
            String canonicalCli,
            String rawLine,
            boolean isStderr,
            String workDirPath,
            long totalChars,
            AtomicBoolean sawPartialStreamEvents,
            Consumer<ModelProgressEvent> listener
    ) {
        observeCliStreamLine(canonicalCli, rawLine, isStderr, workDirPath, totalChars, sawPartialStreamEvents, null, listener);
    }

    public static void observeCliStreamLine(
            String canonicalCli,
            String rawLine,
            boolean isStderr,
            String workDirPath,
            long totalChars,
            AtomicBoolean sawPartialStreamEvents,
            Set<Integer> emittedAgyToolSteps,
            Consumer<ModelProgressEvent> listener
    ) {
        if (listener == null || rawLine == null) {
            return;
        }
        String cleaned = stripAnsiAndControl(rawLine).trim();
        if (cleaned.isEmpty()) {
            return;
        }

        if (!isStderr && cleaned.startsWith("{") && cleaned.endsWith("}")) {
            if ("claude".equals(canonicalCli)) {
                // Fast pre-filter: skip allocating JsonObject trees for huge tool_result dumps and non-delta stream frames
                if (isClaudeUserToolResultLine(cleaned)) {
                    return;
                }
                if (isClaudeStreamEventLine(cleaned)
                        && !cleaned.contains("\"text_delta\"")
                        && !cleaned.contains("\"thinking_delta\"")) {
                    return;
                }
            }
            try {
                JsonElement el = JsonParser.parseString(cleaned);
                if (el.isJsonObject()) {
                    JsonObject obj = el.getAsJsonObject();
                    if ("claude".equals(canonicalCli) && obj.has("type")) {
                        observeClaudeJsonEvent(obj, workDirPath, totalChars, sawPartialStreamEvents, listener);
                        return;
                    }
                    if ("agy".equals(canonicalCli) && obj.has("event")) {
                        observeAgyJsonEvent(obj, workDirPath, totalChars, emittedAgyToolSteps, listener);
                        return;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        // Generic stdout/stderr inspection (Codex CLI tool/status lines & ### FILE: headers)
        Matcher fileMatcher = FILE_HEADER_PROGRESS_PATTERN.matcher(cleaned);
        if (fileMatcher.find()) {
            String rel = relativizeProgressPath(fileMatcher.group(1).trim(), workDirPath);
            emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                    ModelProgressEvent.Kind.EDITING_FILE,
                    "Generating " + rel,
                    rel,
                    isStderr ? "" : (cleaned + "\n"),
                    totalChars
            ));
            return;
        }

        if (isStderr) {
            String lower = cleaned.toLowerCase(Locale.ROOT);
            if ("codex".equals(canonicalCli) && isCodexBannerLine(cleaned)) {
                return;
            }
            if (lower.startsWith("thinking") || lower.contains("reasoning")) {
                emitProgressSafe(listener, ModelProgressEvent.of(
                        ModelProgressEvent.Kind.THINKING, truncateProgress(cleaned, 110), "", totalChars));
            } else if (lower.startsWith("exec ") || lower.startsWith("running ") || lower.contains("rg ")
                    || lower.contains("grep ")) {
                emitProgressSafe(listener, ModelProgressEvent.of(
                        ModelProgressEvent.Kind.SEARCHING, truncateProgress(cleaned, 110), "", totalChars));
            } else if (lower.contains("apply_patch") || lower.startsWith("edit ") || lower.startsWith("updated ")) {
                emitProgressSafe(listener, ModelProgressEvent.of(
                        ModelProgressEvent.Kind.EDITING_FILE, truncateProgress(cleaned, 110), "", totalChars));
            }
        } else {
            emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                    ModelProgressEvent.Kind.WRITING_OUTPUT,
                    "Streaming output...",
                    "",
                    rawLine + "\n",
                    totalChars
            ));
        }
    }

    private static void observeClaudeJsonEvent(
            JsonObject obj,
            String workDirPath,
            long totalChars,
            AtomicBoolean sawPartialStreamEvents,
            Consumer<ModelProgressEvent> listener
    ) {
        String type = getJsonString(obj, "type").trim().toLowerCase(Locale.ROOT);
        if ("system".equals(type)) {
            String model = getJsonString(obj, "model");
            emitProgressSafe(listener, ModelProgressEvent.of(
                    ModelProgressEvent.Kind.CONNECTED,
                    "Claude session initialized" + (model.isBlank() ? "" : " (" + model + ")"),
                    "",
                    totalChars
            ));
            return;
        }
        if ("assistant".equals(type) && obj.has("message") && obj.get("message").isJsonObject()) {
            JsonObject msg = obj.getAsJsonObject("message");
            if (msg.has("content") && msg.get("content").isJsonArray()) {
                JsonArray content = msg.getAsJsonArray("content");
                for (JsonElement item : content) {
                    if (!item.isJsonObject()) continue;
                    JsonObject block = item.getAsJsonObject();
                    String bType = getJsonString(block, "type").trim().toLowerCase(Locale.ROOT);
                    if ("thinking".equals(bType)) {
                        String thought = getJsonString(block, "thinking");
                        boolean alreadyStreamed = sawPartialStreamEvents != null && sawPartialStreamEvents.get();
                        emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                                ModelProgressEvent.Kind.THINKING,
                                thought.isBlank() ? "Thinking through analysis..." : truncateProgress(firstNonEmptyLine(thought), 110),
                                "",
                                (thought.isBlank() || alreadyStreamed)
                                        ? ""
                                        : "[Thinking] " + truncateProgress(thought.replace('\n', ' '), 240) + "\n",
                                totalChars
                        ));
                    } else if ("tool_use".equals(bType)) {
                        String toolName = getJsonString(block, "name").trim();
                        JsonObject input = (block.has("input") && block.get("input").isJsonObject())
                                ? block.getAsJsonObject("input") : new JsonObject();
                        String rawPath = firstNonBlank(
                                getJsonString(input, "file_path"),
                                getJsonString(input, "notebook_path"),
                                getJsonString(input, "path")
                        );
                        String relPath = relativizeProgressPath(rawPath, workDirPath);
                        String lowerTool = toolName.toLowerCase(Locale.ROOT);
                        if (lowerTool.equals("read") || lowerTool.equals("notebookread")) {
                            String label = relPath.isEmpty() ? "Reading workspace file..." : "Reading " + relPath;
                            emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                                    ModelProgressEvent.Kind.READING_FILE, label, relPath,
                                    "-> " + label + "\n", totalChars));
                        } else if (lowerTool.equals("edit") || lowerTool.equals("multiedit")
                                || lowerTool.equals("write") || lowerTool.equals("notebookedit")) {
                            String verb = lowerTool.equals("write") ? "Writing " : "Editing ";
                            String label = relPath.isEmpty() ? verb + "workspace file..." : verb + relPath;
                            emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                                    ModelProgressEvent.Kind.EDITING_FILE, label, relPath,
                                    "-> " + label + "\n", totalChars));
                        } else if (lowerTool.equals("glob") || lowerTool.equals("grep") || lowerTool.equals("ls")) {
                            String pat = firstNonBlank(getJsonString(input, "pattern"), relPath);
                            String label = "Searching (" + toolName + (pat.isEmpty() ? "" : ": " + truncateProgress(pat, 60)) + ")";
                            emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                                    ModelProgressEvent.Kind.SEARCHING, label, "",
                                    "-> " + label + "\n", totalChars));
                        } else if (lowerTool.equals("bash")) {
                            String cmd = getJsonString(input, "command");
                            String label = "Running: " + truncateProgress(cmd.isBlank() ? "shell command" : cmd, 72);
                            emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                                    ModelProgressEvent.Kind.SEARCHING, label, "",
                                    "-> " + label + "\n", totalChars));
                        } else {
                            String label = "Tool: " + (toolName.isBlank() ? "inspecting" : toolName)
                                    + (relPath.isEmpty() ? "" : " (" + relPath + ")");
                            emitProgressSafe(listener, ModelProgressEvent.of(
                                    ModelProgressEvent.Kind.SEARCHING, label, relPath, totalChars));
                        }
                    } else if ("text".equals(bType)) {
                        String text = getJsonString(block, "text");
                        if (!text.isBlank()) {
                            Matcher m = FILE_HEADER_PROGRESS_PATTERN.matcher(text);
                            String lastFile = "";
                            while (m.find()) {
                                String f = relativizeProgressPath(m.group(1).trim(), workDirPath);
                                if (!f.isEmpty()) {
                                    lastFile = f;
                                    emitProgressSafe(listener, ModelProgressEvent.of(
                                            ModelProgressEvent.Kind.EDITING_FILE,
                                            "Generated " + f,
                                            f,
                                            totalChars
                                    ));
                                }
                            }
                            boolean alreadyStreamed = sawPartialStreamEvents != null && sawPartialStreamEvents.get();
                            emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                                    ModelProgressEvent.Kind.WRITING_OUTPUT,
                                    lastFile.isEmpty() ? "Writing response..." : "Generated " + lastFile,
                                    lastFile,
                                    alreadyStreamed ? "" : (text.endsWith("\n") ? text : (text + "\n")),
                                    totalChars
                            ));
                        }
                    }
                }
            }
            return;
        }
        if ("stream_event".equals(type) && obj.has("event") && obj.get("event").isJsonObject()) {
            JsonObject ev = obj.getAsJsonObject("event");
            if (ev.has("delta") && ev.get("delta").isJsonObject()) {
                JsonObject delta = ev.getAsJsonObject("delta");
                String dType = getJsonString(delta, "type");
                if ("text_delta".equals(dType)) {
                    String chunk = getJsonString(delta, "text");
                    if (!chunk.isEmpty()) {
                        if (sawPartialStreamEvents != null) {
                            sawPartialStreamEvents.set(true);
                        }
                        emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                                ModelProgressEvent.Kind.WRITING_OUTPUT, "Streaming output...", "", chunk, totalChars));
                    }
                } else if ("thinking_delta".equals(dType)) {
                    String chunk = getJsonString(delta, "thinking");
                    if (!chunk.isEmpty()) {
                        if (sawPartialStreamEvents != null) {
                            sawPartialStreamEvents.set(true);
                        }
                        emitProgressSafe(listener, ModelProgressEvent.of(
                                ModelProgressEvent.Kind.THINKING, "Thinking...", "", totalChars));
                    }
                }
            }
            return;
        }
        if ("result".equals(type)) {
            emitProgressSafe(listener, ModelProgressEvent.of(
                    ModelProgressEvent.Kind.WRITING_OUTPUT, "Completed Claude response", "", totalChars));
        }
    }

    private static void observeAgyJsonEvent(
            JsonObject obj,
            String workDirPath,
            long totalChars,
            Set<Integer> emittedAgyToolSteps,
            Consumer<ModelProgressEvent> listener
    ) {
        String event = getJsonString(obj, "event").trim().toLowerCase(Locale.ROOT);
        if ("init".equals(event)) {
            String model = (obj.has("init") && obj.get("init").isJsonObject())
                    ? getJsonString(obj.getAsJsonObject("init"), "model") : "";
            emitProgressSafe(listener, ModelProgressEvent.of(
                    ModelProgressEvent.Kind.CONNECTED,
                    "Antigravity session active" + (model.isBlank() ? "" : " (" + model + ")"),
                    "",
                    totalChars
            ));
            return;
        }
        if ("step_update".equals(event) && obj.has("step_update") && obj.get("step_update").isJsonObject()) {
            JsonObject su = obj.getAsJsonObject("step_update");
            String stepType = getJsonString(su, "step_type").trim().toLowerCase(Locale.ROOT);
            if ("user_input".equals(stepType) || "checkpoint".equals(stepType)) {
                return;
            }
            String state = getJsonString(su, "state").trim().toUpperCase(Locale.ROOT);
            int stepIdx = (int) getJsonLong(su, "step_index", -1L);
            String delta = firstNonBlank(getJsonString(su, "text_delta"), getJsonString(su, "text"), getJsonString(su, "thought"));
            if ("thought".equals(stepType) || "thinking".equals(stepType) || "reasoning".equals(stepType)) {
                emitProgressSafe(listener, ModelProgressEvent.of(
                        ModelProgressEvent.Kind.THINKING,
                        delta.isBlank() ? "Thinking..." : truncateProgress(firstNonEmptyLine(delta), 110),
                        "",
                        totalChars
                ));
            } else if ("tool".equals(stepType) || "tool_call".equals(stepType)) {
                JsonObject toolInfo = (su.has("tool_info") && su.get("tool_info").isJsonObject())
                        ? su.getAsJsonObject("tool_info") : null;
                JsonObject params = (toolInfo != null && toolInfo.has("parameters") && toolInfo.get("parameters").isJsonObject())
                        ? toolInfo.getAsJsonObject("parameters")
                        : ((su.has("parameters") && su.get("parameters").isJsonObject()) ? su.getAsJsonObject("parameters") : null);

                String toolName = firstNonBlank(
                        getJsonString(su, "tool_name"),
                        toolInfo == null ? "" : getJsonString(toolInfo, "name"),
                        getJsonString(su, "title"),
                        "workspace tool"
                );
                String rawPath = firstNonBlank(
                        getJsonString(su, "file_path"),
                        getJsonString(su, "path"),
                        toolInfo == null ? "" : getJsonString(toolInfo, "file_path"),
                        toolInfo == null ? "" : getJsonString(toolInfo, "path"),
                        params == null ? "" : firstNonBlank(
                                getJsonString(params, "AbsolutePath"),
                                getJsonString(params, "file_path"),
                                getJsonString(params, "path"),
                                getJsonString(params, "TargetFile"),
                                getJsonString(params, "FilePath"),
                                getJsonString(params, "DirectoryPath"),
                                getJsonString(params, "SearchPath")
                        )
                );
                String rel = relativizeProgressPath(rawPath, workDirPath);
                String cmdLine = params == null ? "" : firstNonBlank(
                        getJsonString(params, "CommandLine"),
                        getJsonString(params, "command"),
                        getJsonString(params, "cmd")
                );
                String queryPat = params == null ? "" : firstNonBlank(
                        getJsonString(params, "Query"),
                        getJsonString(params, "query"),
                        getJsonString(params, "Pattern"),
                        getJsonString(params, "pattern")
                );

                String lower = toolName.toLowerCase(Locale.ROOT);
                ModelProgressEvent.Kind kind;
                String msg;
                if (lower.contains("edit") || lower.contains("write") || lower.contains("replace")) {
                    kind = ModelProgressEvent.Kind.EDITING_FILE;
                    msg = rel.isEmpty() ? ("Editing file (" + toolName + ")") : ("Editing " + rel);
                } else if (lower.contains("read") || lower.contains("view")) {
                    kind = ModelProgressEvent.Kind.READING_FILE;
                    msg = rel.isEmpty() ? ("Reading file (" + toolName + ")") : ("Reading " + rel);
                } else if (lower.contains("command") || "bash".equals(lower)) {
                    kind = ModelProgressEvent.Kind.SEARCHING;
                    msg = cmdLine.isEmpty()
                            ? toolName
                            : ("Running: " + truncateProgress(cmdLine.replace('\n', ' ').replace('\r', ' '), 72));
                } else if (!queryPat.isEmpty()) {
                    kind = ModelProgressEvent.Kind.SEARCHING;
                    msg = "Searching (" + toolName + ": " + truncateProgress(queryPat, 50)
                            + (rel.isEmpty() ? "" : " in " + rel) + ")";
                } else {
                    kind = ModelProgressEvent.Kind.SEARCHING;
                    msg = toolName + (rel.isEmpty() ? "" : " " + rel);
                }

                boolean hasDetail = !rel.isEmpty() || !cmdLine.isEmpty() || !queryPat.isEmpty();
                String truncatedMsg = truncateProgress(msg, 110);
                if ("ACTIVE".equals(state)) {
                    if (hasDetail) {
                        boolean shouldLog = emittedAgyToolSteps == null || stepIdx < 0 || emittedAgyToolSteps.add(stepIdx);
                        if (shouldLog) {
                            emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                                    kind, truncatedMsg, rel, "-> " + msg + "\n", totalChars));
                        } else {
                            emitProgressSafe(listener, ModelProgressEvent.of(kind, truncatedMsg, rel, totalChars));
                        }
                    } else {
                        // Update live header pill immediately on ACTIVE, waiting for DONE (which carries tool_info.parameters) to log transcript line
                        emitProgressSafe(listener, ModelProgressEvent.of(kind, truncatedMsg, rel, totalChars));
                    }
                } else {
                    boolean shouldLog = emittedAgyToolSteps == null || stepIdx < 0 || emittedAgyToolSteps.add(stepIdx);
                    if (shouldLog) {
                        emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                                kind, truncatedMsg, rel, "-> " + msg + "\n", totalChars));
                    } else {
                        emitProgressSafe(listener, ModelProgressEvent.of(kind, truncatedMsg, rel, totalChars));
                    }
                }
            } else if (!delta.isEmpty()) {
                Matcher m = FILE_HEADER_PROGRESS_PATTERN.matcher(delta);
                String foundFile = "";
                if (m.find()) {
                    foundFile = relativizeProgressPath(m.group(1).trim(), workDirPath);
                    if (!foundFile.isEmpty()) {
                        emitProgressSafe(listener, ModelProgressEvent.of(
                                ModelProgressEvent.Kind.EDITING_FILE, "Generating " + foundFile, foundFile, totalChars));
                    }
                }
                emitProgressSafe(listener, ModelProgressEvent.withStreamDelta(
                        ModelProgressEvent.Kind.WRITING_OUTPUT,
                        foundFile.isEmpty() ? "Streaming response..." : "Generating " + foundFile,
                        foundFile,
                        delta,
                        totalChars
                ));
            }
        }
    }

    private static String relativizeProgressPath(String rawPath, String workDirPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        String p = rawPath.trim();
        if (p.startsWith("file://")) {
            p = p.substring("file://".length());
        } else if (p.startsWith("devbox://")) {
            p = p.substring("devbox://".length());
        }
        p = p.replace('\\', '/');
        if (workDirPath != null && !workDirPath.isBlank()) {
            String wd = workDirPath.trim().replace('\\', '/');
            if (wd.endsWith("/")) {
                wd = wd.substring(0, wd.length() - 1);
            }
            if (!wd.isEmpty() && p.startsWith(wd + "/")) {
                p = p.substring(wd.length() + 1);
            }
        }
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        return p;
    }

    private static String firstNonBlank(String... candidates) {
        if (candidates == null) return "";
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return "";
    }

    private static String truncateProgress(String text, int maxLen) {
        if (text == null) return "";
        String t = text.trim();
        return t.length() <= maxLen ? t : t.substring(0, maxLen - 3) + "...";
    }

    private static void enrichPathForGuiApps(Map<String, String> env) {
        String sep = File.pathSeparator;
        List<String> dirs = candidateBinDirectories();
        String pathKey = "PATH";
        for (String existingKey : env.keySet()) {
            if ("PATH".equalsIgnoreCase(existingKey)) {
                pathKey = existingKey;
                break;
            }
        }
        env.put(pathKey, String.join(sep, dirs));
    }

    private static String firstNonEmptyLine(String s) {
        if (s == null) return "";
        for (String line : s.split("\\R")) {
            String t = line.trim();
            if (!t.isBlank()) {
                return t.length() > 140 ? t.substring(0, 140) + "..." : t;
            }
        }
        return "";
    }

    static ParsedCliOutput parseCliStdout(String canonicalCli, String rawStdout) {
        if ("agy".equals(canonicalCli)) {
            return parseAgyStreamOrTextOutput(rawStdout);
        }
        if ("claude".equals(canonicalCli)) {
            return parseClaudeStreamOrTextOutput(rawStdout);
        }
        return new ParsedCliOutput(rawStdout == null ? "" : rawStdout.trim(), 0L, 0L, null);
    }

    /**
     * Parses Claude Code CLI `--output-format stream-json --verbose` NDJSON events
     * (system, assistant, stream_event, user, result), extracting the final Markdown response,
     * thinking blocks, real input/cache/output token usage, and structured errors — while falling
     * back cleanly to plain text if non-JSON stdout was produced.
     */
    public static ParsedCliOutput parseClaudeStreamOrTextOutput(String rawStdout) {
        if (rawStdout == null || rawStdout.isBlank()) {
            return new ParsedCliOutput("", "", 0L, 0L, null);
        }
        String cleaned = stripAnsiAndControl(rawStdout);
        if (cleaned.isBlank()) {
            return new ParsedCliOutput("", "", 0L, 0L, null);
        }

        boolean sawClaudeEvent = false;
        List<String> assistantTextParts = new ArrayList<>();
        List<String> assistantThinkingParts = new ArrayList<>();
        StringBuilder streamTextDeltas = new StringBuilder();
        StringBuilder streamThinkingDeltas = new StringBuilder();
        String finalResultText = "";
        String resultError = null;

        long maxTurnInputTokens = 0L;
        long maxTurnCachedInputTokens = 0L;
        long sumTurnOutputTokens = 0L;
        long resultInputTokens = 0L;
        long resultCachedInputTokens = 0L;
        long resultOutputTokens = 0L;

        int len = cleaned.length();
        int lineStart = 0;
        while (lineStart < len) {
            int lineEnd = lineStart;
            while (lineEnd < len) {
                char ch = cleaned.charAt(lineEnd);
                if (ch == '\n' || ch == '\r') break;
                lineEnd++;
            }
            int nextStart = lineEnd + 1;
            if (lineEnd < len && cleaned.charAt(lineEnd) == '\r'
                    && nextStart < len && cleaned.charAt(nextStart) == '\n') {
                nextStart++;
            }

            // Trim leading/trailing whitespace on indices before allocating a substring
            int s = lineStart;
            int e = lineEnd;
            while (s < e && cleaned.charAt(s) <= ' ') s++;
            while (e > s && cleaned.charAt(e - 1) <= ' ') e--;
            lineStart = nextStart;
            if (s >= e || cleaned.charAt(e - 1) != '}') {
                continue;
            }
            String line = cleaned.substring(s, e);
            if (!line.startsWith("{")) {
                int braceIdx = line.indexOf("{\"");
                if (braceIdx > 0) {
                    line = line.substring(braceIdx);
                }
            }
            if (!line.startsWith("{")) {
                continue;
            }
            if (isClaudeUserToolResultLine(line)) {
                sawClaudeEvent = true;
                continue;
            }
            if (isClaudeStreamEventLine(line)
                    && !line.contains("\"text_delta\"")
                    && !line.contains("\"thinking_delta\"")) {
                sawClaudeEvent = true;
                continue;
            }
            try {
                JsonElement parsedEl = JsonParser.parseString(line);
                if (!parsedEl.isJsonObject()) continue;
                JsonObject obj = parsedEl.getAsJsonObject();
                String type = getJsonString(obj, "type").trim().toLowerCase(Locale.ROOT);
                if (!Set.of("system", "assistant", "user", "result", "stream_event", "error").contains(type)) {
                    continue;
                }
                sawClaudeEvent = true;

                if ("assistant".equals(type) && obj.has("message") && obj.get("message").isJsonObject()) {
                    JsonObject msg = obj.getAsJsonObject("message");
                    if (msg.has("content") && msg.get("content").isJsonArray()) {
                        for (JsonElement item : msg.getAsJsonArray("content")) {
                            if (!item.isJsonObject()) continue;
                            JsonObject block = item.getAsJsonObject();
                            String bType = getJsonString(block, "type").trim().toLowerCase(Locale.ROOT);
                            if ("text".equals(bType)) {
                                String t = getJsonString(block, "text").trim();
                                if (!t.isEmpty()) {
                                    assistantTextParts.add(t);
                                }
                            } else if ("thinking".equals(bType)) {
                                String th = getJsonString(block, "thinking").trim();
                                if (!th.isEmpty()) {
                                    assistantThinkingParts.add(th);
                                }
                            }
                        }
                    }
                    if (msg.has("usage") && msg.get("usage").isJsonObject()) {
                        JsonObject u = msg.getAsJsonObject("usage");
                        long turnIn = extractClaudeUsageInputTokens(u);
                        if (turnIn >= maxTurnInputTokens) {
                            maxTurnInputTokens = turnIn;
                            maxTurnCachedInputTokens = Math.max(0L, getJsonLong(u, "cache_read_input_tokens", 0L));
                        }
                        sumTurnOutputTokens += Math.max(0L, getJsonLong(u, "output_tokens", 0L));
                    }
                } else if ("stream_event".equals(type) && obj.has("event") && obj.get("event").isJsonObject()) {
                    JsonObject ev = obj.getAsJsonObject("event");
                    if (ev.has("delta") && ev.get("delta").isJsonObject()) {
                        JsonObject delta = ev.getAsJsonObject("delta");
                        String dType = getJsonString(delta, "type");
                        if ("text_delta".equals(dType)) {
                            streamTextDeltas.append(getJsonString(delta, "text"));
                        } else if ("thinking_delta".equals(dType)) {
                            streamThinkingDeltas.append(getJsonString(delta, "thinking"));
                        }
                    }
                } else if ("result".equals(type)) {
                    boolean isError = obj.has("is_error") && obj.get("is_error").isJsonPrimitive()
                            && obj.get("is_error").getAsBoolean();
                    String subtype = getJsonString(obj, "subtype").trim();
                    String resText = getJsonString(obj, "result").trim();
                    if (isError || subtype.toLowerCase(Locale.ROOT).startsWith("error")) {
                        if (!resText.isEmpty()) {
                            resultError = resText;
                        } else if (obj.has("errors") && obj.get("errors").isJsonArray()) {
                            List<String> errs = new ArrayList<>();
                            for (JsonElement eEl : obj.getAsJsonArray("errors")) {
                                String es = extractAgyErrorText(eEl);
                                if (!es.isBlank()) errs.add(es);
                            }
                            if (!errs.isEmpty()) {
                                resultError = String.join("; ", errs);
                            }
                        }
                        if ((resultError == null || resultError.isBlank()) && !subtype.isEmpty()) {
                            resultError = "Claude CLI finished with " + subtype;
                        }
                    } else if (!resText.isEmpty()) {
                        finalResultText = resText;
                    }
                    if (obj.has("usage") && obj.get("usage").isJsonObject()) {
                        JsonObject u = obj.getAsJsonObject("usage");
                        resultInputTokens = extractClaudeUsageInputTokens(u);
                        resultCachedInputTokens = Math.max(0L, getJsonLong(u, "cache_read_input_tokens", 0L));
                        resultOutputTokens = Math.max(0L, getJsonLong(u, "output_tokens", 0L));
                    }
                } else if ("error".equals(type)) {
                    String err = extractAgyErrorText(obj.has("error") ? obj.get("error") : obj.get("message"));
                    if (!err.isBlank()) {
                        resultError = err;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        if (!sawClaudeEvent) {
            return new ParsedCliOutput(cleaned.trim(), "", 0L, 0L, null);
        }

        String joinedAssistant = assistantTextParts.isEmpty()
                ? streamTextDeltas.toString().trim()
                : String.join("\n\n", assistantTextParts);
        String thinking = assistantThinkingParts.isEmpty()
                ? streamThinkingDeltas.toString().trim()
                : String.join("\n\n", assistantThinkingParts);

        String content;
        if (!finalResultText.isBlank()) {
            if (!finalResultText.contains("### FILE:") && joinedAssistant.contains("### FILE:")) {
                content = joinedAssistant;
            } else {
                content = finalResultText;
            }
        } else {
            content = joinedAssistant;
        }

        long inTok = resultInputTokens > 0 ? resultInputTokens : maxTurnInputTokens;
        long cachedTok = resultInputTokens > 0 ? resultCachedInputTokens : maxTurnCachedInputTokens;
        long outTok = resultOutputTokens > 0 ? resultOutputTokens : sumTurnOutputTokens;
        return new ParsedCliOutput(content, thinking, inTok, cachedTok, outTok, resultError);
    }

    private static long extractClaudeUsageInputTokens(JsonObject usage) {
        if (usage == null) return 0L;
        long direct = Math.max(0L, getJsonLong(usage, "input_tokens", 0L));
        long cacheCreate = Math.max(0L, getJsonLong(usage, "cache_creation_input_tokens", 0L));
        long cacheRead = Math.max(0L, getJsonLong(usage, "cache_read_input_tokens", 0L));
        return direct + cacheCreate + cacheRead;
    }

    public static ParsedCliOutput parseAgyStreamOrTextOutput(String rawStdout) {
        if (rawStdout == null || rawStdout.isBlank()) {
            return new ParsedCliOutput("", "", 0L, 0L, null);
        }
        String cleaned = stripAnsiAndControl(rawStdout);
        if (cleaned.isBlank()) {
            return new ParsedCliOutput("", "", 0L, 0L, null);
        }

        boolean sawAgyEvent = false;
        String finalResponse = "";
        String finalThinking = "";
        Map<Integer, StringBuilder> responseStepMap = new LinkedHashMap<>();
        Map<Integer, StringBuilder> thoughtStepMap = new LinkedHashMap<>();
        Set<Integer> activeResponseSteps = new LinkedHashSet<>();
        Set<Integer> activeThoughtSteps = new LinkedHashSet<>();
        int syntheticStepSeq = -1000;

        long stepInputTokens = 0L;
        long accumulatedResetOutputTokens = 0L;
        long currentSegmentMaxOutputTokens = 0L;
        long prevSeenStepOutputTokens = 0L;
        int prevUsageStepIdx = Integer.MIN_VALUE;

        long resultInputTokens = 0L;
        long resultOutputTokens = 0L;
        String resultError = null;

        for (String rawLine : cleaned.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (!line.startsWith("{")) {
                int braceIdx = line.indexOf("{\"");
                if (braceIdx > 0 && line.endsWith("}")) {
                    line = line.substring(braceIdx);
                }
            }
            if (!line.startsWith("{") || !line.endsWith("}")) {
                continue;
            }
            try {
                JsonElement parsedEl = JsonParser.parseString(line);
                if (!parsedEl.isJsonObject()) {
                    continue;
                }
                JsonObject obj = parsedEl.getAsJsonObject();
                if (!obj.has("event") || !obj.get("event").isJsonPrimitive()) {
                    continue;
                }
                sawAgyEvent = true;
                String event = obj.get("event").getAsString();
                if ("step_update".equals(event) && obj.has("step_update") && obj.get("step_update").isJsonObject()) {
                    JsonObject su = obj.getAsJsonObject("step_update");
                    String stepType = getJsonString(su, "step_type").trim().toLowerCase(Locale.ROOT);
                    String state = getJsonString(su, "state").trim().toUpperCase(Locale.ROOT);
                    int rawStepIdx = (int) getJsonLong(su, "step_index", -1L);
                    int stepIdx = rawStepIdx >= 0 ? rawStepIdx : syntheticStepSeq;
                    if (rawStepIdx < 0 && "DONE".equals(state)) {
                        syntheticStepSeq--;
                    }

                    boolean isThought = "thought".equals(stepType)
                            || "thinking".equals(stepType)
                            || "reasoning".equals(stepType);
                    boolean isIgnoredNonResponse = "tool".equals(stepType)
                            || "tool_call".equals(stepType)
                            || "tool_result".equals(stepType)
                            || "subagent".equals(stepType)
                            || "user".equals(stepType)
                            || "system".equals(stepType);

                    String delta = getJsonString(su, "text_delta");
                    if (delta.isEmpty()) {
                        delta = isThought ? getJsonString(su, "thought") : getJsonString(su, "text");
                    }

                    if (!delta.isEmpty() && !isIgnoredNonResponse) {
                        Map<Integer, StringBuilder> targetMap = isThought ? thoughtStepMap : responseStepMap;
                        Set<Integer> activeSet = isThought ? activeThoughtSteps : activeResponseSteps;
                        StringBuilder stepBuf = targetMap.computeIfAbsent(stepIdx, k -> new StringBuilder());
                        appendAgyStepDelta(stepBuf, delta, state, activeSet.contains(stepIdx));
                        if ("ACTIVE".equals(state)) {
                            activeSet.add(stepIdx);
                        }
                    }

                    if (su.has("usage") && su.get("usage").isJsonObject()) {
                        JsonObject usage = su.getAsJsonObject("usage");
                        long uIn = extractAgyUsageInputTokens(usage);
                        long uOut = extractAgyUsageOutputTokens(usage);
                        stepInputTokens = Math.max(stepInputTokens, uIn);
                        if (uOut > 0) {
                            if (stepIdx != prevUsageStepIdx && prevUsageStepIdx != Integer.MIN_VALUE && uOut < prevSeenStepOutputTokens) {
                                accumulatedResetOutputTokens += currentSegmentMaxOutputTokens;
                                currentSegmentMaxOutputTokens = uOut;
                            } else {
                                currentSegmentMaxOutputTokens = Math.max(currentSegmentMaxOutputTokens, uOut);
                            }
                            prevSeenStepOutputTokens = uOut;
                            prevUsageStepIdx = stepIdx;
                        }
                    }
                } else if ("result".equals(event) && obj.has("result") && obj.get("result").isJsonObject()) {
                    ParsedCliOutput resParsed = parseAgyResultEnvelope(obj.getAsJsonObject("result"));
                    if (!resParsed.content().isBlank()) {
                        finalResponse = resParsed.content();
                    }
                    if (!resParsed.thinking().isBlank()) {
                        finalThinking = resParsed.thinking();
                    }
                    if (resParsed.inputTokens() > 0) {
                        resultInputTokens = resParsed.inputTokens();
                    }
                    if (resParsed.outputTokens() > 0) {
                        resultOutputTokens = resParsed.outputTokens();
                    }
                    if (resParsed.errorMessage() != null && !resParsed.errorMessage().isBlank()) {
                        resultError = resParsed.errorMessage();
                    }
                } else if ("error".equals(event)) {
                    String err = extractAgyErrorText(obj.has("error") ? obj.get("error") : obj.get("message"));
                    if (!err.isBlank()) {
                        resultError = err;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        if (!sawAgyEvent) {
            String trimmed = cleaned.trim();
            ParsedCliOutput standaloneJson = tryParseStandaloneAgyJsonOutput(trimmed);
            if (standaloneJson != null) {
                return standaloneJson;
            }
            return new ParsedCliOutput(trimmed, "", 0L, 0L, null);
        }

        String streamedContent = joinNonBlankStepBuffers(responseStepMap);
        String streamedThinking = joinNonBlankStepBuffers(thoughtStepMap);
        String content = !finalResponse.isBlank() ? finalResponse : streamedContent;
        String thinking = !finalThinking.isBlank() ? finalThinking : streamedThinking;
        long stepOutputTokens = accumulatedResetOutputTokens + currentSegmentMaxOutputTokens;
        long inTok = resultInputTokens > 0 ? resultInputTokens : stepInputTokens;
        long outTok = resultOutputTokens > 0 ? resultOutputTokens : stepOutputTokens;
        return new ParsedCliOutput(content, thinking, inTok, outTok, resultError);
    }

    private static void appendAgyStepDelta(
            StringBuilder stepBuf,
            String delta,
            String state,
            boolean hadActiveChunks
    ) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        if ("DONE".equals(state) && hadActiveChunks && stepBuf.length() > 0) {
            String existing = stepBuf.toString();
            if (delta.equals(existing)) {
                return;
            }
            if (existing.length() >= 8 && delta.startsWith(existing)) {
                stepBuf.setLength(0);
                stepBuf.append(delta);
                return;
            }
        }
        stepBuf.append(delta);
    }

    private static String joinNonBlankStepBuffers(Map<Integer, StringBuilder> stepMap) {
        if (stepMap.isEmpty()) {
            return "";
        }
        StringBuilder joined = new StringBuilder();
        for (StringBuilder sb : stepMap.values()) {
            String part = sb.toString().trim();
            if (part.isEmpty()) {
                continue;
            }
            if (joined.length() > 0) {
                joined.append("\n\n");
            }
            joined.append(part);
        }
        return joined.toString();
    }

    private static ParsedCliOutput tryParseStandaloneAgyJsonOutput(String trimmed) {
        if (trimmed == null || trimmed.isEmpty()) {
            return null;
        }
        int firstBrace = trimmed.indexOf('{');
        int lastBrace = trimmed.lastIndexOf('}');
        if (firstBrace < 0 || lastBrace <= firstBrace) {
            return null;
        }
        String candidate = (firstBrace == 0 && lastBrace == trimmed.length() - 1)
                ? trimmed
                : null;
        if (candidate == null) {
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(candidate);
            if (!el.isJsonObject()) {
                return null;
            }
            JsonObject obj = el.getAsJsonObject();
            if (obj.has("event") && obj.get("event").isJsonPrimitive()) {
                String ev = obj.get("event").getAsString();
                if ("result".equals(ev) && obj.has("result") && obj.get("result").isJsonObject()) {
                    return parseAgyResultEnvelope(obj.getAsJsonObject("result"));
                }
                if ("error".equals(ev)) {
                    String err = extractAgyErrorText(obj.has("error") ? obj.get("error") : obj.get("message"));
                    return new ParsedCliOutput("", "", 0L, 0L, err.isBlank() ? "Antigravity CLI error" : err);
                }
            }
            boolean looksLikeAgyEnvelope = obj.has("status") && (
                    obj.has("response")
                            || obj.has("structured_output")
                            || obj.has("error")
                            || obj.has("usage")
                            || obj.has("conversation_id")
                            || obj.has("session_id")
                            || obj.has("num_turns")
            );
            if (looksLikeAgyEnvelope) {
                return parseAgyResultEnvelope(obj);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static ParsedCliOutput parseAgyResultEnvelope(JsonObject res) {
        if (res == null) {
            return new ParsedCliOutput("", "", 0L, 0L, null);
        }
        String status = getJsonString(res, "status").trim();
        String resp = getJsonString(res, "response");
        if (resp.isBlank()) {
            resp = getJsonString(res, "output");
        }
        if (resp.isBlank() && res.has("structured_output") && !res.get("structured_output").isJsonNull()) {
            JsonElement structured = res.get("structured_output");
            resp = structured.isJsonPrimitive() ? structured.getAsString() : GSON.toJson(structured);
        }
        String content = resp == null ? "" : resp.trim();
        String thinking = getJsonString(res, "thinking");
        if (thinking.isBlank()) {
            thinking = getJsonString(res, "thought");
        }

        long inTok = 0L;
        long outTok = 0L;
        if (res.has("usage") && res.get("usage").isJsonObject()) {
            JsonObject usage = res.getAsJsonObject("usage");
            inTok = extractAgyUsageInputTokens(usage);
            outTok = extractAgyUsageOutputTokens(usage);
        }

        String err = null;
        if (res.has("error") && !res.get("error").isJsonNull()) {
            String extracted = extractAgyErrorText(res.get("error"));
            if (!extracted.isBlank()) {
                err = extracted;
            }
        }
        if (err == null && !status.isBlank()
                && !"SUCCESS".equalsIgnoreCase(status)
                && !"COMPLETED".equalsIgnoreCase(status)
                && !"OK".equalsIgnoreCase(status)
                && content.isBlank()) {
            err = "Antigravity CLI finished with status: " + status;
        }
        return new ParsedCliOutput(content, thinking == null ? "" : thinking.trim(), inTok, outTok, err);
    }

    private static long extractAgyUsageInputTokens(JsonObject usage) {
        long in = getJsonLong(usage, "input_tokens", 0L);
        if (in <= 0L) {
            in = getJsonLong(usage, "total_input_tokens", 0L);
        }
        if (in <= 0L) {
            in = getJsonLong(usage, "prompt_tokens", 0L);
        }
        return Math.max(0L, in);
    }

    private static long extractAgyUsageOutputTokens(JsonObject usage) {
        long out = getJsonLong(usage, "output_tokens", 0L);
        if (out <= 0L) {
            out = getJsonLong(usage, "total_output_tokens", 0L);
        }
        if (out <= 0L) {
            out = getJsonLong(usage, "completion_tokens", 0L);
        }
        long thought = getJsonLong(usage, "thought_tokens", 0L);
        if (thought <= 0L) {
            thought = getJsonLong(usage, "total_thought_tokens", 0L);
        }
        return Math.max(0L, out) + Math.max(0L, thought);
    }

    private static String extractAgyErrorText(JsonElement errEl) {
        if (errEl == null || errEl.isJsonNull()) {
            return "";
        }
        if (errEl.isJsonPrimitive()) {
            return errEl.getAsString().trim();
        }
        if (errEl.isJsonObject()) {
            JsonObject obj = errEl.getAsJsonObject();
            for (String key : List.of("message", "detail", "error", "reason", "status")) {
                String val = getJsonString(obj, key);
                if (!val.isBlank()) {
                    return val.trim();
                }
                if (obj.has(key) && obj.get(key).isJsonObject()) {
                    String nested = extractAgyErrorText(obj.get(key));
                    if (!nested.isBlank()) {
                        return nested;
                    }
                }
            }
        }
        return errEl.toString();
    }

    private static String getJsonString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive()) {
            return "";
        }
        try {
            return obj.get(key).getAsString();
        } catch (Exception e) {
            return "";
        }
    }

    private static long getJsonLong(JsonObject obj, String key, long fallback) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive()) {
            return fallback;
        }
        try {
            return obj.get(key).getAsLong();
        } catch (Exception e) {
            return fallback;
        }
    }

    private static void destroyProcessTree(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.descendants().forEach(ph -> {
                try {
                    ph.destroyForcibly();
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
        try {
            process.destroyForcibly();
        } catch (Exception ignored) {
        }
    }

    private static long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}

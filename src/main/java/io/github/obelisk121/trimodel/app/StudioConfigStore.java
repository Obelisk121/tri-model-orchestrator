package io.github.obelisk121.trimodel.app;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.github.obelisk121.trimodel.model.AgentSkillConfig;
import io.github.obelisk121.trimodel.model.ConnectionMode;
import io.github.obelisk121.trimodel.model.ModelProviderType;
import io.github.obelisk121.trimodel.model.OrchestrationMode;
import io.github.obelisk121.trimodel.model.RoleAssignment;
import io.github.obelisk121.trimodel.provider.CliModelClient;
import io.github.obelisk121.trimodel.settings.OrchestratorSettingsView;
import io.github.obelisk121.trimodel.settings.ProviderConfig;
import io.github.obelisk121.trimodel.settings.SecretStorageService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Thread-safe persistent JSON configuration store for the standalone Tri-Model AI Studio application.
 * Stores non-secret settings in {@code ~/.tri-model-orchestrator/studio-config.json} with owner-only (0600) permissions.
 */
public final class StudioConfigStore implements OrchestratorSettingsView {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    public static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 300;

    public static class StudioState {
        public int schemaVersion = 1;
        public boolean autoDetectedOnce = false;
        public ProviderConfig claude = ProviderConfig.defaultsFor(ModelProviderType.CLAUDE);
        public ProviderConfig chatgpt = ProviderConfig.defaultsFor(ModelProviderType.CHATGPT);
        public ProviderConfig gemini = ProviderConfig.defaultsFor(ModelProviderType.GEMINI);

        public OrchestrationMode defaultMode = OrchestrationMode.PIPELINE;
        public ModelProviderType architectRole = ModelProviderType.GEMINI;
        public ModelProviderType coderRole = ModelProviderType.CLAUDE;
        public ModelProviderType reviewerRole = ModelProviderType.CHATGPT;
        public ModelProviderType synthesizerRole = ModelProviderType.CLAUDE;

        public int maxReviewRounds = 2;
        public boolean councilCrossCritique = true;
        public AgentSkillConfig agentSkills = AgentSkillConfig.forPreset(AgentSkillConfig.Preset.INDEPENDENT_PRECISE);
        public int requestTimeoutSeconds = DEFAULT_REQUEST_TIMEOUT_SECONDS;
        public int maxOutputTokens = 24576;
        public String customSystemInstructions = "";
        public String verificationTestCommand = "";
        public double maxRunCostUsd = 0.0;

        public String workspaceRoot = "";
        public List<String> authorizedDirectories = new ArrayList<>();
        public boolean authorizeWorkspaceByDefault = true;
        public boolean pauseForApprovalBeforeCoder = false;
        public boolean autoApplyApprovedCoderChanges = true;
        public List<SshMountService.SshMountProfile> sshProfiles = new ArrayList<>();
    }

    private final Path configFile;
    private StudioState state = new StudioState();

    public StudioConfigStore(Path configFile, String initialWorkspaceRoot) {
        this.configFile = configFile;
        loadFromDisk();
        if ((state.workspaceRoot == null || state.workspaceRoot.isBlank())
                && initialWorkspaceRoot != null && !initialWorkspaceRoot.isBlank()) {
            setWorkspaceRoot(initialWorkspaceRoot);
        }
        ensureDefaults(state);
    }

    public static Path defaultConfigDir() {
        String custom = System.getenv("TRIMODEL_HOME");
        if (custom != null && !custom.isBlank()) {
            return Path.of(custom.trim()).toAbsolutePath().normalize();
        }
        String userHome = System.getProperty("user.home", ".");
        return Path.of(userHome, ".tri-model-orchestrator").toAbsolutePath().normalize();
    }

    public Path getMountsDirectory() {
        if (configFile != null && configFile.getParent() != null) {
            return configFile.getParent().toAbsolutePath().normalize().resolve("mounts");
        }
        return defaultConfigDir().resolve("mounts");
    }

    public Path getWorktreesDirectory() {
        if (configFile != null && configFile.getParent() != null) {
            return configFile.getParent().toAbsolutePath().normalize().resolve("worktrees");
        }
        return defaultConfigDir().resolve("worktrees");
    }

    public Path getHistoryFile() {
        if (configFile != null && configFile.getParent() != null) {
            return configFile.getParent().toAbsolutePath().normalize().resolve("chat-sessions.json");
        }
        return defaultConfigDir().resolve("chat-sessions.json");
    }

    public synchronized void loadFromDisk() {
        if (configFile == null || !Files.isRegularFile(configFile)) {
            ensureDefaults(state);
            return;
        }
        try {
            String raw = Files.readString(configFile, StandardCharsets.UTF_8);
            StudioState loaded = GSON.fromJson(raw, StudioState.class);
            if (loaded != null) {
                this.state = loaded;
            }
        } catch (Exception ignored) {
        }
        ensureDefaults(state);
        if (!state.workspaceRoot.isBlank()) {
            try {
                if (!Files.isDirectory(Path.of(state.workspaceRoot))) {
                    state.workspaceRoot = "";
                }
            } catch (Exception e) {
                state.workspaceRoot = "";
            }
        }
        if (state.authorizedDirectories != null && !state.authorizedDirectories.isEmpty()) {
            Path mountsDir = getMountsDirectory();
            state.authorizedDirectories.removeIf(dir -> {
                if (dir == null || dir.isBlank()) return true;
                try {
                    Path p = Path.of(dir).toAbsolutePath().normalize();
                    return p.startsWith(mountsDir) && !Files.isDirectory(p);
                } catch (Exception e) {
                    return true;
                }
            });
        }
    }

    public synchronized void saveToDisk() {
        ensureDefaults(state);
        if (configFile == null) {
            return;
        }
        try {
            Path parent = configFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
                SecretStorageService.restrictOwnerOnlyPermissions(parent, true);
            }
            Path tmp = configFile.resolveSibling(configFile.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(state) + "\n", StandardCharsets.UTF_8);
            SecretStorageService.restrictOwnerOnlyPermissions(tmp, false);
            Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            SecretStorageService.restrictOwnerOnlyPermissions(configFile, false);
        } catch (IOException ignored) {
            try {
                Files.writeString(configFile, GSON.toJson(state) + "\n", StandardCharsets.UTF_8);
                SecretStorageService.restrictOwnerOnlyPermissions(configFile, false);
            } catch (IOException ignoredFallback) {
            }
        }
    }

    @Override
    public synchronized ProviderConfig getProviderConfig(ModelProviderType type) {
        ensureDefaults(state);
        return switch (type) {
            case CLAUDE -> state.claude.copy();
            case CHATGPT -> state.chatgpt.copy();
            case GEMINI -> state.gemini.copy();
        };
    }

    @Override
    public synchronized void setProviderConfig(ModelProviderType type, ProviderConfig config) {
        if (config == null) return;
        switch (type) {
            case CLAUDE -> state.claude = config.copy();
            case CHATGPT -> state.chatgpt = config.copy();
            case GEMINI -> state.gemini = config.copy();
        }
    }

    public synchronized boolean isAutoDetectedOnce() {
        return state.autoDetectedOnce;
    }

    @Override
    public synchronized void setAutoDetectedOnce(boolean autoDetectedOnce) {
        state.autoDetectedOnce = autoDetectedOnce;
    }

    @Override
    public synchronized void notifySettingsChanged() {
        saveToDisk();
    }

    public synchronized StudioState snapshot() {
        ensureDefaults(state);
        StudioState copy = GSON.fromJson(GSON.toJson(state), StudioState.class);
        ensureDefaults(copy);
        return copy;
    }

    public synchronized RoleAssignment getRoleAssignment() {
        ensureDefaults(state);
        return new RoleAssignment(
                state.architectRole,
                state.coderRole,
                state.reviewerRole,
                state.synthesizerRole
        );
    }

    public synchronized void setRoleAssignment(RoleAssignment roles) {
        if (roles == null) return;
        state.architectRole = roles.getArchitect();
        state.coderRole = roles.getCoder();
        state.reviewerRole = roles.getReviewer();
        state.synthesizerRole = roles.getSynthesizer();
    }

    public synchronized OrchestrationMode getDefaultMode() {
        ensureDefaults(state);
        return state.defaultMode;
    }

    public synchronized void setDefaultMode(OrchestrationMode mode) {
        if (mode != null) {
            state.defaultMode = mode;
        }
    }

    public synchronized AgentSkillConfig getAgentSkills() {
        ensureDefaults(state);
        return state.agentSkills.copy();
    }

    public synchronized void setAgentSkills(AgentSkillConfig skills) {
        if (skills != null) {
            state.agentSkills = skills.copy();
        }
    }

    public synchronized int getMaxReviewRounds() {
        return Math.max(1, Math.min(4, state.maxReviewRounds));
    }

    public synchronized void setMaxReviewRounds(int rounds) {
        state.maxReviewRounds = Math.max(1, Math.min(4, rounds));
    }

    public synchronized boolean isCouncilCrossCritique() {
        return state.councilCrossCritique;
    }

    public synchronized void setCouncilCrossCritique(boolean enabled) {
        state.councilCrossCritique = enabled;
    }

    public synchronized int getRequestTimeoutSeconds() {
        return Math.max(15, Math.min(1800, state.requestTimeoutSeconds));
    }

    public synchronized void setRequestTimeoutSeconds(int seconds) {
        state.requestTimeoutSeconds = Math.max(15, Math.min(1800, seconds));
    }

    public synchronized int getMaxOutputTokens() {
        return Math.max(512, Math.min(65536, state.maxOutputTokens));
    }

    public synchronized void setMaxOutputTokens(int tokens) {
        state.maxOutputTokens = Math.max(512, Math.min(65536, tokens));
    }

    public synchronized String getCustomSystemInstructions() {
        return state.customSystemInstructions == null ? "" : state.customSystemInstructions;
    }

    public synchronized void setCustomSystemInstructions(String text) {
        state.customSystemInstructions = text == null ? "" : text;
    }

    public synchronized String getWorkspaceRoot() {
        return state.workspaceRoot == null ? "" : state.workspaceRoot;
    }

    public synchronized void setWorkspaceRoot(String rootPath) {
        if (rootPath == null || rootPath.isBlank()) {
            state.workspaceRoot = "";
            return;
        }
        try {
            Path p = Path.of(rootPath.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) {
                String canonical = p.toRealPath().toString();
                state.workspaceRoot = canonical;
                Set<String> dirs = new LinkedHashSet<>();
                dirs.add(canonical);
                if (state.authorizedDirectories != null) {
                    dirs.addAll(state.authorizedDirectories);
                }
                state.authorizedDirectories = new ArrayList<>(dirs);
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized List<String> getAuthorizedDirectories() {
        ensureDefaults(state);
        Set<String> dirs = new LinkedHashSet<>();
        if (state.authorizeWorkspaceByDefault && state.workspaceRoot != null && !state.workspaceRoot.isBlank()) {
            dirs.add(state.workspaceRoot);
        }
        if (state.authorizedDirectories != null) {
            for (String d : state.authorizedDirectories) {
                if (d != null && !d.isBlank()) {
                    dirs.add(d.trim());
                }
            }
        }
        return new ArrayList<>(dirs);
    }

    public synchronized void setAuthorizedDirectories(List<String> dirs) {
        Set<String> clean = new LinkedHashSet<>();
        if (dirs != null) {
            for (String d : dirs) {
                if (d != null && !d.isBlank()) {
                    clean.add(d.trim());
                }
            }
        }
        state.authorizedDirectories = new ArrayList<>(clean);
    }

    public synchronized boolean isAuthorizeWorkspaceByDefault() {
        return state.authorizeWorkspaceByDefault;
    }

    public synchronized void setAuthorizeWorkspaceByDefault(boolean authorize) {
        state.authorizeWorkspaceByDefault = authorize;
    }

    public synchronized boolean isPauseForApprovalBeforeCoder() {
        return state.pauseForApprovalBeforeCoder;
    }

    public synchronized void setPauseForApprovalBeforeCoder(boolean pause) {
        state.pauseForApprovalBeforeCoder = pause;
    }

    public synchronized boolean isAutoApplyApprovedCoderChanges() {
        return state.autoApplyApprovedCoderChanges;
    }

    public synchronized void setAutoApplyApprovedCoderChanges(boolean autoApply) {
        state.autoApplyApprovedCoderChanges = autoApply;
    }

    public synchronized List<SshMountService.SshMountProfile> getSshProfiles() {
        ensureDefaults(state);
        List<SshMountService.SshMountProfile> out = new ArrayList<>();
        for (SshMountService.SshMountProfile p : state.sshProfiles) {
            if (p != null) {
                out.add(p.copy());
            }
        }
        return out;
    }

    public synchronized SshMountService.SshMountProfile upsertSshProfile(SshMountService.SshMountProfile profile) {
        if (profile == null) {
            return null;
        }
        ensureDefaults(state);
        SshMountService.SshMountProfile clean = profile.copy();
        clean.host = clean.host == null ? "" : clean.host.trim();
        clean.user = clean.user == null ? "" : clean.user.trim();
        clean.remotePath = clean.remotePath == null ? "" : clean.remotePath.trim();
        clean.label = clean.label == null ? "" : clean.label.trim();
        clean.identityFile = clean.identityFile == null ? "" : clean.identityFile.trim();
        clean.jumpHost = clean.jumpHost == null ? "" : clean.jumpHost.trim();
        clean.knownHostsFile = clean.knownHostsFile == null ? "" : clean.knownHostsFile.trim();
        if (clean.port < 1 || clean.port > 65535) {
            clean.port = 22;
        }
        if (clean.mountMode == null) {
            clean.mountMode = SshMountService.MountMode.AUTO;
        }
        if (clean.id == null || clean.id.isBlank()) {
            clean.id = java.util.UUID.randomUUID().toString();
        }

        int existingIdx = -1;
        for (int i = 0; i < state.sshProfiles.size(); i++) {
            SshMountService.SshMountProfile cur = state.sshProfiles.get(i);
            if (cur == null) continue;
            if (clean.id.equals(cur.id)) {
                existingIdx = i;
                break;
            }
            if (clean.host.equals(cur.host)
                    && clean.user.equals(cur.user)
                    && clean.port == cur.port
                    && clean.remotePath.equals(cur.remotePath)) {
                clean.id = (cur.id == null || cur.id.isBlank()) ? clean.id : cur.id;
                existingIdx = i;
                break;
            }
        }
        if (existingIdx >= 0) {
            state.sshProfiles.set(existingIdx, clean);
        } else {
            state.sshProfiles.add(clean);
        }
        saveToDisk();
        return clean.copy();
    }

    public synchronized boolean deleteSshProfile(String profileId) {
        if (profileId == null || profileId.isBlank()) {
            return false;
        }
        ensureDefaults(state);
        boolean removed = state.sshProfiles.removeIf(p -> p != null && profileId.equals(p.id));
        if (removed) {
            saveToDisk();
        }
        return removed;
    }

    public synchronized String getVerificationTestCommand() {
        return state.verificationTestCommand == null ? "" : state.verificationTestCommand.trim();
    }

    public synchronized void setVerificationTestCommand(String cmd) {
        state.verificationTestCommand = cmd == null ? "" : cmd.trim();
        saveToDisk();
    }

    public synchronized double getMaxRunCostUsd() {
        return Math.max(0.0, state.maxRunCostUsd);
    }

    public synchronized void setMaxRunCostUsd(double maxUsd) {
        state.maxRunCostUsd = Math.max(0.0, maxUsd);
        saveToDisk();
    }

    private static void ensureDefaults(StudioState s) {
        if (s.claude == null) s.claude = ProviderConfig.defaultsFor(ModelProviderType.CLAUDE);
        if (s.chatgpt == null) s.chatgpt = ProviderConfig.defaultsFor(ModelProviderType.CHATGPT);
        if (s.gemini == null) s.gemini = ProviderConfig.defaultsFor(ModelProviderType.GEMINI);

        String gemExe = CliModelClient.canonicalCliName(s.gemini.cliExecutable);
        if (gemExe.isBlank() || "gemini".equals(gemExe)) {
            s.gemini.cliExecutable = ModelProviderType.GEMINI.getDefaultCliExecutable();
            s.gemini.cliArgs = ModelProviderType.GEMINI.getDefaultCliArgs();
        }
        if (s.defaultMode == null) s.defaultMode = OrchestrationMode.PIPELINE;
        if (s.architectRole == null) s.architectRole = ModelProviderType.GEMINI;
        if (s.coderRole == null) s.coderRole = ModelProviderType.CLAUDE;
        if (s.reviewerRole == null) s.reviewerRole = ModelProviderType.CHATGPT;
        if (s.synthesizerRole == null) s.synthesizerRole = ModelProviderType.CLAUDE;
        if (s.agentSkills == null) {
            s.agentSkills = AgentSkillConfig.forPreset(AgentSkillConfig.Preset.INDEPENDENT_PRECISE);
        }
        if (s.maxReviewRounds < 1 || s.maxReviewRounds > 4) s.maxReviewRounds = 2;
        if (s.requestTimeoutSeconds < 15 || s.requestTimeoutSeconds > 1800) {
            s.requestTimeoutSeconds = DEFAULT_REQUEST_TIMEOUT_SECONDS;
        }
        if (s.maxOutputTokens < 512 || s.maxOutputTokens > 131072) s.maxOutputTokens = 24576;
        if (s.customSystemInstructions == null) s.customSystemInstructions = "";
        if (s.verificationTestCommand == null) s.verificationTestCommand = "";
        if (s.maxRunCostUsd < 0.0 || Double.isNaN(s.maxRunCostUsd) || Double.isInfinite(s.maxRunCostUsd)) {
            s.maxRunCostUsd = 0.0;
        }
        if (s.workspaceRoot == null) s.workspaceRoot = "";
        if (s.authorizedDirectories == null) s.authorizedDirectories = new ArrayList<>();
        if (s.sshProfiles == null) {
            s.sshProfiles = new ArrayList<>();
        } else {
            s.sshProfiles.removeIf(java.util.Objects::isNull);
            for (SshMountService.SshMountProfile p : s.sshProfiles) {
                if (p.id == null || p.id.isBlank()) {
                    p.id = java.util.UUID.randomUUID().toString();
                }
                if (p.port < 1 || p.port > 65535) {
                    p.port = 22;
                }
                if (p.mountMode == null) {
                    p.mountMode = SshMountService.MountMode.AUTO;
                }
            }
        }
    }
}

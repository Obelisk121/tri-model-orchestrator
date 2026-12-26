package io.github.obelisk121.trimodel.app;

import io.github.obelisk121.trimodel.provider.CliModelClient;
import io.github.obelisk121.trimodel.settings.SecretStorageService;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/**
 * Cross-platform SSH remote directory mount engine for Tri-Model AI Studio.
 *
 * <p>Supports two complementary strategies so remote SSH workspaces work on every macOS, Linux,
 * and Windows system without fragile kernel driver requirements:
 * <ol>
 *   <li><b>SSHFS FUSE Mount</b> ({@link MountMode#SSHFS_FUSE}): mounts {@code user@host:/path}
 *       directly via {@code sshfs} when FUSE/macFUSE/WinFsp is installed.</li>
 *   <li><b>Zero-Dependency OpenSSH Mirror &amp; Write-Through Sync</b> ({@link MountMode#OPENSSH_MIRROR}):
 *       uses standard {@code ssh} with multi-strategy compressed streaming, activity heartbeats,
 *       and transport self-healing to mirror secret-safe project files into a local {@code 0700} mount
 *       directory (so local CLIs {@code claude}, {@code codex}, and {@code agy} can inspect the
 *       workspace natively via {@code --add-dir}) and writes file edits &amp; undos atomically back
 *       to the remote host over {@code ssh}.</li>
 * </ol>
 */
public final class SshMountService implements AutoCloseable {

    private static final int SSH_CONNECT_TIMEOUT_SECONDS = 15;
    private static final int SSH_CMD_IDLE_STALL_SECONDS = 18;
    private static final int SSH_SYNC_IDLE_STALL_SECONDS = 24;
    private static final int SSH_SYNC_HARD_CEILING_SECONDS = 360;
    private static final long MAX_SINGLE_SYNC_FILE_BYTES = 512_000L;
    private static final long MAX_TOTAL_SYNC_BYTES = 48L * 1024L * 1024L;
    private static final long MAX_DECOMPRESSED_TAR_BYTES = MAX_TOTAL_SYNC_BYTES + 8L * 1024L * 1024L;
    private static final int MAX_SYNC_FILES = 2_500;

    private static final Set<String> PRUNED_REMOTE_DIRS = Set.of(
            ".git", ".hg", ".svn", ".idea", ".vscode", ".gradle", ".mvn",
            ".agents", ".claude", ".codex", ".cursor", ".gemini",
            "node_modules", ".venv", "venv", "env", "virtualenv", "__pycache__",
            ".mypy_cache", ".pytest_cache", ".ruff_cache", ".tox", ".nox",
            ".terraform", ".terragrunt-cache", ".cache", ".parcel-cache", ".turbo",
            ".svelte-kit", ".astro", ".serverless", ".aws-sam", ".chalice", "cdk.out",
            "build", "dist", "out", "target", ".next", ".nuxt", "coverage", "htmlcov",
            "vendor", "logs", "tmp", "temp", "artifacts", "wheels", "eggs", ".eggs",
            "__pypackages__", "site-packages"
    );
    private static final Set<String> SKIPPED_BINARY_EXTS = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".pdf", ".zip", ".tar",
            ".gz", ".tgz", ".bz2", ".xz", ".7z", ".rar", ".zst",
            ".jar", ".war", ".whl", ".so", ".dylib", ".dll", ".exe", ".bin", ".o", ".a",
            ".class", ".pyc", ".pyo", ".pyd",
            ".wasm", ".sqlite", ".sqlite3", ".db", ".mp4", ".mov", ".avi", ".mp3", ".wav",
            ".woff", ".woff2", ".ttf", ".otf", ".eot", ".parquet", ".onnx", ".pt", ".safetensors"
    );

    public enum MountMode {
        AUTO("Auto (SSHFS if available, else OpenSSH Sync)"),
        OPENSSH_MIRROR("OpenSSH Mirror & Write-Through Sync (No FUSE needed)"),
        SSHFS_FUSE("Native SSHFS FUSE Mount (Requires sshfs)");

        private final String displayName;

        MountMode(String displayName) {
            this.displayName = displayName;
        }

        public String getDisplayName() {
            return displayName;
        }

        @Override
        public String toString() {
            return displayName;
        }
    }

    /**
     * Serializable non-secret SSH bookmark configuration. Passwords/passphrases are never stored here.
     */
    public static class SshMountProfile {
        public String id = "";
        public String label = "";
        public String host = "";
        public String user = "";
        public int port = 22;
        public String remotePath = "";
        public String identityFile = "";
        public String jumpHost = "";
        public String knownHostsFile = "";
        public boolean strictHostKeyChecking = false; // false = accept-new, true = yes
        public MountMode mountMode = MountMode.AUTO;

        public SshMountProfile() {
        }

        public SshMountProfile copy() {
            SshMountProfile c = new SshMountProfile();
            c.id = this.id;
            c.label = this.label;
            c.host = this.host;
            c.user = this.user;
            c.port = this.port;
            c.remotePath = this.remotePath;
            c.identityFile = this.identityFile;
            c.jumpHost = this.jumpHost;
            c.knownHostsFile = this.knownHostsFile;
            c.strictHostKeyChecking = this.strictHostKeyChecking;
            c.mountMode = this.mountMode == null ? MountMode.AUTO : this.mountMode;
            return c;
        }

        public String userAtHost() {
            String h = host == null ? "" : host.trim();
            String u = user == null ? "" : user.trim();
            if (h.contains("@") || u.isEmpty()) {
                return h;
            }
            return u + "@" + h;
        }

        public String displaySpec() {
            String portPart = (port > 0 && port != 22) ? ":" + port : "";
            String pathPart = (remotePath == null || remotePath.isBlank()) ? "~" : remotePath.trim();
            return userAtHost() + portPart + ":" + pathPart;
        }

        public String effectiveLabel() {
            if (label != null && !label.isBlank()) {
                return label.trim();
            }
            return displaySpec();
        }

        @Override
        public String toString() {
            return effectiveLabel();
        }
    }

    public record SshTestResult(
            boolean success,
            String resolvedRemotePath,
            boolean sshfsAvailable,
            String message
    ) {
    }

    public record RemoteBrowseResult(
            String currentPath,
            String parentPath,
            List<StudioWorkspaceService.DirectoryEntry> directories,
            String error
    ) {
    }

    public record ActiveSshMount(
            SshMountProfile profile,
            MountMode effectiveMode,
            Path localMountDir,
            String resolvedRemotePath,
            int syncedFileCount,
            Instant mountedAt
    ) {
        public String displayBadge() {
            return profile.userAtHost() + ":" + resolvedRemotePath;
        }
    }

    public record MountOutcome(
            boolean success,
            ActiveSshMount mount,
            String message
    ) {
    }

    public record RemoteWriteItem(String relativePath, byte[] bytes, boolean deleteFile) {
    }

    private final Path mountsBaseDir;
    private final Object stateLock = new Object();
    private final Object mountLifecycleLock = new Object();
    private volatile ActiveSshMount activeMount = null;
    private char[] activeSessionSecret = null;
    private volatile String sshExecutableOverride = null;

    public SshMountService(Path mountsBaseDir) {
        this.mountsBaseDir = mountsBaseDir.toAbsolutePath().normalize();
        Runtime.getRuntime().addShutdownHook(new Thread(this::close, "TriModelStudio-SshUnmount"));
    }

    /**
     * Allows tests or custom environments to specify a dedicated OpenSSH client executable path.
     */
    public void setSshExecutableOverride(String sshExecutableOverride) {
        this.sshExecutableOverride = (sshExecutableOverride == null || sshExecutableOverride.isBlank())
                ? null : sshExecutableOverride.trim();
    }

    public ActiveSshMount getActiveMount() {
        return activeMount;
    }

    public boolean isMountedWorkspace(String workspaceRoot) {
        ActiveSshMount current = activeMount;
        if (current == null || workspaceRoot == null || workspaceRoot.isBlank()) {
            return false;
        }
        try {
            Path ws = Path.of(workspaceRoot.trim()).toRealPath();
            Path mp = current.localMountDir().toRealPath();
            return ws.equals(mp);
        } catch (IOException e) {
            return Path.of(workspaceRoot.trim()).toAbsolutePath().normalize()
                    .equals(current.localMountDir().toAbsolutePath().normalize());
        }
    }

    public static boolean isSshInstalled() {
        return CliModelClient.resolveExecutable("ssh") != null;
    }

    public static boolean isSshfsInstalled() {
        return CliModelClient.resolveExecutable("sshfs") != null;
    }

    public static String validateProfile(SshMountProfile profile) {
        if (profile == null) {
            return "SSH connection profile is missing.";
        }
        String host = profile.host == null ? "" : profile.host.trim();
        if (host.isEmpty()) {
            return "SSH host (hostname, IP, or ~/.ssh/config alias) is required.";
        }
        if (host.startsWith("-") || host.contains(" ") || host.contains("\0") || host.contains("\n")) {
            return "Invalid SSH host value: " + host;
        }
        String user = profile.user == null ? "" : profile.user.trim();
        if (!user.isEmpty() && (user.startsWith("-") || user.contains(" ") || user.contains("\0"))) {
            return "Invalid SSH username: " + user;
        }
        if (profile.port < 1 || profile.port > 65535) {
            return "SSH port must be between 1 and 65535.";
        }
        String remote = profile.remotePath == null ? "" : profile.remotePath.trim();
        if (remote.isEmpty()) {
            return "Remote directory path is required (e.g. /srv/my-app or ~/project).";
        }
        if (remote.contains("\0") || remote.contains("\n") || remote.contains("\r")) {
            return "Invalid characters in remote directory path.";
        }
        if (!isSshInstalled()) {
            return "OpenSSH client ('ssh') was not found on PATH.";
        }
        return null;
    }

    public SshTestResult testConnection(SshMountProfile profile, String sessionSecret) {
        return testConnection(profile, sessionSecret, () -> false);
    }

    public SshTestResult testConnection(
            SshMountProfile profile,
            String sessionSecret,
            BooleanSupplier isCancelled
    ) {
        BooleanSupplier cancel = isCancelled == null ? () -> false : isCancelled;
        String err = validateProfileForInstance(profile);
        if (err != null) {
            return new SshTestResult(false, "", isSshfsInstalled(), err);
        }
        String remoteExpr = remoteCdExpression(profile.remotePath.trim()) + " && pwd -P";
        ExecResult res = runSshCommandWithSelfHealing(
                profile,
                sessionSecret,
                remoteExpr,
                null,
                SSH_CMD_IDLE_STALL_SECONDS,
                SSH_CONNECT_TIMEOUT_SECONDS + 10,
                null,
                cancel
        );
        if (res.cancelled) {
            return new SshTestResult(false, "", isSshfsInstalled(), "SSH connection test cancelled.");
        }
        if (res.exitCode != 0) {
            return new SshTestResult(false, "", isSshfsInstalled(),
                    "SSH connection failed: " + summarizeSshError(res));
        }
        String resolved = firstNonBlankLine(res.stdoutString());
        if (resolved.isEmpty() || !resolved.startsWith("/")) {
            return new SshTestResult(false, "", isSshfsInstalled(),
                    "Remote path did not resolve to a valid directory.");
        }
        boolean sshfs = isSshfsInstalled();
        String modeNote = sshfs ? "ssh & sshfs ready" : "ssh ready (using OpenSSH Mirror & Write-Through Sync)";
        return new SshTestResult(true, resolved, sshfs,
                "Connected to " + profile.userAtHost() + ":" + resolved + " (" + modeNote + ")");
    }

    public RemoteBrowseResult browseRemoteDirectories(
            SshMountProfile profile,
            String sessionSecret,
            String requestedRemoteDir
    ) {
        return browseRemoteDirectories(profile, sessionSecret, requestedRemoteDir, () -> false);
    }

    public RemoteBrowseResult browseRemoteDirectories(
            SshMountProfile profile,
            String sessionSecret,
            String requestedRemoteDir,
            BooleanSupplier isCancelled
    ) {
        BooleanSupplier cancel = isCancelled == null ? () -> false : isCancelled;
        String target = (requestedRemoteDir == null || requestedRemoteDir.isBlank())
                ? ((profile.remotePath == null || profile.remotePath.isBlank()) ? "~" : profile.remotePath.trim())
                : requestedRemoteDir.trim();
        SshMountProfile browseProfile = profile.copy();
        browseProfile.remotePath = target;
        String err = validateProfileForInstance(browseProfile);
        if (err != null) {
            return new RemoteBrowseResult("", "", List.of(), err);
        }

        String script = remoteCdExpression(target)
                + " && cur=$(pwd -P) && printf 'CUR:%s\\n' \"$cur\""
                + " && for d in */ ; do"
                + " [ -d \"$d\" ] || continue;"
                + " name=\"${d%/}\";"
                + " case \"$name\" in .*|node_modules|__pycache__|venv*|*venv|target|build|dist) continue ;; esac;"
                + " repo=0;"
                + " if [ -e \"$d/.git\" ] || [ -f \"$d/pyproject.toml\" ] || [ -f \"$d/package.json\" ]"
                + " || [ -f \"$d/pom.xml\" ] || [ -f \"$d/build.gradle.kts\" ] || [ -f \"$d/Cargo.toml\" ] || [ -f \"$d/go.mod\" ]; then repo=1; fi;"
                + " printf 'DIR:%s\\t%s\\n' \"$repo\" \"$name\";"
                + " done && :";

        ExecResult res = runSshCommandWithSelfHealing(
                browseProfile,
                sessionSecret,
                script,
                null,
                SSH_CMD_IDLE_STALL_SECONDS,
                SSH_CONNECT_TIMEOUT_SECONDS + 12,
                null,
                cancel
        );
        if (res.cancelled) {
            return new RemoteBrowseResult("", "", List.of(), "Remote folder browse cancelled.");
        }
        if (res.exitCode != 0) {
            return new RemoteBrowseResult("", "", List.of(), "Cannot browse remote folder: " + summarizeSshError(res));
        }

        String currentPath = "";
        List<StudioWorkspaceService.DirectoryEntry> dirs = new ArrayList<>();
        for (String rawLine : res.stdoutString().split("\\R")) {
            String line = rawLine.trim();
            if (line.startsWith("CUR:")) {
                currentPath = line.substring(4).trim();
            } else if (line.startsWith("DIR:")) {
                String rest = line.substring(4);
                int tab = rest.indexOf('\t');
                if (tab > 0 && !currentPath.isEmpty()) {
                    boolean isRepo = "1".equals(rest.substring(0, tab));
                    String name = rest.substring(tab + 1).trim();
                    if (!name.isEmpty() && !name.contains("/")) {
                        String full = "/".equals(currentPath) ? "/" + name : currentPath + "/" + name;
                        dirs.add(new StudioWorkspaceService.DirectoryEntry(name, full, isRepo));
                    }
                }
            }
        }
        dirs.sort(Comparator.comparing(d -> d.name().toLowerCase(Locale.ROOT)));
        String parentPath = "";
        if (!currentPath.isEmpty() && !"/".equals(currentPath)) {
            int lastSlash = currentPath.lastIndexOf('/');
            parentPath = lastSlash <= 0 ? "/" : currentPath.substring(0, lastSlash);
        }
        return new RemoteBrowseResult(currentPath, parentPath, dirs, null);
    }

    public MountOutcome mount(
            SshMountProfile profile,
            String sessionSecret,
            Consumer<String> progressCallback
    ) {
        return mount(profile, sessionSecret, progressCallback, () -> false);
    }

    public MountOutcome mount(
            SshMountProfile profile,
            String sessionSecret,
            Consumer<String> progressCallback,
            BooleanSupplier isCancelled
    ) {
        Consumer<String> progress = progressCallback == null ? s -> {} : progressCallback;
        BooleanSupplier cancel = isCancelled == null ? () -> false : isCancelled;
        String err = validateProfileForInstance(profile);
        if (err != null) {
            return new MountOutcome(false, null, err);
        }

        synchronized (mountLifecycleLock) {
            if (cancel.getAsBoolean()) {
                return new MountOutcome(false, null, "SSH mount cancelled.");
            }
            progress.accept("Connecting to " + profile.userAtHost() + "...");
            SshTestResult test = testConnection(profile, sessionSecret, cancel);
            if (!test.success()) {
                return new MountOutcome(false, null, test.message());
            }
            if (cancel.getAsBoolean()) {
                return new MountOutcome(false, null, "SSH mount cancelled.");
            }

            // Unmount any previously active mount before creating the new one
            unmountCurrent();

            String resolvedRemote = test.resolvedRemotePath();
            String folderBase = Path.of(resolvedRemote).getFileName() != null
                    ? Path.of(resolvedRemote).getFileName().toString()
                    : "root";
            String safeSlug = sanitizeSlug(profile.userAtHost() + "-" + folderBase);
            Path mountDir = mountsBaseDir.resolve(safeSlug);

            try {
                Files.createDirectories(mountsBaseDir);
                SecretStorageService.restrictOwnerOnlyPermissions(mountsBaseDir, true);
                deleteDirectoryTreeQuietly(mountDir);
                Files.createDirectories(mountDir);
                SecretStorageService.restrictOwnerOnlyPermissions(mountDir, true);
            } catch (IOException e) {
                return new MountOutcome(false, null, "Could not prepare local mount directory: " + e.getMessage());
            }

            MountMode requestedMode = profile.mountMode == null ? MountMode.AUTO : profile.mountMode;
            if (requestedMode == MountMode.SSHFS_FUSE || (requestedMode == MountMode.AUTO && isSshfsInstalled())) {
                progress.accept("Mounting " + profile.userAtHost() + ":" + resolvedRemote + " via SSHFS...");
                String sshfsErr = tryMountWithSshfs(profile, sessionSecret, resolvedRemote, mountDir, cancel);
                if (sshfsErr == null) {
                    ActiveSshMount created = new ActiveSshMount(
                            profile.copy(),
                            MountMode.SSHFS_FUSE,
                            mountDir,
                            resolvedRemote,
                            -1,
                            Instant.now()
                    );
                    synchronized (stateLock) {
                        wipeSecretLocked();
                        this.activeSessionSecret = (sessionSecret == null || sessionSecret.isEmpty())
                                ? null : sessionSecret.toCharArray();
                        this.activeMount = created;
                    }
                    return new MountOutcome(true, created,
                            "Mounted " + created.displayBadge() + " via SSHFS at " + mountDir);
                }
                if (cancel.getAsBoolean()) {
                    deleteDirectoryTreeQuietly(mountDir);
                    return new MountOutcome(false, null, "SSH mount cancelled.");
                }
                if (requestedMode == MountMode.SSHFS_FUSE) {
                    deleteDirectoryTreeQuietly(mountDir);
                    return new MountOutcome(false, null, "SSHFS mount failed: " + sshfsErr);
                }
                progress.accept("SSHFS unavailable (" + sshfsErr + ") — self-healing with OpenSSH Mirror & Sync...");
            }

            String remoteBadge = profile.userAtHost() + ":" + resolvedRemote;
            progress.accept("Syncing workspace files from " + remoteBadge + "...");
            try {
                int count = pullRemoteMirrorInto(profile, sessionSecret, resolvedRemote, mountDir, progress, cancel);
                ActiveSshMount created = new ActiveSshMount(
                        profile.copy(),
                        MountMode.OPENSSH_MIRROR,
                        mountDir,
                        resolvedRemote,
                        count,
                        Instant.now()
                );
                synchronized (stateLock) {
                    wipeSecretLocked();
                    this.activeSessionSecret = (sessionSecret == null || sessionSecret.isEmpty())
                            ? null : sessionSecret.toCharArray();
                    this.activeMount = created;
                }
                return new MountOutcome(true, created,
                        "Mounted " + created.displayBadge() + " (" + count + " files synced via OpenSSH)");
            } catch (IOException e) {
                deleteDirectoryTreeQuietly(mountDir);
                if (cancel.getAsBoolean()) {
                    return new MountOutcome(false, null, "SSH mount cancelled.");
                }
                return new MountOutcome(false, null, "Failed to sync remote SSH directory: " + e.getMessage());
            }
        }
    }

    /**
     * Re-pulls remote workspace files for an active {@link MountMode#OPENSSH_MIRROR} mount.
     */
    public MountOutcome syncFromRemote(Consumer<String> progressCallback) {
        return syncFromRemote(progressCallback, () -> false);
    }

    public MountOutcome syncFromRemote(
            Consumer<String> progressCallback,
            BooleanSupplier isCancelled
    ) {
        Consumer<String> progress = progressCallback == null ? s -> {} : progressCallback;
        BooleanSupplier cancel = isCancelled == null ? () -> false : isCancelled;

        synchronized (mountLifecycleLock) {
            ActiveSshMount current = this.activeMount;
            if (current == null) {
                return new MountOutcome(false, null, "No SSH remote directory is currently mounted.");
            }
            if (current.effectiveMode() == MountMode.SSHFS_FUSE) {
                return new MountOutcome(true, current, "SSHFS mount is live (" + current.displayBadge() + ").");
            }

            progress.accept("Refreshing files from " + current.displayBadge() + "...");
            String secret;
            synchronized (stateLock) {
                secret = activeSessionSecret == null ? null : new String(activeSessionSecret);
            }

            Path staging = mountsBaseDir.resolve(
                    current.localMountDir().getFileName() + ".sync-" + UUID.randomUUID().toString().substring(0, 8));
            try {
                Files.createDirectories(staging);
                SecretStorageService.restrictOwnerOnlyPermissions(staging, true);
                int count = pullRemoteMirrorInto(
                        current.profile(), secret, current.resolvedRemotePath(), staging, progress, cancel);

                deleteDirectoryContentsOnly(current.localMountDir());
                moveDirectoryContents(staging, current.localMountDir());
                deleteDirectoryTreeQuietly(staging);

                ActiveSshMount updated = new ActiveSshMount(
                        current.profile(),
                        MountMode.OPENSSH_MIRROR,
                        current.localMountDir(),
                        current.resolvedRemotePath(),
                        count,
                        Instant.now()
                );
                synchronized (stateLock) {
                    if (this.activeMount != null) {
                        this.activeMount = updated;
                    }
                }
                return new MountOutcome(true, updated,
                        "Synced " + count + " file(s) from " + updated.displayBadge());
            } catch (IOException e) {
                deleteDirectoryTreeQuietly(staging);
                if (cancel.getAsBoolean()) {
                    return new MountOutcome(false, current, "Remote SSH sync cancelled.");
                }
                return new MountOutcome(false, current, "Remote SSH sync failed: " + e.getMessage());
            }
        }
    }

    /**
     * Pushes applied file writes or undo restorations/deletions back to the remote SSH server
     * when the workspace is backed by {@link MountMode#OPENSSH_MIRROR}.
     *
     * <p>Uses a single batched atomic SSH transaction when writing multiple files and automatically
     * self-heals via fresh non-multiplexed per-file atomic writes if batch streaming is interrupted.
     */
    public void pushChangesToRemoteIfMirrored(
            String workspaceRoot,
            List<RemoteWriteItem> items
    ) throws IOException {
        if (items == null || items.isEmpty()) {
            return;
        }
        synchronized (mountLifecycleLock) {
            ActiveSshMount current = this.activeMount;
            if (current == null || current.effectiveMode() != MountMode.OPENSSH_MIRROR) {
                return;
            }
            if (!isMountedWorkspace(workspaceRoot)) {
                return;
            }

            List<RemoteWriteItem> sanitizedItems = new ArrayList<>(items.size());
            for (RemoteWriteItem item : items) {
                String cleanRel = StudioWorkspaceService.sanitizeRelativePath(item.relativePath());
                if (cleanRel == null) {
                    throw new IOException("Unsafe relative path rejected for remote SSH write: " + item.relativePath());
                }
                sanitizedItems.add(new RemoteWriteItem(
                        cleanRel,
                        item.bytes() == null ? new byte[0] : item.bytes(),
                        item.deleteFile()
                ));
            }

            String secret;
            synchronized (stateLock) {
                secret = activeSessionSecret == null ? null : new String(activeSessionSecret);
            }
            String remoteBase = current.resolvedRemotePath();

            // Fast path for multi-item updates: single batched tar + rm transaction over 1 SSH connection
            if (sanitizedItems.size() > 1 && tryBatchPushToRemote(current.profile(), secret, remoteBase, sanitizedItems)) {
                return;
            }

            // Per-item atomic write/remove with multi-attempt transport self-healing
            for (RemoteWriteItem item : sanitizedItems) {
                String cleanRel = item.relativePath();
                String remoteFile = "/".equals(remoteBase) ? "/" + cleanRel : remoteBase + "/" + cleanRel;
                if (item.deleteFile()) {
                    String rmCmd = "rm -f -- " + posixSingleQuote(remoteFile);
                    ExecResult rmRes = runSshCommandWithSelfHealing(
                            current.profile(), secret, rmCmd, null,
                            SSH_CMD_IDLE_STALL_SECONDS, 30, null, () -> false);
                    if (rmRes.exitCode != 0) {
                        throw new IOException("Failed to remove remote file " + remoteFile + ": " + summarizeSshError(rmRes));
                    }
                } else {
                    int slash = remoteFile.lastIndexOf('/');
                    String remoteParent = slash <= 0 ? "/" : remoteFile.substring(0, slash);
                    String writeCmd = "mkdir -p -- " + posixSingleQuote(remoteParent)
                            + " && tmp=" + posixSingleQuote(remoteFile) + ".trimodel.$$"
                            + " && cat > \"$tmp\" && mv -f \"$tmp\" " + posixSingleQuote(remoteFile);
                    ExecResult wrRes = runSshCommandWithSelfHealing(
                            current.profile(), secret, writeCmd, item.bytes(),
                            SSH_CMD_IDLE_STALL_SECONDS, 45, null, () -> false);
                    if (wrRes.exitCode != 0) {
                        throw new IOException("Failed to write remote file " + remoteFile + ": " + summarizeSshError(wrRes));
                    }
                }
            }
        }
    }

    public String unmountCurrent() {
        synchronized (mountLifecycleLock) {
            ActiveSshMount prev;
            synchronized (stateLock) {
                prev = this.activeMount;
                this.activeMount = null;
                wipeSecretLocked();
            }
            if (prev == null) {
                return "No active SSH mount.";
            }

            if (prev.effectiveMode() == MountMode.SSHFS_FUSE) {
                unmountFusePath(prev.localMountDir());
                try {
                    Files.deleteIfExists(prev.localMountDir());
                } catch (IOException ignored) {
                    // Keep non-empty directory intact if FUSE unmount was lazy/busy!
                }
            } else {
                deleteDirectoryTreeQuietly(prev.localMountDir());
            }
            return "Unmounted " + prev.displayBadge();
        }
    }

    @Override
    public void close() {
        if (activeMount != null) {
            unmountCurrent();
        } else {
            synchronized (stateLock) {
                wipeSecretLocked();
            }
        }
    }

    private void wipeSecretLocked() {
        if (activeSessionSecret != null) {
            Arrays.fill(activeSessionSecret, '\0');
            activeSessionSecret = null;
        }
    }

    private String validateProfileForInstance(SshMountProfile profile) {
        if (sshExecutableOverride != null) {
            if (profile == null) return "SSH connection profile is missing.";
            String host = profile.host == null ? "" : profile.host.trim();
            if (host.isEmpty()) return "SSH host (hostname, IP, or ~/.ssh/config alias) is required.";
            if (host.startsWith("-") || host.contains(" ") || host.contains("\0") || host.contains("\n")) {
                return "Invalid SSH host value: " + host;
            }
            String user = profile.user == null ? "" : profile.user.trim();
            if (!user.isEmpty() && (user.startsWith("-") || user.contains(" ") || user.contains("\0"))) {
                return "Invalid SSH username: " + user;
            }
            if (profile.port < 1 || profile.port > 65535) return "SSH port must be between 1 and 65535.";
            String remote = profile.remotePath == null ? "" : profile.remotePath.trim();
            if (remote.isEmpty()) return "Remote directory path is required (e.g. /srv/my-app or ~/project).";
            if (remote.contains("\0") || remote.contains("\n") || remote.contains("\r")) {
                return "Invalid characters in remote directory path.";
            }
            return null;
        }
        return validateProfile(profile);
    }

    private boolean tryBatchPushToRemote(
            SshMountProfile profile,
            String sessionSecret,
            String remoteBase,
            List<RemoteWriteItem> items
    ) {
        try {
            ByteArrayOutputStream tarOut = new ByteArrayOutputStream();
            List<String> deletes = new ArrayList<>();
            int writeCount = 0;

            for (RemoteWriteItem item : items) {
                if (item.deleteFile()) {
                    deletes.add(item.relativePath());
                } else {
                    if (item.relativePath().getBytes(StandardCharsets.UTF_8).length > 99) {
                        // Fall back cleanly to per-file writer for paths > 99 UTF-8 bytes
                        return false;
                    }
                    writeUstarEntry(tarOut, item.relativePath(), item.bytes());
                    writeCount++;
                }
            }
            if (writeCount > 0) {
                tarOut.write(new byte[1024]); // Two 512-byte EOF blocks
            }

            StringBuilder cmd = new StringBuilder();
            cmd.append("cd -- ").append(posixSingleQuote(remoteBase));
            for (String delRel : deletes) {
                cmd.append(" && rm -f -- ").append(posixSingleQuote(delRel));
            }
            if (writeCount > 0) {
                cmd.append(" && tar -xf -");
            }

            byte[] payload = writeCount > 0 ? tarOut.toByteArray() : null;
            ExecResult res = runSshCommandWithSelfHealing(
                    profile, sessionSecret, cmd.toString(), payload,
                    SSH_CMD_IDLE_STALL_SECONDS, 60, null, () -> false);
            return res.exitCode == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void writeUstarEntry(ByteArrayOutputStream out, String relPath, byte[] data) throws IOException {
        byte[] content = data == null ? new byte[0] : data;
        byte[] header = new byte[512];
        byte[] nameBytes = relPath.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
        writeOctalField(header, 100, 8, 0644L);
        writeOctalField(header, 108, 8, 0L);
        writeOctalField(header, 116, 8, 0L);
        writeOctalField(header, 124, 12, content.length);
        writeOctalField(header, 136, 12, System.currentTimeMillis() / 1000L);
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = (byte) '0';
        System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 6);
        System.arraycopy("00".getBytes(StandardCharsets.US_ASCII), 0, header, 263, 2);
        long checksum = 0L;
        for (byte b : header) {
            checksum += (b & 0xFFL);
        }
        String oct = String.format(Locale.ROOT, "%06o", checksum);
        byte[] chk = oct.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(chk, 0, header, 148, Math.min(chk.length, 6));
        header[154] = 0;
        header[155] = (byte) ' ';

        out.write(header);
        out.write(content);
        int rem = content.length % 512;
        if (rem != 0) {
            out.write(new byte[512 - rem]);
        }
    }

    private static void writeOctalField(byte[] buf, int offset, int len, long value) {
        String oct = Long.toOctalString(value);
        int digits = len - 1;
        String padded = "0".repeat(Math.max(0, digits - oct.length())) + oct;
        byte[] ascii = padded.getBytes(StandardCharsets.US_ASCII);
        int copyLen = Math.min(ascii.length, digits);
        System.arraycopy(ascii, ascii.length - copyLen, buf, offset + (digits - copyLen), copyLen);
        buf[offset + digits] = 0;
    }

    /**
     * Multi-strategy progressive self-healing remote sync:
     * <ol>
     *   <li><b>Strategy 1 (Git-Aware Compressed Python 3 Streaming {@code tar.gz})</b>: uses
     *       {@code git ls-files} when the remote root is a Git checkout (avoiding traversal of
     *       virtualenvs, {@code .terraform}, Docker volumes, or gitignored data) or a pruned
     *       {@code os.walk}, streaming {@code gzip -1} tar blocks directly over stdout.</li>
     *   <li><b>Strategy 2 (POSIX Pruned {@code find} + {@code tar} + {@code gzip -1}, fresh SSH socket)</b>:
     *       runs without Python, bypasses stale {@code ControlMaster} sockets, caps file count to
     *       {@link #MAX_SYNC_FILES}, tolerates GNU {@code tar} exit code {@code 1} (concurrent log edits),
     *       and NEVER falls back to unfiltered {@code tar -cf - .}.</li>
     *   <li><b>Strategy 3 (Shallow Essential Source Self-Heal)</b>: if Strategies 1 &amp; 2 still stall
     *       on a huge remote directory or slow link, syncs top-level source files
     *       ({@code maxdepth 4}, {@code < 128 KB}, max {@code 800} files) so the workspace mounts reliably.</li>
     * </ol>
     */
    private int pullRemoteMirrorInto(
            SshMountProfile profile,
            String sessionSecret,
            String resolvedRemotePath,
            Path targetDir,
            Consumer<String> progressCallback,
            BooleanSupplier isCancelled
    ) throws IOException {
        Consumer<String> progress = progressCallback == null ? s -> {} : progressCallback;
        BooleanSupplier cancel = isCancelled == null ? () -> false : isCancelled;
        String remoteBadge = profile.userAtHost() + ":" + resolvedRemotePath;

        List<SyncStrategy> strategies = List.of(
                new SyncStrategy(
                        "Git-aware compressed stream",
                        buildPythonCompressedSyncCommand(resolvedRemotePath, MAX_SYNC_FILES, MAX_SINGLE_SYNC_FILE_BYTES),
                        false
                ),
                new SyncStrategy(
                        "POSIX pruned compressed archive (fresh SSH channel)",
                        buildPosixFilteredSyncCommand(resolvedRemotePath, 0, 512, MAX_SYNC_FILES),
                        true
                ),
                new SyncStrategy(
                        "shallow source recovery sync",
                        buildPosixFilteredSyncCommand(resolvedRemotePath, 4, 128, 800),
                        true
                )
        );

        String lastFailure = "Remote sync returned no archive data.";
        for (int idx = 0; idx < strategies.size(); idx++) {
            if (cancel.getAsBoolean()) {
                throw new IOException("Cancelled by user");
            }
            SyncStrategy strategy = strategies.get(idx);
            if (idx > 0) {
                deleteDirectoryContentsOnly(targetDir);
                progress.accept("Self-healing SSH sync (" + strategy.label + ") from " + remoteBadge + "...");
            }

            final String prefix = idx == 0
                    ? "Syncing workspace files from " + remoteBadge
                    : "Self-healing sync (" + strategy.label + ") from " + remoteBadge;
            Consumer<Long> byteProgress = bytes -> {
                if (bytes > 0) {
                    progress.accept(String.format(
                            Locale.US, "%s... (%s received)", prefix, formatTransferBytes(bytes)));
                }
            };

            ExecResult res = runSingleSshAttempt(
                    profile,
                    sessionSecret,
                    strategy.remoteCommand,
                    null,
                    SSH_SYNC_IDLE_STALL_SECONDS,
                    SSH_SYNC_HARD_CEILING_SECONDS,
                    strategy.bypassControlMaster,
                    false,
                    byteProgress,
                    cancel
            );

            if (res.cancelled || cancel.getAsBoolean()) {
                throw new IOException("Cancelled by user");
            }
            if (isPermanentSshFailure(res)) {
                throw new IOException(summarizeSshError(res));
            }

            // Accept exitCode 0, or GNU tar warning exitCode 1 ("file changed as we read it") when archive bytes arrived
            boolean acceptableExit = (res.exitCode == 0) || (res.exitCode == 1 && res.stdout.length > 0);
            if (!res.timedOut && acceptableExit) {
                if (res.stdout.length == 0) {
                    return 0;
                }
                try {
                    return extractSafeTarBytes(res.stdout, targetDir);
                } catch (IOException extractErr) {
                    lastFailure = "Archive stream interrupted (" + extractErr.getMessage() + ")";
                    continue;
                }
            }

            lastFailure = summarizeSshError(res);
        }

        throw new IOException(lastFailure);
    }

    private record SyncStrategy(String label, String remoteCommand, boolean bypassControlMaster) {
    }

    private static String buildPythonCompressedSyncCommand(
            String resolvedRemotePath,
            int maxFiles,
            long maxSingleFileBytes
    ) {
        StringBuilder prunedPySet = new StringBuilder("{");
        boolean first = true;
        for (String d : PRUNED_REMOTE_DIRS) {
            if (!first) prunedPySet.append(',');
            first = false;
            prunedPySet.append("'").append(d).append("'");
        }
        prunedPySet.append("}");

        StringBuilder binExtPySet = new StringBuilder("{");
        first = true;
        for (String ext : SKIPPED_BINARY_EXTS) {
            if (!first) binExtPySet.append(',');
            first = false;
            binExtPySet.append("'").append(ext).append("'");
        }
        binExtPySet.append("}");

        String pyScript = String.join("\n",
                "import os, stat, subprocess, sys, tarfile",
                "PRUNE = " + prunedPySet,
                "BEXT = " + binExtPySet,
                "MAX_F = " + maxFiles,
                "MAX_S = " + maxSingleFileBytes,
                "MAX_TOT = " + MAX_TOTAL_SYNC_BYTES,
                "def skip_dir(d):",
                "    dl = d.lower()",
                "    if d in PRUNE or dl.startswith('.venv') or dl.startswith('venv') or dl.endswith('.egg-info') or dl.endswith('.dist-info'):",
                "        return True",
                "    return d.startswith('.') and d != '.github'",
                "def skip_rel(rel):",
                "    parts = [p for p in rel.replace('\\\\', '/').split('/') if p and p != '.']",
                "    if not parts:",
                "        return True",
                "    for seg in parts[:-1]:",
                "        if skip_dir(seg):",
                "            return True",
                "    fn = parts[-1].lower()",
                "    if fn in ('.env.example', '.env.sample', '.env.template'):",
                "        return False",
                "    if fn == '.env' or fn.startswith('.env.'):",
                "        return True",
                "    if fn.endswith(('.pem', '.key', '.p12', '.pfx', '.jks', '.keystore')):",
                "        return True",
                "    if fn.startswith(('id_rsa', 'id_ed25519', 'id_ecdsa')):",
                "        return True",
                "    if fn in ('.netrc', '.npmrc', '.pypirc') or 'credentials.json' in fn or 'service-account' in fn:",
                "        return True",
                "    dot = fn.rfind('.')",
                "    return dot >= 0 and fn[dot:] in BEXT",
                "cands = None",
                "if os.path.exists('.git'):",
                "    try:",
                "        p = subprocess.run(['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard'], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=12)",
                "        if p.returncode == 0:",
                "            cands = [x.decode('utf-8', 'surrogateescape') for x in p.stdout.split(b'\\x00') if x]",
                "    except Exception:",
                "        cands = None",
                "def walk_cands():",
                "    for root, dirs, files in os.walk('.', followlinks=False):",
                "        dirs[:] = sorted([d for d in dirs if not skip_dir(d)])",
                "        files.sort()",
                "        rel_root = '' if root in ('.', './') else root[2:] if root.startswith('./') else root",
                "        for f in files:",
                "            yield (rel_root + '/' + f) if rel_root else f",
                "it = cands if cands is not None else walk_cands()",
                "cnt = 0",
                "tot = 0",
                "with tarfile.open(fileobj=sys.stdout.buffer, mode='w|gz', compresslevel=1) as tf:",
                "    for rel in it:",
                "        if cnt >= MAX_F or tot >= MAX_TOT:",
                "            break",
                "        if skip_rel(rel):",
                "            continue",
                "        try:",
                "            st = os.lstat(rel)",
                "            if not stat.S_ISREG(st.st_mode) or st.st_size > MAX_S or (tot + st.st_size) > MAX_TOT:",
                "                continue",
                "            with open(rel, 'rb') as fh:",
                "                head = fh.read(1024)",
                "                if b'\\x00' in head:",
                "                    continue",
                "                fh.seek(0)",
                "                ti = tarfile.TarInfo(name=rel)",
                "                ti.size = st.st_size",
                "                ti.mtime = int(st.st_mtime)",
                "                ti.mode = 0o644",
                "                tf.addfile(ti, fh)",
                "            cnt += 1",
                "            tot += st.st_size",
                "            if (cnt & 31) == 0:",
                "                sys.stdout.buffer.flush()",
                "        except Exception:",
                "            continue",
                "sys.stdout.buffer.flush()"
        );

        return "cd -- " + posixSingleQuote(resolvedRemotePath)
                + " && command -v python3 >/dev/null 2>&1"
                + " && python3 -c " + posixSingleQuote(pyScript);
    }

    private static String buildPosixFilteredSyncCommand(
            String resolvedRemotePath,
            int maxDepth,
            int maxSizeKb,
            int maxFiles
    ) {
        StringBuilder pruneExpr = new StringBuilder();
        for (String dir : PRUNED_REMOTE_DIRS) {
            if (pruneExpr.length() > 0) pruneExpr.append(" -o ");
            pruneExpr.append("-name ").append(posixSingleQuote(dir));
        }
        pruneExpr.append(" -o -name '.venv*' -o -name 'venv*' -o -name '*.egg-info' -o -name '*.dist-info'");

        String depthClause = maxDepth > 0 ? " -maxdepth " + maxDepth : "";
        int effectiveMaxKb = Math.max(32, maxSizeKb);
        int effectiveMaxFiles = Math.max(50, maxFiles);

        // Strictly filtered archive pipeline: NEVER falls back to unfiltered `tar -cf - .`!
        return "cd -- " + posixSingleQuote(resolvedRemotePath)
                + " && tmp_list=\"${TMPDIR:-/tmp}/.trimodel_sync_$$\""
                + " && trap 'rm -f \"$tmp_list\"' EXIT INT TERM"
                + " && (if [ -e .git ] && command -v git >/dev/null 2>&1"
                + " && git ls-files --cached --others --exclude-standard >/dev/null 2>&1; then"
                + " git ls-files --cached --others --exclude-standard 2>/dev/null"
                + " | grep -Ev '(^|/)(node_modules|\\.git|\\.venv[^/]*|venv[^/]*|__pycache__|\\.terraform|dist|build|target)(/|$)'"
                + " | head -n " + effectiveMaxFiles + " > \"$tmp_list\";"
                + " else"
                + " find ." + depthClause + " \\( " + pruneExpr + " \\) -prune"
                + " -o -type f -size -" + effectiveMaxKb + "k"
                + " ! -name '.env'"
                + " ! \\( -name '.env.*' ! -name '.env.example' ! -name '.env.sample' ! -name '.env.template' \\)"
                + " ! -name '*.pem' ! -name '*.key' ! -name '*.p12' ! -name '*.pfx'"
                + " ! -name '*.png' ! -name '*.jpg' ! -name '*.jpeg' ! -name '*.zip' ! -name '*.tar' ! -name '*.gz'"
                + " ! -name '*.jar' ! -name '*.whl' ! -name '*.so' ! -name '*.dylib' ! -name '*.pyc' ! -name '*.sqlite' ! -name '*.db'"
                + " -print 2>/dev/null | head -n " + effectiveMaxFiles + " > \"$tmp_list\";"
                + " fi)"
                + " && if [ ! -s \"$tmp_list\" ]; then rm -f \"$tmp_list\"; exit 0; fi"
                + " && (tar -T \"$tmp_list\" -cf - 2>/dev/null || xargs tar -cf - 2>/dev/null < \"$tmp_list\")"
                + " | (if command -v gzip >/dev/null 2>&1; then gzip -1 2>/dev/null; else cat; fi)";
    }

    /**
     * Pure-Java tar / tar.gz stream extractor supporting transparent GZIP decompression,
     * POSIX USTAR, GNU LongLink ('L'), and PAX ('x') headers.
     * Enforces strict path-traversal, symlink/hardlink rejection, secret-file filtering, and size caps
     * before writing any byte to disk.
     */
    public static int extractSafeTarBytes(byte[] rawArchiveBytes, Path targetRoot) throws IOException {
        if (rawArchiveBytes == null || rawArchiveBytes.length == 0) {
            return 0;
        }
        byte[] tarBytes = maybeGunzip(rawArchiveBytes);
        if (tarBytes.length == 0) {
            return 0;
        }
        Path realRoot = targetRoot.toRealPath();
        int extractedCount = 0;
        long totalBytes = 0L;
        int offset = 0;
        String pendingLongName = null;
        String pendingPaxPath = null;
        Long pendingPaxSize = null;

        while (offset + 512 <= tarBytes.length) {
            if (isAllZeroBlock(tarBytes, offset)) {
                offset += 512;
                continue;
            }

            String rawName = readTarString(tarBytes, offset, 100);
            long size = pendingPaxSize != null ? pendingPaxSize : readTarSize(tarBytes, offset + 124, 12);
            byte typeFlag = tarBytes[offset + 156];
            String magic = readTarString(tarBytes, offset + 257, 6);
            String prefix = magic.startsWith("ustar") ? readTarString(tarBytes, offset + 345, 155) : "";
            offset += 512;

            if (size < 0 || offset + size > tarBytes.length) {
                throw new EOFException("Truncated or malformed tar stream from remote SSH host.");
            }
            int paddedBlocks = (int) (((size + 511L) / 512L) * 512L);

            if (typeFlag == (byte) 'L') {
                pendingLongName = new String(tarBytes, offset, (int) size, StandardCharsets.UTF_8);
                int nul = pendingLongName.indexOf('\0');
                if (nul >= 0) pendingLongName = pendingLongName.substring(0, nul);
                offset += paddedBlocks;
                continue;
            }

            if (typeFlag == (byte) 'x') {
                String paxText = new String(tarBytes, offset, (int) size, StandardCharsets.UTF_8);
                Map<String, String> pax = parsePaxHeaders(paxText);
                if (pax.containsKey("path")) {
                    pendingPaxPath = pax.get("path");
                }
                if (pax.containsKey("size")) {
                    try {
                        pendingPaxSize = Long.parseLong(pax.get("size"));
                    } catch (NumberFormatException ignored) {
                    }
                }
                offset += paddedBlocks;
                continue;
            }

            if (typeFlag == (byte) 'g') {
                // Global PAX header — skip cleanly
                offset += paddedBlocks;
                continue;
            }

            String effectiveName;
            if (pendingPaxPath != null) {
                effectiveName = pendingPaxPath;
            } else if (pendingLongName != null) {
                effectiveName = pendingLongName;
            } else if (!prefix.isEmpty()) {
                effectiveName = prefix + "/" + rawName;
            } else {
                effectiveName = rawName;
            }
            pendingLongName = null;
            pendingPaxPath = null;
            pendingPaxSize = null;

            boolean isRegularFile = (typeFlag == 0 || typeFlag == (byte) '0' || typeFlag == (byte) '7');
            if (isRegularFile
                    && size <= MAX_SINGLE_SYNC_FILE_BYTES
                    && extractedCount < MAX_SYNC_FILES
                    && (totalBytes + size) <= MAX_TOTAL_SYNC_BYTES) {
                String cleanRel = StudioWorkspaceService.sanitizeRelativePath(effectiveName);
                if (cleanRel != null && !shouldSkipSyncedRelPath(cleanRel) && !containsBinaryNullByte(tarBytes, offset, (int) size)) {
                    Path dest = realRoot.resolve(cleanRel).normalize();
                    if (dest.startsWith(realRoot)) {
                        Path parent = dest.getParent();
                        if (parent != null) {
                            Files.createDirectories(parent);
                        }
                        byte[] fileBytes = Arrays.copyOfRange(tarBytes, offset, offset + (int) size);
                        Files.write(dest, fileBytes);
                        extractedCount++;
                        totalBytes += size;
                    }
                }
            }

            offset += paddedBlocks;
        }
        return extractedCount;
    }

    private static byte[] maybeGunzip(byte[] rawBytes) throws IOException {
        if (rawBytes.length < 2 || (rawBytes[0] & 0xFF) != 0x1F || (rawBytes[1] & 0xFF) != 0x8B) {
            return rawBytes;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(rawBytes.length * 4, 16 * 1024 * 1024));
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(rawBytes), 16384)) {
            byte[] buf = new byte[16384];
            long total = 0L;
            int n;
            while ((n = gis.read(buf)) != -1) {
                total += n;
                if (total > MAX_DECOMPRESSED_TAR_BYTES) {
                    throw new IOException("Compressed remote tar stream exceeded safety cap ("
                            + (MAX_DECOMPRESSED_TAR_BYTES / (1024 * 1024)) + " MB).");
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static boolean shouldSkipSyncedRelPath(String cleanRel) {
        String[] segments = cleanRel.split("/");
        for (int i = 0; i < segments.length - 1; i++) {
            String dir = segments[i];
            String lowerDir = dir.toLowerCase(Locale.ROOT);
            if (PRUNED_REMOTE_DIRS.contains(dir)
                    || PRUNED_REMOTE_DIRS.contains(lowerDir)
                    || lowerDir.startsWith(".venv")
                    || lowerDir.startsWith("venv")
                    || lowerDir.endsWith(".egg-info")
                    || lowerDir.endsWith(".dist-info")
                    || (dir.startsWith(".") && !".github".equals(dir))) {
                return true;
            }
        }
        String fileName = segments[segments.length - 1].toLowerCase(Locale.ROOT);
        if (".env.example".equals(fileName) || ".env.sample".equals(fileName) || ".env.template".equals(fileName)) {
            return false;
        }
        if (".env".equals(fileName) || fileName.startsWith(".env.")) {
            return true;
        }
        if (fileName.endsWith(".pem") || fileName.endsWith(".key") || fileName.endsWith(".p12")
                || fileName.endsWith(".pfx") || fileName.endsWith(".jks") || fileName.endsWith(".keystore")) {
            return true;
        }
        if (fileName.startsWith("id_rsa") || fileName.startsWith("id_ed25519") || fileName.startsWith("id_ecdsa")) {
            return true;
        }
        if (".netrc".equals(fileName) || ".npmrc".equals(fileName) || ".pypirc".equals(fileName)
                || fileName.contains("credentials.json") || fileName.contains("service-account")) {
            return true;
        }
        int dot = fileName.lastIndexOf('.');
        return dot >= 0 && SKIPPED_BINARY_EXTS.contains(fileName.substring(dot));
    }

    private static boolean containsBinaryNullByte(byte[] buf, int offset, int len) {
        int probe = Math.min(len, 1024);
        for (int i = 0; i < probe; i++) {
            if (buf[offset + i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAllZeroBlock(byte[] buf, int offset) {
        for (int i = 0; i < 512; i++) {
            if (buf[offset + i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static String readTarString(byte[] buf, int offset, int maxLen) {
        int end = offset;
        int limit = offset + maxLen;
        while (end < limit && buf[end] != 0) {
            end++;
        }
        return new String(buf, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static long readTarSize(byte[] buf, int offset, int len) {
        if ((buf[offset] & 0x80) != 0) {
            long val = 0L;
            for (int i = offset + 1; i < offset + len; i++) {
                val = (val << 8) | (buf[i] & 0xFFL);
            }
            return val;
        }
        String oct = readTarString(buf, offset, len).trim();
        if (oct.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(oct, 8);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static Map<String, String> parsePaxHeaders(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        int idx = 0;
        while (idx < text.length()) {
            int sp = text.indexOf(' ', idx);
            if (sp <= idx) break;
            int recLen;
            try {
                recLen = Integer.parseInt(text.substring(idx, sp));
            } catch (NumberFormatException e) {
                break;
            }
            if (recLen <= 0 || idx + recLen > text.length()) break;
            String record = text.substring(sp + 1, idx + recLen);
            if (record.endsWith("\n")) {
                record = record.substring(0, record.length() - 1);
            }
            int eq = record.indexOf('=');
            if (eq > 0) {
                out.put(record.substring(0, eq), record.substring(eq + 1));
            }
            idx += recLen;
        }
        return out;
    }

    private String tryMountWithSshfs(
            SshMountProfile profile,
            String sessionSecret,
            String resolvedRemotePath,
            Path mountDir,
            BooleanSupplier isCancelled
    ) {
        String sshfsBin = CliModelClient.resolveExecutable("sshfs");
        if (sshfsBin == null) {
            return "sshfs binary not installed";
        }
        // Pre-clean any orphaned FUSE endpoint on mountDir before mounting
        unmountFusePath(mountDir);

        ExecResult lastRes = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (isCancelled != null && isCancelled.getAsBoolean()) {
                return "Cancelled by user";
            }
            boolean bypassMux = attempt > 0;
            List<String> cmd = buildSshfsCommand(sshfsBin, profile, sessionSecret, resolvedRemotePath, mountDir, bypassMux);
            lastRes = executeProcessWithOptionalAskPass(
                    cmd,
                    sessionSecret,
                    null,
                    SSH_CMD_IDLE_STALL_SECONDS,
                    SSH_CONNECT_TIMEOUT_SECONDS + 10,
                    null,
                    isCancelled
            );
            if (lastRes.exitCode == 0) {
                return null;
            }
            if (lastRes.cancelled || isPermanentSshFailure(lastRes)) {
                break;
            }
            unmountFusePath(mountDir);
            sleepQuietly(300, isCancelled);
        }
        return lastRes == null ? "sshfs mount failed" : summarizeSshError(lastRes);
    }

    private static List<String> buildSshfsCommand(
            String sshfsBin,
            SshMountProfile profile,
            String sessionSecret,
            String resolvedRemotePath,
            Path mountDir,
            boolean bypassControlMaster
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add(sshfsBin);
        cmd.add(profile.userAtHost() + ":" + resolvedRemotePath);
        cmd.add(mountDir.toString());
        if (profile.port > 0 && profile.port != 22) {
            cmd.add("-p");
            cmd.add(String.valueOf(profile.port));
        }
        cmd.add("-o");
        cmd.add("reconnect,ServerAliveInterval=15,ServerAliveCountMax=3,Compression=yes");
        cmd.add("-o");
        cmd.add("StrictHostKeyChecking=" + (profile.strictHostKeyChecking ? "yes" : "accept-new"));
        if (bypassControlMaster) {
            cmd.add("-o");
            cmd.add("ControlMaster=no,ControlPath=none");
        }
        if (sessionSecret == null || sessionSecret.isBlank()) {
            cmd.add("-o");
            cmd.add("BatchMode=yes");
        }
        if (profile.identityFile != null && !profile.identityFile.isBlank()) {
            cmd.add("-o");
            cmd.add("IdentityFile=" + expandTilde(profile.identityFile.trim()));
        }
        if (profile.jumpHost != null && !profile.jumpHost.isBlank()) {
            cmd.add("-o");
            cmd.add("ProxyJump=" + profile.jumpHost.trim());
        }
        if (profile.knownHostsFile != null && !profile.knownHostsFile.isBlank()) {
            cmd.add("-o");
            cmd.add("UserKnownHostsFile=" + expandTilde(profile.knownHostsFile.trim()));
        }
        return cmd;
    }

    private static void unmountFusePath(Path mountDir) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        List<List<String>> attempts = new ArrayList<>();
        if (os.contains("mac") || os.contains("darwin")) {
            attempts.add(List.of("umount", mountDir.toString()));
            attempts.add(List.of("diskutil", "unmount", "force", mountDir.toString()));
        } else {
            attempts.add(List.of("fusermount3", "-u", mountDir.toString()));
            attempts.add(List.of("fusermount", "-u", mountDir.toString()));
            attempts.add(List.of("umount", mountDir.toString()));
        }
        for (List<String> cmd : attempts) {
            String bin = CliModelClient.resolveExecutable(cmd.get(0));
            if (bin == null) continue;
            List<String> resolved = new ArrayList<>(cmd);
            resolved.set(0, bin);
            try {
                Process p = new ProcessBuilder(resolved).start();
                if (p.waitFor(8, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    return;
                }
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Executes an SSH command with automatic transport self-healing:
     * <ul>
     *   <li>Attempt 1 runs standard OpenSSH options with {@code Compression=yes}.</li>
     *   <li>If Attempt 1 fails due to a stale {@code ControlMaster} multiplex socket, broken pipe,
     *       connection reset, stall timeout, or older OpenSSH rejecting {@code accept-new}, Attempt 2
     *       self-heals with {@code -o ControlMaster=no -o ControlPath=none} (and legacy host-key option
     *       fallback when non-strict mode is active).</li>
     * </ul>
     */
    private ExecResult runSshCommandWithSelfHealing(
            SshMountProfile profile,
            String sessionSecret,
            String remoteShellCommand,
            byte[] stdinBytes,
            int idleStallSeconds,
            int hardCeilingSeconds,
            Consumer<Long> byteProgress,
            BooleanSupplier isCancelled
    ) {
        BooleanSupplier cancel = isCancelled == null ? () -> false : isCancelled;
        ExecResult first = runSingleSshAttempt(
                profile,
                sessionSecret,
                remoteShellCommand,
                stdinBytes,
                idleStallSeconds,
                hardCeilingSeconds,
                false,
                false,
                byteProgress,
                cancel
        );
        if (first.exitCode == 0 || first.cancelled || cancel.getAsBoolean() || isPermanentSshFailure(first)) {
            return first;
        }

        boolean legacyStrictFallback = !profile.strictHostKeyChecking && mentionsAcceptNewUnsupported(first.stderr);
        sleepQuietly(350, cancel);
        if (cancel.getAsBoolean()) {
            return new ExecResult(-2, new byte[0], "Cancelled by user", true, false);
        }

        return runSingleSshAttempt(
                profile,
                sessionSecret,
                remoteShellCommand,
                stdinBytes,
                idleStallSeconds,
                hardCeilingSeconds,
                true,
                legacyStrictFallback,
                byteProgress,
                cancel
        );
    }

    private ExecResult runSingleSshAttempt(
            SshMountProfile profile,
            String sessionSecret,
            String remoteShellCommand,
            byte[] stdinBytes,
            int idleStallSeconds,
            int hardCeilingSeconds,
            boolean bypassControlMaster,
            boolean legacyHostKeyOption,
            Consumer<Long> byteProgress,
            BooleanSupplier isCancelled
    ) {
        String overrideExe = this.sshExecutableOverride;
        String sshBin = (overrideExe != null && !overrideExe.isBlank())
                ? overrideExe
                : Objects.requireNonNullElse(CliModelClient.resolveExecutable("ssh"), "ssh");

        List<String> cmd = new ArrayList<>();
        cmd.add(sshBin);
        cmd.add("-T");
        cmd.add("-o");
        cmd.add("ConnectTimeout=" + SSH_CONNECT_TIMEOUT_SECONDS);
        cmd.add("-o");
        cmd.add("ServerAliveInterval=10");
        cmd.add("-o");
        cmd.add("ServerAliveCountMax=3");
        cmd.add("-o");
        cmd.add("Compression=yes");
        String hostKeyMode = profile.strictHostKeyChecking
                ? "yes"
                : (legacyHostKeyOption ? "no" : "accept-new");
        cmd.add("-o");
        cmd.add("StrictHostKeyChecking=" + hostKeyMode);
        if (bypassControlMaster) {
            cmd.add("-o");
            cmd.add("ControlMaster=no");
            cmd.add("-o");
            cmd.add("ControlPath=none");
        }
        if (sessionSecret == null || sessionSecret.isBlank()) {
            cmd.add("-o");
            cmd.add("BatchMode=yes");
        }
        if (profile.port > 0 && profile.port != 22) {
            cmd.add("-p");
            cmd.add(String.valueOf(profile.port));
        }
        if (profile.identityFile != null && !profile.identityFile.isBlank()) {
            cmd.add("-i");
            cmd.add(expandTilde(profile.identityFile.trim()));
        }
        if (profile.jumpHost != null && !profile.jumpHost.isBlank()) {
            cmd.add("-J");
            cmd.add(profile.jumpHost.trim());
        }
        if (profile.knownHostsFile != null && !profile.knownHostsFile.isBlank()) {
            cmd.add("-o");
            cmd.add("UserKnownHostsFile=" + expandTilde(profile.knownHostsFile.trim()));
        }
        cmd.add("--");
        cmd.add(profile.userAtHost());
        cmd.add(remoteShellCommand);

        return executeProcessWithOptionalAskPass(
                cmd,
                sessionSecret,
                stdinBytes,
                idleStallSeconds,
                hardCeilingSeconds,
                byteProgress,
                isCancelled
        );
    }

    private static boolean isPermanentSshFailure(ExecResult res) {
        if (res == null || res.timedOut) {
            return false;
        }
        String lower = ((res.stderr == null ? "" : res.stderr) + "\n" + res.stdoutString())
                .toLowerCase(Locale.ROOT);
        return lower.contains("permission denied")
                || lower.contains("host key verification failed")
                || lower.contains("remote host identification has changed")
                || lower.contains("no such file or directory")
                || lower.contains("not a directory")
                || lower.contains("could not resolve hostname");
    }

    private static boolean mentionsAcceptNewUnsupported(String stderr) {
        if (stderr == null || stderr.isBlank()) return false;
        String lower = stderr.toLowerCase(Locale.ROOT);
        return lower.contains("accept-new")
                || (lower.contains("stricthostkeychecking") && lower.contains("unsupported"));
    }

    private static void sleepQuietly(long millis, BooleanSupplier isCancelled) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < end) {
            if (isCancelled != null && isCancelled.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static ExecResult executeProcessWithOptionalAskPass(
            List<String> cmd,
            String sessionSecret,
            byte[] stdinBytes,
            int idleStallSeconds,
            int hardCeilingSeconds,
            Consumer<Long> byteProgress,
            BooleanSupplier isCancelled
    ) {
        BooleanSupplier cancel = isCancelled == null ? () -> false : isCancelled;
        Path askPassScript = null;
        try {
            if (cancel.getAsBoolean()) {
                return new ExecResult(-2, new byte[0], "Cancelled by user", true, false);
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (sessionSecret != null && !sessionSecret.isEmpty()) {
                askPassScript = createTempAskPassScript();
                Map<String, String> env = pb.environment();
                env.put("TRIMODEL_SSH_SECRET", sessionSecret);
                env.put("SSH_ASKPASS", askPassScript.toString());
                env.put("SSH_ASKPASS_REQUIRE", "force");
                env.putIfAbsent("DISPLAY", "trimodel:0");
            }

            long startNanos = System.nanoTime();
            AtomicLong lastActivityNanos = new AtomicLong(startNanos);
            AtomicLong stdoutBytesCounter = new AtomicLong(0L);

            Process proc = pb.start();
            Thread stdinThread = new Thread(() -> {
                try (OutputStream os = proc.getOutputStream()) {
                    if (stdinBytes != null && stdinBytes.length > 0) {
                        int offset = 0;
                        while (offset < stdinBytes.length) {
                            int chunk = Math.min(16384, stdinBytes.length - offset);
                            os.write(stdinBytes, offset, chunk);
                            os.flush();
                            offset += chunk;
                            lastActivityNanos.set(System.nanoTime());
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "TriModelSsh-Stdin");
            stdinThread.setDaemon(true);
            stdinThread.start();

            ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
            Thread outReader = streamToBuffer(
                    proc.getInputStream(),
                    stdoutBuf,
                    MAX_TOTAL_SYNC_BYTES + 4_000_000L,
                    lastActivityNanos,
                    stdoutBytesCounter
            );
            Thread errReader = streamToBuffer(
                    proc.getErrorStream(),
                    stderrBuf,
                    256_000L,
                    lastActivityNanos,
                    null
            );

            long idleStallNanos = TimeUnit.SECONDS.toNanos(Math.max(5, idleStallSeconds));
            long hardDeadlineNanos = startNanos + TimeUnit.SECONDS.toNanos(Math.max(idleStallSeconds + 5, hardCeilingSeconds));
            long lastProgressEmitNanos = startNanos;
            long lastReportedBytes = 0L;

            while (proc.isAlive()) {
                if (cancel.getAsBoolean()) {
                    destroyProcessTree(proc);
                    return new ExecResult(-2, new byte[0], "Cancelled by user", true, false);
                }

                long now = System.nanoTime();
                long curBytes = stdoutBytesCounter.get();
                if (byteProgress != null && curBytes > lastReportedBytes
                        && (now - lastProgressEmitNanos) >= TimeUnit.MILLISECONDS.toNanos(400)) {
                    lastReportedBytes = curBytes;
                    lastProgressEmitNanos = now;
                    try {
                        byteProgress.accept(curBytes);
                    } catch (Exception ignored) {
                    }
                }

                if ((now - lastActivityNanos.get()) > idleStallNanos) {
                    destroyProcessTree(proc);
                    long idleSec = TimeUnit.NANOSECONDS.toSeconds(now - lastActivityNanos.get());
                    return new ExecResult(
                            -1,
                            new byte[0],
                            "SSH stream stalled (no data received for " + idleSec + "s)",
                            false,
                            true
                    );
                }
                if (now > hardDeadlineNanos) {
                    destroyProcessTree(proc);
                    return new ExecResult(
                            -1,
                            new byte[0],
                            "SSH operation exceeded maximum time limit (" + hardCeilingSeconds + "s)",
                            false,
                            true
                    );
                }

                proc.waitFor(100, TimeUnit.MILLISECONDS);
            }

            outReader.join(2000);
            errReader.join(2000);

            long finalBytes = stdoutBytesCounter.get();
            if (byteProgress != null && finalBytes > lastReportedBytes) {
                try {
                    byteProgress.accept(finalBytes);
                } catch (Exception ignored) {
                }
            }

            return new ExecResult(
                    proc.exitValue(),
                    stdoutBuf.toByteArray(),
                    stderrBuf.toString(StandardCharsets.UTF_8),
                    false,
                    false
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ExecResult(-2, new byte[0], "SSH operation interrupted", true, false);
        } catch (Exception e) {
            return new ExecResult(-1, new byte[0], e.getMessage() == null ? e.toString() : e.getMessage(), false, false);
        } finally {
            if (askPassScript != null) {
                try {
                    Files.deleteIfExists(askPassScript);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void destroyProcessTree(Process proc) {
        if (proc == null) return;
        try {
            proc.descendants().forEach(ph -> {
                try {
                    ph.destroyForcibly();
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
        try {
            proc.destroyForcibly();
        } catch (Exception ignored) {
        }
    }

    private static Path createTempAskPassScript() throws IOException {
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (isWin) {
            Path bat = Files.createTempFile("trimodel-askpass-", ".cmd");
            Files.writeString(bat, "@echo off\r\necho %TRIMODEL_SSH_SECRET%\r\n", StandardCharsets.UTF_8);
            return bat;
        }
        Path sh = Files.createTempFile("trimodel-askpass-", ".sh");
        Files.writeString(sh, "#!/bin/sh\nprintf '%s\\n' \"$TRIMODEL_SSH_SECRET\"\n", StandardCharsets.UTF_8);
        SecretStorageService.restrictOwnerOnlyPermissions(sh, false);
        sh.toFile().setExecutable(true, true);
        return sh;
    }

    private static Thread streamToBuffer(
            InputStream in,
            ByteArrayOutputStream out,
            long maxBytes,
            AtomicLong lastActivityNanos,
            AtomicLong byteCounter
    ) {
        Thread t = new Thread(() -> {
            try (InputStream is = in) {
                byte[] chunk = new byte[16384];
                long total = 0L;
                int n;
                while ((n = is.read(chunk)) != -1) {
                    if (lastActivityNanos != null) {
                        lastActivityNanos.set(System.nanoTime());
                    }
                    if (byteCounter != null) {
                        byteCounter.addAndGet(n);
                    }
                    if (total < maxBytes) {
                        int keep = (int) Math.min(n, maxBytes - total);
                        out.write(chunk, 0, keep);
                        total += keep;
                    }
                }
            } catch (IOException ignored) {
            }
        }, "TriModelSsh-Stream");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static String formatTransferBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    /**
     * Escapes a remote directory target for {@code cd}, allowing leading {@code ~} or {@code ~/...}
     * to expand to the remote user's {@code $HOME} while quoting the remainder strictly.
     */
    public static String remoteCdExpression(String rawRemotePath) {
        String p = rawRemotePath == null ? "" : rawRemotePath.trim();
        if (p.isEmpty() || "~".equals(p)) {
            return "cd \"$HOME\"";
        }
        if (p.startsWith("~/")) {
            String sub = p.substring(2);
            return "cd \"$HOME\"/" + posixSingleQuote(sub);
        }
        return "cd -- " + posixSingleQuote(p);
    }

    public static String posixSingleQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String expandTilde(String path) {
        if (path.startsWith("~")) {
            String home = System.getProperty("user.home", "");
            if (!home.isBlank()) {
                String rest = path.substring(1);
                while (rest.startsWith("/") || rest.startsWith("\\")) {
                    rest = rest.substring(1);
                }
                return rest.isEmpty() ? home : new File(home, rest).getAbsolutePath();
            }
        }
        return path;
    }

    private static String sanitizeSlug(String raw) {
        String cleaned = raw.replaceAll("[^A-Za-z0-9._-]+", "_");
        while (cleaned.startsWith("_") || cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.isEmpty()) cleaned = "ssh_mount";
        return cleaned.length() > 72 ? cleaned.substring(0, 72) : cleaned;
    }

    private static String summarizeSshError(ExecResult res) {
        String err = res.stderr == null ? "" : res.stderr.trim();
        if (err.isEmpty()) {
            err = res.stdoutString().trim();
        }
        if (err.isEmpty()) {
            return "exit code " + res.exitCode;
        }
        String[] lines = err.split("\\R");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("Warning: Permanently added")) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(t);
        }
        String joined = sb.length() > 0 ? sb.toString() : err;
        return joined.length() > 280 ? joined.substring(0, 280) + "..." : joined;
    }

    private static String firstNonBlankLine(String s) {
        if (s == null) return "";
        for (String line : s.split("\\R")) {
            String t = line.trim();
            if (!t.isEmpty()) return t;
        }
        return "";
    }

    private static void deleteDirectoryContentsOnly(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return;
        try (var stream = Files.list(dir)) {
            for (Path child : stream.toList()) {
                deleteDirectoryTreeQuietly(child);
            }
        }
    }

    private static void moveDirectoryContents(Path fromDir, Path toDir) throws IOException {
        try (var stream = Files.list(fromDir)) {
            for (Path child : stream.toList()) {
                Path target = toDir.resolve(child.getFileName());
                Files.move(child, target);
            }
        }
    }

    private static void deleteDirectoryTreeQuietly(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private record ExecResult(
            int exitCode,
            byte[] stdout,
            String stderr,
            boolean cancelled,
            boolean timedOut
    ) {
        String stdoutString() {
            return stdout == null ? "" : new String(stdout, StandardCharsets.UTF_8);
        }
    }
}

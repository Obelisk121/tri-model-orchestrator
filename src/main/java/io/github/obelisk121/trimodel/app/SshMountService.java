package io.github.obelisk121.trimodel.app;

import io.github.obelisk121.trimodel.provider.CliModelClient;
import io.github.obelisk121.trimodel.settings.SecretStorageService;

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
import java.util.function.Consumer;

/**
 * Cross-platform SSH remote directory mount engine for Tri-Model AI Studio.
 *
 * <p>Supports two complementary strategies so remote SSH workspaces work on every macOS, Linux,
 * and Windows system without fragile kernel driver requirements:
 * <ol>
 *   <li><b>SSHFS FUSE Mount</b> ({@link MountMode#SSHFS_FUSE}): mounts {@code user@host:/path}
 *       directly via {@code sshfs} when FUSE/macFUSE/WinFsp is installed.</li>
 *   <li><b>Zero-Dependency OpenSSH Mirror &amp; Write-Through Sync</b> ({@link MountMode#OPENSSH_MIRROR}):
 *       uses standard {@code ssh} to mirror secret-safe project files into a local {@code 0700} mount
 *       directory (so local CLIs {@code claude}, {@code codex}, and {@code agy} can inspect the
 *       workspace natively via {@code --add-dir}) and writes file edits &amp; undos atomically back
 *       to the remote host over {@code ssh}.</li>
 * </ol>
 */
public final class SshMountService implements AutoCloseable {

    private static final int SSH_CONNECT_TIMEOUT_SECONDS = 15;
    private static final int SSH_SYNC_TIMEOUT_SECONDS = 120;
    private static final long MAX_SINGLE_SYNC_FILE_BYTES = 512_000L;
    private static final long MAX_TOTAL_SYNC_BYTES = 48L * 1024L * 1024L;
    private static final int MAX_SYNC_FILES = 2_500;

    private static final Set<String> PRUNED_REMOTE_DIRS = Set.of(
            ".git", ".hg", ".svn", ".idea", ".vscode", ".gradle", ".mvn",
            ".agents", ".claude", ".codex", ".cursor", ".gemini",
            "node_modules", ".venv", "venv", "env", "__pycache__",
            ".mypy_cache", ".pytest_cache", ".ruff_cache",
            "build", "dist", "out", "target", ".next", ".nuxt", "coverage", "vendor"
    );
    private static final Set<String> SKIPPED_BINARY_EXTS = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".pdf", ".zip", ".tar",
            ".gz", ".jar", ".whl", ".so", ".dylib", ".dll", ".exe", ".class", ".pyc",
            ".wasm", ".sqlite", ".db", ".mp4", ".mp3", ".woff", ".woff2"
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
    private ActiveSshMount activeMount = null;
    private char[] activeSessionSecret = null;

    public SshMountService(Path mountsBaseDir) {
        this.mountsBaseDir = mountsBaseDir.toAbsolutePath().normalize();
        Runtime.getRuntime().addShutdownHook(new Thread(this::close, "TriModelStudio-SshUnmount"));
    }

    public synchronized ActiveSshMount getActiveMount() {
        return activeMount;
    }

    public synchronized boolean isMountedWorkspace(String workspaceRoot) {
        if (activeMount == null || workspaceRoot == null || workspaceRoot.isBlank()) {
            return false;
        }
        try {
            Path ws = Path.of(workspaceRoot.trim()).toRealPath();
            Path mp = activeMount.localMountDir().toRealPath();
            return ws.equals(mp);
        } catch (IOException e) {
            return Path.of(workspaceRoot.trim()).toAbsolutePath().normalize()
                    .equals(activeMount.localMountDir().toAbsolutePath().normalize());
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
        String err = validateProfile(profile);
        if (err != null) {
            return new SshTestResult(false, "", isSshfsInstalled(), err);
        }
        String remoteExpr = remoteCdExpression(profile.remotePath.trim()) + " && pwd -P";
        ExecResult res = runSshCommand(profile, sessionSecret, remoteExpr, null, SSH_CONNECT_TIMEOUT_SECONDS, false);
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
        return new SshTestResult(true, resolved, sshfs, "Connected to " + profile.userAtHost() + ":" + resolved + " (" + modeNote + ")");
    }

    public RemoteBrowseResult browseRemoteDirectories(
            SshMountProfile profile,
            String sessionSecret,
            String requestedRemoteDir
    ) {
        String target = (requestedRemoteDir == null || requestedRemoteDir.isBlank())
                ? ((profile.remotePath == null || profile.remotePath.isBlank()) ? "~" : profile.remotePath.trim())
                : requestedRemoteDir.trim();
        SshMountProfile browseProfile = profile.copy();
        browseProfile.remotePath = target;
        String err = validateProfile(browseProfile);
        if (err != null) {
            return new RemoteBrowseResult("", "", List.of(), err);
        }

        String script = remoteCdExpression(target)
                + " && cur=$(pwd -P) && printf 'CUR:%s\\n' \"$cur\""
                + " && for d in */ ; do"
                + " [ -d \"$d\" ] || continue;"
                + " name=\"${d%/}\";"
                + " case \"$name\" in .*|node_modules|__pycache__|venv|.venv) continue ;; esac;"
                + " repo=0;"
                + " if [ -e \"$d/.git\" ] || [ -f \"$d/pyproject.toml\" ] || [ -f \"$d/package.json\" ]"
                + " || [ -f \"$d/pom.xml\" ] || [ -f \"$d/build.gradle.kts\" ] || [ -f \"$d/Cargo.toml\" ] || [ -f \"$d/go.mod\" ]; then repo=1; fi;"
                + " printf 'DIR:%s\\t%s\\n' \"$repo\" \"$name\";"
                + " done && :";

        ExecResult res = runSshCommand(browseProfile, sessionSecret, script, null, SSH_CONNECT_TIMEOUT_SECONDS, false);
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

    public synchronized MountOutcome mount(
            SshMountProfile profile,
            String sessionSecret,
            Consumer<String> progressCallback
    ) {
        Consumer<String> progress = progressCallback == null ? s -> {} : progressCallback;
        String err = validateProfile(profile);
        if (err != null) {
            return new MountOutcome(false, null, err);
        }

        progress.accept("Connecting to " + profile.userAtHost() + "...");
        SshTestResult test = testConnection(profile, sessionSecret);
        if (!test.success()) {
            return new MountOutcome(false, null, test.message());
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
            String sshfsErr = tryMountWithSshfs(profile, sessionSecret, resolvedRemote, mountDir);
            if (sshfsErr == null) {
                this.activeSessionSecret = (sessionSecret == null || sessionSecret.isEmpty())
                        ? null : sessionSecret.toCharArray();
                this.activeMount = new ActiveSshMount(
                        profile.copy(),
                        MountMode.SSHFS_FUSE,
                        mountDir,
                        resolvedRemote,
                        -1,
                        Instant.now()
                );
                return new MountOutcome(true, activeMount,
                        "Mounted " + activeMount.displayBadge() + " via SSHFS at " + mountDir);
            }
            if (requestedMode == MountMode.SSHFS_FUSE) {
                deleteDirectoryTreeQuietly(mountDir);
                return new MountOutcome(false, null, "SSHFS mount failed: " + sshfsErr);
            }
            progress.accept("SSHFS unavailable (" + sshfsErr + ") — falling back to OpenSSH Mirror & Sync...");
        }

        progress.accept("Syncing workspace files from " + profile.userAtHost() + ":" + resolvedRemote + "...");
        try {
            int count = pullRemoteMirrorInto(profile, sessionSecret, resolvedRemote, mountDir);
            this.activeSessionSecret = (sessionSecret == null || sessionSecret.isEmpty())
                    ? null : sessionSecret.toCharArray();
            this.activeMount = new ActiveSshMount(
                    profile.copy(),
                    MountMode.OPENSSH_MIRROR,
                    mountDir,
                    resolvedRemote,
                    count,
                    Instant.now()
            );
            return new MountOutcome(true, activeMount,
                    "Mounted " + activeMount.displayBadge() + " (" + count + " files synced via OpenSSH)");
        } catch (IOException e) {
            deleteDirectoryTreeQuietly(mountDir);
            return new MountOutcome(false, null, "Failed to sync remote SSH directory: " + e.getMessage());
        }
    }

    /**
     * Re-pulls remote workspace files for an active {@link MountMode#OPENSSH_MIRROR} mount.
     */
    public synchronized MountOutcome syncFromRemote(Consumer<String> progressCallback) {
        if (activeMount == null) {
            return new MountOutcome(false, null, "No SSH remote directory is currently mounted.");
        }
        if (activeMount.effectiveMode() == MountMode.SSHFS_FUSE) {
            return new MountOutcome(true, activeMount, "SSHFS mount is live (" + activeMount.displayBadge() + ").");
        }
        Consumer<String> progress = progressCallback == null ? s -> {} : progressCallback;
        progress.accept("Refreshing files from " + activeMount.displayBadge() + "...");
        String secret = activeSessionSecret == null ? null : new String(activeSessionSecret);

        Path staging = mountsBaseDir.resolve(activeMount.localMountDir().getFileName() + ".sync-" + UUID.randomUUID().toString().substring(0, 8));
        try {
            Files.createDirectories(staging);
            SecretStorageService.restrictOwnerOnlyPermissions(staging, true);
            int count = pullRemoteMirrorInto(activeMount.profile(), secret, activeMount.resolvedRemotePath(), staging);

            deleteDirectoryContentsOnly(activeMount.localMountDir());
            moveDirectoryContents(staging, activeMount.localMountDir());
            deleteDirectoryTreeQuietly(staging);

            this.activeMount = new ActiveSshMount(
                    activeMount.profile(),
                    MountMode.OPENSSH_MIRROR,
                    activeMount.localMountDir(),
                    activeMount.resolvedRemotePath(),
                    count,
                    Instant.now()
            );
            return new MountOutcome(true, activeMount,
                    "Synced " + count + " file(s) from " + activeMount.displayBadge());
        } catch (IOException e) {
            deleteDirectoryTreeQuietly(staging);
            return new MountOutcome(false, activeMount, "Remote SSH sync failed: " + e.getMessage());
        }
    }

    /**
     * Pushes applied file writes or undo restorations/deletions back to the remote SSH server
     * when the workspace is backed by {@link MountMode#OPENSSH_MIRROR}.
     */
    public synchronized void pushChangesToRemoteIfMirrored(
            String workspaceRoot,
            List<RemoteWriteItem> items
    ) throws IOException {
        if (activeMount == null || items == null || items.isEmpty()) {
            return;
        }
        if (activeMount.effectiveMode() != MountMode.OPENSSH_MIRROR) {
            return;
        }
        if (!isMountedWorkspace(workspaceRoot)) {
            return;
        }
        String secret = activeSessionSecret == null ? null : new String(activeSessionSecret);
        String remoteBase = activeMount.resolvedRemotePath();

        for (RemoteWriteItem item : items) {
            String cleanRel = StudioWorkspaceService.sanitizeRelativePath(item.relativePath());
            if (cleanRel == null) {
                throw new IOException("Unsafe relative path rejected for remote SSH write: " + item.relativePath());
            }
            String remoteFile = "/".equals(remoteBase) ? "/" + cleanRel : remoteBase + "/" + cleanRel;
            if (item.deleteFile()) {
                String rmCmd = "rm -f -- " + posixSingleQuote(remoteFile);
                ExecResult rmRes = runSshCommand(activeMount.profile(), secret, rmCmd, null, SSH_CONNECT_TIMEOUT_SECONDS, false);
                if (rmRes.exitCode != 0) {
                    throw new IOException("Failed to remove remote file " + remoteFile + ": " + summarizeSshError(rmRes));
                }
            } else {
                int slash = remoteFile.lastIndexOf('/');
                String remoteParent = slash <= 0 ? "/" : remoteFile.substring(0, slash);
                String writeCmd = "mkdir -p -- " + posixSingleQuote(remoteParent)
                        + " && tmp=" + posixSingleQuote(remoteFile) + ".trimodel.$$"
                        + " && cat > \"$tmp\" && mv -f \"$tmp\" " + posixSingleQuote(remoteFile);
                byte[] payload = item.bytes() == null ? new byte[0] : item.bytes();
                ExecResult wrRes = runSshCommand(activeMount.profile(), secret, writeCmd, payload, 30, false);
                if (wrRes.exitCode != 0) {
                    throw new IOException("Failed to write remote file " + remoteFile + ": " + summarizeSshError(wrRes));
                }
            }
        }
    }

    public synchronized String unmountCurrent() {
        if (activeMount == null) {
            wipeSecret();
            return "No active SSH mount.";
        }
        ActiveSshMount prev = activeMount;
        activeMount = null;
        wipeSecret();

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

    @Override
    public synchronized void close() {
        if (activeMount != null) {
            unmountCurrent();
        } else {
            wipeSecret();
        }
    }

    private void wipeSecret() {
        if (activeSessionSecret != null) {
            Arrays.fill(activeSessionSecret, '\0');
            activeSessionSecret = null;
        }
    }

    private int pullRemoteMirrorInto(
            SshMountProfile profile,
            String sessionSecret,
            String resolvedRemotePath,
            Path targetDir
    ) throws IOException {
        StringBuilder pruneExpr = new StringBuilder();
        for (String dir : PRUNED_REMOTE_DIRS) {
            if (pruneExpr.length() > 0) pruneExpr.append(" -o ");
            pruneExpr.append("-name ").append(posixSingleQuote(dir));
        }

        // Prefer filtered find + tar so multi-GB artifacts/node_modules/.git never cross the SSH wire;
        // fall back cleanly to plain tar if minimal BusyBox tar lacks -T support.
        String remoteTarCmd = "cd -- " + posixSingleQuote(resolvedRemotePath)
                + " && (find . \\( " + pruneExpr + " \\) -prune -o -type f -size -512k"
                + " ! -name '.env'"
                + " ! \\( -name '.env.*' ! -name '.env.example' ! -name '.env.sample' ! -name '.env.template' \\)"
                + " ! -name '*.pem' ! -name '*.key' ! -name '*.p12' ! -name '*.pfx'"
                + " -print 2>/dev/null | tar -T - -cf - 2>/dev/null"
                + " || tar -cf - .)";

        ExecResult res = runSshCommand(profile, sessionSecret, remoteTarCmd, null, SSH_SYNC_TIMEOUT_SECONDS, true);
        if (res.exitCode != 0 && res.stdout.length == 0) {
            throw new IOException(summarizeSshError(res));
        }
        return extractSafeTarBytes(res.stdout, targetDir);
    }

    /**
     * Pure-Java tar stream extractor supporting POSIX USTAR, GNU LongLink ('L'), and PAX ('x') headers.
     * Enforces strict path-traversal, symlink/hardlink rejection, secret-file filtering, and size caps
     * before writing any byte to disk.
     */
    public static int extractSafeTarBytes(byte[] tarBytes, Path targetRoot) throws IOException {
        if (tarBytes == null || tarBytes.length == 0) {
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

    private static boolean shouldSkipSyncedRelPath(String cleanRel) {
        String[] segments = cleanRel.split("/");
        for (int i = 0; i < segments.length - 1; i++) {
            String dir = segments[i];
            if (PRUNED_REMOTE_DIRS.contains(dir) || (dir.startsWith(".") && !".github".equals(dir))) {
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
            Path mountDir
    ) {
        String sshfsBin = CliModelClient.resolveExecutable("sshfs");
        if (sshfsBin == null) {
            return "sshfs binary not installed";
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(sshfsBin);
        cmd.add(profile.userAtHost() + ":" + resolvedRemotePath);
        cmd.add(mountDir.toString());
        if (profile.port > 0 && profile.port != 22) {
            cmd.add("-p");
            cmd.add(String.valueOf(profile.port));
        }
        cmd.add("-o");
        cmd.add("reconnect,ServerAliveInterval=15,ServerAliveCountMax=3");
        cmd.add("-o");
        cmd.add("StrictHostKeyChecking=" + (profile.strictHostKeyChecking ? "yes" : "accept-new"));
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

        ExecResult res = executeProcessWithOptionalAskPass(cmd, sessionSecret, null, SSH_CONNECT_TIMEOUT_SECONDS);
        if (res.exitCode == 0) {
            return null;
        }
        return summarizeSshError(res);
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

    private ExecResult runSshCommand(
            SshMountProfile profile,
            String sessionSecret,
            String remoteShellCommand,
            byte[] stdinBytes,
            int timeoutSeconds,
            boolean binaryStdout
    ) {
        String sshBin = Objects.requireNonNullElse(CliModelClient.resolveExecutable("ssh"), "ssh");
        List<String> cmd = new ArrayList<>();
        cmd.add(sshBin);
        cmd.add("-T");
        cmd.add("-o");
        cmd.add("ConnectTimeout=" + SSH_CONNECT_TIMEOUT_SECONDS);
        cmd.add("-o");
        cmd.add("ServerAliveInterval=15");
        cmd.add("-o");
        cmd.add("StrictHostKeyChecking=" + (profile.strictHostKeyChecking ? "yes" : "accept-new"));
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

        return executeProcessWithOptionalAskPass(cmd, sessionSecret, stdinBytes, timeoutSeconds);
    }

    private static ExecResult executeProcessWithOptionalAskPass(
            List<String> cmd,
            String sessionSecret,
            byte[] stdinBytes,
            int timeoutSeconds
    ) {
        Path askPassScript = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (sessionSecret != null && !sessionSecret.isEmpty()) {
                askPassScript = createTempAskPassScript();
                Map<String, String> env = pb.environment();
                env.put("TRIMODEL_SSH_SECRET", sessionSecret);
                env.put("SSH_ASKPASS", askPassScript.toString());
                env.put("SSH_ASKPASS_REQUIRE", "force");
                env.putIfAbsent("DISPLAY", "trimodel:0");
            }

            Process proc = pb.start();
            Thread stdinThread = new Thread(() -> {
                try (OutputStream os = proc.getOutputStream()) {
                    if (stdinBytes != null && stdinBytes.length > 0) {
                        os.write(stdinBytes);
                        os.flush();
                    }
                } catch (IOException ignored) {
                }
            }, "TriModelSsh-Stdin");
            stdinThread.setDaemon(true);
            stdinThread.start();

            ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
            Thread outReader = streamToBuffer(proc.getInputStream(), stdoutBuf, MAX_TOTAL_SYNC_BYTES + 2_000_000L);
            Thread errReader = streamToBuffer(proc.getErrorStream(), stderrBuf, 256_000L);

            boolean finished = proc.waitFor(Math.max(5, timeoutSeconds), TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return new ExecResult(-1, new byte[0], "SSH operation timed out after " + timeoutSeconds + "s");
            }
            outReader.join(2000);
            errReader.join(2000);
            return new ExecResult(
                    proc.exitValue(),
                    stdoutBuf.toByteArray(),
                    stderrBuf.toString(StandardCharsets.UTF_8)
            );
        } catch (Exception e) {
            return new ExecResult(-1, new byte[0], e.getMessage() == null ? e.toString() : e.getMessage());
        } finally {
            if (askPassScript != null) {
                try {
                    Files.deleteIfExists(askPassScript);
                } catch (IOException ignored) {
                }
            }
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

    private static Thread streamToBuffer(InputStream in, ByteArrayOutputStream out, long maxBytes) {
        Thread t = new Thread(() -> {
            try (InputStream is = in) {
                byte[] chunk = new byte[8192];
                long total = 0L;
                int n;
                while ((n = is.read(chunk)) != -1) {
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
                    if (!Files.isSymbolicLink(p) || !Files.isDirectory(p)) {
                        Files.deleteIfExists(p);
                    } else {
                        Files.deleteIfExists(p);
                    }
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private record ExecResult(int exitCode, byte[] stdout, String stderr) {
        String stdoutString() {
            return stdout == null ? "" : new String(stdout, StandardCharsets.UTF_8);
        }
    }
}

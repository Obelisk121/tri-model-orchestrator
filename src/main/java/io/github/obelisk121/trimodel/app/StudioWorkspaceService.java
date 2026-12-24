package io.github.obelisk121.trimodel.app;

import io.github.obelisk121.trimodel.ide.WorkspacePathService;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Local filesystem service for Tri-Model AI Studio providing secret-safe workspace browsing,
 * file attachments, unified line-by-line diff generation, atomic file apply, and multi-batch Undo.
 */
public final class StudioWorkspaceService {

    private static final int MAX_UNDO_BATCHES = 25;
    private static final int MAX_DIFF_LINES = 2500;
    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", ".hg", ".svn", ".idea", ".vscode", ".gradle", ".mvn",
            ".agents", ".claude", ".codex", ".cursor", ".gemini",
            "node_modules", ".venv", "venv", "env", "__pycache__",
            ".mypy_cache", ".pytest_cache", ".ruff_cache",
            "build", "dist", "out", "target", ".next", ".nuxt", "coverage", "vendor"
    );
    private static final Set<String> BINARY_EXTS = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".pdf", ".zip", ".tar",
            ".gz", ".jar", ".whl", ".so", ".dylib", ".dll", ".exe", ".class", ".pyc",
            ".wasm", ".sqlite", ".db", ".mp4", ".mp3", ".woff", ".woff2"
    );

    public record DirectoryEntry(String name, String path, boolean isRepoRoot) {
    }

    public record BrowseResult(String currentPath, String parentPath, List<DirectoryEntry> directories, String error) {
    }

    public record WorkspaceFileEntry(String relativePath, long sizeBytes) {
    }

    public record DiffLine(String type, int oldLine, int newLine, String text) {
    }

    public record FileDiffResult(
            String relativePath,
            boolean existsOnDisk,
            boolean identical,
            int addedLines,
            int removedLines,
            String unifiedDiff,
            List<DiffLine> lines,
            String error
    ) {
    }

    public record FileWriteRequest(String relativePath, String content, boolean delete) {
        public FileWriteRequest(String relativePath, String content) {
            this(relativePath, content, false);
        }
    }

    public record ApplyOutcome(boolean success, List<String> appliedFiles, int undoDepth, String error) {
    }

    public record UndoOutcome(boolean success, List<String> restoredFiles, int remainingUndoDepth, String error) {
    }

    private record FileBackup(Path targetPath, boolean existedBefore, byte[] previousBytes, String relativePath) {
    }

    private record UndoBatch(Instant appliedAt, String workspaceRoot, List<FileBackup> backups) {
    }

    private final Deque<UndoBatch> undoStack = new ArrayDeque<>();
    private SshMountService sshMountService;

    public StudioWorkspaceService() {
    }

    public StudioWorkspaceService(SshMountService sshMountService) {
        this.sshMountService = sshMountService;
    }

    public synchronized void setSshMountService(SshMountService sshMountService) {
        this.sshMountService = sshMountService;
    }

    public synchronized SshMountService getSshMountService() {
        return sshMountService;
    }

    public synchronized int getUndoDepth() {
        return undoStack.size();
    }

    public BrowseResult browseDirectories(String requestedPath) {
        String userHome = System.getProperty("user.home", ".");
        Path start;
        try {
            if (requestedPath == null || requestedPath.isBlank()) {
                start = Path.of(userHome).toAbsolutePath().normalize();
            } else if (requestedPath.startsWith("~")) {
                String rest = requestedPath.length() > 1 ? requestedPath.substring(1) : "";
                while (rest.startsWith("/") || rest.startsWith("\\")) {
                    rest = rest.substring(1);
                }
                start = rest.isEmpty()
                        ? Path.of(userHome).toAbsolutePath().normalize()
                        : Path.of(userHome, rest).toAbsolutePath().normalize();
            } else {
                start = Path.of(requestedPath.trim()).toAbsolutePath().normalize();
            }
            if (!Files.exists(start)) {
                return new BrowseResult("", "", List.of(), "Directory does not exist: " + requestedPath);
            }
            if (!Files.isDirectory(start)) {
                start = start.getParent();
            }
            if (start == null || !Files.isDirectory(start)) {
                return new BrowseResult("", "", List.of(), "Not a valid directory.");
            }
            Path realStart = start.toRealPath();
            Path parent = realStart.getParent();
            String parentStr = parent != null ? parent.toString() : "";

            List<DirectoryEntry> entries = new ArrayList<>();
            try (var stream = Files.list(realStart)) {
                stream.filter(Files::isDirectory)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .forEach(sub -> {
                            String name = sub.getFileName() != null ? sub.getFileName().toString() : "";
                            if (name.startsWith(".") || IGNORED_DIRS.contains(name)) {
                                return;
                            }
                            if (WorkspacePathService.isRestrictedSystemOrSecretPath(sub, userHome)) {
                                return;
                            }
                            boolean isRepo = Files.exists(sub.resolve(".git"))
                                    || Files.exists(sub.resolve("pyproject.toml"))
                                    || Files.exists(sub.resolve("package.json"))
                                    || Files.exists(sub.resolve("build.gradle.kts"))
                                    || Files.exists(sub.resolve("pom.xml"))
                                    || Files.exists(sub.resolve("Cargo.toml"))
                                    || Files.exists(sub.resolve("go.mod"));
                            entries.add(new DirectoryEntry(name, sub.toAbsolutePath().normalize().toString(), isRepo));
                        });
            }
            return new BrowseResult(realStart.toString(), parentStr, entries, null);
        } catch (Exception e) {
            return new BrowseResult("", "", List.of(), "Cannot browse directory: " + e.getMessage());
        }
    }

    public String validateWorkspaceRoot(String candidatePath) {
        if (candidatePath == null || candidatePath.isBlank()) {
            return "Workspace path must not be empty.";
        }
        String userHome = System.getProperty("user.home", "");
        try {
            Path p = expandHome(candidatePath.trim(), userHome);
            if (!Files.isDirectory(p)) {
                return "Directory does not exist: " + candidatePath;
            }
            Path real = p.toRealPath();
            if (real.getParent() == null) {
                return "Filesystem root '/' cannot be authorized as a workspace.";
            }
            if (!userHome.isBlank()) {
                Path homeReal = Path.of(userHome).toRealPath();
                if (real.equals(homeReal)) {
                    return "Your entire home directory cannot be authorized directly; pick a project subfolder.";
                }
            }
            if (WorkspacePathService.isRestrictedSystemOrSecretPath(real, userHome)) {
                return "Restricted system or credential directory cannot be used as a workspace: " + real;
            }
            return null;
        } catch (Exception e) {
            return "Invalid directory path: " + e.getMessage();
        }
    }

    public Path resolveRealWorkspaceRoot(String workspaceRoot) throws IOException {
        String err = validateWorkspaceRoot(workspaceRoot);
        if (err != null) {
            throw new IOException(err);
        }
        return expandHome(workspaceRoot.trim(), System.getProperty("user.home", "")).toRealPath();
    }

    public List<WorkspaceFileEntry> listWorkspaceFiles(String workspaceRoot, int maxFiles) {
        List<WorkspaceFileEntry> out = new ArrayList<>();
        if (workspaceRoot == null || workspaceRoot.isBlank()) {
            return out;
        }
        String userHome = System.getProperty("user.home", "");
        try {
            Path root = resolveRealWorkspaceRoot(workspaceRoot);
            int cap = Math.max(10, Math.min(800, maxFiles));
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (out.size() >= cap) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(root)) {
                        String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
                        if (IGNORED_DIRS.contains(name) || (name.startsWith(".") && !".github".equals(name))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (Files.isSymbolicLink(dir) || WorkspacePathService.isRestrictedSystemOrSecretPath(dir, userHome)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (out.size() >= cap) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (Files.isSymbolicLink(file) || !attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    String fileName = file.getFileName() != null ? file.getFileName().toString() : "";
                    if (".git".equals(fileName) || ".DS_Store".equals(fileName)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (attrs.size() > 512_000 || isSecretOrBinaryFile(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (WorkspacePathService.isRestrictedSystemOrSecretPath(file, userHome)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String rel = root.relativize(file).toString().replace('\\', '/');
                    out.add(new WorkspaceFileEntry(rel, attrs.size()));
                    return FileVisitResult.CONTINUE;
                }
            });
            out.sort(Comparator.comparing(WorkspaceFileEntry::relativePath));
        } catch (Exception ignored) {
        }
        return out;
    }

    public String readWorkspaceFile(String workspaceRoot, String relativePath, int maxChars) throws IOException {
        Path root = resolveRealWorkspaceRoot(workspaceRoot);
        Path target = resolveSafeRelativeTarget(root, relativePath);
        if (!Files.isRegularFile(target) || Files.isSymbolicLink(target)) {
            throw new IOException("File not found: " + relativePath);
        }
        if (isSecretOrBinaryFile(target)) {
            throw new IOException("Refusing to read secret or binary file: " + relativePath);
        }
        byte[] bytes = Files.readAllBytes(target);
        int probeLen = Math.min(bytes.length, 2048);
        for (int i = 0; i < probeLen; i++) {
            if (bytes[i] == 0) {
                throw new IOException("Binary file cannot be attached as text: " + relativePath);
            }
        }
        String content = new String(bytes, StandardCharsets.UTF_8);
        int limit = maxChars <= 0 ? 120_000 : maxChars;
        if (content.length() > limit) {
            return content.substring(0, limit) + "\n... [truncated at " + limit + " chars]";
        }
        return content;
    }

    public FileDiffResult computeDiff(String workspaceRoot, String relativePath, String proposedContent) {
        String cleanRel = sanitizeRelativePath(relativePath);
        if (cleanRel == null) {
            return new FileDiffResult(relativePath == null ? "" : relativePath, false, false, 0, 0, "",
                    List.of(), "Unsafe or missing relative file path.");
        }
        String proposed = normalizeNewlines(proposedContent == null ? "" : proposedContent);
        boolean exists = false;
        String original = "";

        if (workspaceRoot != null && !workspaceRoot.isBlank()) {
            try {
                Path root = resolveRealWorkspaceRoot(workspaceRoot);
                Path target = resolveSafeRelativeTarget(root, cleanRel);
                if (Files.isRegularFile(target) && !Files.isSymbolicLink(target)) {
                    if (isSecretFileName(target.getFileName().toString())) {
                        return new FileDiffResult(cleanRel, true, false, 0, 0, "", List.of(),
                                "Refusing to diff or overwrite sensitive secret file: " + cleanRel);
                    }
                    exists = true;
                    original = normalizeNewlines(Files.readString(target, StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                return new FileDiffResult(cleanRel, false, false, 0, 0, "", List.of(), e.getMessage());
            }
        }

        if (exists && original.equals(proposed)) {
            return new FileDiffResult(cleanRel, true, true, 0, 0,
                    "--- a/" + cleanRel + "\n+++ b/" + cleanRel + "\n(No changes — identical to workspace file)",
                    List.of(), null);
        }

        String[] oldLines = exists && !original.isEmpty() ? splitKeepTrailing(original) : new String[0];
        String[] newLines = !proposed.isEmpty() ? splitKeepTrailing(proposed) : new String[0];
        return buildStructuredDiff(cleanRel, exists, oldLines, newLines);
    }

    public synchronized ApplyOutcome applyChanges(String workspaceRoot, List<FileWriteRequest> requests) {
        return applyChanges(workspaceRoot, requests, false);
    }

    public synchronized ApplyOutcome applyChanges(
            String workspaceRoot,
            List<FileWriteRequest> requests,
            boolean allowProtectedConfigPaths
    ) {
        if (requests == null || requests.isEmpty()) {
            return new ApplyOutcome(false, List.of(), undoStack.size(), "No file changes selected to apply.");
        }
        Path root;
        try {
            root = resolveRealWorkspaceRoot(workspaceRoot);
        } catch (IOException e) {
            return new ApplyOutcome(false, List.of(), undoStack.size(), e.getMessage());
        }

        record ValidatedTarget(String relPath, Path path, String content, boolean delete) {
        }
        List<ValidatedTarget> targets = new ArrayList<>();
        String userHome = System.getProperty("user.home", "");

        for (FileWriteRequest req : requests) {
            if (req == null) continue;
            String cleanRel = sanitizeRelativePath(req.relativePath());
            if (cleanRel == null) {
                return new ApplyOutcome(false, List.of(), undoStack.size(),
                        "Blocked unsafe relative path: " + req.relativePath());
            }
            String lowerRel = cleanRel.toLowerCase(java.util.Locale.ROOT);
            // Always block .git internals and secret/key files even if protected config override is granted
            if (lowerRel.equals(".git") || lowerRel.startsWith(".git/")) {
                return new ApplyOutcome(false, List.of(), undoStack.size(),
                        "Refusing to write inside protected Git metadata directory: " + cleanRel);
            }
            try {
                Path target = resolveSafeRelativeTarget(root, cleanRel);
                if (isSecretFileName(target.getFileName().toString())
                        || WorkspacePathService.isRestrictedSystemOrSecretPath(target, userHome)) {
                    return new ApplyOutcome(false, List.of(), undoStack.size(),
                            "Refusing to write sensitive/restricted path: " + cleanRel);
                }
                if (!allowProtectedConfigPaths
                        && io.github.obelisk121.trimodel.orchestration.WorkspaceTestVerifier.isProtectedRepoExecutionPath(cleanRel)) {
                    return new ApplyOutcome(false, List.of(), undoStack.size(),
                            "Blocked edit to protected project configuration path (" + cleanRel
                                    + "). Review manually before modifying .claude/, .mcp.json, .idea/, .vscode/, or .github/workflows/.");
                }
                if (Files.exists(target) && Files.isDirectory(target)) {
                    return new ApplyOutcome(false, List.of(), undoStack.size(),
                            "Target path is an existing directory: " + cleanRel);
                }
                targets.add(new ValidatedTarget(cleanRel, target, req.content() == null ? "" : req.content(), req.delete()));
            } catch (IOException e) {
                return new ApplyOutcome(false, List.of(), undoStack.size(), e.getMessage());
            }
        }

        List<FileBackup> backups = new ArrayList<>();
        List<String> applied = new ArrayList<>();
        List<SshMountService.RemoteWriteItem> remoteWrites = new ArrayList<>();
        try {
            for (ValidatedTarget t : targets) {
                boolean existed = Files.isRegularFile(t.path());
                byte[] prev = existed ? Files.readAllBytes(t.path()) : null;
                backups.add(new FileBackup(t.path(), existed, prev, t.relPath()));

                if (t.delete()) {
                    Files.deleteIfExists(t.path());
                    applied.add(t.relPath());
                    remoteWrites.add(new SshMountService.RemoteWriteItem(t.relPath(), null, true));
                } else {
                    Path parent = t.path().getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    byte[] newBytes = t.content().getBytes(StandardCharsets.UTF_8);
                    Files.write(t.path(), newBytes);
                    applied.add(t.relPath());
                    remoteWrites.add(new SshMountService.RemoteWriteItem(t.relPath(), newBytes, false));
                }
            }
            if (sshMountService != null && sshMountService.isMountedWorkspace(root.toString())) {
                sshMountService.pushChangesToRemoteIfMirrored(root.toString(), remoteWrites);
            }
            while (undoStack.size() >= MAX_UNDO_BATCHES) {
                undoStack.removeLast();
            }
            undoStack.push(new UndoBatch(Instant.now(), root.toString(), backups));
            return new ApplyOutcome(true, applied, undoStack.size(), null);
        } catch (IOException e) {
            // Roll back any partial writes from this batch automatically
            for (int i = backups.size() - 1; i >= 0; i--) {
                FileBackup b = backups.get(i);
                try {
                    if (b.existedBefore() && b.previousBytes() != null) {
                        Files.write(b.targetPath(), b.previousBytes());
                    } else if (!b.existedBefore()) {
                        Files.deleteIfExists(b.targetPath());
                    }
                } catch (IOException ignored) {
                }
            }
            return new ApplyOutcome(false, List.of(), undoStack.size(), "Failed to write files (rolled back): " + e.getMessage());
        }
    }

    public synchronized UndoOutcome undoLastApply() {
        if (undoStack.isEmpty()) {
            return new UndoOutcome(false, List.of(), 0, "Nothing to undo.");
        }
        UndoBatch batch = undoStack.pop();
        List<String> restored = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<SshMountService.RemoteWriteItem> remoteUndos = new ArrayList<>();

        for (int i = batch.backups().size() - 1; i >= 0; i--) {
            FileBackup b = batch.backups().get(i);
            try {
                if (b.existedBefore() && b.previousBytes() != null) {
                    Path parent = b.targetPath().getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    Files.write(b.targetPath(), b.previousBytes());
                    restored.add(b.relativePath() + " (restored)");
                    remoteUndos.add(new SshMountService.RemoteWriteItem(b.relativePath(), b.previousBytes(), false));
                } else {
                    Files.deleteIfExists(b.targetPath());
                    restored.add(b.relativePath() + " (removed new file)");
                    remoteUndos.add(new SshMountService.RemoteWriteItem(b.relativePath(), null, true));
                }
            } catch (IOException e) {
                errors.add(b.relativePath() + ": " + e.getMessage());
            }
        }
        if (errors.isEmpty() && sshMountService != null && sshMountService.isMountedWorkspace(batch.workspaceRoot())) {
            try {
                sshMountService.pushChangesToRemoteIfMirrored(batch.workspaceRoot(), remoteUndos);
            } catch (IOException e) {
                errors.add("Remote SSH undo sync failed: " + e.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            return new UndoOutcome(false, restored, undoStack.size(), String.join("; ", errors));
        }
        return new UndoOutcome(true, restored, undoStack.size(), null);
    }

    public static FileDiffResult computeContentDiff(
            String relativePath,
            boolean existedBefore,
            String baselineContent,
            String proposedContent
    ) {
        String cleanRel = sanitizeRelativePath(relativePath);
        if (cleanRel == null) {
            return new FileDiffResult(relativePath == null ? "" : relativePath, existedBefore, false, 0, 0, "",
                    List.of(), "Unsafe or missing relative file path.");
        }
        String original = normalizeNewlines(baselineContent == null ? "" : baselineContent);
        String proposed = normalizeNewlines(proposedContent == null ? "" : proposedContent);
        if (existedBefore && original.equals(proposed)) {
            return new FileDiffResult(cleanRel, true, true, 0, 0,
                    "--- a/" + cleanRel + "\n+++ b/" + cleanRel + "\n(No changes — identical to baseline)",
                    List.of(), null);
        }
        String[] oldLines = existedBefore && !original.isEmpty() ? splitKeepTrailing(original) : new String[0];
        String[] newLines = !proposed.isEmpty() ? splitKeepTrailing(proposed) : new String[0];
        return buildStructuredDiff(cleanRel, existedBefore, oldLines, newLines);
    }

    public static boolean isSensitiveOrBinaryPath(Path file) {
        if (file == null) return true;
        if (Files.isRegularFile(file)) {
            return isSecretOrBinaryFile(file);
        }
        String name = file.getFileName() != null ? file.getFileName().toString() : "";
        if (isSecretFileName(name)) {
            return true;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        return dot >= 0 && BINARY_EXTS.contains(lower.substring(dot));
    }

    private static FileDiffResult buildStructuredDiff(
            String relPath,
            boolean existsOnDisk,
            String[] oldLines,
            String[] newLines
    ) {
        int m = oldLines.length;
        int n = newLines.length;

        List<DiffLine> rawOps = new ArrayList<>();
        if ((long) m * (long) n <= 1_600_000L && m <= MAX_DIFF_LINES && n <= MAX_DIFF_LINES) {
            int[][] dp = new int[m + 1][n + 1];
            for (int i = m - 1; i >= 0; i--) {
                for (int j = n - 1; j >= 0; j--) {
                    if (oldLines[i].equals(newLines[j])) {
                        dp[i][j] = dp[i + 1][j + 1] + 1;
                    } else {
                        dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                    }
                }
            }
            int i = 0;
            int j = 0;
            while (i < m && j < n) {
                if (oldLines[i].equals(newLines[j])) {
                    rawOps.add(new DiffLine("ctx", i + 1, j + 1, oldLines[i]));
                    i++;
                    j++;
                } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                    rawOps.add(new DiffLine("del", i + 1, 0, oldLines[i]));
                    i++;
                } else {
                    rawOps.add(new DiffLine("add", 0, j + 1, newLines[j]));
                    j++;
                }
            }
            while (i < m) {
                rawOps.add(new DiffLine("del", i + 1, 0, oldLines[i]));
                i++;
            }
            while (j < n) {
                rawOps.add(new DiffLine("add", 0, j + 1, newLines[j]));
                j++;
            }
        } else {
            // Large-file linear prefix/suffix fallback
            int prefix = 0;
            while (prefix < m && prefix < n && oldLines[prefix].equals(newLines[prefix])) {
                rawOps.add(new DiffLine("ctx", prefix + 1, prefix + 1, oldLines[prefix]));
                prefix++;
            }
            int oldEnd = m - 1;
            int newEnd = n - 1;
            while (oldEnd >= prefix && newEnd >= prefix && oldLines[oldEnd].equals(newLines[newEnd])) {
                oldEnd--;
                newEnd--;
            }
            for (int i = prefix; i <= oldEnd; i++) {
                rawOps.add(new DiffLine("del", i + 1, 0, oldLines[i]));
            }
            for (int j = prefix; j <= newEnd; j++) {
                rawOps.add(new DiffLine("add", 0, j + 1, newLines[j]));
            }
            for (int k = 1; oldEnd + k < m && newEnd + k < n; k++) {
                rawOps.add(new DiffLine("ctx", oldEnd + k + 1, newEnd + k + 1, oldLines[oldEnd + k]));
            }
        }

        int added = 0;
        int removed = 0;
        boolean[] keep = new boolean[rawOps.size()];
        int contextRadius = 3;
        for (int idx = 0; idx < rawOps.size(); idx++) {
            String t = rawOps.get(idx).type();
            if ("add".equals(t)) added++;
            if ("del".equals(t)) removed++;
            if (!"ctx".equals(t)) {
                int from = Math.max(0, idx - contextRadius);
                int to = Math.min(rawOps.size() - 1, idx + contextRadius);
                for (int c = from; c <= to; c++) {
                    keep[c] = true;
                }
            }
        }

        List<DiffLine> compactLines = new ArrayList<>();
        StringBuilder unified = new StringBuilder();
        unified.append("--- ").append(existsOnDisk ? "a/" + relPath : "/dev/null").append("\n");
        unified.append("+++ b/").append(relPath).append("\n");

        boolean inGap = false;
        for (int idx = 0; idx < rawOps.size(); idx++) {
            if (!keep[idx]) {
                inGap = true;
                continue;
            }
            DiffLine dl = rawOps.get(idx);
            if (inGap || compactLines.isEmpty()) {
                String hdr = "@@ line " + (dl.oldLine() > 0 ? dl.oldLine() : dl.newLine()) + " @@";
                compactLines.add(new DiffLine("hunk", 0, 0, hdr));
                unified.append(hdr).append("\n");
                inGap = false;
            }
            compactLines.add(dl);
            char prefix = "add".equals(dl.type()) ? '+' : ("del".equals(dl.type()) ? '-' : ' ');
            unified.append(prefix).append(dl.text()).append("\n");
        }

        return new FileDiffResult(relPath, existsOnDisk, false, added, removed, unified.toString(), compactLines, null);
    }

    public static String sanitizeRelativePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String p = rawPath.trim().replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        if (p.isEmpty() || p.startsWith("/") || p.startsWith("~") || p.contains("\0")) {
            return null;
        }
        if (p.length() >= 2 && Character.isLetter(p.charAt(0)) && p.charAt(1) == ':') {
            return null;
        }
        String[] parts = p.split("/");
        List<String> cleanParts = new ArrayList<>();
        for (String seg : parts) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                return null;
            }
            cleanParts.add(seg);
        }
        return cleanParts.isEmpty() ? null : String.join("/", cleanParts);
    }

    private static Path resolveSafeRelativeTarget(Path realWorkspaceRoot, String relativePath) throws IOException {
        String cleanRel = sanitizeRelativePath(relativePath);
        if (cleanRel == null) {
            throw new IOException("Unsafe relative path rejected: " + relativePath);
        }
        Path candidate = realWorkspaceRoot.resolve(cleanRel).normalize();
        if (!candidate.startsWith(realWorkspaceRoot)) {
            throw new IOException("Path escapes workspace boundary: " + relativePath);
        }
        // Verify no existing ancestor inside workspace is a symlink escaping root
        Path cur = realWorkspaceRoot;
        for (Path part : realWorkspaceRoot.relativize(candidate)) {
            cur = cur.resolve(part);
            if (Files.exists(cur) && Files.isSymbolicLink(cur)) {
                throw new IOException("Refusing to traverse symbolic link inside workspace: " + relativePath);
            }
        }
        return candidate;
    }

    private static Path expandHome(String raw, String userHome) {
        if (raw.startsWith("~") && !userHome.isBlank()) {
            String rest = raw.substring(1);
            while (rest.startsWith("/") || rest.startsWith("\\")) {
                rest = rest.substring(1);
            }
            return rest.isEmpty()
                    ? Path.of(userHome).toAbsolutePath().normalize()
                    : Path.of(userHome, rest).toAbsolutePath().normalize();
        }
        return Path.of(raw).toAbsolutePath().normalize();
    }

    private static boolean isSecretOrBinaryFile(Path file) {
        String name = file.getFileName() != null ? file.getFileName().toString() : "";
        if (isSecretFileName(name)) {
            return true;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot >= 0 && BINARY_EXTS.contains(lower.substring(dot))) {
            return true;
        }
        try (InputStream is = Files.newInputStream(file)) {
            byte[] buf = is.readNBytes(512);
            for (byte b : buf) {
                if (b == 0) return true;
            }
        } catch (IOException e) {
            return true;
        }
        return false;
    }

    private static boolean isSecretFileName(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (".env.example".equals(lower) || ".env.sample".equals(lower) || ".env.template".equals(lower)) {
            return false;
        }
        if (".env".equals(lower) || lower.startsWith(".env.")) {
            return true;
        }
        if (lower.endsWith(".pem") || lower.endsWith(".key") || lower.endsWith(".p12")
                || lower.endsWith(".pfx") || lower.endsWith(".jks") || lower.endsWith(".keystore")) {
            return true;
        }
        if (lower.startsWith("id_rsa") || lower.startsWith("id_ed25519") || lower.startsWith("id_ecdsa")) {
            return true;
        }
        return ".netrc".equals(lower) || ".npmrc".equals(lower) || ".pypirc".equals(lower)
                || lower.contains("credentials.json") || lower.contains("service-account");
    }

    private static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String[] splitKeepTrailing(String text) {
        String trimmed = text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
        return trimmed.isEmpty() ? new String[0] : trimmed.split("\n", -1);
    }
}

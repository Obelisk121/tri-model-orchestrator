package io.github.obelisk121.trimodel.ide;

import io.github.obelisk121.trimodel.model.ContextAttachment;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects local filesystem paths referenced in prompts, enforces system/credential boundary guards,
 * resolves enclosing repository roots, checks workspace path authorization coverage, and builds
 * secret-safe bounded directory snapshots for Audit, Bug Fix, and REST API models.
 */
public final class WorkspacePathService {

    public static final int DEFAULT_MAX_SNAPSHOT_FILES = 20;
    public static final int DEFAULT_MAX_SNAPSHOT_TOTAL_CHARS = 120_000;
    private static final int MAX_SINGLE_SNAPSHOT_FILE_CHARS = 32_000;
    private static final int MAX_TREE_ENTRIES = 160;
    private static final int MAX_WALK_DEPTH = 8;
    private static final int MAX_DISCOVERED_FILES = 400;

    private static final Pattern QUOTED_OR_BACKTICK_PATTERN = Pattern.compile(
            "\"([^\"\\r\\n]{2,400})\"|'([^'\\r\\n]{2,400})'|`([^`\\r\\n]{2,400})`");
    private static final Pattern FILE_URI_PATTERN = Pattern.compile("file://[^\\s\"'<>`()\\[\\]{}]+");
    private static final Pattern UNQUOTED_PATH_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_:/.-])(?:~[\\\\/][^\\s\"'<>`()\\[\\]{}]+|/(?:[A-Za-z0-9._+@~-]+/)+[A-Za-z0-9._+@~-]+/?|[A-Za-z]:[\\\\/][^\\s\"'<>`()\\[\\]{}|*?]+)");
    private static final Pattern TRAILING_LINE_COL_PATTERN = Pattern.compile(":\\d+(?::\\d+)?$");

    private static final Set<String> REPO_MARKERS = Set.of(
            ".git", "pyproject.toml", "setup.py", "package.json", "Cargo.toml",
            "go.mod", "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
            "settings.gradle.kts", "CMakeLists.txt", "Makefile", "composer.json", "Gemfile"
    );

    private static final Set<String> SKIP_DIRS = Set.of(
            ".git", ".hg", ".svn", ".idea", ".vscode", ".gradle", ".mvn",
            "node_modules", ".venv", "venv", "env", "__pycache__",
            ".mypy_cache", ".pytest_cache", ".ruff_cache", ".tox", ".nox",
            "build", "dist", "out", "target", ".next", ".nuxt", ".turbo",
            "coverage", "htmlcov", "vendor", "Pods", ".terraform"
    );

    private static final Set<String> LOCK_AND_NOISE_FILES = Set.of(
            "package-lock.json", "pnpm-lock.yaml", "yarn.lock", "bun.lockb", "bun.lock",
            "poetry.lock", "uv.lock", "pipfile.lock", "cargo.lock", "podfile.lock",
            "composer.lock", "gemfile.lock", "go.sum", ".ds_store"
    );

    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "gif", "webp", "ico", "bmp", "tiff", "pdf",
            "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "war", "whl",
            "so", "dylib", "dll", "exe", "bin", "o", "a", "class", "pyc", "pyo", "pyd",
            "wasm", "mp3", "mp4", "mov", "avi", "wav", "ogg", "ttf", "otf", "woff", "woff2",
            "eot", "sqlite", "sqlite3", "db", "parquet", "feather", "npy", "npz", "pt", "pth", "onnx"
    );

    private static final Set<String> SENSITIVE_HOME_SUBDIRS = Set.of(
            ".ssh", ".aws", ".gnupg", ".kube", ".docker", ".npm", ".pypirc",
            ".netrc", ".claude", ".codex", ".gemini", ".antigravity", ".password-store"
    );

    private static final Set<String> CONTAINER_ROOT_DIRS = Set.of(
            "/", "/users", "/home", "/opt", "/var", "/private", "/private/var",
            "/tmp", "/private/tmp", "/volumes", "/mnt", "/media", "/srv", "/opt/repo"
    );

    public record DetectedPathTarget(
            String rawMention,
            String canonicalPath,
            String workspaceDirectory,
            boolean isDirectory,
            String summary
    ) {
    }

    public record DirectorySnapshot(
            String rootPath,
            String treeMarkdown,
            List<ContextAttachment> attachments,
            int totalFilesDiscovered,
            boolean truncated
    ) {
    }

    private WorkspacePathService() {
    }

    public static List<DetectedPathTarget> detectPromptPaths(String promptText) {
        return detectPromptPaths(promptText, System.getProperty("user.home", ""));
    }

    /**
     * Scans prompt text for existing local directory/file paths that are safe to offer for user authorization.
     */
    public static List<DetectedPathTarget> detectPromptPaths(String promptText, String homeDir) {
        if (promptText == null || promptText.isBlank()) {
            return List.of();
        }
        record OffsetCandidate(int offset, String raw) {}
        List<OffsetCandidate> rawCandidates = new ArrayList<>();

        Matcher uriMatcher = FILE_URI_PATTERN.matcher(promptText);
        while (uriMatcher.find()) {
            rawCandidates.add(new OffsetCandidate(uriMatcher.start(), uriMatcher.group()));
        }

        Matcher quotedMatcher = QUOTED_OR_BACKTICK_PATTERN.matcher(promptText);
        while (quotedMatcher.find()) {
            for (int g = 1; g <= 3; g++) {
                String val = quotedMatcher.group(g);
                if (val != null && looksLikeLocalPathToken(val)) {
                    rawCandidates.add(new OffsetCandidate(quotedMatcher.start(g), val));
                }
            }
        }

        Matcher unquotedMatcher = UNQUOTED_PATH_PATTERN.matcher(promptText);
        while (unquotedMatcher.find()) {
            rawCandidates.add(new OffsetCandidate(unquotedMatcher.start(), unquotedMatcher.group()));
        }

        rawCandidates.sort(Comparator.comparingInt(OffsetCandidate::offset));

        Map<String, DetectedPathTarget> deduplicated = new LinkedHashMap<>();
        for (OffsetCandidate cand : rawCandidates) {
            String raw = cand.raw();
            Path resolved = resolveExistingLocalPath(raw, homeDir);
            if (resolved == null) {
                continue;
            }
            String canonical = canonicalizePath(resolved);
            if (deduplicated.containsKey(canonical)) {
                continue;
            }
            if (isRestrictedSystemOrSecretPath(resolved, homeDir)) {
                continue;
            }
            boolean isDir = Files.isDirectory(resolved);
            if (!isDir && !Files.isRegularFile(resolved)) {
                continue;
            }
            if (!isDir && isSensitiveSecretFile(resolved)) {
                continue;
            }

            Path workspaceRoot = isDir ? resolved : resolveEnclosingWorkspaceRoot(resolved, homeDir);
            if (workspaceRoot == null || isRestrictedSystemOrSecretPath(workspaceRoot, homeDir)) {
                continue;
            }
            String workspaceCanonical = canonicalizePath(workspaceRoot);
            String summary = describeTarget(resolved, isDir, workspaceCanonical);
            deduplicated.put(canonical, new DetectedPathTarget(
                    cleanRawToken(raw),
                    canonical,
                    workspaceCanonical,
                    isDir,
                    summary
            ));
        }

        return new ArrayList<>(deduplicated.values());
    }

    /**
     * Returns true if {@code candidatePath} is equal to or nested inside at least one directory in {@code authorizedDirs}.
     */
    public static boolean isPathCoveredBy(String candidatePath, Collection<String> authorizedDirs) {
        if (candidatePath == null || candidatePath.isBlank() || authorizedDirs == null || authorizedDirs.isEmpty()) {
            return false;
        }
        Path candidate;
        try {
            candidate = toCanonicalNioPath(Path.of(candidatePath.trim()));
        } catch (InvalidPathException e) {
            return false;
        }
        for (String rawAuth : authorizedDirs) {
            if (rawAuth == null || rawAuth.isBlank()) continue;
            try {
                Path authPath = toCanonicalNioPath(Path.of(rawAuth.trim()));
                if (candidate.startsWith(authPath)) {
                    return true;
                }
            } catch (InvalidPathException ignored) {
            }
        }
        return false;
    }

    /**
     * Resolves the nearest enclosing repository/project root for a file (or its parent directory if no repo marker exists),
     * stopping before container directories such as $HOME, /opt, /Users, or /.
     */
    public static Path resolveEnclosingWorkspaceRoot(Path fileOrDir, String homeDir) {
        if (fileOrDir == null) return null;
        Path normalized = toCanonicalNioPath(fileOrDir);
        Path startDir = Files.isDirectory(normalized) ? normalized : normalized.getParent();
        if (startDir == null) return null;

        Path homePath = parseOptionalPath(homeDir);
        Path cursor = startDir;
        while (cursor != null) {
            if (isContainerRoot(cursor, homePath) || isRestrictedSystemOrSecretPath(cursor, homeDir)) {
                break;
            }
            for (String marker : REPO_MARKERS) {
                if (Files.exists(cursor.resolve(marker))) {
                    return cursor;
                }
            }
            cursor = cursor.getParent();
        }
        return startDir;
    }

    /**
     * Rejects OS system directories, package caches, root containers, and sensitive credential paths.
     */
    public static boolean isRestrictedSystemOrSecretPath(Path path, String homeDir) {
        if (path == null) return true;
        Path norm = toCanonicalNioPath(path);
        if (norm.getNameCount() == 0) {
            return true; // Filesystem root (/ or C:\)
        }

        String unix = norm.toString().replace('\\', '/');
        String lower = unix.toLowerCase(Locale.ROOT);
        while (lower.length() > 1 && lower.endsWith("/")) {
            lower = lower.substring(0, lower.length() - 1);
        }

        if (CONTAINER_ROOT_DIRS.contains(lower)) {
            return true;
        }
        if (lower.matches("^[a-z]:$")) {
            return true;
        }

        // System, OS, & toolchain prefixes
        List<String> blockedPrefixes = List.of(
                "/dev/", "/proc/", "/sys/", "/etc/", "/private/etc/",
                "/bin/", "/sbin/", "/usr/", "/lib/", "/lib64/",
                "/system/", "/library/", "/applications/",
                "/opt/homebrew/", "/opt/local/", "/nix/", "/snap/",
                "c:/windows/", "c:/program files/", "c:/program files (x86)/", "c:/programdata/"
        );
        for (String prefix : blockedPrefixes) {
            String trimmedPrefix = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
            if (lower.equals(trimmedPrefix) || lower.startsWith(prefix)) {
                return true;
            }
        }

        // Runtime / third-party dependency caches often seen in stack traces
        List<String> cacheSegments = List.of(
                "/site-packages/", "/dist-packages/", "/node_modules/",
                "/.venv/", "/venv/", "/.pyenv/", "/.nvm/", "/.fnm/",
                "/.cargo/registry/", "/.gradle/caches/", "/.m2/repository/"
        );
        String padded = lower + "/";
        for (String seg : cacheSegments) {
            if (padded.contains(seg)) {
                return true;
            }
        }

        Path homePath = parseOptionalPath(homeDir);
        if (homePath != null) {
            if (norm.equals(homePath)) {
                // Never authorize the entire user home directory recursively
                return true;
            }
            if (norm.startsWith(homePath) && norm.getNameCount() > homePath.getNameCount()) {
                String firstRel = norm.getName(homePath.getNameCount()).toString().toLowerCase(Locale.ROOT);
                if (SENSITIVE_HOME_SUBDIRS.contains(firstRel)) {
                    return true;
                }
                if (".config".equals(firstRel) && norm.getNameCount() > homePath.getNameCount() + 1) {
                    String secondRel = norm.getName(homePath.getNameCount() + 1).toString().toLowerCase(Locale.ROOT);
                    if (Set.of("gcloud", "gh", "hub", "1password", "op").contains(secondRel)) {
                        return true;
                    }
                }
                if ("library".equals(firstRel) && norm.getNameCount() > homePath.getNameCount() + 1) {
                    String secondRel = norm.getName(homePath.getNameCount() + 1).toString().toLowerCase(Locale.ROOT);
                    if ("keychains".equals(secondRel)) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    public static boolean isSensitiveSecretFile(Path file) {
        if (file == null) return false;
        String name = file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.isEmpty()) return false;

        // Safe templates are allowed
        if (name.equals(".env.example") || name.equals(".env.sample") || name.equals(".env.template")) {
            return false;
        }
        if (name.equals(".env") || name.startsWith(".env.")) {
            return true;
        }
        if (name.endsWith(".pem") || name.endsWith(".key") || name.endsWith(".p12")
                || name.endsWith(".pfx") || name.endsWith(".jks") || name.endsWith(".keystore")
                || name.endsWith(".kdbx")) {
            return true;
        }
        if (name.startsWith("id_rsa") || name.startsWith("id_ed25519") || name.startsWith("id_ecdsa")
                || name.startsWith("id_dsa")) {
            return true;
        }
        return name.equals(".netrc") || name.equals(".npmrc") || name.equals(".pypirc")
                || name.contains("credentials.json") || name.contains("service-account")
                || name.contains("client_secret");
    }

    /**
     * Collects a bounded, secret-safe workspace snapshot (directory tree + prioritized source files)
     * so REST API models and zero-attachment folder runs receive immediate code context.
     */
    public static DirectorySnapshot collectDirectorySnapshot(
            Path rootDir,
            int maxFilesToAttach,
            int maxTotalChars
    ) {
        if (rootDir == null || !Files.isDirectory(rootDir)) {
            return new DirectorySnapshot("", "", List.of(), 0, false);
        }
        Path canonicalRoot = toCanonicalNioPath(rootDir);
        int fileLimit = maxFilesToAttach <= 0 ? DEFAULT_MAX_SNAPSHOT_FILES : maxFilesToAttach;
        int charBudget = maxTotalChars <= 0 ? DEFAULT_MAX_SNAPSHOT_TOTAL_CHARS : maxTotalChars;

        List<Path> discovered = new ArrayList<>();
        boolean[] walkTruncated = new boolean[]{false};

        try {
            Files.walkFileTree(canonicalRoot, Set.of(), MAX_WALK_DEPTH, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(canonicalRoot)) {
                        String dirName = dir.getFileName() == null ? "" : dir.getFileName().toString();
                        if (SKIP_DIRS.contains(dirName) || SKIP_DIRS.contains(dirName.toLowerCase(Locale.ROOT))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (dirName.startsWith(".") && !dirName.equals(".github")) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (isSensitiveSecretFile(file) || isBinaryOrNoiseFile(file, attrs.size())) {
                        return FileVisitResult.CONTINUE;
                    }
                    discovered.add(file);
                    if (discovered.size() >= MAX_DISCOVERED_FILES) {
                        walkTruncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }

        discovered.sort(Comparator.comparing((Path p) -> canonicalRoot.relativize(p).toString().replace('\\', '/')));

        StringBuilder tree = new StringBuilder();
        if (!discovered.isEmpty()) {
            tree.append("### Workspace Tree (`").append(canonicalRoot.getFileName() != null
                    ? canonicalRoot.getFileName() : canonicalRoot).append("`)\n```\n");
            int count = Math.min(MAX_TREE_ENTRIES, discovered.size());
            for (int i = 0; i < count; i++) {
                tree.append(canonicalRoot.relativize(discovered.get(i)).toString().replace('\\', '/')).append("\n");
            }
            if (discovered.size() > count || walkTruncated[0]) {
                tree.append("... (+").append(Math.max(1, discovered.size() - count)).append(" more files)\n");
            }
            tree.append("```\n");
        }

        // Prioritize build/project manifests and core source code over docs/configs
        List<Path> prioritized = new ArrayList<>(discovered);
        prioritized.sort(Comparator
                .comparingInt((Path p) -> filePriorityScore(canonicalRoot.relativize(p)))
                .thenComparingInt(p -> canonicalRoot.relativize(p).getNameCount())
                .thenComparing(p -> canonicalRoot.relativize(p).toString()));

        List<ContextAttachment> attachments = new ArrayList<>();
        int usedChars = 0;
        boolean budgetTruncated = walkTruncated[0];

        for (Path file : prioritized) {
            if (attachments.size() >= fileLimit || usedChars >= charBudget) {
                budgetTruncated = true;
                break;
            }
            ContextAttachment att = readLocalFileAttachment(file, canonicalRoot,
                    Math.min(MAX_SINGLE_SNAPSHOT_FILE_CHARS, charBudget - usedChars));
            if (att != null && !att.content().isBlank()) {
                attachments.add(att);
                usedChars += att.content().length();
            }
        }

        return new DirectorySnapshot(
                canonicalRoot.toString(),
                tree.toString(),
                attachments,
                discovered.size(),
                budgetTruncated
        );
    }

    public static ContextAttachment readLocalFileAttachment(Path file, Path workspaceRoot, int maxChars) {
        if (file == null || !Files.isRegularFile(file) || isSensitiveSecretFile(file)) {
            return null;
        }
        try {
            long size = Files.size(file);
            if (size > 2_000_000 || isLikelyBinaryContent(file)) {
                return null;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int limit = maxChars <= 0 ? 120_000 : maxChars;
            if (text.length() > limit) {
                text = text.substring(0, limit) + "\n# [truncated due to snapshot budget]\n";
            }
            int lines = text.isEmpty() ? 0 : text.split("\n", -1).length;
            String relPath;
            if (workspaceRoot != null && toCanonicalNioPath(file).startsWith(toCanonicalNioPath(workspaceRoot))) {
                relPath = toCanonicalNioPath(workspaceRoot).relativize(toCanonicalNioPath(file))
                        .toString().replace('\\', '/');
            } else {
                relPath = file.getFileName() != null ? file.getFileName().toString() : file.toString();
            }
            return new ContextAttachment(relPath, detectLanguageByPath(file), text, false, 1, lines, List.of());
        } catch (Exception e) {
            return null;
        }
    }

    public static String canonicalizePath(Path path) {
        return toCanonicalNioPath(path).toString();
    }

    public static String canonicalizePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return "";
        try {
            return toCanonicalNioPath(Path.of(rawPath.trim())).toString();
        } catch (InvalidPathException e) {
            return rawPath.trim();
        }
    }

    private static Path toCanonicalNioPath(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    private static boolean isContainerRoot(Path dir, Path homePath) {
        if (dir.getNameCount() == 0) return true;
        if (homePath != null && dir.equals(homePath)) return true;
        String lower = dir.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (lower.length() > 1 && lower.endsWith("/")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        return CONTAINER_ROOT_DIRS.contains(lower);
    }

    private static Path parseOptionalPath(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return toCanonicalNioPath(Path.of(raw.trim()));
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static boolean looksLikeLocalPathToken(String token) {
        if (token == null) return false;
        String t = token.trim();
        if (t.startsWith("http://") || t.startsWith("https://")) return false;
        return t.startsWith("/") || t.startsWith("~/") || t.startsWith("~\\")
                || t.startsWith("file://") || t.matches("^[A-Za-z]:[\\\\/].+");
    }

    private static String cleanRawToken(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        while (!t.isEmpty()) {
            char first = t.charAt(0);
            if (first == '"' || first == '\'' || first == '`' || first == '(' || first == '[') {
                t = t.substring(1).trim();
            } else {
                break;
            }
        }
        while (!t.isEmpty()) {
            char last = t.charAt(t.length() - 1);
            if (last == '"' || last == '\'' || last == '`' || last == '.' || last == ','
                    || last == ';' || last == ')' || last == ']' || last == '?' || last == '!') {
                t = t.substring(0, t.length() - 1).trim();
            } else {
                break;
            }
        }
        return t;
    }

    private static Path resolveExistingLocalPath(String rawCandidate, String homeDir) {
        String cleaned = cleanRawToken(rawCandidate);
        if (cleaned.isEmpty() || cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
            return null;
        }
        if (cleaned.startsWith("file://")) {
            try {
                Path fromUri = Path.of(URI.create(cleaned));
                if (Files.exists(fromUri)) {
                    return toCanonicalNioPath(fromUri);
                }
            } catch (Exception ignored) {
                cleaned = cleaned.substring("file://".length());
            }
        }
        if ((cleaned.startsWith("~/") || cleaned.startsWith("~\\")) && homeDir != null && !homeDir.isBlank()) {
            String sep = cleaned.charAt(1) == '\\' ? "\\" : "/";
            String rest = cleaned.substring(2);
            cleaned = homeDir.endsWith(sep) ? homeDir + rest : homeDir + File.separator + rest;
        }

        // Try direct candidate first, then strip optional trailing :line[:col] suffix
        List<String> attempts = new ArrayList<>();
        attempts.add(cleaned);
        Matcher lineSuffix = TRAILING_LINE_COL_PATTERN.matcher(cleaned);
        if (lineSuffix.find()) {
            attempts.add(cleaned.substring(0, lineSuffix.start()));
        }
        if (cleaned.endsWith(":")) {
            attempts.add(cleaned.substring(0, cleaned.length() - 1));
        }

        for (String attempt : attempts) {
            if (attempt.isBlank()) continue;
            try {
                Path p = Path.of(attempt);
                if (!p.isAbsolute()) continue;
                if (Files.exists(p)) {
                    return toCanonicalNioPath(p);
                }
            } catch (InvalidPathException ignored) {
            }
        }
        return null;
    }

    private static String describeTarget(Path resolved, boolean isDir, String workspaceRoot) {
        if (isDir) {
            int sourceCount = countApproxSourceFiles(resolved, 200);
            return sourceCount > 0
                    ? "Directory (" + (sourceCount >= 200 ? "200+" : sourceCount) + " source files)"
                    : "Directory";
        }
        try {
            long lines = Files.lines(resolved, StandardCharsets.UTF_8).limit(10_000).count();
            return "File (" + (lines >= 10_000 ? "10000+" : lines) + " lines) — workspace: " + workspaceRoot;
        } catch (Exception e) {
            return "File — workspace: " + workspaceRoot;
        }
    }

    private static int countApproxSourceFiles(Path dir, int cap) {
        int[] count = new int[]{0};
        try {
            Files.walkFileTree(dir, Set.of(), 5, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                    if (!d.equals(dir)) {
                        String name = d.getFileName() == null ? "" : d.getFileName().toString();
                        if (SKIP_DIRS.contains(name) || name.startsWith(".")) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && !isSensitiveSecretFile(file) && !isBinaryOrNoiseFile(file, attrs.size())) {
                        count[0]++;
                        if (count[0] >= cap) {
                            return FileVisitResult.TERMINATE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
        return count[0];
    }

    private static boolean isBinaryOrNoiseFile(Path file, long sizeBytes) {
        if (sizeBytes > 1_000_000) {
            return true;
        }
        String name = file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (LOCK_AND_NOISE_FILES.contains(name) || name.endsWith(".min.js") || name.endsWith(".min.css")
                || name.endsWith(".map")) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && BINARY_EXTENSIONS.contains(name.substring(dot + 1))) {
            return true;
        }
        return isLikelyBinaryContent(file);
    }

    private static boolean isLikelyBinaryContent(Path file) {
        byte[] sample = new byte[2048];
        try (InputStream in = Files.newInputStream(file)) {
            int n = in.read(sample);
            for (int i = 0; i < n; i++) {
                if (sample[i] == 0) {
                    return true;
                }
            }
        } catch (IOException e) {
            return true;
        }
        return false;
    }

    private static int filePriorityScore(Path relPath) {
        String name = relPath.getFileName() == null ? "" : relPath.getFileName().toString().toLowerCase(Locale.ROOT);
        String rel = relPath.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        if (REPO_MARKERS.contains(name) || REPO_MARKERS.contains(relPath.getFileName().toString())) {
            return 0;
        }
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1) : "";
        boolean isTest = rel.contains("test") || rel.startsWith("tests/");
        if (Set.of("py", "pyi", "java", "kt", "ts", "tsx", "js", "jsx", "go", "rs", "c", "cpp", "h", "cs", "rb", "php")
                .contains(ext)) {
            return isTest ? 2 : 1;
        }
        if (Set.of("sql", "graphql", "proto", "toml", "yaml", "yml", "json", "sh").contains(ext)) {
            return 3;
        }
        if (name.startsWith("readme")) {
            return 4;
        }
        return 5;
    }

    private static String detectLanguageByPath(Path file) {
        String name = file.getFileName() == null ? "" : file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        return switch (ext) {
            case "py", "pyi" -> "python";
            case "js", "mjs", "cjs" -> "javascript";
            case "ts", "tsx" -> "typescript";
            case "java" -> "java";
            case "kt", "kts" -> "kotlin";
            case "go" -> "go";
            case "rs" -> "rust";
            case "sql" -> "sql";
            case "json" -> "json";
            case "yml", "yaml" -> "yaml";
            case "toml" -> "toml";
            case "sh", "zsh", "bash" -> "bash";
            case "md" -> "markdown";
            default -> ext;
        };
    }
}
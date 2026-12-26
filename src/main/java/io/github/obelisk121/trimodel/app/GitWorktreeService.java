package io.github.obelisk121.trimodel.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Native Git worktree management service for Tri-Model AI Studio.
 * Allows the Coder agent and developer to work inside isolated Git worktrees
 * (under ~/.tri-model-orchestrator/worktrees), inspect live Git diffs against HEAD
 * or the main checkout, apply approved worktree changes back to the main workspace
 * with full Undo support, and clean up worktrees safely.
 */
public final class GitWorktreeService {

    private static final DateTimeFormatter DEFAULT_BRANCH_TIME_FMT =
            DateTimeFormatter.ofPattern("MMdd-HHmmss");

    public enum ChangeKind {
        MODIFIED,
        ADDED,
        DELETED
    }

    public record RepoStatus(
            boolean isGitRepo,
            String repoRoot,
            String mainRepoRoot,
            String branch,
            String headShort,
            String headFull,
            boolean isLinkedWorktree,
            String error
    ) {
        public static RepoStatus notGit(String reason) {
            return new RepoStatus(false, "", "", "", "", "", false, reason == null ? "" : reason);
        }
    }

    public record WorktreeInfo(
            String path,
            String branch,
            String headShort,
            boolean isMainCheckout,
            boolean detached,
            int changedFileCount
    ) {
        public String displayLabel() {
            String dirName = Path.of(path).getFileName() != null
                    ? Path.of(path).getFileName().toString() : path;
            String branchLabel = (branch == null || branch.isBlank())
                    ? (detached ? "detached@" + headShort : "HEAD")
                    : branch;
            String prefix = isMainCheckout ? "Main Checkout" : "Worktree";
            String changesSuffix = changedFileCount > 0 ? " [" + changedFileCount + " changed]" : "";
            return prefix + ": " + branchLabel + " (" + dirName + ")" + changesSuffix;
        }
    }

    public record WorktreeChangeEntry(
            String relativePath,
            ChangeKind kind,
            String currentContent,
            StudioWorkspaceService.FileDiffResult diff
    ) {
    }

    public record CreateWorktreeResult(
            boolean success,
            WorktreeInfo worktree,
            String message
    ) {
    }

    public record ApplyWorktreeResult(
            boolean success,
            List<String> appliedFiles,
            int undoDepth,
            String message
    ) {
    }

    private record GitCmdResult(int exitCode, byte[] stdoutBytes, String stderr, String launchError) {
        String stdoutUtf8() {
            return new String(stdoutBytes, StandardCharsets.UTF_8);
        }
    }

    private final Path worktreesBaseDir;

    public GitWorktreeService() {
        this(Path.of(System.getProperty("user.home", "."), ".tri-model-orchestrator", "worktrees"));
    }

    public GitWorktreeService(Path worktreesBaseDir) {
        this.worktreesBaseDir = worktreesBaseDir.toAbsolutePath().normalize();
    }

    public Path getWorktreesBaseDir() {
        return worktreesBaseDir;
    }

    public static String suggestBranchName() {
        return "ai/coder-" + LocalDateTime.now().format(DEFAULT_BRANCH_TIME_FMT);
    }

    public static String sanitizeBranchName(String rawBranch) {
        if (rawBranch == null || rawBranch.isBlank()) {
            return suggestBranchName();
        }
        String cleaned = rawBranch.trim()
                .replace('\\', '/')
                .replaceAll("\\s+", "-")
                .replaceAll("[^A-Za-z0-9._/-]", "-");
        while (cleaned.startsWith("/") || cleaned.startsWith("-") || cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1);
        }
        while (cleaned.endsWith("/") || cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        cleaned = cleaned.replace("..", "-").replace("//", "/").replace("@{", "-");
        if (cleaned.endsWith(".lock")) {
            cleaned = cleaned.substring(0, cleaned.length() - 5);
        }
        return cleaned.isBlank() ? suggestBranchName() : cleaned;
    }

    public RepoStatus inspectRepository(String workspacePath) {
        if (workspacePath == null || workspacePath.isBlank()) {
            return RepoStatus.notGit("No workspace folder selected.");
        }
        Path dir;
        try {
            dir = Path.of(workspacePath.trim()).toAbsolutePath().normalize();
            if (!Files.isDirectory(dir)) {
                return RepoStatus.notGit("Directory does not exist: " + workspacePath);
            }
            dir = dir.toRealPath();
        } catch (Exception e) {
            return RepoStatus.notGit("Invalid directory: " + e.getMessage());
        }

        GitCmdResult topRes = runGit(dir, 6, "rev-parse", "--show-toplevel");
        if (topRes.launchError() != null) {
            return RepoStatus.notGit("Git CLI not available: " + topRes.launchError());
        }
        if (topRes.exitCode() != 0 || topRes.stdoutUtf8().isBlank()) {
            return RepoStatus.notGit("Selected folder is not a Git repository.");
        }

        Path repoRoot = canonicalPath(Path.of(topRes.stdoutUtf8().trim()));
        Path mainRepoRoot = repoRoot;
        GitCmdResult commonRes = runGit(repoRoot, 5, "rev-parse", "--git-common-dir");
        if (commonRes.exitCode() == 0 && !commonRes.stdoutUtf8().isBlank()) {
            Path commonPath = Path.of(commonRes.stdoutUtf8().trim());
            if (!commonPath.isAbsolute()) {
                commonPath = repoRoot.resolve(commonPath);
            }
            commonPath = canonicalPath(commonPath);
            if (".git".equals(commonPath.getFileName() != null ? commonPath.getFileName().toString() : "")
                    && commonPath.getParent() != null) {
                mainRepoRoot = canonicalPath(commonPath.getParent());
            }
        }

        String branch = "";
        GitCmdResult branchRes = runGit(repoRoot, 5, " symbolic-ref".trim(), "--quiet", "--short", "HEAD");
        if (branchRes.exitCode() == 0 && !branchRes.stdoutUtf8().isBlank()) {
            branch = branchRes.stdoutUtf8().trim();
        } else {
            GitCmdResult abbrevRes = runGit(repoRoot, 5, "rev-parse", "--abbrev-ref", "HEAD");
            if (abbrevRes.exitCode() == 0) {
                String b = abbrevRes.stdoutUtf8().trim();
                if (!"HEAD".equals(b)) {
                    branch = b;
                }
            }
        }

        String headShort = "";
        String headFull = "";
        GitCmdResult headShortRes = runGit(repoRoot, 5, "rev-parse", "--short", "HEAD");
        if (headShortRes.exitCode() == 0) {
            headShort = headShortRes.stdoutUtf8().trim();
        }
        GitCmdResult headFullRes = runGit(repoRoot, 5, "rev-parse", "--verify", "HEAD");
        if (headFullRes.exitCode() == 0) {
            headFull = headFullRes.stdoutUtf8().trim();
        }

        boolean linked = !repoRoot.equals(mainRepoRoot);
        return new RepoStatus(
                true,
                repoRoot.toString(),
                mainRepoRoot.toString(),
                branch,
                headShort,
                headFull,
                linked,
                ""
        );
    }

    public List<WorktreeInfo> listWorktrees(String workspacePath) {
        RepoStatus status = inspectRepository(workspacePath);
        if (!status.isGitRepo()) {
            return List.of();
        }
        Path mainRoot = Path.of(status.mainRepoRoot());
        GitCmdResult res = runGit(mainRoot, 8, "worktree", "list", "--porcelain");
        if (res.exitCode() != 0 || res.stdoutUtf8().isBlank()) {
            int changed = countChangedFiles(Path.of(status.repoRoot()));
            return List.of(new WorktreeInfo(
                    status.repoRoot(),
                    status.branch(),
                    status.headShort(),
                    !status.isLinkedWorktree(),
                    status.branch().isBlank(),
                    changed
            ));
        }

        List<WorktreeInfo> out = new ArrayList<>();
        String curPath = null;
        String curHead = "";
        String curBranch = "";
        boolean curDetached = false;
        boolean curBare = false;
        boolean curPrunable = false;

        String[] lines = res.stdoutUtf8().split("\\R", -1);
        for (int i = 0; i <= lines.length; i++) {
            String line = i < lines.length ? lines[i].trim() : "";
            if (line.isEmpty()) {
                if (curPath != null && !curBare && !curPrunable) {
                    Path wtDir = Path.of(curPath);
                    if (Files.isDirectory(wtDir)) {
                        Path canon = canonicalPath(wtDir);
                        boolean isMain = canon.equals(canonicalPath(mainRoot)) || out.isEmpty();
                        String shortHead = curHead.length() > 7 ? curHead.substring(0, 7) : curHead;
                        int changed = countChangedFiles(canon);
                        out.add(new WorktreeInfo(
                                canon.toString(),
                                curBranch,
                                shortHead,
                                isMain,
                                curDetached,
                                changed
                        ));
                    }
                }
                curPath = null;
                curHead = "";
                curBranch = "";
                curDetached = false;
                curBare = false;
                curPrunable = false;
                continue;
            }
            if (line.startsWith("worktree ")) {
                curPath = line.substring("worktree ".length()).trim();
            } else if (line.startsWith("HEAD ")) {
                curHead = line.substring("HEAD ".length()).trim();
            } else if (line.startsWith("branch ")) {
                String ref = line.substring("branch ".length()).trim();
                curBranch = ref.startsWith("refs/heads/") ? ref.substring("refs/heads/".length()) : ref;
            } else if ("detached".equals(line)) {
                curDetached = true;
            } else if ("bare".equals(line)) {
                curBare = true;
            } else if (line.startsWith("prunable")) {
                curPrunable = true;
            }
        }
        return out;
    }

    public CreateWorktreeResult createWorktree(String workspacePath, String requestedBranchName) {
        RepoStatus status = inspectRepository(workspacePath);
        if (!status.isGitRepo()) {
            return new CreateWorktreeResult(false, null,
                    status.error().isBlank() ? "Current workspace is not a Git repository." : status.error());
        }
        if (status.headFull().isBlank()) {
            return new CreateWorktreeResult(false, null,
                    "Repository has no commits yet (unborn HEAD). Create an initial Git commit before adding a worktree.");
        }

        String branch = sanitizeBranchName(requestedBranchName);
        Path mainRoot = Path.of(status.mainRepoRoot());

        // If a linked worktree already has this branch checked out, reuse it seamlessly
        for (WorktreeInfo existing : listWorktrees(mainRoot.toString())) {
            if (branch.equals(existing.branch()) && !existing.isMainCheckout()) {
                return new CreateWorktreeResult(true, existing,
                        "Switched to existing Git worktree on branch '" + branch + "'.");
            }
            if (branch.equals(existing.branch()) && existing.isMainCheckout()) {
                branch = branch + "-wt";
                break;
            }
        }

        String repoName = mainRoot.getFileName() != null ? mainRoot.getFileName().toString() : "repo";
        String dirSlug = (repoName + "-" + branch.replace('/', '-'))
                .replaceAll("[^A-Za-z0-9._-]", "-");
        try {
            Files.createDirectories(worktreesBaseDir);
        } catch (IOException e) {
            return new CreateWorktreeResult(false, null,
                    "Could not create worktrees directory '" + worktreesBaseDir + "': " + e.getMessage());
        }

        Path targetDir = worktreesBaseDir.resolve(dirSlug).normalize();
        int suffix = 2;
        while (Files.exists(targetDir)) {
            targetDir = worktreesBaseDir.resolve(dirSlug + "-" + suffix).normalize();
            suffix++;
        }

        String baseCommit = status.headFull();
        GitCmdResult addRes = attemptAddWorktree(mainRoot, branch, targetDir, baseCommit, false);

        // Self-heal stale/orphaned worktree metadata (e.g. deleted worktree folder still registered in .git/worktrees)
        if (addRes.launchError() == null && addRes.exitCode() != 0) {
            String combinedErr = (addRes.stderr() + "\n" + addRes.stdoutUtf8()).toLowerCase(Locale.ROOT);
            if (combinedErr.contains("worktree") || combinedErr.contains("already registered")
                    || combinedErr.contains("already checked out") || combinedErr.contains("already used by")) {
                runGit(mainRoot, 8, "worktree", "prune");
                boolean forceMissingRegistered = combinedErr.contains("missing but already registered");
                addRes = attemptAddWorktree(mainRoot, branch, targetDir, baseCommit, forceMissingRegistered);
            }
        }

        if (addRes.launchError() != null) {
            return new CreateWorktreeResult(false, null, "Failed to run git worktree add: " + addRes.launchError());
        }
        if (addRes.exitCode() != 0) {
            String err = addRes.stderr().isBlank() ? addRes.stdoutUtf8().trim() : addRes.stderr().trim();
            return new CreateWorktreeResult(false, null,
                    "git worktree add failed: " + (err.isBlank() ? "exit code " + addRes.exitCode() : err));
        }

        Path canonTarget = canonicalPath(targetDir);
        for (WorktreeInfo info : listWorktrees(mainRoot.toString())) {
            if (canonicalPath(Path.of(info.path())).equals(canonTarget)) {
                return new CreateWorktreeResult(true, info,
                        "Created isolated Git worktree '" + branch + "' at " + canonTarget);
            }
        }
        WorktreeInfo fallbackInfo = new WorktreeInfo(canonTarget.toString(), branch, status.headShort(), false, false, 0);
        return new CreateWorktreeResult(true, fallbackInfo,
                "Created isolated Git worktree '" + branch + "' at " + canonTarget);
    }

    private static GitCmdResult attemptAddWorktree(
            Path mainRoot,
            String branch,
            Path targetDir,
            String baseCommit,
            boolean forceRegistered
    ) {
        GitCmdResult branchCheck = runGit(mainRoot, 5, "show-ref", "--verify", "--quiet", "refs/heads/" + branch);
        if (branchCheck.exitCode() == 0) {
            if (forceRegistered) {
                return runGit(mainRoot, 20, "worktree", "add", "--force", targetDir.toString(), branch);
            }
            return runGit(mainRoot, 20, "worktree", "add", targetDir.toString(), branch);
        }
        if (forceRegistered) {
            return runGit(mainRoot, 20, "worktree", "add", "--force", "-b", branch, targetDir.toString(), baseCommit);
        }
        return runGit(mainRoot, 20, "worktree", "add", "-b", branch, targetDir.toString(), baseCommit);
    }

    /**
     * Collects all modified, added, and deleted text files inside a Git workspace or worktree
     * compared to {@code HEAD} (or an optional base commit SHA such as the main checkout's HEAD).
     */
    public List<WorktreeChangeEntry> collectWorktreeChanges(String worktreePath) {
        return collectWorktreeChangesAgainstBase(worktreePath, "HEAD");
    }

    public List<WorktreeChangeEntry> collectWorktreeChangesAgainstBase(String worktreePath, String baseRefOrHead) {
        RepoStatus status = inspectRepository(worktreePath);
        if (!status.isGitRepo()) {
            return List.of();
        }
        Path root = Path.of(status.repoRoot());
        String baseRef = (baseRefOrHead == null || baseRefOrHead.isBlank()) ? "HEAD" : baseRefOrHead.trim();

        Map<String, ChangeKind> changedPaths = new LinkedHashMap<>();

        // 1. Tracked modifications, additions, deletions, and renames relative to baseRef
        GitCmdResult diffRes = runGit(root, 10, "diff", "--name-status", "-z", baseRef);
        if (diffRes.exitCode() == 0 && diffRes.stdoutBytes().length > 0) {
            List<String> tokens = splitNulTokens(diffRes.stdoutBytes());
            for (int i = 0; i < tokens.size(); ) {
                String code = tokens.get(i++);
                if (code.isEmpty() || i >= tokens.size()) {
                    continue;
                }
                char c = Character.toUpperCase(code.charAt(0));
                if (c == 'R' || c == 'C') {
                    String oldRel = StudioWorkspaceService.sanitizeRelativePath(tokens.get(i++));
                    String newRel = i < tokens.size()
                            ? StudioWorkspaceService.sanitizeRelativePath(tokens.get(i++)) : null;
                    if (c == 'R' && oldRel != null) {
                        changedPaths.put(oldRel, ChangeKind.DELETED);
                    }
                    if (newRel != null) {
                        changedPaths.put(newRel, ChangeKind.ADDED);
                    }
                } else {
                    String rel = StudioWorkspaceService.sanitizeRelativePath(tokens.get(i++));
                    if (rel != null) {
                        ChangeKind kind = c == 'A' ? ChangeKind.ADDED
                                : (c == 'D' ? ChangeKind.DELETED : ChangeKind.MODIFIED);
                        changedPaths.put(rel, kind);
                    }
                }
            }
        }

        // 2. Untracked non-ignored files in the worktree
        GitCmdResult untrackedRes = runGit(root, 10, "ls-files", "--others", "--exclude-standard", "-z");
        if (untrackedRes.exitCode() == 0 && untrackedRes.stdoutBytes().length > 0) {
            for (String raw : splitNulTokens(untrackedRes.stdoutBytes())) {
                String rel = StudioWorkspaceService.sanitizeRelativePath(raw);
                if (rel != null) {
                    changedPaths.putIfAbsent(rel, ChangeKind.ADDED);
                }
            }
        }

        List<WorktreeChangeEntry> entries = new ArrayList<>();
        for (Map.Entry<String, ChangeKind> entry : changedPaths.entrySet()) {
            String rel = entry.getKey();
            Path diskFile = root.resolve(rel).normalize();
            if (!diskFile.startsWith(root)) {
                continue;
            }
            if (Files.isSymbolicLink(diskFile) || Files.isDirectory(diskFile)) {
                continue;
            }
            if (StudioWorkspaceService.isSensitiveOrBinaryPath(diskFile)) {
                continue;
            }

            boolean existsNow = Files.isRegularFile(diskFile);
            ChangeKind kind = entry.getValue();
            if (!existsNow && kind != ChangeKind.DELETED) {
                continue;
            }

            String baseline = "";
            boolean existedInBase = false;
            if (kind != ChangeKind.ADDED) {
                GitCmdResult showRes = runGit(root, 6, "show", baseRef + ":" + rel);
                if (showRes.exitCode() == 0 && !containsNulByte(showRes.stdoutBytes())) {
                    existedInBase = true;
                    baseline = showRes.stdoutUtf8();
                }
            }

            String current = "";
            if (existsNow) {
                try {
                    byte[] curBytes = Files.readAllBytes(diskFile);
                    if (curBytes.length > 512_000 || containsNulByte(curBytes)) {
                        continue;
                    }
                    current = new String(curBytes, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    continue;
                }
            }

            StudioWorkspaceService.FileDiffResult diff =
                    StudioWorkspaceService.computeContentDiff(rel, existedInBase, baseline, current);
            if (!diff.identical()) {
                ChangeKind effectiveKind = !existsNow ? ChangeKind.DELETED
                        : (!existedInBase ? ChangeKind.ADDED : ChangeKind.MODIFIED);
                entries.add(new WorktreeChangeEntry(rel, effectiveKind, current, diff));
            }
        }

        entries.sort(Comparator.comparing(WorktreeChangeEntry::relativePath));
        return entries;
    }

    /**
     * Copies all modified, added, and deleted files from an isolated Git worktree back into
     * the main workspace checkout through {@link StudioWorkspaceService#applyChanges} so the
     * entire merge/sync is atomic and 1-click Undoable on main.
     */
    public ApplyWorktreeResult applyWorktreeChangesToMain(
            String worktreePath,
            String mainWorkspacePath,
            StudioWorkspaceService workspaceService
    ) {
        if (workspaceService == null) {
            return new ApplyWorktreeResult(false, List.of(), 0, "Workspace service is required.");
        }
        RepoStatus wtStatus = inspectRepository(worktreePath);
        RepoStatus mainStatus = inspectRepository(mainWorkspacePath);
        if (!wtStatus.isGitRepo() || !mainStatus.isGitRepo()) {
            return new ApplyWorktreeResult(false, List.of(), workspaceService.getUndoDepth(),
                    "Both the worktree and main workspace must be valid Git checkouts.");
        }
        if (canonicalPath(Path.of(wtStatus.repoRoot())).equals(canonicalPath(Path.of(mainStatus.repoRoot())))) {
            return new ApplyWorktreeResult(false, List.of(), workspaceService.getUndoDepth(),
                    "Already on the main workspace checkout.");
        }

        String baseRef = !mainStatus.headFull().isBlank() ? mainStatus.headFull() : "HEAD";
        List<WorktreeChangeEntry> changes = collectWorktreeChangesAgainstBase(wtStatus.repoRoot(), baseRef);
        if (changes.isEmpty()) {
            changes = collectWorktreeChanges(wtStatus.repoRoot());
        }
        if (changes.isEmpty()) {
            return new ApplyWorktreeResult(false, List.of(), workspaceService.getUndoDepth(),
                    "No file changes found in worktree '" + wtStatus.branch() + "' to apply to main.");
        }

        List<StudioWorkspaceService.FileWriteRequest> writes = new ArrayList<>(changes.size());
        for (WorktreeChangeEntry ch : changes) {
            if (ch.kind() == ChangeKind.DELETED) {
                writes.add(new StudioWorkspaceService.FileWriteRequest(ch.relativePath(), "", true));
            } else {
                writes.add(new StudioWorkspaceService.FileWriteRequest(ch.relativePath(), ch.currentContent(), false));
            }
        }

        StudioWorkspaceService.ApplyOutcome outcome = workspaceService.applyChanges(mainStatus.repoRoot(), writes);
        if (!outcome.success()) {
            return new ApplyWorktreeResult(false, List.of(), outcome.undoDepth(),
                    outcome.error() == null ? "Failed to apply worktree changes." : outcome.error());
        }
        return new ApplyWorktreeResult(
                true,
                outcome.appliedFiles(),
                outcome.undoDepth(),
                "Applied " + outcome.appliedFiles().size() + " file(s) from worktree '"
                        + (wtStatus.branch().isBlank() ? wtStatus.headShort() : wtStatus.branch())
                        + "' into main checkout (Undoable)."
        );
    }

    public String removeWorktree(String mainRepoRoot, String worktreePath) {
        if (mainRepoRoot == null || mainRepoRoot.isBlank() || worktreePath == null || worktreePath.isBlank()) {
            return "Missing repository or worktree path.";
        }
        Path mainDir = canonicalPath(Path.of(mainRepoRoot.trim()));
        Path wtDir = canonicalPath(Path.of(worktreePath.trim()));
        if (mainDir.equals(wtDir)) {
            return "Cannot remove the main Git checkout.";
        }
        GitCmdResult rmRes = runGit(mainDir, 15, "worktree", "remove", "--force", wtDir.toString());
        if (rmRes.launchError() == null && rmRes.exitCode() != 0) {
            // Self-heal locked or partially deleted worktrees via unlock + double --force + prune
            runGit(mainDir, 6, "worktree", "unlock", wtDir.toString());
            rmRes = runGit(mainDir, 15, "worktree", "remove", "--force", "--force", wtDir.toString());
        }
        runGit(mainDir, 6, "worktree", "prune");
        if (rmRes.launchError() != null) {
            return "Failed to remove worktree: " + rmRes.launchError();
        }
        if (rmRes.exitCode() != 0 && Files.exists(wtDir)) {
            String err = rmRes.stderr().isBlank() ? rmRes.stdoutUtf8().trim() : rmRes.stderr().trim();
            return "git worktree remove failed: " + (err.isBlank() ? "exit code " + rmRes.exitCode() : err);
        }
        return null;
    }

    private int countChangedFiles(Path repoDir) {
        GitCmdResult res = runGit(repoDir, 5, "status", "--porcelain=v1", "-unormal");
        if (res.exitCode() != 0 || res.stdoutUtf8().isBlank()) {
            return 0;
        }
        int count = 0;
        for (String line : res.stdoutUtf8().split("\\R")) {
            if (!line.trim().isEmpty()) {
                count++;
            }
        }
        return count;
    }

    private static List<String> splitNulTokens(byte[] bytes) {
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == 0) {
                if (i > start) {
                    out.add(new String(bytes, start, i - start, StandardCharsets.UTF_8));
                } else {
                    out.add("");
                }
                start = i + 1;
            }
        }
        if (start < bytes.length) {
            out.add(new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8));
        }
        return out;
    }

    private static boolean containsNulByte(byte[] bytes) {
        int limit = Math.min(bytes.length, 2048);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static Path canonicalPath(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    private static GitCmdResult runGit(Path workingDir, int timeoutSeconds, String... gitArgs) {
        GitCmdResult last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            last = runGitSingleAttempt(workingDir, timeoutSeconds, gitArgs);
            if (last.exitCode() == 0 || last.launchError() != null) {
                return last;
            }
            String errLower = (last.stderr() + " " + last.stdoutUtf8()).toLowerCase(Locale.ROOT);
            boolean transientLockContention = errLower.contains("index.lock")
                    || errLower.contains("another git process seems to be running")
                    || errLower.contains("cannot lock ref")
                    || errLower.contains("unable to create") && errLower.contains(".lock");
            if (!transientLockContention || attempt == 2) {
                return last;
            }
            try {
                Thread.sleep(200L * (attempt + 1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return last;
            }
        }
        return last;
    }

    private static GitCmdResult runGitSingleAttempt(Path workingDir, int timeoutSeconds, String... gitArgs) {
        List<String> cmd = new ArrayList<>(gitArgs.length + 3);
        cmd.add("git");
        if (workingDir != null) {
            cmd.add("-C");
            cmd.add(workingDir.toString());
        }
        for (String a : gitArgs) {
            if (a != null && !a.isEmpty()) {
                cmd.add(a);
            }
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("LC_ALL", "C");

        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            return new GitCmdResult(-1, new byte[0], "", e.getMessage());
        }
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
        }

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread tOut = drainBytesAsync(p.getInputStream(), outBuf);
        Thread tErr = drainBytesAsync(p.getErrorStream(), errBuf);

        try {
            if (!p.waitFor(Math.max(2, timeoutSeconds), TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new GitCmdResult(-1, outBuf.toByteArray(),
                        errBuf.toString(StandardCharsets.UTF_8), "git command timed out");
            }
            tOut.join(1000);
            tErr.join(1000);
            return new GitCmdResult(
                    p.exitValue(),
                    outBuf.toByteArray(),
                    errBuf.toString(StandardCharsets.UTF_8),
                    null
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            return new GitCmdResult(-1, outBuf.toByteArray(),
                    errBuf.toString(StandardCharsets.UTF_8), "interrupted");
        }
    }

    private static Thread drainBytesAsync(InputStream stream, ByteArrayOutputStream sink) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4096];
            int n;
            try {
                while ((n = stream.read(buf)) != -1) {
                    sink.write(buf, 0, n);
                }
            } catch (IOException ignored) {
            }
        }, "TriModel-Git-Reader");
        t.setDaemon(true);
        t.start();
        return t;
    }
}

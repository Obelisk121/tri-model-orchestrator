package io.github.obelisk121.trimodel.orchestration;

import io.github.obelisk121.trimodel.model.ProposedFileChange;
import io.github.obelisk121.trimodel.provider.CliModelClient;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Executes a developer-approved project build/test command inside an ephemeral isolated
 * Git worktree (or temporary sandbox copy) with the Coder's proposed file changes staged,
 * feeding real compiler/test results to the independent reviewers without mutating the main checkout.
 */
public final class WorkspaceTestVerifier {

    private static final int MAX_CAPTURED_OUTPUT_CHARS = 12_000;
    private static final int DEFAULT_VERIFY_TIMEOUT_SECONDS = 90;
    private static final Set<String> SKIP_COPY_DIRS = Set.of(
            ".git", ".hg", ".svn", "node_modules", ".gradle", "build", "target", "dist", "out",
            ".venv", "venv", "__pycache__", ".pytest_cache", ".mypy_cache"
    );

    public record VerificationReport(
            boolean executed,
            boolean passed,
            int exitCode,
            long durationMs,
            String command,
            String output,
            String skipReason
    ) {
        public static VerificationReport skipped(String reason) {
            return new VerificationReport(false, true, 0, 0L, "", "", reason == null ? "" : reason);
        }

        public String formatForReviewerPrompt() {
            if (!executed) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("\n## Automated Build/Test Verification Result (Executed in Isolated Sandbox)\n");
            sb.append("- **Command:** `").append(command).append("`\n");
            sb.append("- **Status:** ").append(passed ? "PASSED (exit code 0)" : "FAILED (exit code " + exitCode + ")")
                    .append(" in ").append(String.format(java.util.Locale.US, "%.2fs", durationMs / 1000.0)).append("\n");
            if (output != null && !output.isBlank()) {
                sb.append("```text\n").append(output.trim()).append("\n```\n");
            }
            if (!passed) {
                sb.append("- **Reviewer Directive:** The verification command FAILED. You MUST treat build/test failures ")
                        .append("caused by the proposed implementation as `[CRITICAL]` and issue `VERDICT: REVISE`.\n");
            }
            return sb.toString();
        }
    }

    private WorkspaceTestVerifier() {
    }

    public static VerificationReport verifyProposedCode(
            String workingDirectory,
            String verificationCommand,
            String coderMarkdownOutput,
            int timeoutSeconds,
            BooleanSupplier isCancelled
    ) {
        if (verificationCommand == null || verificationCommand.isBlank()) {
            return VerificationReport.skipped("No verification command configured");
        }
        if (workingDirectory == null || workingDirectory.isBlank()) {
            return VerificationReport.skipped("No workspace directory configured");
        }
        Path root = Path.of(workingDirectory.trim()).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return VerificationReport.skipped("Workspace directory does not exist: " + root);
        }

        List<ProposedFileChange> changes = CodeChangeExtractor.extract(coderMarkdownOutput, "Coder Verification");
        Path sandboxDir = null;
        boolean createdGitWorktree = false;
        long startNanos = System.nanoTime();
        try {
            sandboxDir = Files.createTempDirectory("trimodel-verify-");
            createdGitWorktree = tryAddDetachedGitWorktree(root, sandboxDir);
            if (!createdGitWorktree) {
                copyLightweightWorkspace(root, sandboxDir);
            }

            // Overlay uncommitted working-tree edits from root and apply proposed file changes
            for (ProposedFileChange change : changes) {
                if (!change.hasExplicitPath()) continue;
                String cleanRel = CodeChangeExtractor.sanitizePath(change.filePath());
                if (cleanRel == null || cleanRel.isBlank() || isProtectedRepoExecutionPath(cleanRel)) {
                    continue;
                }
                Path target = sandboxDir.resolve(cleanRel).normalize();
                if (!target.startsWith(sandboxDir) || Files.isSymbolicLink(target)) {
                    continue;
                }
                Path parent = target.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(target, change.code(), StandardCharsets.UTF_8);
            }

            int effectiveTimeout = timeoutSeconds > 0
                    ? Math.min(timeoutSeconds, 180)
                    : DEFAULT_VERIFY_TIMEOUT_SECONDS;
            return runCommandInDirectory(sandboxDir, verificationCommand.trim(), effectiveTimeout, startNanos, isCancelled);
        } catch (Exception e) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new VerificationReport(true, false, -1, elapsedMs, verificationCommand.trim(),
                    "Verification harness error: " + e.getMessage(), "");
        } finally {
            cleanupSandbox(root, sandboxDir, createdGitWorktree);
        }
    }

    public static boolean isProtectedRepoExecutionPath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return true;
        }
        String norm = relativePath.trim().replace('\\', '/');
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        String lower = norm.toLowerCase(java.util.Locale.ROOT);
        if (lower.equals(".git") || lower.startsWith(".git/")
                || lower.equals(".claude") || lower.startsWith(".claude/")
                || lower.equals(".codex") || lower.startsWith(".codex/")
                || lower.equals(".gemini") || lower.startsWith(".gemini/")
                || lower.equals(".agents") || lower.startsWith(".agents/")
                || lower.equals(".idea") || lower.startsWith(".idea/")
                || lower.equals(".vscode") || lower.startsWith(".vscode/")
                || lower.equals(".github/workflows") || lower.startsWith(".github/workflows/")
                || lower.equals(".mcp.json") || lower.endsWith("/.mcp.json")) {
            return true;
        }
        String fileName = lower.contains("/") ? lower.substring(lower.lastIndexOf('/') + 1) : lower;
        return fileName.equals(".env")
                || (fileName.startsWith(".env.") && !fileName.equals(".env.example")
                && !fileName.equals(".env.sample") && !fileName.equals(".env.template"))
                || fileName.endsWith(".pem")
                || fileName.endsWith(".key")
                || fileName.endsWith(".p12")
                || fileName.endsWith(".pfx")
                || fileName.equals("id_rsa")
                || fileName.equals("id_ed25519");
    }

    private static boolean tryAddDetachedGitWorktree(Path repoRoot, Path targetDir) {
        if (!Files.exists(repoRoot.resolve(".git"))) {
            return false;
        }
        try {
            // git worktree add requires a non-existent or empty target path
            Files.deleteIfExists(targetDir);
            ProcessBuilder pb = new ProcessBuilder(
                    "git", "worktree", "add", "--detach", "--quiet", targetDir.toString(), "HEAD");
            pb.directory(repoRoot.toFile());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.getInputStream().readAllBytes();
            boolean finished = p.waitFor(15, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                Files.createDirectories(targetDir);
                return false;
            }
            if (p.exitValue() == 0 && Files.isDirectory(targetDir)) {
                return true;
            }
            Files.createDirectories(targetDir);
            return false;
        } catch (Exception e) {
            try {
                Files.createDirectories(targetDir);
            } catch (IOException ignored) {
            }
            return false;
        }
    }

    private static void copyLightweightWorkspace(Path sourceRoot, Path targetRoot) throws IOException {
        final int[] copied = {0};
        Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (copied[0] >= 400) {
                    return FileVisitResult.TERMINATE;
                }
                if (!dir.equals(sourceRoot)) {
                    String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
                    if (SKIP_COPY_DIRS.contains(name) || Files.isSymbolicLink(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path rel = sourceRoot.relativize(dir);
                    Files.createDirectories(targetRoot.resolve(rel));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (copied[0] >= 400) {
                    return FileVisitResult.TERMINATE;
                }
                if (Files.isSymbolicLink(file) || !attrs.isRegularFile() || attrs.size() > 2_000_000L) {
                    return FileVisitResult.CONTINUE;
                }
                Path rel = sourceRoot.relativize(file);
                Path dest = targetRoot.resolve(rel);
                if (dest.getParent() != null) {
                    Files.createDirectories(dest.getParent());
                }
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING);
                copied[0]++;
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static VerificationReport runCommandInDirectory(
            Path workDir,
            String command,
            int timeoutSeconds,
            long startNanos,
            BooleanSupplier isCancelled
    ) throws Exception {
        boolean isWin = CliModelClient.isWindowsOs(System.getProperty("os.name", ""));
        List<String> shellCmd = isWin
                ? List.of("cmd.exe", "/d", "/s", "/c", command)
                : List.of("/bin/sh", "-c", command);
        ProcessBuilder pb = new ProcessBuilder(shellCmd);
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("CI", "1");
        pb.environment().put("TERM", "dumb");
        pb.environment().put("NO_COLOR", "1");

        Process p = pb.start();
        p.getOutputStream().close();
        StringBuilder outBuf = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (InputStream is = p.getInputStream()) {
                byte[] buf = new byte[2048];
                int n;
                while ((n = is.read(buf)) != -1) {
                    String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                    synchronized (outBuf) {
                        outBuf.append(chunk);
                        if (outBuf.length() > MAX_CAPTURED_OUTPUT_CHARS * 2) {
                            outBuf.delete(0, outBuf.length() - MAX_CAPTURED_OUTPUT_CHARS);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "trimodel-verify-reader");
        reader.setDaemon(true);
        reader.start();

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (p.isAlive()) {
            if (isCancelled != null && isCancelled.getAsBoolean()) {
                p.destroyForcibly();
                return VerificationReport.skipped("Cancelled");
            }
            if (System.nanoTime() > deadlineNanos) {
                p.destroyForcibly();
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                String captured;
                synchronized (outBuf) {
                    captured = tailChars(outBuf.toString(), MAX_CAPTURED_OUTPUT_CHARS);
                }
                return new VerificationReport(true, false, 124, elapsedMs, command,
                        "Verification command timed out after " + timeoutSeconds + "s.\n" + captured, "");
            }
            Thread.sleep(40L);
        }
        reader.join(1000L);
        int exitCode = p.exitValue();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        String captured;
        synchronized (outBuf) {
            captured = tailChars(outBuf.toString(), MAX_CAPTURED_OUTPUT_CHARS);
        }
        return new VerificationReport(true, exitCode == 0, exitCode, elapsedMs, command, captured, "");
    }

    private static String tailChars(String text, int maxChars) {
        if (text == null) return "";
        if (text.length() <= maxChars) return text;
        return "...[truncated earlier output]...\n" + text.substring(text.length() - maxChars);
    }

    private static void cleanupSandbox(Path repoRoot, Path sandboxDir, boolean createdGitWorktree) {
        if (sandboxDir == null) return;
        if (createdGitWorktree) {
            try {
                ProcessBuilder pb = new ProcessBuilder(
                        "git", "worktree", "remove", "--force", sandboxDir.toString());
                pb.directory(repoRoot.toFile());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                p.waitFor(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
        if (Files.exists(sandboxDir)) {
            try (var stream = Files.walk(sandboxDir)) {
                stream.sorted(Comparator.reverseOrder())
                        .map(Path::toFile)
                        .forEach(File::delete);
            } catch (IOException ignored) {
            }
        }
    }
}

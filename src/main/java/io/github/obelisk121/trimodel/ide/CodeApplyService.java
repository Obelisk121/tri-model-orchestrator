package io.github.obelisk121.trimodel.ide;

import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffManager;
import com.intellij.diff.contents.DiffContent;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.SelectionModel;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectUtil;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import io.github.obelisk121.trimodel.model.ProposedFileChange;
import io.github.obelisk121.trimodel.orchestration.CodeChangeExtractor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Native PyCharm Diff preview and atomic Undo-capable code application service.
 */
public final class CodeApplyService {
    private static final String NOTIFICATION_GROUP = "Tri-Model AI Orchestrator";

    private CodeApplyService() {
    }

    public static void showDiffForChange(Project project, ProposedFileChange change) {
        showDiffForChange(project, change, null);
    }

    public static void showDiffForChange(Project project, ProposedFileChange change, VirtualFile targetRootOverride) {
        if (project == null || change == null) return;
        DiffContentFactory factory = DiffContentFactory.getInstance();

        VirtualFile existing = resolveExistingFile(project, change, targetRootOverride);
        FileType fileType = detectFileType(change, existing);

        DiffContent leftContent;
        String leftTitle;
        if (existing != null) {
            leftContent = factory.create(project, existing);
            leftTitle = "Current: " + displayRelativePath(project, existing, targetRootOverride);
        } else {
            Editor activeEditor = FileEditorManager.getInstance(project).getSelectedTextEditor();
            if (!change.hasExplicitPath() && activeEditor != null) {
                SelectionModel sel = activeEditor.getSelectionModel();
                if (sel.hasSelection() && sel.getSelectedText() != null) {
                    leftContent = factory.create(project, sel.getSelectedText(), fileType);
                    leftTitle = "Current Selection";
                } else {
                    leftContent = factory.create(project, activeEditor.getDocument());
                    leftTitle = "Current Active Editor";
                }
            } else {
                leftContent = factory.create(project, "", fileType);
                leftTitle = "New File: " + change.displayName();
            }
        }

        DiffContent rightContent = factory.create(project, StringUtil.convertLineSeparators(change.code()), fileType);
        String rightTitle = "Proposed (" + change.sourceLabel() + ")";
        String title = "Tri-Model AI Diff — " + change.displayName();

        SimpleDiffRequest request = new SimpleDiffRequest(title, leftContent, rightContent, leftTitle, rightTitle);
        DiffManager.getInstance().showDiff(project, request);
    }

    public static boolean replaceActiveEditorOrSelection(Project project, String code) {
        if (project == null || code == null) return false;
        Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
        if (editor == null) {
            notify(project, "No active editor is open to apply code.", NotificationType.WARNING);
            return false;
        }
        Document doc = editor.getDocument();
        SelectionModel sel = editor.getSelectionModel();
        boolean hadSelection = sel.hasSelection();
        int start = hadSelection ? sel.getSelectionStart() : 0;
        int end = hadSelection ? sel.getSelectionEnd() : doc.getTextLength();

        String normalized = StringUtil.convertLineSeparators(code);
        WriteCommandAction.runWriteCommandAction(project, "Apply Tri-Model AI Code", null, () -> {
            doc.replaceString(start, end, normalized);
        });
        notify(project,
                hadSelection ? "Replaced selected code in active editor (Cmd/Ctrl+Z to undo)."
                        : "Replaced active editor contents (Cmd/Ctrl+Z to undo).",
                NotificationType.INFORMATION);
        return true;
    }

    public static List<String> applyFileChanges(Project project, List<ProposedFileChange> changes) {
        return applyFileChanges(project, changes, null);
    }

    public static List<String> applyFileChanges(
            Project project,
            List<ProposedFileChange> changes,
            VirtualFile targetRootOverride
    ) {
        List<String> appliedPaths = new ArrayList<>();
        if (project == null || changes == null || changes.isEmpty()) {
            return appliedPaths;
        }
        VirtualFile baseDir = effectiveBaseDir(project, targetRootOverride);
        if (baseDir == null) {
            notify(project, "Cannot resolve target root directory to apply changes.", NotificationType.ERROR);
            return appliedPaths;
        }

        List<String> errors = new ArrayList<>();
        List<VirtualFile> filesToOpen = new ArrayList<>();
        String baseLocalPath = baseDir.getPath();
        String userHome = System.getProperty("user.home", "");

        // Ask separately on EDT before starting WriteCommandAction if any proposed path targets protected config folders
        List<String> confirmableProtected = new ArrayList<>();
        for (ProposedFileChange change : changes) {
            if (!change.hasExplicitPath()) continue;
            String safePath = CodeChangeExtractor.sanitizePath(change.filePath());
            if (safePath == null) continue;
            String lower = safePath.toLowerCase(java.util.Locale.ROOT);
            if (!lower.equals(".git") && !lower.startsWith(".git/")
                    && !isSecretOrKeyPath(safePath)
                    && io.github.obelisk121.trimodel.orchestration.WorkspaceTestVerifier.isProtectedRepoExecutionPath(safePath)) {
                confirmableProtected.add(safePath);
            }
        }
        final boolean approvedProtectedConfigEdits;
        if (!confirmableProtected.isEmpty()) {
            int answer = com.intellij.openapi.ui.Messages.showYesNoDialog(
                    project,
                    "The proposed changes modify protected project configuration or workflow file(s) that can execute code:\n\n  • "
                            + String.join("\n  • ", confirmableProtected)
                            + "\n\nAllow writing to these protected path(s)?",
                    "Confirm Protected Project Configuration Edit",
                    "Allow Protected Edits",
                    "Skip Protected Files",
                    com.intellij.openapi.ui.Messages.getWarningIcon()
            );
            approvedProtectedConfigEdits = (answer == com.intellij.openapi.ui.Messages.YES);
        } else {
            approvedProtectedConfigEdits = false;
        }

        WriteCommandAction.runWriteCommandAction(project, "Apply Tri-Model AI Changes", null, () -> {
            for (ProposedFileChange change : changes) {
                try {
                    String normalizedCode = StringUtil.convertLineSeparators(change.code());
                    if (!change.hasExplicitPath()) {
                        Editor active = FileEditorManager.getInstance(project).getSelectedTextEditor();
                        if (active != null) {
                            Document doc = active.getDocument();
                            SelectionModel sel = active.getSelectionModel();
                            if (sel.hasSelection()) {
                                doc.replaceString(sel.getSelectionStart(), sel.getSelectionEnd(), normalizedCode);
                            } else {
                                doc.setText(normalizedCode);
                            }
                            VirtualFile vf = FileDocumentManager.getInstance().getFile(doc);
                            appliedPaths.add(vf != null ? IdeContextService.relativePath(project, vf) : "(active editor)");
                        } else {
                            errors.add("Skipped unnamed snippet (no active editor open).");
                        }
                        continue;
                    }

                    String safePath = CodeChangeExtractor.sanitizePath(change.filePath());
                    if (safePath == null) {
                        errors.add("Rejected unsafe file path: " + change.filePath());
                        continue;
                    }
                    String lowerSafe = safePath.toLowerCase(java.util.Locale.ROOT);
                    if (lowerSafe.equals(".git") || lowerSafe.startsWith(".git/") || isSecretOrKeyPath(safePath)) {
                        errors.add("Blocked write to protected Git or secret file: " + safePath);
                        continue;
                    }
                    if (!approvedProtectedConfigEdits
                            && io.github.obelisk121.trimodel.orchestration.WorkspaceTestVerifier.isProtectedRepoExecutionPath(safePath)) {
                        errors.add("Skipped protected configuration path: " + safePath);
                        continue;
                    }
                    if (baseDir.isInLocalFileSystem() && hasSymlinkOrRestrictedTarget(baseLocalPath, safePath, userHome)) {
                        errors.add("Blocked symlink or restricted filesystem target: " + safePath);
                        continue;
                    }

                    VirtualFile target = findOrCreateFile(baseDir, safePath);
                    if (target.is(com.intellij.openapi.vfs.VFileProperty.SYMLINK)) {
                        errors.add("Refusing to overwrite symbolic link: " + safePath);
                        continue;
                    }
                    Document doc = FileDocumentManager.getInstance().getDocument(target);
                    if (doc != null) {
                        doc.setText(normalizedCode);
                        FileDocumentManager.getInstance().saveDocument(doc);
                    } else {
                        VfsUtil.saveText(target, normalizedCode);
                    }
                    appliedPaths.add(safePath);
                    filesToOpen.add(target);
                } catch (Exception ex) {
                    errors.add("Failed writing " + change.displayName() + ": " + ex.getMessage());
                }
            }
        });

        for (VirtualFile vf : filesToOpen) {
            FileEditorManager.getInstance(project).openFile(vf, true);
        }

        if (!appliedPaths.isEmpty()) {
            notify(project,
                    "Applied " + appliedPaths.size() + " change(s): " + String.join(", ", appliedPaths),
                    NotificationType.INFORMATION);
        }
        if (!errors.isEmpty()) {
            notify(project, String.join("\n", errors), NotificationType.WARNING);
        }
        return appliedPaths;
    }

    public static VirtualFile resolveExistingFile(Project project, ProposedFileChange change) {
        return resolveExistingFile(project, change, null);
    }

    public static VirtualFile resolveExistingFile(
            Project project,
            ProposedFileChange change,
            VirtualFile targetRootOverride
    ) {
        if (project == null || change == null || !change.hasExplicitPath()) {
            return null;
        }
        VirtualFile baseDir = effectiveBaseDir(project, targetRootOverride);
        if (baseDir == null) return null;
        String safe = CodeChangeExtractor.sanitizePath(change.filePath());
        if (safe == null) return null;
        return baseDir.findFileByRelativePath(safe);
    }

    private static VirtualFile effectiveBaseDir(Project project, VirtualFile targetRootOverride) {
        if (targetRootOverride != null && targetRootOverride.isValid() && targetRootOverride.isDirectory()) {
            return targetRootOverride;
        }
        return project != null ? ProjectUtil.guessProjectDir(project) : null;
    }

    private static String displayRelativePath(Project project, VirtualFile file, VirtualFile targetRootOverride) {
        if (targetRootOverride != null && targetRootOverride.isValid()) {
            String rel = com.intellij.openapi.vfs.VfsUtilCore.getRelativePath(file, targetRootOverride, '/');
            if (rel != null && !rel.isBlank()) {
                return rel;
            }
        }
        return IdeContextService.relativePath(project, file);
    }

    private static VirtualFile findOrCreateFile(VirtualFile baseDir, String relativePath) throws IOException {
        VirtualFile existing = baseDir.findFileByRelativePath(relativePath);
        if (existing != null) {
            return existing;
        }
        int lastSlash = relativePath.lastIndexOf('/');
        VirtualFile parent = baseDir;
        String fileName = relativePath;
        if (lastSlash > 0) {
            String dirPath = relativePath.substring(0, lastSlash);
            fileName = relativePath.substring(lastSlash + 1);
            parent = VfsUtil.createDirectoryIfMissing(baseDir, dirPath);
        }
        return parent.createChildData(CodeApplyService.class, fileName);
    }

    private static FileType detectFileType(ProposedFileChange change, VirtualFile existing) {
        if (existing != null) {
            return existing.getFileType();
        }
        if (change.hasExplicitPath()) {
            return FileTypeManager.getInstance().getFileTypeByFileName(change.filePath());
        }
        String ext = switch (change.language().toLowerCase()) {
            case "python", "py" -> "py";
            case "javascript", "js" -> "js";
            case "typescript", "ts" -> "ts";
            case "json" -> "json";
            case "yaml", "yml" -> "yaml";
            case "sql" -> "sql";
            case "java" -> "java";
            case "kotlin", "kt" -> "kt";
            default -> "py";
        };
        return FileTypeManager.getInstance().getFileTypeByExtension(ext);
    }

    private static boolean isSecretOrKeyPath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) return true;
        String lower = relativePath.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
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

    private static boolean hasSymlinkOrRestrictedTarget(String baseLocalPath, String safeRelativePath, String userHome) {
        try {
            java.nio.file.Path root = java.nio.file.Path.of(baseLocalPath).toRealPath();
            java.nio.file.Path cursor = root;
            for (String part : safeRelativePath.split("/")) {
                if (part.isEmpty()) continue;
                cursor = cursor.resolve(part);
                if (java.nio.file.Files.isSymbolicLink(cursor)) {
                    return true;
                }
            }
            java.nio.file.Path normalized = cursor.normalize();
            if (!normalized.startsWith(root)) {
                return true;
            }
            return WorkspacePathService.isRestrictedSystemOrSecretPath(normalized, userHome);
        } catch (Exception e) {
            return true;
        }
    }

    public static void notify(Project project, String message, NotificationType type) {
        try {
            NotificationGroupManager.getInstance()
                    .getNotificationGroup(NOTIFICATION_GROUP)
                    .createNotification("Tri-Model AI Orchestrator", message, type)
                    .notify(project);
        } catch (Exception ignored) {
        }
    }
}

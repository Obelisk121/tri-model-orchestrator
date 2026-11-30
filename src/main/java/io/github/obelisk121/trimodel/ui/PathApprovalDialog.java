package io.github.obelisk121.trimodel.ui;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectUtil;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;
import io.github.obelisk121.trimodel.ide.WorkspacePathService;
import org.jetbrains.annotations.Nullable;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Explicit user authorization dialog shown before running an orchestration (such as Deep Audit or Fix Bugs)
 * when local filesystem paths outside the active workspace are referenced in the prompt, or when an audit/fix
 * run has no target path or file attached yet.
 */
public final class PathApprovalDialog extends DialogWrapper {

    private final Project project;
    private final String modeDisplayName;
    private final boolean hasUnrelatedActiveEditor;
    private final Map<String, TargetItem> items = new LinkedHashMap<>();
    private final JBCheckBox rememberForSessionCheck = new JBCheckBox(
            "Remember approved path(s) for this IDE session", true);
    private final JBCheckBox focusApprovedOnlyCheck = new JBCheckBox(
            "Focus strictly on approved path(s) for this run (skip active editor file from current project)", true);

    private JPanel listPanel;

    private static final class TargetItem {
        final WorkspacePathService.DetectedPathTarget target;
        final JBCheckBox checkBox;

        TargetItem(WorkspacePathService.DetectedPathTarget target, boolean selected) {
            this.target = target;
            this.checkBox = new JBCheckBox(target.canonicalPath(), selected);
            this.checkBox.setFont(this.checkBox.getFont().deriveFont(Font.BOLD));
        }
    }

    public PathApprovalDialog(
            Project project,
            String modeDisplayName,
            List<WorkspacePathService.DetectedPathTarget> detectedTargets,
            String fallbackProjectPath,
            boolean hasUnrelatedActiveEditor
    ) {
        super(project, true);
        this.project = project;
        this.modeDisplayName = modeDisplayName == null || modeDisplayName.isBlank() ? "Orchestration" : modeDisplayName;
        this.hasUnrelatedActiveEditor = hasUnrelatedActiveEditor;

        if (detectedTargets != null) {
            for (WorkspacePathService.DetectedPathTarget t : detectedTargets) {
                items.put(t.canonicalPath(), new TargetItem(t, true));
            }
        }
        if (items.isEmpty() && fallbackProjectPath != null && !fallbackProjectPath.isBlank()) {
            Path p = Path.of(fallbackProjectPath);
            if (Files.isDirectory(p)) {
                String canonical = WorkspacePathService.canonicalizePath(p);
                WorkspacePathService.DetectedPathTarget projTarget = new WorkspacePathService.DetectedPathTarget(
                        canonical, canonical, canonical, true, "Current PyCharm project root"
                );
                items.put(canonical, new TargetItem(projTarget, true));
            }
        }

        setTitle("Authorize Path Access — " + this.modeDisplayName);
        setOKButtonText("Authorize && Run");
        init();
        updateOkEnabled();
    }

    @Override
    protected @Nullable JComponent createCenterPanel() {
        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setPreferredSize(new Dimension(640, 340));

        String introHtml = items.isEmpty()
                ? "<html>No files or workspace directories are currently authorized for <b>" + modeDisplayName + "</b>.<br/>"
                + "Choose the folder or files that <b>Claude</b>, <b>ChatGPT</b>, and <b>Gemini</b> may inspect (read-only):</html>"
                : "<html>Approve local path access for <b>" + modeDisplayName + "</b>.<br/>"
                + "Selected directories will be passed to <b>Claude</b> (<code>--add-dir</code>), <b>ChatGPT Codex</b> (<code>-C</code> / <code>--add-dir</code>), "
                + "and <b>Gemini Antigravity</b> (<code>--add-dir</code>) with <b>read-only</b> analysis permissions:</html>";
        JBLabel intro = new JBLabel(introHtml);
        root.add(intro, BorderLayout.NORTH);

        listPanel = new JPanel();
        listPanel.setLayout(new BoxLayout(listPanel, BoxLayout.Y_AXIS));
        listPanel.setBorder(JBUI.Borders.empty(6));
        rebuildItemsList();

        JPanel optionsPanel = new JPanel();
        optionsPanel.setLayout(new BoxLayout(optionsPanel, BoxLayout.Y_AXIS));

        JPanel browseRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 2));
        JButton addFolderBtn = new JButton("Choose Folder or Files...", AllIcons.Nodes.Folder);
        addFolderBtn.addActionListener(e -> chooseAdditionalPaths());
        browseRow.add(addFolderBtn);
        optionsPanel.add(browseRow);
        optionsPanel.add(Box.createVerticalStrut(4));
        optionsPanel.add(rememberForSessionCheck);
        if (hasUnrelatedActiveEditor) {
            optionsPanel.add(focusApprovedOnlyCheck);
        }

        root.add(new JBScrollPane(listPanel), BorderLayout.CENTER);
        root.add(optionsPanel, BorderLayout.SOUTH);
        return root;
    }

    private void rebuildItemsList() {
        listPanel.removeAll();
        if (items.isEmpty()) {
            JBLabel empty = new JBLabel("Click 'Choose Folder or Files...' below to select a target directory or file.");
            empty.setForeground(JBColor.GRAY);
            empty.setBorder(JBUI.Borders.empty(12, 6));
            listPanel.add(empty);
        } else {
            for (TargetItem item : items.values()) {
                JPanel card = new JPanel(new BorderLayout(4, 2));
                card.setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(JBColor.border(), 1, true),
                        JBUI.Borders.empty(6, 8)
                ));
                item.checkBox.addActionListener(e -> updateOkEnabled());
                JBLabel detail = new JBLabel("    " + item.target.summary());
                detail.setForeground(JBColor.GRAY);
                detail.setFont(detail.getFont().deriveFont(11f));
                card.add(item.checkBox, BorderLayout.NORTH);
                card.add(detail, BorderLayout.SOUTH);
                listPanel.add(card);
                listPanel.add(Box.createVerticalStrut(6));
            }
        }
        listPanel.revalidate();
        listPanel.repaint();
        updateOkEnabled();
    }

    private void chooseAdditionalPaths() {
        FileChooserDescriptor descriptor = new FileChooserDescriptor(true, true, false, false, false, true);
        descriptor.setTitle("Select Folder or Files to Authorize for Analysis");
        VirtualFile baseDir = project != null ? ProjectUtil.guessProjectDir(project) : null;
        VirtualFile[] chosen = FileChooser.chooseFiles(descriptor, project, baseDir);
        for (VirtualFile vf : chosen) {
            if (vf == null) continue;
            Path nio = Path.of(vf.getPath());
            String canonical = WorkspacePathService.canonicalizePath(nio);
            if (items.containsKey(canonical)) {
                items.get(canonical).checkBox.setSelected(true);
                continue;
            }
            boolean isDir = vf.isDirectory();
            Path wsRoot = isDir ? nio : WorkspacePathService.resolveEnclosingWorkspaceRoot(nio, System.getProperty("user.home", ""));
            String wsCanonical = wsRoot != null ? WorkspacePathService.canonicalizePath(wsRoot) : canonical;
            String summary = isDir ? "Directory (selected via chooser)" : "File — workspace: " + wsCanonical;
            WorkspacePathService.DetectedPathTarget target = new WorkspacePathService.DetectedPathTarget(
                    canonical, canonical, wsCanonical, isDir, summary
            );
            items.put(canonical, new TargetItem(target, true));
        }
        rebuildItemsList();
    }

    private void updateOkEnabled() {
        boolean anySelected = items.values().stream().anyMatch(i -> i.checkBox.isSelected());
        setOKActionEnabled(anySelected);
    }

    public List<WorkspacePathService.DetectedPathTarget> getApprovedTargets() {
        List<WorkspacePathService.DetectedPathTarget> out = new ArrayList<>();
        for (TargetItem item : items.values()) {
            if (item.checkBox.isSelected()) {
                out.add(item.target);
            }
        }
        return out;
    }

    public List<String> getApprovedWorkspaceDirectories() {
        Set<String> dirs = new LinkedHashSet<>();
        for (WorkspacePathService.DetectedPathTarget t : getApprovedTargets()) {
            if (t.workspaceDirectory() != null && !t.workspaceDirectory().isBlank()) {
                dirs.add(t.workspaceDirectory());
            }
        }
        return new ArrayList<>(dirs);
    }

    public boolean isRememberForSession() {
        return rememberForSessionCheck.isSelected();
    }

    public boolean isSkipUnrelatedActiveEditor() {
        return hasUnrelatedActiveEditor && focusApprovedOnlyCheck.isSelected();
    }
}
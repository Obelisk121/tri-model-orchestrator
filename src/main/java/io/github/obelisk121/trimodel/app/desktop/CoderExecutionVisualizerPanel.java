package io.github.obelisk121.trimodel.app.desktop;

import io.github.obelisk121.trimodel.app.GitWorktreeService;
import io.github.obelisk121.trimodel.app.SshMountService;
import io.github.obelisk121.trimodel.app.StudioWorkspaceService;
import io.github.obelisk121.trimodel.model.ModelProgressEvent;
import io.github.obelisk121.trimodel.model.ProposedFileChange;

import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Interactive Coder & Git Worktree workspace inside Tri-Model AI Studio.
 * Displays all workspace/worktree files immediately, allows checking specific files to focus Coder,
 * streams real-time tool/file progress events and live output, manages isolated Git worktrees,
 * previews unified diffs or line-numbered source code, and supports atomic Apply & Undo.
 */
public final class CoderExecutionVisualizerPanel extends JPanel {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int CHECKBOX_HIT_WIDTH = 28;

    public enum NodeState {
        IDLE,
        AWAITING_APPROVAL,
        ACTIVE,
        DONE,
        WARN,
        ERROR
    }

    public enum FileApplyStatus {
        STAGED,
        WRITTEN,
        REVERTED,
        IDENTICAL,
        BLOCKED
    }

    public enum LiveTouchState {
        NONE,
        READING,
        READ,
        EDITING
    }

    public enum FileFilterMode {
        ALL,
        CHANGED,
        CHECKED
    }

    public record FileOperationCard(
            ProposedFileChange change,
            StudioWorkspaceService.FileDiffResult diff,
            FileApplyStatus status,
            String targetBadge
    ) {
    }

    public record WorktreeComboItem(
            String path,
            String branch,
            boolean isGitRepo,
            boolean isMainCheckout,
            int changedCount,
            String label
    ) {
        @Override
        public String toString() {
            return label;
        }
    }

    private static final class WorkspaceFileRow {
        final String relativePath;
        long sizeBytes;
        boolean focused;
        LiveTouchState liveTouch = LiveTouchState.NONE;
        GitWorktreeService.ChangeKind gitChangeKind = null;
        FileApplyStatus applyStatus = null;
        StudioWorkspaceService.FileDiffResult diff = null;
        ProposedFileChange proposedChange = null;
        String targetBadge = "";

        WorkspaceFileRow(String relativePath, long sizeBytes) {
            this.relativePath = relativePath;
            this.sizeBytes = sizeBytes;
        }

        boolean isChangedOrOperated() {
            if (gitChangeKind != null) {
                return true;
            }
            return applyStatus != null && applyStatus != FileApplyStatus.IDENTICAL;
        }

        int sortPriority() {
            if (liveTouch == LiveTouchState.EDITING || liveTouch == LiveTouchState.READING) {
                return 0;
            }
            if (isChangedOrOperated()) {
                return 1;
            }
            if (focused) {
                return 2;
            }
            if (liveTouch == LiveTouchState.READ) {
                return 3;
            }
            return 4;
        }
    }

    private DesktopTheme theme;
    private StudioWorkspaceService workspaceService;
    private GitWorktreeService gitWorktreeService;
    private SshMountService sshMountService;

    private String mainWorkspaceRoot = "";
    private String activeWorkingDirectory = "";
    private GitWorktreeService.RepoStatus mainRepoStatus = GitWorktreeService.RepoStatus.notGit("");
    private boolean suppressWorktreeComboEvents = false;

    // Top Row 1: Git Worktree Toolbar
    private final DefaultComboBoxModel<WorktreeComboItem> worktreeComboModel = new DefaultComboBoxModel<>();
    private final JComboBox<WorktreeComboItem> worktreeCombo = new JComboBox<>(worktreeComboModel);
    private final JButton newWorktreeBtn = new JButton("+ New Worktree");
    private final JCheckBox isolateWorktreeCheck = new JCheckBox("Auto-isolate in worktree", true);
    private final JButton refreshFilesBtn = new JButton("↻");
    private final JButton applyWorktreeToMainBtn = new JButton("✓ Apply → Main");
    private final JButton removeWorktreeBtn = new JButton("Remove");

    // Top Row 2: 4-Node Pipeline + Live Progress Bar Strip
    private final PipelineCanvas pipelineCanvas;
    private final JProgressBar liveProgressBar = new JProgressBar(0, 100);
    private final JLabel liveStatusLabel = new JLabel("Select a workspace folder to browse files and run Coder.");
    private final JLabel liveMetricsLabel = new JLabel("");
    private final JButton stopCoderInlineBtn = new JButton("■ Stop");

    // Top Row 3: Instructions + Primary Action Buttons
    private final JTextField directiveField = new JTextField();
    private final JCheckBox autoApplyCheck = new JCheckBox("Auto-write changes (Undoable)", true);
    private final JButton approveAndCodeBtn = new JButton("✓ Approve & Run Coder");
    private final JButton declineGateBtn = new JButton("✕ Decline");
    private final JButton writeStagedBtn = new JButton("✓ Apply Staged");
    private final JButton undoChangesBtn = new JButton("↶ Undo");

    // Left Split: Always-Visible Workspace / Worktree File Explorer
    private FileFilterMode filterMode = FileFilterMode.ALL;
    private final JButton filterAllBtn = new JButton("All (0)");
    private final JButton filterChangedBtn = new JButton("Changed (0)");
    private final JButton filterCheckedBtn = new JButton("Checked (0)");
    private final JButton clearChecksBtn = new JButton("Clear");
    private final JTextField fileSearchField = new JTextField();
    private final JLabel explorerHintLabel = new JLabel("☑ Check files to focus Coder • Click file to preview");
    private final DefaultListModel<WorkspaceFileRow> visibleFilesModel = new DefaultListModel<>();
    private final JList<WorkspaceFileRow> fileExplorerList = new JList<>(visibleFilesModel);

    // Master file state
    private final Map<String, WorkspaceFileRow> allFileRows = new LinkedHashMap<>();
    private final Set<String> focusedPaths = new LinkedHashSet<>();
    private final List<FileOperationCard> explicitOperationCards = new ArrayList<>();

    // Right Split: Compact Step Log + Tabbed Diff/Source Preview & Live Coder Stream
    private final JTextArea activityLogArea = new JTextArea(4, 40);
    private final JLabel previewHeaderLabel = new JLabel("Click any file on the left to inspect source code or unified diff");
    private final JButton showDiffPreviewBtn = new JButton("Diff / File Preview");
    private final JButton showLiveStreamBtn = new JButton("Live Coder Stream");
    private final CardLayout previewCards = new CardLayout();
    private final JPanel previewCardHost = new JPanel(previewCards);
    private boolean showingLiveStream = false;

    private final VisualizerDiffTableModel diffModel = new VisualizerDiffTableModel();
    private final JTable diffTable = new JTable(diffModel);
    private final JTextArea liveStreamArea = new JTextArea();

    // Pipeline 4-stage live state
    private final NodeState[] nodeStates = {
            NodeState.IDLE, NodeState.IDLE, NodeState.IDLE, NodeState.IDLE
    };
    private final String[] nodeTitles = {
            "1. Plan / Task",
            "2. Coder Agent",
            "3. Worktree & Diff",
            "4. Main Workspace"
    };
    private final String[] nodeSubtitles = {
            "Ready for task",
            "Idle",
            "0 changed files",
            "Untouched"
    };

    private long activeStageStartMs = 0L;
    private int activeTimedNodeIndex = -1;
    private String activeTimedBaseText = "";
    private int pulseTick = 0;
    private final Timer pulseTimer;
    private final Timer worktreeWatchTimer;
    private final AtomicBoolean worktreePollInFlight = new AtomicBoolean(false);

    // Live progress telemetry during an active Coder run
    private final Set<String> liveFilesRead = new LinkedHashSet<>();
    private final Set<String> liveFilesEdited = new LinkedHashSet<>();
    private long liveStreamChars = 0L;
    private String lastLoggedMilestone = "";
    private final StringBuilder pendingStreamBuf = new StringBuilder();
    private final AtomicBoolean streamFlushScheduled = new AtomicBoolean(false);

    // Callbacks wired by TriModelDesktopFrame
    private Consumer<String> onApproveTriggered = notes -> {};
    private Runnable onDeclineGateTriggered = () -> {};
    private Runnable onWriteStagedTriggered = () -> {};
    private Runnable onUndoTriggered = () -> {};
    private Runnable onStopTriggered = () -> {};
    private Consumer<String> onStatusNotification = msg -> {};
    private Consumer<Boolean> onAutoApplyToggled = enabled -> {};
    private BooleanSupplier canUndoSupplier = () -> false;
    private BooleanSupplier hasPromptFallbackSupplier = () -> false;

    private boolean waitingAtMidPipelineGate = false;
    private boolean coderBusy = false;
    private boolean hasApprovableOutput = false;

    public CoderExecutionVisualizerPanel(DesktopTheme initialTheme, boolean initialAutoApply) {
        super(new BorderLayout());
        this.theme = initialTheme;
        this.autoApplyCheck.setSelected(initialAutoApply);
        this.pipelineCanvas = new PipelineCanvas();

        this.pulseTimer = new Timer(350, e -> {
            if (!isDisplayable()) {
                ((Timer) e.getSource()).stop();
                return;
            }
            pulseTick = (pulseTick + 1) % 20;
            if (activeTimedNodeIndex >= 0 && activeTimedNodeIndex < 4 && activeStageStartMs > 0L) {
                long secs = Math.max(1L, (System.currentTimeMillis() - activeStageStartMs) / 1000L);
                nodeSubtitles[activeTimedNodeIndex] = activeTimedBaseText + " (" + secs + "s)";
                updateLiveMetricsText();
            }
            pipelineCanvas.repaint();
        });

        this.worktreeWatchTimer = new Timer(1600, e -> {
            if (!isDisplayable()) {
                ((Timer) e.getSource()).stop();
                return;
            }
            if (coderBusy) {
                pollWorktreeChangesAsync();
            }
        });

        buildLayout();
        wireInternalListeners();
        refreshActionButtons();
    }

    public void setServices(
            StudioWorkspaceService workspaceService,
            GitWorktreeService gitWorktreeService,
            SshMountService sshMountService
    ) {
        this.workspaceService = workspaceService;
        this.gitWorktreeService = gitWorktreeService;
        this.sshMountService = sshMountService;
    }

    public void setStopAndStatusCallbacks(
            Runnable onStopTriggered,
            Consumer<String> onStatusNotification,
            BooleanSupplier hasPromptFallbackSupplier
    ) {
        this.onStopTriggered = onStopTriggered != null ? onStopTriggered : () -> {};
        this.onStatusNotification = onStatusNotification != null ? onStatusNotification : msg -> {};
        this.hasPromptFallbackSupplier = hasPromptFallbackSupplier != null ? hasPromptFallbackSupplier : () -> false;
        refreshActionButtons();
    }

    public void disposeTimers() {
        pulseTimer.stop();
        worktreeWatchTimer.stop();
    }

    public void setTheme(DesktopTheme newTheme) {
        this.theme = newTheme;
        String savedDirective = directiveField.getText();
        String savedFilter = fileSearchField.getText();
        WorkspaceFileRow prevSel = fileExplorerList.getSelectedValue();
        String prevSelPath = prevSel != null ? prevSel.relativePath : null;

        removeAll();
        buildLayout();
        directiveField.setText(savedDirective);
        fileSearchField.setText(savedFilter);
        rebuildVisibleFileList(prevSelPath);
        updateViewToggleStyles();
        refreshActionButtons();
        revalidate();
        repaint();
    }

    public void setCallbacks(
            Consumer<String> onApproveTriggered,
            Runnable onDeclineGateTriggered,
            Runnable onWriteStagedTriggered,
            Runnable onUndoTriggered,
            Consumer<Boolean> onAutoApplyToggled,
            BooleanSupplier canUndoSupplier
    ) {
        this.onApproveTriggered = onApproveTriggered != null ? onApproveTriggered : notes -> {};
        this.onDeclineGateTriggered = onDeclineGateTriggered != null ? onDeclineGateTriggered : () -> {};
        this.onWriteStagedTriggered = onWriteStagedTriggered != null ? onWriteStagedTriggered : () -> {};
        this.onUndoTriggered = onUndoTriggered != null ? onUndoTriggered : () -> {};
        this.onAutoApplyToggled = onAutoApplyToggled != null ? onAutoApplyToggled : b -> {};
        this.canUndoSupplier = canUndoSupplier != null ? canUndoSupplier : () -> false;
        refreshActionButtons();
    }

    public boolean isAutoApplySelected() {
        return autoApplyCheck.isSelected();
    }

    public void setAutoApplySelected(boolean selected) {
        autoApplyCheck.setSelected(selected);
    }

    public boolean isIsolateWorktreeSelected() {
        return isolateWorktreeCheck.isSelected();
    }

    public void setIsolateWorktreeSelected(boolean selected) {
        isolateWorktreeCheck.setSelected(selected);
    }

    public String getDirectiveNotes() {
        return directiveField.getText() == null ? "" : directiveField.getText().trim();
    }

    public void setDirectiveNotes(String notes) {
        directiveField.setText(notes == null ? "" : notes);
        refreshActionButtons();
    }

    public String getActiveWorkingDirectory() {
        if (!activeWorkingDirectory.isBlank()) {
            return activeWorkingDirectory;
        }
        return mainWorkspaceRoot;
    }

    public boolean isActiveLinkedWorktree() {
        WorktreeComboItem sel = (WorktreeComboItem) worktreeCombo.getSelectedItem();
        return sel != null && sel.isGitRepo() && !sel.isMainCheckout();
    }

    public boolean isLocalGitRepositoryAvailable() {
        return mainRepoStatus.isGitRepo() && !isSshMountedWorkspace(mainWorkspaceRoot);
    }

    public List<String> getFocusedRelativePaths() {
        return List.copyOf(focusedPaths);
    }

    public void setFocusedRelativePaths(List<String> paths) {
        focusedPaths.clear();
        if (paths != null) {
            for (String p : paths) {
                if (p != null && !p.isBlank()) {
                    focusedPaths.add(p.trim());
                }
            }
        }
        for (WorkspaceFileRow row : allFileRows.values()) {
            row.focused = focusedPaths.contains(row.relativePath);
        }
        rebuildVisibleFileList(getSelectedFilePath());
        refreshActionButtons();
    }

    /**
     * Returns the count of changed, staged, or operated files (preserving test contract).
     */
    public int getFileOperationCount() {
        int changed = countChangedRows();
        return Math.max(changed, explicitOperationCards.size());
    }

    /**
     * Returns the total number of workspace/worktree files loaded in the file explorer.
     */
    public int getWorkspaceFileCount() {
        return allFileRows.size();
    }

    /* ------------------------------------------------------------------------
       Workspace & Git Worktree Synchronization
       ------------------------------------------------------------------------ */
    public void syncMainWorkspaceRoot(String workspaceRoot) {
        String cleanRoot = workspaceRoot == null ? "" : workspaceRoot.trim();
        boolean rootChanged = !cleanRoot.equals(this.mainWorkspaceRoot);
        this.mainWorkspaceRoot = cleanRoot;

        if (rootChanged) {
            focusedPaths.clear();
            explicitOperationCards.clear();
        }

        if (cleanRoot.isEmpty() || workspaceService == null) {
            this.mainRepoStatus = GitWorktreeService.RepoStatus.notGit("No workspace selected");
            this.activeWorkingDirectory = "";
            populateNonGitWorktreeCombo("(No workspace folder selected — click Folder above)");
            allFileRows.clear();
            rebuildVisibleFileList(null);
            liveStatusLabel.setForeground(theme.textSecondary);
            liveStatusLabel.setText("Click 'Folder' or 'SSH Mount...' in the top header to load your project files.");
            refreshActionButtons();
            return;
        }

        boolean sshMounted = isSshMountedWorkspace(cleanRoot);
        if (!sshMounted && gitWorktreeService != null) {
            this.mainRepoStatus = gitWorktreeService.inspectRepository(cleanRoot);
        } else {
            this.mainRepoStatus = GitWorktreeService.RepoStatus.notGit(
                    sshMounted ? "Remote SSH workspace" : "Local folder");
        }

        if (mainRepoStatus.isGitRepo() && !sshMounted) {
            reloadGitWorktreeCombo(rootChanged ? mainRepoStatus.repoRoot() : activeWorkingDirectory);
        } else {
            this.activeWorkingDirectory = cleanRoot;
            String label = sshMounted && sshMountService != null && sshMountService.getActiveMount() != null
                    ? "SSH Mount: " + sshMountService.getActiveMount().displayBadge()
                    : "Local Folder: " + shortFolderName(cleanRoot);
            populateNonGitWorktreeCombo(label);
        }

        refreshWorkspaceExplorer();
    }

    private void populateNonGitWorktreeCombo(String label) {
        suppressWorktreeComboEvents = true;
        try {
            worktreeComboModel.removeAllElements();
            worktreeComboModel.addElement(new WorktreeComboItem(
                    activeWorkingDirectory, "", false, true, 0, label
            ));
        } finally {
            suppressWorktreeComboEvents = false;
        }
    }

    private void reloadGitWorktreeCombo(String preferredPathToSelect) {
        if (gitWorktreeService == null || !mainRepoStatus.isGitRepo()) {
            return;
        }
        List<GitWorktreeService.WorktreeInfo> worktrees =
                gitWorktreeService.listWorktrees(mainRepoStatus.mainRepoRoot());
        suppressWorktreeComboEvents = true;
        try {
            worktreeComboModel.removeAllElements();
            WorktreeComboItem toSelect = null;
            for (GitWorktreeService.WorktreeInfo wt : worktrees) {
                WorktreeComboItem item = new WorktreeComboItem(
                        wt.path(),
                        wt.branch(),
                        true,
                        wt.isMainCheckout(),
                        wt.changedFileCount(),
                        wt.displayLabel()
                );
                worktreeComboModel.addElement(item);
                if (preferredPathToSelect != null && preferredPathToSelect.equals(wt.path())) {
                    toSelect = item;
                } else if (toSelect == null && wt.isMainCheckout()) {
                    toSelect = item;
                }
            }
            if (toSelect != null) {
                worktreeCombo.setSelectedItem(toSelect);
                this.activeWorkingDirectory = toSelect.path();
            } else if (worktreeComboModel.getSize() > 0) {
                WorktreeComboItem first = worktreeComboModel.getElementAt(0);
                worktreeCombo.setSelectedItem(first);
                this.activeWorkingDirectory = first.path();
            }
        } finally {
            suppressWorktreeComboEvents = false;
        }
    }

    /**
     * Ensures an isolated Git worktree is active before running Coder when
     * "Auto-isolate Coder in Git worktree" is checked on a local Git repository.
     * Returns the effective directory where Coder should execute.
     */
    public String prepareTargetDirectoryForCoderRun() {
        if (!isLocalGitRepositoryAvailable() || gitWorktreeService == null) {
            return getActiveWorkingDirectory();
        }
        if (isActiveLinkedWorktree()) {
            return activeWorkingDirectory;
        }
        if (!isolateWorktreeCheck.isSelected()) {
            return getActiveWorkingDirectory();
        }

        // Reuse an existing linked ai/coder-* worktree if one already exists, otherwise create a fresh one
        for (int i = 0; i < worktreeComboModel.getSize(); i++) {
            WorktreeComboItem item = worktreeComboModel.getElementAt(i);
            if (!item.isMainCheckout() && item.branch().startsWith("ai/")) {
                selectWorktreeByPath(item.path());
                appendLog("⎇ Switched to isolated Git worktree '" + item.branch() + "' (" + item.path() + ")");
                return activeWorkingDirectory;
            }
        }

        GitWorktreeService.CreateWorktreeResult created =
                gitWorktreeService.createWorktree(mainRepoStatus.mainRepoRoot(), GitWorktreeService.suggestBranchName());
        if (created.success() && created.worktree() != null) {
            reloadGitWorktreeCombo(created.worktree().path());
            refreshWorkspaceExplorer();
            appendLog("⎇ " + created.message());
            onStatusNotification.accept(created.message());
            return activeWorkingDirectory;
        } else {
            appendLog("⚠ Could not auto-create Git worktree (" + created.message() + ") — running in current checkout.");
            return getActiveWorkingDirectory();
        }
    }

    public GitWorktreeService.CreateWorktreeResult createAndSelectWorktree(String branchName) {
        if (gitWorktreeService == null || !isLocalGitRepositoryAvailable()) {
            return new GitWorktreeService.CreateWorktreeResult(false, null,
                    "Select a local Git repository folder first to create a Git worktree.");
        }
        GitWorktreeService.CreateWorktreeResult res =
                gitWorktreeService.createWorktree(mainRepoStatus.mainRepoRoot(), branchName);
        if (res.success() && res.worktree() != null) {
            explicitOperationCards.clear();
            reloadGitWorktreeCombo(res.worktree().path());
            refreshWorkspaceExplorer();
            appendLog("⎇ " + res.message());
            liveStatusLabel.setForeground(theme.statusOk);
            liveStatusLabel.setText("Active Git worktree: " + res.worktree().branch()
                    + " — main checkout stays untouched until you click '✓ Apply Worktree → Main'.");
            onStatusNotification.accept(res.message());
        }
        return res;
    }

    public GitWorktreeService.ApplyWorktreeResult applyActiveWorktreeToMain() {
        if (gitWorktreeService == null || workspaceService == null || !isActiveLinkedWorktree()) {
            return new GitWorktreeService.ApplyWorktreeResult(false, List.of(), 0,
                    "Select a linked Git worktree with changes first.");
        }
        GitWorktreeService.ApplyWorktreeResult res = gitWorktreeService.applyWorktreeChangesToMain(
                activeWorkingDirectory, mainRepoStatus.mainRepoRoot(), workspaceService);
        if (res.success()) {
            nodeStates[3] = NodeState.DONE;
            nodeSubtitles[3] = "Applied " + res.appliedFiles().size() + " file(s) to main";
            appendLog("✓ " + res.message());
            liveStatusLabel.setForeground(theme.statusOk);
            liveStatusLabel.setText(res.message());
            onStatusNotification.accept(res.message());
            pipelineCanvas.repaint();
        } else {
            appendLog("⚠ " + res.message());
            liveStatusLabel.setForeground(theme.statusWarn);
            liveStatusLabel.setText(res.message());
        }
        refreshActionButtons();
        return res;
    }

    public String removeActiveWorktree() {
        if (gitWorktreeService == null || !isActiveLinkedWorktree()) {
            return "Select a linked Git worktree to remove.";
        }
        String toRemove = activeWorkingDirectory;
        String err = gitWorktreeService.removeWorktree(mainRepoStatus.mainRepoRoot(), toRemove);
        if (err == null) {
            explicitOperationCards.clear();
            reloadGitWorktreeCombo(mainRepoStatus.mainRepoRoot());
            refreshWorkspaceExplorer();
            String msg = "Removed Git worktree " + shortFolderName(toRemove) + " and returned to main checkout.";
            appendLog("⎇ " + msg);
            liveStatusLabel.setForeground(theme.textSecondary);
            liveStatusLabel.setText(msg);
            onStatusNotification.accept(msg);
        }
        refreshActionButtons();
        return err;
    }

    public void selectWorktreeByPath(String path) {
        if (path == null || path.isBlank()) return;
        for (int i = 0; i < worktreeComboModel.getSize(); i++) {
            WorktreeComboItem item = worktreeComboModel.getElementAt(i);
            if (path.equals(item.path())) {
                suppressWorktreeComboEvents = true;
                try {
                    worktreeCombo.setSelectedIndex(i);
                    activeWorkingDirectory = item.path();
                } finally {
                    suppressWorktreeComboEvents = false;
                }
                explicitOperationCards.clear();
                refreshWorkspaceExplorer();
                return;
            }
        }
    }

    /**
     * Scans all files in the active workspace / SSH mount / Git worktree, overlays any live Git worktree
     * diffs and staged Coder file operations, and populates the left file explorer immediately.
     */
    public void refreshWorkspaceExplorer() {
        String targetDir = getActiveWorkingDirectory();
        String prevSelectedPath = getSelectedFilePath();

        Map<String, LiveTouchState> prevTouches = new LinkedHashMap<>();
        for (WorkspaceFileRow r : allFileRows.values()) {
            if (r.liveTouch != LiveTouchState.NONE) {
                prevTouches.put(r.relativePath, r.liveTouch);
            }
        }

        allFileRows.clear();
        if (workspaceService != null && !targetDir.isBlank()) {
            List<StudioWorkspaceService.WorkspaceFileEntry> diskFiles =
                    workspaceService.listWorkspaceFiles(targetDir, 600);
            for (StudioWorkspaceService.WorkspaceFileEntry entry : diskFiles) {
                WorkspaceFileRow row = new WorkspaceFileRow(entry.relativePath(), entry.sizeBytes());
                row.focused = focusedPaths.contains(entry.relativePath());
                row.liveTouch = prevTouches.getOrDefault(entry.relativePath(), LiveTouchState.NONE);
                allFileRows.put(entry.relativePath(), row);
            }
        }

        // Overlay Git changes if inside a Git checkout or linked worktree
        if (gitWorktreeService != null && !targetDir.isBlank() && !isSshMountedWorkspace(targetDir)) {
            GitWorktreeService.RepoStatus targetGit = gitWorktreeService.inspectRepository(targetDir);
            if (targetGit.isGitRepo()) {
                String baseRef = (!targetGit.isLinkedWorktree() || mainRepoStatus.headFull().isBlank())
                        ? "HEAD"
                        : mainRepoStatus.headFull();
                List<GitWorktreeService.WorktreeChangeEntry> gitChanges =
                        gitWorktreeService.collectWorktreeChangesAgainstBase(targetDir, baseRef);
                for (GitWorktreeService.WorktreeChangeEntry gc : gitChanges) {
                    WorkspaceFileRow row = allFileRows.computeIfAbsent(
                            gc.relativePath(), p -> new WorkspaceFileRow(p, gc.currentContent().length()));
                    row.focused = focusedPaths.contains(gc.relativePath());
                    row.gitChangeKind = gc.kind();
                    row.diff = gc.diff();
                    row.targetBadge = targetGit.isLinkedWorktree()
                            ? "Worktree: " + targetGit.branch()
                            : "Git: " + targetGit.branch();
                }
            }
        }

        // Overlay explicit staged/written Coder cards (e.g. from Markdown ### FILE: blocks or non-Git folders)
        for (FileOperationCard card : explicitOperationCards) {
            String rel = card.change().filePath();
            if (rel == null || rel.isBlank()) continue;
            WorkspaceFileRow row = allFileRows.computeIfAbsent(
                    rel, p -> new WorkspaceFileRow(p, card.change().code().length()));
            row.focused = focusedPaths.contains(rel);
            row.proposedChange = card.change();
            row.applyStatus = card.status();
            if (card.diff() != null) {
                row.diff = card.diff();
            }
            row.targetBadge = card.targetBadge();
        }

        int changedCount = countChangedRows();
        if (!coderBusy) {
            nodeSubtitles[2] = changedCount > 0
                    ? changedCount + " file(s) changed"
                    : allFileRows.size() + " file(s) in workspace";
            if (isActiveLinkedWorktree()) {
                WorktreeComboItem sel = (WorktreeComboItem) worktreeCombo.getSelectedItem();
                String br = sel != null && !sel.branch().isBlank() ? sel.branch() : "worktree";
                nodeSubtitles[3] = changedCount > 0
                        ? "Worktree '" + br + "' ready to apply"
                        : "Worktree '" + br + "' clean";
            }
            if (!hasApprovableOutput && liveStatusLabel.getText().startsWith("Select a workspace")) {
                liveStatusLabel.setForeground(theme.textSecondary);
                liveStatusLabel.setText("Loaded " + allFileRows.size() + " workspace files"
                        + (changedCount > 0 ? " (" + changedCount + " with changes)" : "")
                        + ". Click any file to inspect, or check files to focus Coder.");
            }
        }

        rebuildVisibleFileList(prevSelectedPath);
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    private void pollWorktreeChangesAsync() {
        String targetDir = getActiveWorkingDirectory();
        if (gitWorktreeService == null || targetDir.isBlank() || isSshMountedWorkspace(targetDir)) {
            return;
        }
        if (!worktreePollInFlight.compareAndSet(false, true)) {
            return;
        }
        String mainHead = mainRepoStatus.headFull();
        Thread t = new Thread(() -> {
            try {
                GitWorktreeService.RepoStatus st = gitWorktreeService.inspectRepository(targetDir);
                if (!st.isGitRepo()) {
                    return;
                }
                String baseRef = (!st.isLinkedWorktree() || mainHead.isBlank()) ? "HEAD" : mainHead;
                List<GitWorktreeService.WorktreeChangeEntry> changes =
                        gitWorktreeService.collectWorktreeChangesAgainstBase(targetDir, baseRef);
                SwingUtilities.invokeLater(() -> applyPolledGitChangesOnEdt(st, changes));
            } finally {
                worktreePollInFlight.set(false);
            }
        }, "TriModel-WorktreeWatcher");
        t.setDaemon(true);
        t.start();
    }

    private void applyPolledGitChangesOnEdt(
            GitWorktreeService.RepoStatus st,
            List<GitWorktreeService.WorktreeChangeEntry> changes
    ) {
        String prevSelected = getSelectedFilePath();
        for (WorkspaceFileRow row : allFileRows.values()) {
            row.gitChangeKind = null;
        }
        for (GitWorktreeService.WorktreeChangeEntry gc : changes) {
            WorkspaceFileRow row = allFileRows.computeIfAbsent(
                    gc.relativePath(), p -> new WorkspaceFileRow(p, gc.currentContent().length()));
            row.gitChangeKind = gc.kind();
            row.diff = gc.diff();
            row.targetBadge = st.isLinkedWorktree() ? "Worktree: " + st.branch() : "Git: " + st.branch();
            liveFilesEdited.add(gc.relativePath());
        }
        if (!changes.isEmpty()) {
            nodeStates[2] = NodeState.ACTIVE;
            nodeSubtitles[2] = changes.size() + " file(s) modified live";
        }
        updateLiveMetricsText();
        rebuildVisibleFileList(prevSelected);
        pipelineCanvas.repaint();
    }

    /* ------------------------------------------------------------------------
       UI Layout Construction
       ------------------------------------------------------------------------ */
    private void buildLayout() {
        setBackground(theme.bgApp);

        JPanel northStack = new JPanel(new BorderLayout());
        northStack.setBackground(theme.bgSurface);
        northStack.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle));

        // 1. Git Worktree & Workspace Target Bar (flexible CENTER combo — zero overlap at any width)
        JPanel worktreeBar = new JPanel(new BorderLayout(8, 0));
        worktreeBar.setBackground(theme.bgElevated);
        worktreeBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(6, 12, 6, 12)
        ));

        JLabel wtLbl = new JLabel("WORKTREE");
        wtLbl.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        wtLbl.setForeground(theme.textMuted);
        worktreeBar.add(wtLbl, BorderLayout.WEST);

        worktreeCombo.updateUI();
        worktreeCombo.setFont(theme.fontMonoSmall);
        worktreeCombo.setBackground(theme.bgInput);
        worktreeCombo.setForeground(theme.textPrimary);
        worktreeCombo.setMinimumSize(new Dimension(120, 26));
        worktreeCombo.setPreferredSize(new Dimension(240, 26));
        worktreeCombo.setToolTipText("Switch between your Main Git Checkout and isolated Git worktrees");
        worktreeBar.add(worktreeCombo, BorderLayout.CENTER);

        JPanel wtRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        wtRight.setOpaque(false);

        theme.styleCompactButton(newWorktreeBtn);
        newWorktreeBtn.setToolTipText("Create a separate Git worktree branch so Coder edits in isolation without touching your main branch");

        isolateWorktreeCheck.setOpaque(false);
        isolateWorktreeCheck.setFont(theme.fontSmall);
        isolateWorktreeCheck.setForeground(theme.textSecondary);
        isolateWorktreeCheck.setToolTipText("Automatically run Coder inside a dedicated Git worktree branch (fast direct CLI edits, zero risk to main)");

        theme.styleCompactButton(refreshFilesBtn);
        refreshFilesBtn.setToolTipText("Rescan files and Git status in the active workspace / worktree");

        theme.stylePrimaryButton(applyWorktreeToMainBtn);
        applyWorktreeToMainBtn.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        applyWorktreeToMainBtn.setToolTipText("Copy all modified/new/deleted files from this isolated Git worktree back into your Main Checkout (Undoable)");

        theme.styleCompactButton(removeWorktreeBtn);
        removeWorktreeBtn.setToolTipText("Remove the currently selected linked Git worktree and switch back to Main Checkout");

        wtRight.add(newWorktreeBtn);
        wtRight.add(isolateWorktreeCheck);
        wtRight.add(refreshFilesBtn);
        wtRight.add(applyWorktreeToMainBtn);
        wtRight.add(removeWorktreeBtn);
        worktreeBar.add(wtRight, BorderLayout.EAST);
        northStack.add(worktreeBar, BorderLayout.NORTH);

        // 2. 4-Stage Visual Pipeline + Live Progress Bar Strip
        JPanel middleProgressWrap = new JPanel(new BorderLayout());
        middleProgressWrap.setBackground(theme.bgSurface);

        pipelineCanvas.setPreferredSize(new Dimension(720, 74));
        pipelineCanvas.setBackground(theme.bgSurface);
        middleProgressWrap.add(pipelineCanvas, BorderLayout.NORTH);

        JPanel progressStrip = new JPanel(new BorderLayout(10, 0));
        progressStrip.setBackground(theme.bgSurface);
        progressStrip.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(5, 12, 6, 12)
        ));

        JPanel progLeft = new JPanel(new BorderLayout(8, 0));
        progLeft.setOpaque(false);
        liveProgressBar.setPreferredSize(new Dimension(130, 10));
        liveProgressBar.setBackground(theme.bgElevated);
        liveProgressBar.setForeground(theme.accentPrimary);
        liveProgressBar.setBorder(BorderFactory.createLineBorder(theme.borderDefault, 1));

        liveStatusLabel.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        liveStatusLabel.setForeground(theme.textSecondary);
        progLeft.add(liveProgressBar, BorderLayout.WEST);
        progLeft.add(liveStatusLabel, BorderLayout.CENTER);
        progressStrip.add(progLeft, BorderLayout.CENTER);

        JPanel progRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        progRight.setOpaque(false);
        liveMetricsLabel.setFont(theme.fontMonoSmall);
        liveMetricsLabel.setForeground(theme.textMuted);
        theme.styleDangerButton(stopCoderInlineBtn);
        stopCoderInlineBtn.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        stopCoderInlineBtn.setVisible(coderBusy);
        progRight.add(liveMetricsLabel);
        progRight.add(stopCoderInlineBtn);
        progressStrip.add(progRight, BorderLayout.EAST);

        middleProgressWrap.add(progressStrip, BorderLayout.SOUTH);
        northStack.add(middleProgressWrap, BorderLayout.CENTER);

        // 3. Single Clear Instructions & Action Bar
        JPanel controlBar = new JPanel(new BorderLayout(10, 0));
        controlBar.setBackground(theme.bgElevated);
        controlBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(7, 12, 7, 12)
        ));

        JPanel directiveBox = new JPanel(new BorderLayout(6, 0));
        directiveBox.setOpaque(false);
        JLabel dirLbl = new JLabel("Coder Instructions:");
        dirLbl.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        dirLbl.setForeground(theme.textSecondary);
        directiveField.setFont(theme.fontSans);
        directiveField.setBackground(theme.bgInput);
        directiveField.setForeground(theme.textPrimary);
        directiveField.setCaretColor(theme.textPrimary);
        directiveField.setBorder(theme.inputBorder());
        directiveField.setToolTipText("Instructions or steering note for Coder (press Enter or click Run Coder)");
        directiveBox.add(dirLbl, BorderLayout.WEST);
        directiveBox.add(directiveField, BorderLayout.CENTER);
        controlBar.add(directiveBox, BorderLayout.CENTER);

        JPanel actionBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        actionBtns.setOpaque(false);
        autoApplyCheck.setOpaque(false);
        autoApplyCheck.setFont(theme.fontSmall);
        autoApplyCheck.setForeground(theme.textSecondary);

        theme.styleDangerButton(declineGateBtn);
        theme.styleSuccessButton(approveAndCodeBtn);
        theme.stylePrimaryButton(writeStagedBtn);
        theme.styleSecondaryButton(undoChangesBtn);

        actionBtns.add(autoApplyCheck);
        actionBtns.add(declineGateBtn);
        actionBtns.add(approveAndCodeBtn);
        actionBtns.add(writeStagedBtn);
        actionBtns.add(undoChangesBtn);
        controlBar.add(actionBtns, BorderLayout.EAST);

        northStack.add(controlBar, BorderLayout.SOUTH);
        add(northStack, BorderLayout.NORTH);

        // Center Main Split: Left = Workspace / Worktree File Explorer, Right = Activity Feed + Diff/Stream Inspector
        JPanel leftExplorer = buildLeftFileExplorerPane();
        JPanel rightInspector = buildRightInspectorPane();

        JSplitPane mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftExplorer, rightInspector);
        mainSplit.setDividerLocation(325);
        mainSplit.setDividerSize(5);
        mainSplit.setContinuousLayout(true);
        mainSplit.setBorder(BorderFactory.createEmptyBorder());
        add(mainSplit, BorderLayout.CENTER);
    }

    private JPanel buildLeftFileExplorerPane() {
        JPanel pane = new JPanel(new BorderLayout());
        pane.setBackground(theme.bgSurface);
        pane.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, theme.borderSubtle));

        JPanel topBox = new JPanel(new BorderLayout(0, 5));
        topBox.setBackground(theme.bgElevated);
        topBox.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(7, 8, 7, 8)
        ));

        // Filter pills row
        JPanel filterRow = new JPanel(new BorderLayout(4, 0));
        filterRow.setOpaque(false);
        JPanel pills = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        pills.setOpaque(false);
        theme.styleCompactButton(filterAllBtn);
        theme.styleCompactButton(filterChangedBtn);
        theme.styleCompactButton(filterCheckedBtn);
        pills.add(filterAllBtn);
        pills.add(filterChangedBtn);
        pills.add(filterCheckedBtn);
        filterRow.add(pills, BorderLayout.WEST);

        theme.styleCompactButton(clearChecksBtn);
        clearChecksBtn.setToolTipText("Uncheck all focused files");
        filterRow.add(clearChecksBtn, BorderLayout.EAST);
        topBox.add(filterRow, BorderLayout.NORTH);

        // Search input
        JPanel searchWrap = new JPanel(new BorderLayout(5, 0));
        searchWrap.setOpaque(false);
        JLabel findLbl = new JLabel("Filter:");
        findLbl.setFont(theme.fontSmall);
        findLbl.setForeground(theme.textMuted);
        fileSearchField.setFont(theme.fontMonoSmall);
        fileSearchField.setBackground(theme.bgInput);
        fileSearchField.setForeground(theme.textPrimary);
        fileSearchField.setCaretColor(theme.textPrimary);
        fileSearchField.setBorder(theme.inputBorder());
        fileSearchField.setToolTipText("Type any filename or directory path to filter workspace files");
        searchWrap.add(findLbl, BorderLayout.WEST);
        searchWrap.add(fileSearchField, BorderLayout.CENTER);
        topBox.add(searchWrap, BorderLayout.CENTER);

        explorerHintLabel.setFont(theme.fontSmall.deriveFont(10.5f));
        explorerHintLabel.setForeground(theme.textMuted);
        topBox.add(explorerHintLabel, BorderLayout.SOUTH);
        pane.add(topBox, BorderLayout.NORTH);

        fileExplorerList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        fileExplorerList.setBackground(theme.bgSurface);
        fileExplorerList.setCellRenderer(new WorkspaceFileRowRenderer());
        JScrollPane filesScroll = new JScrollPane(fileExplorerList);
        filesScroll.setBorder(BorderFactory.createEmptyBorder());
        pane.add(filesScroll, BorderLayout.CENTER);
        return pane;
    }

    private JPanel buildRightInspectorPane() {
        // Top compact live step feed
        JPanel logPanel = new JPanel(new BorderLayout());
        logPanel.setBackground(theme.bgSurface);

        JLabel logHdr = new JLabel("  LIVE PROGRESS & GIT WORKTREE LOG");
        logHdr.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        logHdr.setForeground(theme.textMuted);
        logHdr.setOpaque(true);
        logHdr.setBackground(theme.bgElevated);
        logHdr.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(5, 6, 5, 6)
        ));
        logPanel.add(logHdr, BorderLayout.NORTH);

        activityLogArea.setEditable(false);
        activityLogArea.setLineWrap(true);
        activityLogArea.setWrapStyleWord(true);
        activityLogArea.setFont(theme.fontMonoSmall);
        activityLogArea.setBackground(theme.bgCode);
        activityLogArea.setForeground(theme.textSecondary);
        activityLogArea.setBorder(BorderFactory.createEmptyBorder(6, 10, 6, 10));
        if (activityLogArea.getText().isBlank()) {
            activityLogArea.setText("Ready. Browse or check files on the left, optionally isolate in a Git worktree above, and run Coder.\n");
        }
        JScrollPane logScroll = new JScrollPane(activityLogArea);
        logScroll.setBorder(BorderFactory.createEmptyBorder());
        logPanel.add(logScroll, BorderLayout.CENTER);

        // Bottom: Dual-mode Diff / Source Preview & Live Coder Stream
        JPanel previewPanel = new JPanel(new BorderLayout());
        previewPanel.setBackground(theme.bgSurface);

        JPanel previewHdr = new JPanel(new BorderLayout(8, 0));
        previewHdr.setBackground(theme.bgElevated);
        previewHdr.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(5, 10, 5, 10)
        ));
        previewHeaderLabel.setFont(theme.fontMonoSmall.deriveFont(Font.BOLD));
        previewHeaderLabel.setForeground(theme.textPrimary);
        previewHeaderLabel.setMinimumSize(new Dimension(60, 18));
        previewHdr.add(previewHeaderLabel, BorderLayout.CENTER);

        JPanel viewBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        viewBtns.setOpaque(false);
        theme.styleCompactButton(showDiffPreviewBtn);
        theme.styleCompactButton(showLiveStreamBtn);
        viewBtns.add(showDiffPreviewBtn);
        viewBtns.add(showLiveStreamBtn);
        previewHdr.add(viewBtns, BorderLayout.EAST);
        previewPanel.add(previewHdr, BorderLayout.NORTH);

        diffTable.setTableHeader(null);
        diffTable.setShowGrid(false);
        diffTable.setIntercellSpacing(new Dimension(0, 0));
        diffTable.setRowHeight(20);
        diffTable.setBackground(theme.bgCode);
        diffTable.setFillsViewportHeight(true);
        diffTable.setDefaultRenderer(Object.class, new VisualizerDiffCellRenderer());
        diffTable.getColumnModel().getColumn(0).setMaxWidth(52);
        diffTable.getColumnModel().getColumn(0).setPreferredWidth(46);
        diffTable.getColumnModel().getColumn(1).setMaxWidth(52);
        diffTable.getColumnModel().getColumn(1).setPreferredWidth(46);

        JScrollPane diffScroll = new JScrollPane(diffTable);
        diffScroll.setBorder(BorderFactory.createEmptyBorder());
        diffScroll.getViewport().setBackground(theme.bgCode);

        liveStreamArea.setEditable(false);
        liveStreamArea.setLineWrap(true);
        liveStreamArea.setWrapStyleWord(true);
        liveStreamArea.setFont(theme.fontMonoSmall);
        liveStreamArea.setBackground(theme.bgCode);
        liveStreamArea.setForeground(theme.textPrimary);
        liveStreamArea.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));
        JScrollPane streamScroll = new JScrollPane(liveStreamArea);
        streamScroll.setBorder(BorderFactory.createEmptyBorder());
        streamScroll.getViewport().setBackground(theme.bgCode);

        previewCardHost.removeAll();
        previewCardHost.add(diffScroll, "DIFF");
        previewCardHost.add(streamScroll, "STREAM");
        previewCards.show(previewCardHost, showingLiveStream ? "STREAM" : "DIFF");
        previewPanel.add(previewCardHost, BorderLayout.CENTER);

        JSplitPane rightVerticalSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, logPanel, previewPanel);
        rightVerticalSplit.setDividerLocation(108);
        rightVerticalSplit.setDividerSize(5);
        rightVerticalSplit.setContinuousLayout(true);
        rightVerticalSplit.setBorder(BorderFactory.createEmptyBorder());

        JPanel wrap = new JPanel(new BorderLayout());
        wrap.add(rightVerticalSplit, BorderLayout.CENTER);
        updateViewToggleStyles();
        return wrap;
    }

    private void wireInternalListeners() {
        worktreeCombo.addActionListener(e -> {
            if (suppressWorktreeComboEvents || coderBusy) return;
            WorktreeComboItem item = (WorktreeComboItem) worktreeCombo.getSelectedItem();
            if (item != null && !item.path().equals(activeWorkingDirectory)) {
                activeWorkingDirectory = item.path();
                explicitOperationCards.clear();
                refreshWorkspaceExplorer();
                appendLog("⎇ Switched active target to " + item.label());
            }
        });

        newWorktreeBtn.addActionListener(e -> {
            if (coderBusy) return;
            String suggested = GitWorktreeService.suggestBranchName();
            String input = (String) JOptionPane.showInputDialog(
                    this,
                    "Create an isolated Git worktree branch from current HEAD:\n"
                            + "(Coder can edit files directly here while your main branch stays clean)",
                    "New Isolated Git Worktree",
                    JOptionPane.PLAIN_MESSAGE,
                    null,
                    null,
                    suggested
            );
            if (input != null && !input.trim().isEmpty()) {
                GitWorktreeService.CreateWorktreeResult res = createAndSelectWorktree(input.trim());
                if (!res.success()) {
                    JOptionPane.showMessageDialog(this, res.message(),
                            "Could Not Create Git Worktree", JOptionPane.WARNING_MESSAGE);
                }
            }
        });

        refreshFilesBtn.addActionListener(e -> {
            if (isLocalGitRepositoryAvailable()) {
                reloadGitWorktreeCombo(activeWorkingDirectory);
            }
            refreshWorkspaceExplorer();
        });

        applyWorktreeToMainBtn.addActionListener(e -> {
            if (!coderBusy && isActiveLinkedWorktree()) {
                applyActiveWorktreeToMain();
            }
        });

        removeWorktreeBtn.addActionListener(e -> {
            if (coderBusy || !isActiveLinkedWorktree()) return;
            int changed = countChangedRows();
            int choice = JOptionPane.showConfirmDialog(
                    this,
                    "Remove linked Git worktree '" + shortFolderName(activeWorkingDirectory) + "'"
                            + (changed > 0 ? " (discarding " + changed + " unapplied worktree change(s))" : "")
                            + " and return to Main Checkout?",
                    "Remove Git Worktree",
                    JOptionPane.YES_NO_OPTION
            );
            if (choice == JOptionPane.YES_OPTION) {
                String err = removeActiveWorktree();
                if (err != null) {
                    JOptionPane.showMessageDialog(this, err, "Remove Worktree Failed", JOptionPane.WARNING_MESSAGE);
                }
            }
        });

        stopCoderInlineBtn.addActionListener(e -> onStopTriggered.run());

        autoApplyCheck.addActionListener(e -> onAutoApplyToggled.accept(autoApplyCheck.isSelected()));

        directiveField.addActionListener(e -> {
            if (!coderBusy && approveAndCodeBtn.isEnabled()) {
                onApproveTriggered.accept(getDirectiveNotes());
            }
        });
        directiveField.getDocument().addDocumentListener(new SimpleDocListener(this::refreshActionButtons));

        approveAndCodeBtn.addActionListener(e -> {
            if (!coderBusy) {
                onApproveTriggered.accept(getDirectiveNotes());
            }
        });

        declineGateBtn.addActionListener(e -> {
            if (waitingAtMidPipelineGate) {
                onDeclineGateTriggered.run();
            }
        });

        writeStagedBtn.addActionListener(e -> {
            if (!coderBusy) {
                onWriteStagedTriggered.run();
            }
        });

        undoChangesBtn.addActionListener(e -> {
            if (!coderBusy) {
                onUndoTriggered.run();
            }
        });

        filterAllBtn.addActionListener(e -> setFilterMode(FileFilterMode.ALL));
        filterChangedBtn.addActionListener(e -> setFilterMode(FileFilterMode.CHANGED));
        filterCheckedBtn.addActionListener(e -> setFilterMode(FileFilterMode.CHECKED));

        clearChecksBtn.addActionListener(e -> {
            focusedPaths.clear();
            for (WorkspaceFileRow row : allFileRows.values()) {
                row.focused = false;
            }
            if (filterMode == FileFilterMode.CHECKED) {
                filterMode = FileFilterMode.ALL;
            }
            rebuildVisibleFileList(getSelectedFilePath());
            refreshActionButtons();
        });

        fileSearchField.getDocument().addDocumentListener(
                new SimpleDocListener(() -> rebuildVisibleFileList(getSelectedFilePath())));

        fileExplorerList.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                int idx = fileExplorerList.locationToIndex(e.getPoint());
                if (idx < 0 || idx >= visibleFilesModel.size()) return;
                Rectangle cellBounds = fileExplorerList.getCellBounds(idx, idx);
                if (cellBounds == null || !cellBounds.contains(e.getPoint())) return;
                if (e.getX() - cellBounds.x <= CHECKBOX_HIT_WIDTH) {
                    WorkspaceFileRow row = visibleFilesModel.get(idx);
                    row.focused = !row.focused;
                    if (row.focused) {
                        focusedPaths.add(row.relativePath);
                    } else {
                        focusedPaths.remove(row.relativePath);
                    }
                    updateFilterButtonLabels();
                    refreshActionButtons();
                    fileExplorerList.repaint(cellBounds);
                }
            }
        });

        fileExplorerList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                WorkspaceFileRow sel = fileExplorerList.getSelectedValue();
                if (sel != null) {
                    switchPreviewMode(false);
                    renderSelectedFilePreview();
                }
            }
        });

        showDiffPreviewBtn.addActionListener(e -> switchPreviewMode(false));
        showLiveStreamBtn.addActionListener(e -> switchPreviewMode(true));
    }

    private void setFilterMode(FileFilterMode mode) {
        this.filterMode = mode;
        rebuildVisibleFileList(getSelectedFilePath());
    }

    private void switchPreviewMode(boolean streamMode) {
        this.showingLiveStream = streamMode;
        previewCards.show(previewCardHost, streamMode ? "STREAM" : "DIFF");
        updateViewToggleStyles();
    }

    private void updateViewToggleStyles() {
        if (theme == null) return;
        Color activeBg = theme.accentPrimarySoft;
        Color activeFg = theme.accentPrimary;
        showDiffPreviewBtn.setBackground(!showingLiveStream ? activeBg : theme.bgElevated);
        showDiffPreviewBtn.setForeground(!showingLiveStream ? activeFg : theme.textSecondary);
        showLiveStreamBtn.setBackground(showingLiveStream ? activeBg : theme.bgElevated);
        showLiveStreamBtn.setForeground(showingLiveStream ? activeFg : theme.textSecondary);
    }

    private void rebuildVisibleFileList(String preferredSelectionPath) {
        String query = fileSearchField.getText() == null ? "" : fileSearchField.getText().trim().toLowerCase(Locale.ROOT);
        List<WorkspaceFileRow> sorted = new ArrayList<>(allFileRows.values());
        sorted.sort(Comparator.comparingInt(WorkspaceFileRow::sortPriority)
                .thenComparing(r -> r.relativePath));

        visibleFilesModel.clear();
        int idxToSelect = -1;
        for (WorkspaceFileRow row : sorted) {
            if (filterMode == FileFilterMode.CHANGED && !row.isChangedOrOperated()) {
                continue;
            }
            if (filterMode == FileFilterMode.CHECKED && !row.focused) {
                continue;
            }
            if (!query.isEmpty() && !row.relativePath.toLowerCase(Locale.ROOT).contains(query)) {
                continue;
            }
            if (preferredSelectionPath != null && preferredSelectionPath.equals(row.relativePath)) {
                idxToSelect = visibleFilesModel.size();
            }
            visibleFilesModel.addElement(row);
        }

        updateFilterButtonLabels();

        if (idxToSelect >= 0) {
            fileExplorerList.setSelectedIndex(idxToSelect);
        } else if (!visibleFilesModel.isEmpty() && !coderBusy) {
            fileExplorerList.setSelectedIndex(0);
        }
        if (!showingLiveStream) {
            renderSelectedFilePreview();
        }
    }

    private void updateFilterButtonLabels() {
        int total = allFileRows.size();
        int changed = countChangedRows();
        int checked = focusedPaths.size();
        filterAllBtn.setText("All (" + total + ")");
        filterChangedBtn.setText("Changed (" + changed + ")");
        filterCheckedBtn.setText("Checked (" + checked + ")");

        if (theme != null) {
            Color selBg = theme.accentPrimarySoft;
            Color selFg = theme.accentPrimary;
            filterAllBtn.setBackground(filterMode == FileFilterMode.ALL ? selBg : theme.bgElevated);
            filterAllBtn.setForeground(filterMode == FileFilterMode.ALL ? selFg : theme.textSecondary);
            filterChangedBtn.setBackground(filterMode == FileFilterMode.CHANGED ? selBg : theme.bgElevated);
            filterChangedBtn.setForeground(filterMode == FileFilterMode.CHANGED ? selFg : theme.textSecondary);
            filterCheckedBtn.setBackground(filterMode == FileFilterMode.CHECKED ? selBg : theme.bgElevated);
            filterCheckedBtn.setForeground(filterMode == FileFilterMode.CHECKED ? selFg : theme.textSecondary);
        }
        clearChecksBtn.setEnabled(checked > 0);
    }

    private int countChangedRows() {
        int count = 0;
        for (WorkspaceFileRow r : allFileRows.values()) {
            if (r.isChangedOrOperated()) count++;
        }
        return count;
    }

    private String getSelectedFilePath() {
        WorkspaceFileRow sel = fileExplorerList.getSelectedValue();
        return sel != null ? sel.relativePath : null;
    }

    /* ------------------------------------------------------------------------
       Public Live Execution & Progress State Transitions
       ------------------------------------------------------------------------ */
    public void notifyOutputReadyForApproval(String sourceTitle, int existingExtractedChanges) {
        this.waitingAtMidPipelineGate = false;
        this.coderBusy = false;
        this.hasApprovableOutput = true;
        stopTimedNode();
        worktreeWatchTimer.stop();

        nodeStates[0] = NodeState.AWAITING_APPROVAL;
        nodeSubtitles[0] = sourceTitle + " ready";
        if (existingExtractedChanges > 0) {
            nodeStates[1] = NodeState.DONE;
            nodeSubtitles[1] = existingExtractedChanges + " file(s) drafted";
            nodeStates[2] = NodeState.DONE;
            nodeSubtitles[2] = "Diffs ready";
        } else {
            nodeStates[1] = NodeState.IDLE;
            nodeSubtitles[1] = "Ready on approval";
        }
        liveProgressBar.setIndeterminate(false);
        liveProgressBar.setValue(0);
        liveStatusLabel.setForeground(theme.textPrimary);
        liveStatusLabel.setText(sourceTitle + " ready — check specific files on the left (optional) and click '"
                + approveAndCodeBtn.getText() + "'.");
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void enterMidPipelineApprovalGate(String architectName, String coderName) {
        this.waitingAtMidPipelineGate = true;
        this.coderBusy = false;
        this.hasApprovableOutput = true;
        stopTimedNode();
        worktreeWatchTimer.stop();

        nodeStates[0] = NodeState.AWAITING_APPROVAL;
        nodeSubtitles[0] = architectName + " plan awaits OK";
        nodeStates[1] = NodeState.IDLE;
        nodeSubtitles[1] = coderName + " paused";

        liveProgressBar.setIndeterminate(false);
        liveProgressBar.setValue(25);
        liveStatusLabel.setForeground(theme.statusWarn);
        liveStatusLabel.setText("Paused before " + coderName + " — review plan, check target files if desired, and click '✓ Approve Plan & Run Coder'.");

        appendLog("⏸ Paused before Coder (" + coderName + ") — awaiting your approval.");
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void markApprovedAndCoderStarted(String coderDisplayName, String targetWorkspaceLabel, String notes) {
        this.waitingAtMidPipelineGate = false;
        this.coderBusy = true;
        this.hasApprovableOutput = true;

        liveFilesRead.clear();
        liveFilesEdited.clear();
        liveStreamChars = 0L;
        lastLoggedMilestone = "";
        for (WorkspaceFileRow r : allFileRows.values()) {
            r.liveTouch = LiveTouchState.NONE;
        }

        nodeStates[0] = NodeState.DONE;
        nodeSubtitles[0] = focusedPaths.isEmpty() ? "Approved by you" : "Focused on " + focusedPaths.size() + " file(s)";
        nodeStates[1] = NodeState.ACTIVE;
        startTimedNode(1, coderDisplayName + " running");
        nodeStates[2] = NodeState.ACTIVE;
        nodeSubtitles[2] = "Watching file edits...";
        nodeStates[3] = NodeState.IDLE;
        nodeSubtitles[3] = targetWorkspaceLabel;

        liveProgressBar.setForeground(theme.accentPrimary);
        liveProgressBar.setIndeterminate(true);
        liveStatusLabel.setForeground(theme.accentPrimary);
        liveStatusLabel.setText(coderDisplayName + " starting on " + targetWorkspaceLabel
                + (focusedPaths.isEmpty() ? "..." : " (focused on " + focusedPaths.size() + " checked file(s))..."));
        updateLiveMetricsText();

        liveStreamArea.setText("=== " + coderDisplayName + " Live Execution Stream (" + targetWorkspaceLabel + ") ===\n");
        previewHeaderLabel.setText("Live Coder Stream — " + coderDisplayName + " (" + targetWorkspaceLabel + ")");
        switchPreviewMode(true);
        fileExplorerList.repaint();

        appendLog("▶ Started " + coderDisplayName + " on " + targetWorkspaceLabel
                + (focusedPaths.isEmpty() ? "" : " [Focused: " + String.join(", ", focusedPaths) + "]")
                + (notes.isBlank() ? "" : " — Note: \"" + notes + "\""));
        worktreeWatchTimer.start();
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void onCoderProgressEvent(ModelProgressEvent event) {
        if (event == null) return;
        if (!SwingUtilities.isEventDispatchThread()) {
            boolean pureStreamOrHeartbeat = event.filePath().isEmpty()
                    && (event.kind() == ModelProgressEvent.Kind.WRITING_OUTPUT
                    || event.kind() == ModelProgressEvent.Kind.HEARTBEAT);
            if (pureStreamOrHeartbeat) {
                synchronized (pendingStreamBuf) {
                    if (!event.streamDelta().isEmpty()) {
                        pendingStreamBuf.append(event.streamDelta());
                        if (pendingStreamBuf.length() > 48_000) {
                            pendingStreamBuf.delete(0, pendingStreamBuf.length() - 32_000);
                        }
                    }
                    if (event.charsReceived() > 0) {
                        liveStreamChars = Math.max(liveStreamChars, event.charsReceived());
                    }
                }
                if (streamFlushScheduled.compareAndSet(false, true)) {
                    SwingUtilities.invokeLater(this::flushPendingStreamOnEdt);
                }
                return;
            }
            SwingUtilities.invokeLater(() -> onCoderProgressEvent(event));
            return;
        }

        flushPendingStreamOnEdt();

        if (event.charsReceived() > 0) {
            liveStreamChars = Math.max(liveStreamChars, event.charsReceived());
        }

        String rel = event.filePath();
        if (!rel.isEmpty()) {
            for (WorkspaceFileRow r : allFileRows.values()) {
                if (r.liveTouch == LiveTouchState.READING && !r.relativePath.equals(rel)) {
                    r.liveTouch = LiveTouchState.READ;
                }
            }
            WorkspaceFileRow target = allFileRows.computeIfAbsent(rel, p -> new WorkspaceFileRow(p, 0L));
            if (event.kind() == ModelProgressEvent.Kind.READING_FILE) {
                target.liveTouch = LiveTouchState.READING;
                liveFilesRead.add(rel);
            } else if (event.kind() == ModelProgressEvent.Kind.EDITING_FILE) {
                target.liveTouch = LiveTouchState.EDITING;
                liveFilesEdited.add(rel);
                pollWorktreeChangesAsync();
            }
            rebuildVisibleFileList(getSelectedFilePath());
        }

        if (!event.message().isEmpty() && event.kind() != ModelProgressEvent.Kind.HEARTBEAT) {
            String prefix = switch (event.kind()) {
                case CONNECTED -> "● ";
                case DELIVERED -> "✓ [Delivered] ";
                case ACKNOWLEDGED -> "● [ACK] ";
                case SELF_HEALING -> "↻ [Self-Heal] ";
                case FAILOVER -> "⇄ [Failover] ";
                case THINKING -> "◆ [Think] ";
                case SEARCHING -> "▸ [Search] ";
                case READING_FILE -> "▸ [Read] ";
                case EDITING_FILE -> "✦ [Edit] ";
                case WRITING_OUTPUT -> "▸ [Stream] ";
                case HEARTBEAT -> "";
            };
            liveStatusLabel.setForeground(
                    (event.kind() == ModelProgressEvent.Kind.SELF_HEALING || event.kind() == ModelProgressEvent.Kind.FAILOVER)
                            ? theme.statusWarn
                            : theme.accentPrimary
            );
            liveStatusLabel.setText(prefix + event.message());

            if ((event.kind() == ModelProgressEvent.Kind.READING_FILE
                    || event.kind() == ModelProgressEvent.Kind.EDITING_FILE
                    || event.kind() == ModelProgressEvent.Kind.SEARCHING
                    || event.kind() == ModelProgressEvent.Kind.CONNECTED
                    || event.kind() == ModelProgressEvent.Kind.DELIVERED
                    || event.kind() == ModelProgressEvent.Kind.ACKNOWLEDGED
                    || event.kind() == ModelProgressEvent.Kind.SELF_HEALING
                    || event.kind() == ModelProgressEvent.Kind.FAILOVER)
                    && !event.message().equals(lastLoggedMilestone)) {
                lastLoggedMilestone = event.message();
                appendLog("  " + prefix + event.message());
            }
        }

        if (!event.streamDelta().isEmpty()) {
            appendBoundedStreamText(event.streamDelta());
        }

        updateLiveMetricsText();
    }

    private void flushPendingStreamOnEdt() {
        streamFlushScheduled.set(false);
        String chunk;
        synchronized (pendingStreamBuf) {
            if (pendingStreamBuf.length() == 0) {
                updateLiveMetricsText();
                return;
            }
            chunk = pendingStreamBuf.toString();
            pendingStreamBuf.setLength(0);
            if (pendingStreamBuf.capacity() > 16_384) {
                pendingStreamBuf.trimToSize();
            }
        }
        appendBoundedStreamText(chunk);
        updateLiveMetricsText();
    }

    private void appendBoundedStreamText(String text) {
        if (text == null || text.isEmpty()) return;
        liveStreamArea.append(text);
        if (liveStreamArea.getDocument().getLength() > 48_000) {
            try {
                liveStreamArea.getDocument().remove(0, 16_000);
            } catch (Exception ignored) {
            }
        }
        liveStreamArea.setCaretPosition(liveStreamArea.getDocument().getLength());
    }

    public void appendCoderStageNote(String message) {
        appendLog("  • " + message);
    }

    public void presentCoderFileOperations(
            String coderName,
            List<FileOperationCard> cards,
            boolean appliedToWorkspace,
            String targetDesc,
            String applyError
    ) {
        this.coderBusy = false;
        this.waitingAtMidPipelineGate = false;
        stopTimedNode();
        worktreeWatchTimer.stop();

        for (WorkspaceFileRow r : allFileRows.values()) {
            if (r.liveTouch == LiveTouchState.READING || r.liveTouch == LiveTouchState.EDITING) {
                r.liveTouch = LiveTouchState.READ;
            }
        }

        explicitOperationCards.clear();
        if (cards != null) {
            explicitOperationCards.addAll(cards);
        }

        if (isLocalGitRepositoryAvailable()) {
            reloadGitWorktreeCombo(activeWorkingDirectory);
        }
        refreshWorkspaceExplorer();

        int totalAdd = 0;
        int totalDel = 0;
        int writtenCount = 0;
        int stagedCount = 0;
        String firstChangedPath = null;

        for (WorkspaceFileRow row : allFileRows.values()) {
            if (!row.isChangedOrOperated()) continue;
            if (firstChangedPath == null) {
                firstChangedPath = row.relativePath;
            }
            if (row.diff != null) {
                totalAdd += row.diff.addedLines();
                totalDel += row.diff.removedLines();
            }
            if (row.applyStatus == FileApplyStatus.WRITTEN || row.gitChangeKind != null) {
                writtenCount++;
            } else if (row.applyStatus == FileApplyStatus.STAGED) {
                stagedCount++;
            }
        }

        int changedFiles = countChangedRows();
        liveProgressBar.setIndeterminate(false);

        if (changedFiles == 0) {
            nodeStates[1] = NodeState.WARN;
            nodeSubtitles[1] = coderName + ": 0 file edits";
            nodeStates[2] = NodeState.IDLE;
            nodeSubtitles[2] = "No file changes";
            liveProgressBar.setValue(100);
            liveProgressBar.setForeground(theme.statusWarn);
            liveStatusLabel.setForeground(theme.statusWarn);
            liveStatusLabel.setText(coderName + " completed without modifying files — check Final Synthesis or select target files on the left.");
            appendLog("⚠ " + coderName + " finished with 0 modified files.");
        } else {
            nodeStates[1] = NodeState.DONE;
            nodeSubtitles[1] = coderName + " • " + changedFiles + " file(s)";
            nodeStates[2] = NodeState.DONE;
            nodeSubtitles[2] = "+" + totalAdd + " / -" + totalDel + " lines";
            liveProgressBar.setValue(100);
            liveProgressBar.setForeground(theme.statusOk);

            if (applyError != null && !applyError.isBlank()) {
                nodeStates[3] = NodeState.ERROR;
                nodeSubtitles[3] = "Write rolled back";
                liveStatusLabel.setForeground(theme.statusErr);
                liveStatusLabel.setText("Write failed (rolled back): " + applyError);
                appendLog("✕ Workspace write failed (rolled back cleanly): " + applyError);
            } else if (isActiveLinkedWorktree()) {
                WorktreeComboItem sel = (WorktreeComboItem) worktreeCombo.getSelectedItem();
                String br = sel != null ? sel.branch() : "worktree";
                nodeStates[3] = NodeState.AWAITING_APPROVAL;
                nodeSubtitles[3] = "Ready to apply to main";
                liveStatusLabel.setForeground(theme.statusOk);
                liveStatusLabel.setText("✓ " + changedFiles + " file(s) updated in isolated Git worktree '"
                        + br + "' (+" + totalAdd + " / -" + totalDel + "). Review diffs or click '✓ Apply Worktree → Main'.");
                appendLog("✓ Updated " + changedFiles + " file(s) in isolated Git worktree '" + br
                        + "' (+" + totalAdd + " / -" + totalDel + " lines).");
            } else if (appliedToWorkspace || writtenCount > 0) {
                nodeStates[3] = NodeState.DONE;
                nodeSubtitles[3] = "Wrote " + writtenCount + " file(s) • Undo ready";
                liveStatusLabel.setForeground(theme.statusOk);
                liveStatusLabel.setText("✓ Applied " + writtenCount + " file(s) (+" + totalAdd + " / -" + totalDel
                        + " lines) to " + targetDesc + " (Undoable).");
                appendLog("✓ Applied " + writtenCount + " file(s) to " + targetDesc + " with atomic Undo backup.");
            } else {
                nodeStates[3] = NodeState.AWAITING_APPROVAL;
                nodeSubtitles[3] = stagedCount + " file(s) staged";
                liveStatusLabel.setForeground(theme.statusWarn);
                liveStatusLabel.setText("Staged " + stagedCount + " file change(s) — click '✓ Apply Staged' to write to disk.");
                appendLog("✦ Staged " + stagedCount + " file change(s) (+" + totalAdd + " / -" + totalDel + " lines).");
            }

            if (firstChangedPath != null) {
                rebuildVisibleFileList(firstChangedPath);
                switchPreviewMode(false);
                renderSelectedFilePreview();
            }
        }

        updateLiveMetricsText();
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void markCoderFailed(String errorMsg) {
        this.coderBusy = false;
        this.waitingAtMidPipelineGate = false;
        stopTimedNode();
        worktreeWatchTimer.stop();

        for (WorkspaceFileRow r : allFileRows.values()) {
            if (r.liveTouch == LiveTouchState.READING || r.liveTouch == LiveTouchState.EDITING) {
                r.liveTouch = LiveTouchState.NONE;
            }
        }

        nodeStates[1] = NodeState.ERROR;
        nodeSubtitles[1] = "Coder stopped";

        liveProgressBar.setIndeterminate(false);
        liveProgressBar.setValue(100);
        liveProgressBar.setForeground(theme.statusErr);

        String cleanErr = (errorMsg == null || errorMsg.isBlank()) ? "Execution failed." : errorMsg.trim();
        String tip = cleanErr.toLowerCase(Locale.ROOT).contains("timed out")
                ? " — Tip: check 1–3 target files on the left to focus Coder and run again."
                : "";
        liveStatusLabel.setForeground(theme.statusErr);
        liveStatusLabel.setText("✕ " + cleanErr + tip);

        // Refresh explorer so any partial worktree edits or existing workspace files remain visible & clean
        refreshWorkspaceExplorer();
        if (visibleFilesModel.isEmpty()) {
            previewHeaderLabel.setText("Coder stopped: " + cleanErr);
        }

        appendLog("✕ Coder stage failed: " + cleanErr);
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void markGateDeclined() {
        this.waitingAtMidPipelineGate = false;
        this.coderBusy = false;
        stopTimedNode();
        worktreeWatchTimer.stop();

        nodeStates[0] = NodeState.WARN;
        nodeSubtitles[0] = "Paused before Coder";
        nodeStates[1] = NodeState.IDLE;
        nodeSubtitles[1] = "Skipped";

        liveProgressBar.setIndeterminate(false);
        liveProgressBar.setValue(0);
        liveStatusLabel.setForeground(theme.textSecondary);
        liveStatusLabel.setText("Stopped at approval gate — no workspace files were modified.");
        appendLog("⏹ Stopped at approval gate — no workspace files were modified.");
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void markChangesUndone(List<String> restoredSummary, String targetDesc) {
        List<FileOperationCard> updated = new ArrayList<>();
        for (FileOperationCard old : explicitOperationCards) {
            FileApplyStatus nextStatus = old.status() == FileApplyStatus.WRITTEN
                    ? FileApplyStatus.REVERTED
                    : old.status();
            updated.add(new FileOperationCard(old.change(), old.diff(), nextStatus, old.targetBadge()));
        }
        explicitOperationCards.clear();
        explicitOperationCards.addAll(updated);

        refreshWorkspaceExplorer();
        nodeStates[3] = NodeState.WARN;
        nodeSubtitles[3] = "Reverted via Undo";
        liveStatusLabel.setForeground(theme.statusWarn);
        liveStatusLabel.setText("↶ Undid last file apply on " + targetDesc + ".");
        appendLog("↶ Undid file changes on " + targetDesc + ": " + String.join(", ", restoredSummary));
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void refreshActionButtons() {
        boolean hasStaged = false;
        for (FileOperationCard c : explicitOperationCards) {
            if (c.status() == FileApplyStatus.STAGED || c.status() == FileApplyStatus.REVERTED) {
                hasStaged = true;
                break;
            }
        }

        boolean gitAvailable = isLocalGitRepositoryAvailable();
        boolean onLinkedWorktree = isActiveLinkedWorktree();
        int changedCount = countChangedRows();

        worktreeCombo.setEnabled(!coderBusy && worktreeComboModel.getSize() > 0);
        newWorktreeBtn.setEnabled(!coderBusy && gitAvailable);
        isolateWorktreeCheck.setEnabled(!coderBusy && gitAvailable);
        refreshFilesBtn.setEnabled(!coderBusy && !mainWorkspaceRoot.isBlank());
        applyWorktreeToMainBtn.setVisible(gitAvailable);
        applyWorktreeToMainBtn.setEnabled(!coderBusy && onLinkedWorktree && changedCount > 0);
        removeWorktreeBtn.setVisible(gitAvailable);
        removeWorktreeBtn.setEnabled(!coderBusy && onLinkedWorktree);

        stopCoderInlineBtn.setVisible(coderBusy);
        stopCoderInlineBtn.setEnabled(coderBusy);

        declineGateBtn.setVisible(waitingAtMidPipelineGate);
        declineGateBtn.setEnabled(waitingAtMidPipelineGate && !coderBusy);

        int checkedCount = focusedPaths.size();
        boolean hasDirectInstructions = !getDirectiveNotes().isEmpty() || hasPromptFallbackSupplier.getAsBoolean();
        boolean canRunCoder = hasApprovableOutput || hasDirectInstructions;

        if (coderBusy) {
            approveAndCodeBtn.setText("● Coder Running...");
            approveAndCodeBtn.setEnabled(false);
        } else if (waitingAtMidPipelineGate) {
            approveAndCodeBtn.setText(checkedCount > 0
                    ? "✓ Approve & Run (" + checkedCount + " Files)"
                    : "✓ Approve Plan & Run Coder");
            approveAndCodeBtn.setEnabled(true);
        } else if (hasApprovableOutput) {
            approveAndCodeBtn.setText(checkedCount > 0
                    ? "✓ Approve & Run (" + checkedCount + " Files)"
                    : "✓ Approve & Run Coder");
            approveAndCodeBtn.setEnabled(true);
        } else {
            approveAndCodeBtn.setText(checkedCount > 0
                    ? "▶ Run Coder on " + checkedCount + " File(s)"
                    : "▶ Run Coder");
            approveAndCodeBtn.setEnabled(canRunCoder);
        }

        writeStagedBtn.setVisible(hasStaged || !gitAvailable);
        writeStagedBtn.setEnabled(!coderBusy && hasStaged);
        undoChangesBtn.setEnabled(!coderBusy && canUndoSupplier.getAsBoolean());
    }

    public void appendLog(String msg) {
        String ts = LocalTime.now().format(TIME_FMT);
        activityLogArea.append(ts + "  " + msg + "\n");
        if (activityLogArea.getDocument().getLength() > 24_000) {
            try {
                activityLogArea.getDocument().remove(0, 8_000);
            } catch (Exception ignored) {
            }
        }
        activityLogArea.setCaretPosition(activityLogArea.getDocument().getLength());
    }

    private void updateLiveMetricsText() {
        List<String> parts = new ArrayList<>();
        if (!liveFilesRead.isEmpty() || coderBusy) {
            parts.add("Read: " + liveFilesRead.size());
        }
        int changed = Math.max(liveFilesEdited.size(), countChangedRows());
        if (changed > 0 || coderBusy) {
            parts.add("Changed: " + changed);
        }
        if (liveStreamChars > 0) {
            parts.add(String.format(Locale.US, "Stream: %.1f KB", liveStreamChars / 1024.0));
        }
        if (activeStageStartMs > 0L) {
            long secs = Math.max(1L, (System.currentTimeMillis() - activeStageStartMs) / 1000L);
            parts.add(secs + "s");
        }
        liveMetricsLabel.setText(String.join("  •  ", parts));
    }

    /* ------------------------------------------------------------------------
       Right Pane File Source / Unified Diff Preview
       ------------------------------------------------------------------------ */
    private void renderSelectedFilePreview() {
        WorkspaceFileRow row = fileExplorerList.getSelectedValue();
        if (row == null) {
            previewHeaderLabel.setText(allFileRows.isEmpty()
                    ? "Select a workspace folder above to inspect files"
                    : "Select any file on the left to inspect source code or unified diff");
            diffModel.setLines(List.of());
            return;
        }

        if (row.isChangedOrOperated() && row.diff != null) {
            String badge = describeRowBadge(row);
            String target = row.targetBadge.isBlank() ? shortFolderName(getActiveWorkingDirectory()) : row.targetBadge;
            previewHeaderLabel.setText(row.relativePath + "   [" + badge + "]   (" + target + ")");
            if (row.diff.error() != null && !row.diff.error().isBlank()) {
                diffModel.setLines(List.of(new StudioWorkspaceService.DiffLine("del", 0, 0, "Error: " + row.diff.error())));
            } else if (row.diff.identical()) {
                diffModel.setLines(List.of(new StudioWorkspaceService.DiffLine(
                        "hunk", 0, 0, "✓ File matches baseline (0 diff lines)")));
            } else {
                diffModel.setLines(row.diff.lines());
            }
            return;
        }

        // Unchanged workspace/worktree file -> preview clean line-numbered source code!
        String targetDir = getActiveWorkingDirectory();
        if (workspaceService != null && !targetDir.isBlank()) {
            try {
                String content = workspaceService.readWorkspaceFile(targetDir, row.relativePath, 90_000);
                String[] rawLines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
                List<StudioWorkspaceService.DiffLine> sourceRows = new ArrayList<>(Math.min(rawLines.length, 1500) + 1);
                int cap = Math.min(rawLines.length, 1500);
                for (int i = 0; i < cap; i++) {
                    sourceRows.add(new StudioWorkspaceService.DiffLine("ctx", i + 1, i + 1, rawLines[i]));
                }
                if (rawLines.length > cap) {
                    sourceRows.add(new StudioWorkspaceService.DiffLine(
                            "hunk", 0, 0, "... [Preview truncated at " + cap + " of " + rawLines.length + " lines]"));
                }
                previewHeaderLabel.setText(row.relativePath + "   (" + formatBytes(row.sizeBytes)
                        + (row.focused ? " • ☑ Focused for Coder" : "") + ")");
                diffModel.setLines(sourceRows);
                return;
            } catch (IOException e) {
                previewHeaderLabel.setText(row.relativePath + "   (Cannot preview: " + e.getMessage() + ")");
                diffModel.setLines(List.of());
                return;
            }
        }

        previewHeaderLabel.setText(row.relativePath);
        diffModel.setLines(List.of());
    }

    private static String describeRowBadge(WorkspaceFileRow row) {
        if (row.gitChangeKind != null) {
            return switch (row.gitChangeKind) {
                case ADDED -> "NEW FILE";
                case MODIFIED -> "MODIFIED";
                case DELETED -> "DELETED";
            };
        }
        if (row.applyStatus != null) {
            return switch (row.applyStatus) {
                case WRITTEN -> "WRITTEN";
                case STAGED -> "STAGED";
                case REVERTED -> "REVERTED";
                case IDENTICAL -> "IDENTICAL";
                case BLOCKED -> "BLOCKED";
            };
        }
        return "FILE";
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
    }

    private boolean isSshMountedWorkspace(String path) {
        return sshMountService != null && path != null && !path.isBlank()
                && sshMountService.isMountedWorkspace(path);
    }

    private static String shortFolderName(String path) {
        if (path == null || path.isBlank()) return "(none)";
        Path p = Path.of(path);
        return p.getFileName() != null ? p.getFileName().toString() : path;
    }

    private void startTimedNode(int nodeIdx, String baseText) {
        this.activeTimedNodeIndex = nodeIdx;
        this.activeTimedBaseText = baseText;
        this.activeStageStartMs = System.currentTimeMillis();
        this.nodeSubtitles[nodeIdx] = baseText + " (0s)";
    }

    private void stopTimedNode() {
        this.activeTimedNodeIndex = -1;
        this.activeStageStartMs = 0L;
    }

    private void syncPulseTimer() {
        boolean needAnim = coderBusy;
        if (!needAnim) {
            for (NodeState st : nodeStates) {
                if (st == NodeState.ACTIVE || st == NodeState.AWAITING_APPROVAL) {
                    needAnim = true;
                    break;
                }
            }
        }
        if (needAnim && !pulseTimer.isRunning()) {
            pulseTimer.start();
        } else if (!needAnim && pulseTimer.isRunning()) {
            pulseTimer.stop();
        }
    }

    /* ------------------------------------------------------------------------
       Java2D Anti-Aliased 4-Node Visual Execution Pipeline Canvas
       ------------------------------------------------------------------------ */
    private final class PipelineCanvas extends JPanel {
        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB);

            int w = getWidth();
            int h = getHeight();
            int padX = 12;
            int gap = 22;
            int count = 4;
            int cardW = Math.max(110, (w - padX * 2 - gap * (count - 1)) / count);
            int cardH = 56;
            int cardY = (h - cardH) / 2;

            for (int i = 0; i < count; i++) {
                int cx = padX + i * (cardW + gap);
                NodeState st = nodeStates[i];
                Color borderCol = stateBorderColor(st);
                Color fillCol = stateFillColor(st);
                Color badgeCol = stateBadgeColor(st);

                if (st == NodeState.ACTIVE || st == NodeState.AWAITING_APPROVAL) {
                    float alpha = 0.13f + 0.11f * (float) Math.sin(pulseTick * 0.35);
                    g2.setColor(withAlpha(badgeCol, Math.max(18, Math.min(85, (int) (alpha * 255)))));
                    g2.fill(new RoundRectangle2D.Float(cx - 3, cardY - 3, cardW + 6, cardH + 6, 14, 14));
                }

                RoundRectangle2D.Float rect = new RoundRectangle2D.Float(cx, cardY, cardW, cardH, 10, 10);
                g2.setColor(fillCol);
                g2.fill(rect);
                g2.setStroke(new BasicStroke(st == NodeState.ACTIVE || st == NodeState.AWAITING_APPROVAL ? 1.7f : 1.1f));
                g2.setColor(borderCol);
                g2.draw(rect);

                int dotX = cx + 10;
                int dotY = cardY + 11;
                g2.setColor(badgeCol);
                g2.fillOval(dotX, dotY, 9, 9);

                g2.setFont(theme.fontSansBold);
                g2.setColor(theme.textPrimary);
                String title = clipText(g2.getFontMetrics(), nodeTitles[i], cardW - 30);
                g2.drawString(title, dotX + 14, dotY + 8);

                g2.setFont(theme.fontSmall);
                g2.setColor(st == NodeState.IDLE ? theme.textMuted : badgeCol);
                String sub = clipText(g2.getFontMetrics(), statePrefix(st) + nodeSubtitles[i], cardW - 20);
                g2.drawString(sub, cx + 10, cardY + 42);

                if (i + 1 < count) {
                    int ax1 = cx + cardW + 3;
                    int ax2 = cx + cardW + gap - 4;
                    int ay = cardY + cardH / 2;
                    boolean completedLink = (st == NodeState.DONE);
                    Color arrowCol = completedLink ? theme.statusOk : theme.borderStrong;
                    g2.setColor(arrowCol);
                    g2.setStroke(new BasicStroke(completedLink ? 1.9f : 1.3f));
                    g2.drawLine(ax1, ay, ax2, ay);

                    Path2D.Float head = new Path2D.Float();
                    head.moveTo(ax2 - 5, ay - 4);
                    head.lineTo(ax2 + 1, ay);
                    head.lineTo(ax2 - 5, ay + 4);
                    head.closePath();
                    g2.fill(head);
                }
            }
            g2.dispose();
        }

        private Color stateBorderColor(NodeState st) {
            return switch (st) {
                case DONE -> theme.statusOk;
                case ACTIVE -> theme.accentPrimary;
                case AWAITING_APPROVAL, WARN -> theme.statusWarn;
                case ERROR -> theme.statusErr;
                case IDLE -> theme.borderDefault;
            };
        }

        private Color stateFillColor(NodeState st) {
            return switch (st) {
                case DONE -> withAlpha(theme.statusOk, theme.dark ? 28 : 20);
                case ACTIVE -> theme.accentPrimarySoft;
                case AWAITING_APPROVAL, WARN -> withAlpha(theme.statusWarn, theme.dark ? 30 : 22);
                case ERROR -> withAlpha(theme.statusErr, theme.dark ? 34 : 22);
                case IDLE -> theme.bgElevated;
            };
        }

        private Color stateBadgeColor(NodeState st) {
            return switch (st) {
                case DONE -> theme.statusOk;
                case ACTIVE -> theme.accentPrimary;
                case AWAITING_APPROVAL, WARN -> theme.statusWarn;
                case ERROR -> theme.statusErr;
                case IDLE -> theme.borderStrong;
            };
        }

        private String statePrefix(NodeState st) {
            return switch (st) {
                case DONE -> "✓ ";
                case ACTIVE -> "● ";
                case AWAITING_APPROVAL -> "◆ ";
                case WARN -> "⚠ ";
                case ERROR -> "✕ ";
                case IDLE -> "";
            };
        }
    }

    private static Color withAlpha(Color base, int alpha) {
        return new Color(base.getRed(), base.getGreen(), base.getBlue(), Math.max(0, Math.min(255, alpha)));
    }

    private static String clipText(FontMetrics fm, String text, int maxPx) {
        if (text == null) return "";
        if (fm.stringWidth(text) <= maxPx || text.length() <= 4) {
            return text;
        }
        String ell = "…";
        int avail = maxPx - fm.stringWidth(ell);
        int end = text.length();
        while (end > 1 && fm.stringWidth(text.substring(0, end)) > avail) {
            end--;
        }
        return text.substring(0, end) + ell;
    }

    /* ------------------------------------------------------------------------
       File Explorer Row Renderer & Unified Diff Table Model
       ------------------------------------------------------------------------ */
    private final class WorkspaceFileRowRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(
                JList<?> list,
                Object value,
                int index,
                boolean isSelected,
                boolean cellHasFocus
        ) {
            JLabel lbl = (JLabel) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            if (!(value instanceof WorkspaceFileRow row)) {
                return lbl;
            }

            String textHex = DesktopTheme.toHex(theme.textPrimary);
            String mutedHex = DesktopTheme.toHex(theme.textMuted);
            String addHex = DesktopTheme.toHex(theme.statusOk);
            String delHex = DesktopTheme.toHex(theme.statusErr);
            String accentHex = DesktopTheme.toHex(theme.accentPrimary);
            String warnHex = DesktopTheme.toHex(theme.statusWarn);

            String checkGlyph = row.focused
                    ? "<b style='color:" + accentHex + ";'>☑</b>"
                    : "<span style='color:" + mutedHex + ";'>☐</span>";

            String fileName = row.relativePath;
            String dirPrefix = "";
            int slash = fileName.lastIndexOf('/');
            if (slash >= 0) {
                dirPrefix = fileName.substring(0, slash + 1);
                fileName = fileName.substring(slash + 1);
            }

            StringBuilder rightTag = new StringBuilder();
            if (row.liveTouch == LiveTouchState.EDITING) {
                rightTag.append("<b style='color:").append(warnHex).append(";'>EDITING…</b> ");
            } else if (row.liveTouch == LiveTouchState.READING) {
                rightTag.append("<b style='color:").append(accentHex).append(";'>READING…</b> ");
            } else if (row.liveTouch == LiveTouchState.READ && !row.isChangedOrOperated()) {
                rightTag.append("<span style='color:").append(accentHex).append(";'>READ</span> ");
            }

            if (row.gitChangeKind != null) {
                String tagCol = row.gitChangeKind == GitWorktreeService.ChangeKind.DELETED ? delHex : addHex;
                rightTag.append("<b style='color:").append(tagCol).append(";'>")
                        .append(row.gitChangeKind.name()).append("</b>");
            } else if (row.applyStatus != null && row.applyStatus != FileApplyStatus.IDENTICAL) {
                String tagCol = switch (row.applyStatus) {
                    case WRITTEN -> addHex;
                    case STAGED, REVERTED -> warnHex;
                    case BLOCKED -> delHex;
                    case IDENTICAL -> mutedHex;
                };
                rightTag.append("<b style='color:").append(tagCol).append(";'>")
                        .append(row.applyStatus.name()).append("</b>");
            }

            if (row.diff != null && !row.diff.identical()) {
                rightTag.append(" <span style='color:").append(addHex).append(";'>+").append(row.diff.addedLines())
                        .append("</span> <span style='color:").append(delHex).append(";'>-").append(row.diff.removedLines())
                        .append("</span>");
            } else if (!row.isChangedOrOperated()) {
                rightTag.append("<span style='color:").append(mutedHex).append(";'>")
                        .append(formatBytes(row.sizeBytes)).append("</span>");
            }

            lbl.setFont(theme.fontMonoSmall);
            lbl.setText("<html><div style='padding:2px 2px;'>"
                    + checkGlyph + "&nbsp; "
                    + "<span style='color:" + mutedHex + ";'>" + DesktopMarkdownRenderer.escapeHtml(dirPrefix) + "</span>"
                    + "<b style='color:" + textHex + ";'>" + DesktopMarkdownRenderer.escapeHtml(fileName) + "</b>"
                    + "<br><span style='padding-left:18px;font-size:9px;'>" + rightTag + "</span>"
                    + "</div></html>");

            Color rowBg;
            if (isSelected) {
                rowBg = theme.accentPrimarySoft;
            } else if (row.liveTouch == LiveTouchState.EDITING || row.liveTouch == LiveTouchState.READING) {
                rowBg = withAlpha(theme.accentPrimary, theme.dark ? 35 : 18);
            } else {
                rowBg = theme.bgSurface;
            }
            lbl.setBackground(rowBg);
            lbl.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                    BorderFactory.createEmptyBorder(3, 8, 3, 8)
            ));
            return lbl;
        }
    }

    private static final class SimpleDocListener implements DocumentListener {
        private final Runnable callback;

        SimpleDocListener(Runnable callback) {
            this.callback = callback;
        }

        @Override
        public void insertUpdate(DocumentEvent e) {
            callback.run();
        }

        @Override
        public void removeUpdate(DocumentEvent e) {
            callback.run();
        }

        @Override
        public void changedUpdate(DocumentEvent e) {
            callback.run();
        }
    }

    private static final class VisualizerDiffTableModel extends AbstractTableModel {
        private List<StudioWorkspaceService.DiffLine> lines = List.of();

        void setLines(List<StudioWorkspaceService.DiffLine> next) {
            this.lines = next == null ? List.of() : List.copyOf(next);
            fireTableDataChanged();
        }

        StudioWorkspaceService.DiffLine lineAt(int row) {
            return (row >= 0 && row < lines.size()) ? lines.get(row) : null;
        }

        @Override
        public int getRowCount() {
            return lines.size();
        }

        @Override
        public int getColumnCount() {
            return 3;
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            StudioWorkspaceService.DiffLine dl = lines.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> dl.oldLine() > 0 ? String.valueOf(dl.oldLine()) : "";
                case 1 -> dl.newLine() > 0 ? String.valueOf(dl.newLine()) : "";
                default -> {
                    String prefix = switch (dl.type()) {
                        case "add" -> "+ ";
                        case "del" -> "- ";
                        case "hunk" -> "  ";
                        default -> "  ";
                    };
                    yield prefix + dl.text();
                }
            };
        }
    }

    private final class VisualizerDiffCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(
                JTable table, Object value, boolean isSelected, boolean hasFocus, int row, int column
        ) {
            JLabel c = (JLabel) super.getTableCellRendererComponent(table, value, false, false, row, column);
            c.setFont(theme.fontMonoSmall);
            StudioWorkspaceService.DiffLine dl = diffModel.lineAt(row);
            if (dl == null) return c;

            if (column < 2) {
                c.setHorizontalAlignment(RIGHT);
                c.setForeground(theme.textMuted);
                c.setBackground(theme.bgElevated);
                c.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 6));
                return c;
            }
            c.setHorizontalAlignment(LEFT);
            c.setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 8));
            switch (dl.type()) {
                case "add" -> {
                    c.setBackground(theme.diffAddBg);
                    c.setForeground(theme.diffAddFg);
                }
                case "del" -> {
                    c.setBackground(theme.diffDelBg);
                    c.setForeground(theme.diffDelFg);
                }
                case "hunk" -> {
                    c.setBackground(theme.diffHunkBg);
                    c.setForeground(theme.diffHunkFg);
                }
                default -> {
                    c.setBackground(theme.bgCode);
                    c.setForeground(theme.textPrimary);
                }
            }
            return c;
        }
    }
}

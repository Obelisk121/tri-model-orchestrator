package io.github.obelisk121.trimodel.app.desktop;

import io.github.obelisk121.trimodel.app.GitWorktreeService;
import io.github.obelisk121.trimodel.app.SessionHistoryStore;
import io.github.obelisk121.trimodel.app.SshMountService;
import io.github.obelisk121.trimodel.app.StudioConfigStore;
import io.github.obelisk121.trimodel.app.StudioWorkspaceService;
import io.github.obelisk121.trimodel.ide.WorkspacePathService;
import io.github.obelisk121.trimodel.model.AgentSkillConfig;
import io.github.obelisk121.trimodel.model.ChatMessage;
import io.github.obelisk121.trimodel.model.ConnectionMode;
import io.github.obelisk121.trimodel.model.ContextAttachment;
import io.github.obelisk121.trimodel.model.ModelProgressEvent;
import io.github.obelisk121.trimodel.model.ModelProviderType;
import io.github.obelisk121.trimodel.model.OrchestrationListener;
import io.github.obelisk121.trimodel.model.OrchestrationMode;
import io.github.obelisk121.trimodel.model.OrchestrationResult;
import io.github.obelisk121.trimodel.model.ProposedFileChange;
import io.github.obelisk121.trimodel.model.RoleAssignment;
import io.github.obelisk121.trimodel.model.StageResult;
import io.github.obelisk121.trimodel.orchestration.OrchestrationEngine;
import io.github.obelisk121.trimodel.orchestration.SelfHealingSupervisor;
import io.github.obelisk121.trimodel.provider.CliModelClient;
import io.github.obelisk121.trimodel.provider.EnvironmentAutoDetector;
import io.github.obelisk121.trimodel.provider.ModelClient;
import io.github.obelisk121.trimodel.provider.ModelClientFactory;
import io.github.obelisk121.trimodel.settings.ProviderConfig;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.Icon;
import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JEditorPane;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Main native desktop application window for Tri-Model AI Studio.
 * Orchestrates Claude, ChatGPT, and Gemini directly in a native desktop GUI
 * without opening or relying on any web browser interface.
 */
public final class TriModelDesktopFrame extends JFrame {

    private static final int MAX_CONVERSATION_TURNS = 16;
    public static final int CODER_LIVE_TAB_INDEX = 6;
    private static final DateTimeFormatter TURN_TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private final StudioConfigStore configStore;
    private final StudioWorkspaceService workspaceService;
    private final SshMountService sshMountService;
    private final GitWorktreeService gitWorktreeService;
    private final SessionHistoryStore historyStore;
    private final Supplier<Map<ModelProviderType, ModelClient>> customClientSupplier;

    private DesktopTheme theme = DesktopTheme.DARK;
    private boolean updatingControls = false;
    private String previousLocalWorkspaceRoot = "";

    // Header components
    private final JPanel rootContent = new JPanel(new BorderLayout());
    private JButton workspaceBtn;
    private JButton sshMountBtn;
    private JButton sshSyncBtn;
    private JButton sshUnmountBtn;
    private final Map<ModelProviderType, JButton> providerPills = new EnumMap<>(ModelProviderType.class);
    private JButton undoHeaderBtn;
    private JButton themeToggleBtn;

    // Workflow & Role bar
    private final JComboBox<OrchestrationMode> modeCombo = new JComboBox<>(OrchestrationMode.values());
    private final JComboBox<AgentSkillConfig.Preset> skillPresetCombo = new JComboBox<>(AgentSkillConfig.Preset.values());
    private final JComboBox<ModelProviderType> architectCombo = new JComboBox<>(ModelProviderType.values());
    private final JComboBox<ModelProviderType> coderCombo = new JComboBox<>(ModelProviderType.values());
    private final JComboBox<ModelProviderType> reviewerCombo = new JComboBox<>(ModelProviderType.values());
    private final JComboBox<ModelProviderType> chairCombo = new JComboBox<>(ModelProviderType.values());
    private JPanel archRoleChip;
    private JPanel coderRoleChip;
    private JPanel reviewerRoleChip;
    private JPanel chairRoleChip;

    // Persistent Session & Saved-Run Switcher (Left Composer)
    private final DefaultComboBoxModel<SessionHistoryStore.SavedSession> sessionComboModel = new DefaultComboBoxModel<>();
    private final JComboBox<SessionHistoryStore.SavedSession> sessionCombo = new JComboBox<>(sessionComboModel);
    private final DefaultComboBoxModel<SessionHistoryStore.SavedTurn> turnComboModel = new DefaultComboBoxModel<>();
    private final JComboBox<SessionHistoryStore.SavedTurn> turnCombo = new JComboBox<>(turnComboModel);
    private JPanel turnHistoryRow;
    private JButton newSessionBtn;
    private JButton deleteSessionBtn;
    private JButton retryRunBtn;

    // Left Composer
    private final JTextArea promptArea = new JTextArea(8, 34);
    private final JCheckBox authorizeWorkspaceCheck = new JCheckBox("Authorize Workspace Folder", true);
    private final JCheckBox pauseBeforeCoderCheck = new JCheckBox("Pause for Approval Before Coder (Pipeline)", false);
    private final JPanel attachmentChipsPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 4));
    private final JLabel sessionTurnsLabel = new JLabel("Session: 0 turns");
    private JButton runBtn;
    private JButton stopBtn;

    // Right Output, Flight-Deck Monitor, Approval Gate & Live Coder Visualizer
    private final JProgressBar runProgressBar = new JProgressBar();
    private final JLabel statusLabel = new JLabel("Ready — click Claude, ChatGPT, or Gemini above to sign in or add an API key.");
    private final JLabel telemetryLabel = new JLabel("");
    private JButton approveOutputHeaderBtn;
    private final FlightDeckMonitorPanel flightDeckPanel;
    private JPanel midRunApprovalBanner;
    private JLabel midRunApprovalLabel;
    private JTextField midRunApprovalNotesField;
    private final CoderExecutionVisualizerPanel coderVisualizerPanel;
    private JTabbedPane outputTabs;
    private JEditorPane finalOutputPane;
    private JEditorPane timelinePane;
    private final Map<ModelProviderType, JEditorPane> providerOutputPanes = new EnumMap<>(ModelProviderType.class);

    // Code Changes & Diff Inspector
    private final DefaultListModel<ProposedChangeEntry> changeListModel = new DefaultListModel<>();
    private final JList<ProposedChangeEntry> changeList = new JList<>(changeListModel);
    private final DiffTableModel diffTableModel = new DiffTableModel();
    private JTable diffTable;
    private final JTextArea rawProposedCodeArea = new JTextArea();
    private final CardLayout inspectorCards = new CardLayout();
    private final JPanel inspectorCardPanel = new JPanel(inspectorCards);
    private boolean showRawProposedCode = false;
    private JLabel activeChangePathLabel;
    private JButton viewDiffModeBtn;
    private JButton viewCodeModeBtn;
    private JButton copyChangeBtn;
    private JButton applySingleBtn;
    private JButton applyAllBtn;

    // Runtime state
    private final List<String> attachedRelFiles = new ArrayList<>();
    private final List<ContextAttachment> inlineSnippets = new ArrayList<>();
    private final List<ChatMessage> conversationHistory = Collections.synchronizedList(new ArrayList<>());
    private final List<StageResult> liveStages = new ArrayList<>();
    private final List<String> liveNotes = new ArrayList<>();
    private String lastFinalMarkdown = "";
    private String lastUserPromptText = "";
    private final Map<ModelProviderType, String> lastProviderMarkdown = new EnumMap<>(ModelProviderType.class);
    private final List<ProposedFileChange> stagedVisualizerChanges = new ArrayList<>();

    private volatile boolean isRunning = false;
    private volatile AtomicBoolean cancelFlag = new AtomicBoolean(false);
    private volatile CompletableFuture<OrchestrationEngine.ApprovalDecision> pendingGateFuture = null;
    private volatile boolean midPipelineApprovedInThisRun = false;
    private volatile long runStartMillis = 0L;
    private volatile String activeBannerBase = "";
    private volatile OrchestrationEngine activeEngine = null;
    private volatile String activeHistoryTurnId = null;
    private volatile long lastProgressUiRefreshMs = 0L;
    private boolean finalHtmlDirty = false;
    private boolean timelineHtmlDirty = false;
    private final Set<ModelProviderType> dirtyProviderHtmlTabs = EnumSet.noneOf(ModelProviderType.class);
    private final Timer elapsedTimer;
    private final Timer draftSaveTimer;

    private record ProposedChangeEntry(ProposedFileChange change, StudioWorkspaceService.FileDiffResult diff) {
    }

    public TriModelDesktopFrame(
            StudioConfigStore configStore,
            StudioWorkspaceService workspaceService
    ) {
        this(configStore, workspaceService, null, null, null);
    }

    public TriModelDesktopFrame(
            StudioConfigStore configStore,
            StudioWorkspaceService workspaceService,
            Supplier<Map<ModelProviderType, ModelClient>> customClientSupplier
    ) {
        this(configStore, workspaceService, null, null, customClientSupplier);
    }

    public TriModelDesktopFrame(
            StudioConfigStore configStore,
            StudioWorkspaceService workspaceService,
            SshMountService sshMountService,
            Supplier<Map<ModelProviderType, ModelClient>> customClientSupplier
    ) {
        this(configStore, workspaceService, sshMountService, null, customClientSupplier);
    }

    public TriModelDesktopFrame(
            StudioConfigStore configStore,
            StudioWorkspaceService workspaceService,
            SshMountService sshMountService,
            GitWorktreeService gitWorktreeService,
            Supplier<Map<ModelProviderType, ModelClient>> customClientSupplier
    ) {
        super("Tri-Model AI Studio — Claude + ChatGPT + Gemini");
        this.configStore = configStore;
        this.workspaceService = workspaceService;
        SshMountService resolvedSsh = sshMountService != null
                ? sshMountService
                : (workspaceService.getSshMountService() != null
                ? workspaceService.getSshMountService()
                : new SshMountService(configStore.getMountsDirectory()));
        this.sshMountService = resolvedSsh;
        this.workspaceService.setSshMountService(this.sshMountService);
        this.gitWorktreeService = gitWorktreeService != null
                ? gitWorktreeService
                : new GitWorktreeService(configStore.getWorktreesDirectory());
        this.historyStore = new SessionHistoryStore(configStore.getHistoryFile());
        this.historyStore.markStaleRunningTurnsInterrupted();
        this.customClientSupplier = customClientSupplier;
        this.previousLocalWorkspaceRoot = configStore.getWorkspaceRoot();

        this.flightDeckPanel = new FlightDeckMonitorPanel(this.theme);
        this.flightDeckPanel.setOnManualHealStage(this::triggerManualStageHeal);

        this.draftSaveTimer = new Timer(400, e -> saveCurrentDraftToHistory());
        this.draftSaveTimer.setRepeats(false);
        this.promptArea.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                scheduleDraftAutosave();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                scheduleDraftAutosave();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                scheduleDraftAutosave();
            }
        });

        this.coderVisualizerPanel = new CoderExecutionVisualizerPanel(
                this.theme,
                configStore.isAutoApplyApprovedCoderChanges()
        );
        this.coderVisualizerPanel.setServices(this.workspaceService, this.gitWorktreeService, this.sshMountService);
        this.coderVisualizerPanel.setCallbacks(
                this::handleApprovalAndRunCoder,
                this::declinePendingApprovalGate,
                this::writeStagedVisualizerChanges,
                this::undoLastApply,
                auto -> {
                    configStore.setAutoApplyApprovedCoderChanges(auto);
                    configStore.saveToDisk();
                },
                () -> workspaceService.getUndoDepth() > 0
        );
        this.coderVisualizerPanel.setStopAndStatusCallbacks(
                this::stopOrchestrationRun,
                msg -> {
                    statusLabel.setForeground(theme.statusOk);
                    statusLabel.setText(msg);
                    refreshHeaderBadges();
                },
                () -> promptArea.getText() != null && !promptArea.getText().trim().isEmpty()
        );

        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                flushDraftAutosaveNow();
                TriModelDesktopFrame.this.sshMountService.close();
            }
        });
        setIconImages(DesktopTheme.createAppIconImages());
        this.theme.applyToUIManager();

        this.elapsedTimer = new Timer(650, e -> {
            if (isRunning) {
                if (!activeBannerBase.isBlank() && pendingGateFuture == null) {
                    long secs = Math.max(1L, (System.currentTimeMillis() - runStartMillis) / 1000L);
                    statusLabel.setText(activeBannerBase + " (" + secs + "s elapsed)");
                }
                OrchestrationEngine eng = activeEngine;
                if (eng != null && eng.getActiveSupervisor() != null) {
                    List<SelfHealingSupervisor.StageFlightSnapshot> snaps = eng.getActiveSupervisor().snapshotAllStages();
                    flightDeckPanel.updateSnapshots(snaps, true);
                    renderLiveTimelineHtml();
                    for (SelfHealingSupervisor.StageFlightSnapshot snap : snaps) {
                        if (!snap.isFinished() && snap.activeProvider() != null) {
                            updateLiveProviderPane(snap.activeProvider());
                        }
                    }
                }
            }
        });

        rebuildUiForCurrentTheme();
        restoreActiveSessionFromDisk();
        this.coderVisualizerPanel.syncMainWorkspaceRoot(configStore.getWorkspaceRoot());
        setContentPane(rootContent);
        setJMenuBar(buildNativeMenuBar());

        setMinimumSize(new Dimension(980, 620));
        setPreferredSize(new Dimension(1340, 840));
        pack();
        setLocationRelativeTo(null);
    }

    @Override
    public void dispose() {
        flushDraftAutosaveNow();
        elapsedTimer.stop();
        coderVisualizerPanel.disposeTimers();
        super.dispose();
    }

    private void rebuildUiForCurrentTheme() {
        String savedPrompt = promptArea.getText();
        int prevTab = outputTabs != null ? outputTabs.getSelectedIndex() : 0;
        int prevChangeIdx = changeList.getSelectedIndex();

        theme.applyToUIManager();
        flightDeckPanel.setTheme(theme);
        coderVisualizerPanel.setTheme(theme);
        rootContent.removeAll();
        rootContent.setBackground(theme.bgApp);

        JPanel northStack = new JPanel(new BorderLayout());
        northStack.setOpaque(false);
        northStack.add(buildTopHeader(), BorderLayout.NORTH);
        northStack.add(buildWorkflowBar(), BorderLayout.SOUTH);
        rootContent.add(northStack, BorderLayout.NORTH);

        JSplitPane split = new JSplitPane(
                JSplitPane.HORIZONTAL_SPLIT,
                buildLeftComposerPane(),
                buildRightResultsPane()
        );
        split.setDividerLocation(420);
        split.setDividerSize(6);
        split.setContinuousLayout(true);
        split.setBorder(BorderFactory.createEmptyBorder());
        split.setBackground(theme.bgApp);
        rootContent.add(split, BorderLayout.CENTER);

        setJMenuBar(buildNativeMenuBar());
        boolean prevUpdating = updatingControls;
        updatingControls = true;
        try {
            promptArea.setText(savedPrompt);
        } finally {
            updatingControls = prevUpdating;
        }

        loadConfigIntoControls();
        refreshHistoryCombos();
        refreshHeaderBadges();
        renderAttachmentChips();
        rerenderAllMarkdownPanes();

        OrchestrationEngine eng = activeEngine;
        if (eng != null && eng.getActiveSupervisor() != null) {
            flightDeckPanel.updateSnapshots(eng.getActiveSupervisor().snapshotAllStages(), isRunning);
        }

        outputTabs.setTitleAt(1, " Timeline (" + liveStages.size() + ") ");
        outputTabs.setTitleAt(5, " Code Changes (" + changeListModel.size() + ") ");
        if (prevChangeIdx >= 0 && prevChangeIdx < changeListModel.size()) {
            changeList.setSelectedIndex(prevChangeIdx);
        } else if (!changeListModel.isEmpty()) {
            changeList.setSelectedIndex(0);
        }
        refreshChangesInspector();

        if (outputTabs != null && prevTab >= 0 && prevTab < outputTabs.getTabCount()) {
            outputTabs.setSelectedIndex(prevTab);
        }
        DesktopTheme.refreshComponentTree(this);
    }

    private JMenuBar buildNativeMenuBar() {
        int shortcutMask = getShortcutMask();
        JMenuBar bar = new JMenuBar();
        bar.setBackground(theme.bgElevated);
        bar.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle));

        JMenu fileMenu = new JMenu("File");
        JMenuItem openWsItem = new JMenuItem("Open Workspace Folder...");
        openWsItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_O, shortcutMask));
        openWsItem.addActionListener(e -> chooseWorkspaceFolderDialog());

        JMenuItem sshMountItem = new JMenuItem("Mount Remote Directory via SSH...");
        sshMountItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_M, shortcutMask | InputEvent.SHIFT_DOWN_MASK));
        sshMountItem.addActionListener(e -> openSshMountDialog());

        JMenuItem sshSyncItem = new JMenuItem("Sync Remote SSH Workspace");
        sshSyncItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_R, shortcutMask | InputEvent.SHIFT_DOWN_MASK));
        sshSyncItem.addActionListener(e -> syncActiveSshMount());

        JMenuItem sshUnmountItem = new JMenuItem("Unmount Remote SSH Directory");
        sshUnmountItem.addActionListener(e -> unmountActiveSshWorkspace());

        JMenuItem attachItem = new JMenuItem("Attach Workspace Files...");
        attachItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_A, shortcutMask | InputEvent.SHIFT_DOWN_MASK));
        attachItem.addActionListener(e -> openAttachFilesDialog());

        JMenuItem snippetItem = new JMenuItem("Attach Code Snippet...");
        snippetItem.addActionListener(e -> openPasteSnippetDialog());

        JMenuItem newSessionItem = new JMenuItem("New Chat Session");
        newSessionItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_N, shortcutMask));
        newSessionItem.addActionListener(e -> startNewChatSession());

        JMenuItem clearSessionItem = new JMenuItem("Clear Current Session History");
        clearSessionItem.addActionListener(e -> clearSessionHistory());

        fileMenu.add(openWsItem);
        fileMenu.add(sshMountItem);
        fileMenu.add(sshSyncItem);
        fileMenu.add(sshUnmountItem);
        fileMenu.addSeparator();
        fileMenu.add(attachItem);
        fileMenu.add(snippetItem);
        fileMenu.addSeparator();
        fileMenu.add(newSessionItem);
        fileMenu.add(clearSessionItem);

        JMenu orchMenu = new JMenu("Orchestrate");
        JMenuItem runItem = new JMenuItem("Run Orchestration");
        runItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, shortcutMask));
        runItem.addActionListener(e -> startOrchestrationRun());

        JMenuItem stopItem = new JMenuItem("Stop Active Run");
        stopItem.addActionListener(e -> stopOrchestrationRun());
        orchMenu.add(runItem);
        orchMenu.add(stopItem);
        orchMenu.addSeparator();
        for (OrchestrationMode m : OrchestrationMode.values()) {
            JMenuItem mi = new JMenuItem(m.getDisplayName());
            mi.addActionListener(e -> modeCombo.setSelectedItem(m));
            orchMenu.add(mi);
        }

        JMenu changesMenu = new JMenu("Changes");
        JMenuItem approveCoderItem = new JMenuItem("Approve Output & Run Coder in Worktree");
        approveCoderItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_G, shortcutMask | InputEvent.SHIFT_DOWN_MASK));
        approveCoderItem.addActionListener(e -> handleApprovalAndRunCoder(coderVisualizerPanel.getDirectiveNotes()));
        JMenuItem newWorktreeItem = new JMenuItem("Create Isolated Git Worktree...");
        newWorktreeItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_W, shortcutMask | InputEvent.SHIFT_DOWN_MASK));
        newWorktreeItem.addActionListener(e -> {
            outputTabs.setSelectedIndex(CODER_LIVE_TAB_INDEX);
            String suggested = GitWorktreeService.suggestBranchName();
            String branch = (String) JOptionPane.showInputDialog(
                    this,
                    "Enter branch name for isolated Git worktree:",
                    "Create Isolated Git Worktree",
                    JOptionPane.PLAIN_MESSAGE,
                    null,
                    null,
                    suggested
            );
            if (branch != null && !branch.trim().isEmpty()) {
                GitWorktreeService.CreateWorktreeResult res = coderVisualizerPanel.createAndSelectWorktree(branch.trim());
                if (!res.success()) {
                    JOptionPane.showMessageDialog(this, res.message(), "Git Worktree", JOptionPane.WARNING_MESSAGE);
                }
            }
        });
        JMenuItem applyWorktreeItem = new JMenuItem("Apply Worktree Changes to Main Checkout");
        applyWorktreeItem.addActionListener(e -> {
            coderVisualizerPanel.applyActiveWorktreeToMain();
            refreshHeaderBadges();
        });
        JMenuItem applyAllItem = new JMenuItem("Apply All Extracted File Changes");
        applyAllItem.addActionListener(e -> applyAllProposedChanges());
        JMenuItem undoItem = new JMenuItem("Undo Last Apply");
        undoItem.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_Z, shortcutMask | InputEvent.SHIFT_DOWN_MASK));
        undoItem.addActionListener(e -> undoLastApply());
        changesMenu.add(approveCoderItem);
        changesMenu.add(newWorktreeItem);
        changesMenu.add(applyWorktreeItem);
        changesMenu.addSeparator();
        changesMenu.add(applyAllItem);
        changesMenu.add(undoItem);

        JMenu settingsMenu = new JMenu("Settings");
        JMenuItem modelsItem = new JMenuItem("Configure Claude, ChatGPT & Gemini...");
        modelsItem.addActionListener(e -> openProviderDialog(ModelProviderType.GEMINI));
        JMenuItem skillsItem = new JMenuItem("Verification Skills & Limits...");
        skillsItem.addActionListener(e -> openOrchestrationSettingsDialog());
        JMenuItem themeItem = new JMenuItem(theme.dark ? "Switch to Light Theme" : "Switch to Dark Theme");
        themeItem.addActionListener(e -> toggleTheme());
        settingsMenu.add(modelsItem);
        settingsMenu.add(skillsItem);
        settingsMenu.addSeparator();
        settingsMenu.add(themeItem);

        bar.add(fileMenu);
        bar.add(orchMenu);
        bar.add(changesMenu);
        bar.add(settingsMenu);
        return bar;
    }

    private JPanel buildTopHeader() {
        JPanel header = new JPanel(new BorderLayout(12, 0));
        header.setBackground(theme.bgSurface);
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(8, 14, 8, 14)
        ));

        // Left: Brand + Local Workspace & Remote SSH Mount controls
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        left.setOpaque(false);
        JLabel iconLabel = new JLabel(new ImageIcon(DesktopTheme.renderTriModelIcon(26)));
        JLabel titleLabel = new JLabel("Tri-Model AI Studio");
        titleLabel.setFont(theme.fontTitle);
        titleLabel.setForeground(theme.textPrimary);

        workspaceBtn = theme.styleSecondaryButton(new JButton());
        workspaceBtn.setFont(theme.fontMonoSmall);
        workspaceBtn.setToolTipText("Choose local repository / project folder");
        workspaceBtn.addActionListener(e -> chooseWorkspaceFolderDialog());

        sshMountBtn = theme.styleSecondaryButton(new JButton("SSH Mount..."));
        sshMountBtn.setFont(theme.fontMonoSmall);
        sshMountBtn.setToolTipText("Mount a remote server directory over SSH");
        sshMountBtn.addActionListener(e -> openSshMountDialog());

        sshSyncBtn = theme.styleCompactButton(new JButton("Sync"));
        sshSyncBtn.setVisible(false);
        sshSyncBtn.addActionListener(e -> syncActiveSshMount());

        sshUnmountBtn = theme.styleCompactButton(new JButton("Unmount"));
        sshUnmountBtn.setVisible(false);
        sshUnmountBtn.addActionListener(e -> unmountActiveSshWorkspace());

        left.add(iconLabel);
        left.add(titleLabel);
        left.add(workspaceBtn);
        left.add(sshMountBtn);
        left.add(sshSyncBtn);
        left.add(sshUnmountBtn);
        header.add(left, BorderLayout.WEST);

        // Center: Provider Status Pills (Claude, ChatGPT, Gemini) — horizontal single-row layout
        JPanel center = new JPanel(new java.awt.GridBagLayout());
        center.setOpaque(false);
        JPanel pillRow = new JPanel();
        pillRow.setLayout(new javax.swing.BoxLayout(pillRow, javax.swing.BoxLayout.X_AXIS));
        pillRow.setOpaque(false);
        providerPills.clear();
        ModelProviderType[] types = ModelProviderType.values();
        for (int i = 0; i < types.length; i++) {
            ModelProviderType type = types[i];
            JButton pill = theme.styleSecondaryButton(new JButton());
            pill.setFont(theme.fontSmall);
            pill.addActionListener(e -> openProviderDialog(type));
            providerPills.put(type, pill);
            pillRow.add(pill);
            if (i + 1 < types.length) {
                pillRow.add(javax.swing.Box.createHorizontalStrut(5));
            }
        }
        center.add(pillRow);
        header.add(center, BorderLayout.CENTER);

        // Right: Undo, Sign In / Models, Settings, Theme toggle
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        right.setOpaque(false);

        undoHeaderBtn = theme.styleCompactButton(new JButton("Undo (0)"));
        undoHeaderBtn.setEnabled(false);
        undoHeaderBtn.addActionListener(e -> undoLastApply());

        JButton signInBtn = theme.styleCompactButton(new JButton("Models / Sign In"));
        signInBtn.addActionListener(e -> openProviderDialog(ModelProviderType.GEMINI));

        JButton settingsBtn = theme.styleCompactButton(new JButton("Skills & Settings"));
        settingsBtn.addActionListener(e -> openOrchestrationSettingsDialog());

        themeToggleBtn = theme.styleCompactButton(new JButton(theme.dark ? "Light Mode" : "Dark Mode"));
        themeToggleBtn.addActionListener(e -> toggleTheme());

        right.add(undoHeaderBtn);
        right.add(signInBtn);
        right.add(settingsBtn);
        right.add(themeToggleBtn);
        header.add(right, BorderLayout.EAST);

        return header;
    }

    private JPanel buildWorkflowBar() {
        JPanel bar = new JPanel(new BorderLayout(8, 0));
        bar.setBackground(theme.bgApp);
        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(6, 14, 6, 14)
        ));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 7, 0));
        left.setOpaque(false);

        for (JComboBox<?> cb : List.of(modeCombo, skillPresetCombo, architectCombo, coderCombo, reviewerCombo, chairCombo)) {
            cb.updateUI();
            cb.setBackground(theme.bgInput);
            cb.setForeground(theme.textPrimary);
        }

        modeCombo.setFont(theme.fontSans);
        modeCombo.setPreferredSize(new Dimension(245, 27));
        modeCombo.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object val, int idx, boolean sel, boolean foc) {
                JLabel l = (JLabel) super.getListCellRendererComponent(list, val, idx, sel, foc);
                if (val instanceof OrchestrationMode m) {
                    l.setText(idx < 0 ? shortModeTitle(m) : m.getDisplayName());
                    l.setToolTipText(m.getDescription());
                }
                return l;
            }
        });

        skillPresetCombo.setFont(theme.fontSans);
        skillPresetCombo.setPreferredSize(new Dimension(178, 27));
        skillPresetCombo.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object val, int idx, boolean sel, boolean foc) {
                JLabel l = (JLabel) super.getListCellRendererComponent(list, val, idx, sel, foc);
                if (val instanceof AgentSkillConfig.Preset p) {
                    l.setText(idx < 0 ? shortPresetTitle(p) : p.getDisplayName());
                    l.setToolTipText(p.getDescription());
                }
                return l;
            }
        });

        left.add(barLabel("WORKFLOW"));
        left.add(modeCombo);
        left.add(barLabel("VERIFICATION"));
        left.add(skillPresetCombo);
        bar.add(left, BorderLayout.WEST);

        JPanel roles = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        roles.setOpaque(false);
        archRoleChip = roleChip("Architect", architectCombo);
        coderRoleChip = roleChip("Coder", coderCombo);
        reviewerRoleChip = roleChip("Reviewer", reviewerCombo);
        chairRoleChip = roleChip("Chair", chairCombo);
        roles.add(archRoleChip);
        roles.add(coderRoleChip);
        roles.add(reviewerRoleChip);
        roles.add(chairRoleChip);
        bar.add(roles, BorderLayout.EAST);

        for (var listeners : List.of(modeCombo, skillPresetCombo, architectCombo, coderCombo, reviewerCombo, chairCombo)) {
            for (var al : listeners.getActionListeners()) {
                listeners.removeActionListener(al);
            }
        }

        modeCombo.addActionListener(e -> {
            updateRoleVisibilityForMode((OrchestrationMode) modeCombo.getSelectedItem());
            persistHeaderSelections();
        });
        skillPresetCombo.addActionListener(e -> persistHeaderSelections());
        architectCombo.addActionListener(e -> persistHeaderSelections());
        coderCombo.addActionListener(e -> persistHeaderSelections());
        reviewerCombo.addActionListener(e -> persistHeaderSelections());
        chairCombo.addActionListener(e -> persistHeaderSelections());

        return bar;
    }

    private static String shortModeTitle(OrchestrationMode m) {
        return switch (m) {
            case PIPELINE -> "Role Pipeline (4 Stages)";
            case ITERATIVE_LOOP -> "Iterative Dual-Review Loop";
            case PARALLEL_COUNCIL -> "Parallel Council & Chair";
            case DEEP_ANALYSIS -> "Tri-Model Deep Code Audit";
            case SIDE_BY_SIDE -> "Parallel Side-by-Side Compare";
        };
    }

    private static String shortPresetTitle(AgentSkillConfig.Preset p) {
        return switch (p) {
            case INDEPENDENT_PRECISE -> "Independent & Precise";
            case STRICT_ADVERSARIAL -> "Strict Adversarial";
            case PRODUCTION_HARDENED -> "Production Hardened";
            case BALANCED -> "Balanced";
            case CUSTOM -> "Custom Skills";
        };
    }

    private JPanel buildSessionHistorySection() {
        JPanel section = new JPanel(new BorderLayout(0, 5));
        section.setBackground(theme.bgElevated);
        section.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(7, 12, 7, 12)
        ));

        for (JComboBox<?> cb : List.of(sessionCombo, turnCombo)) {
            cb.updateUI();
            cb.setBackground(theme.bgInput);
            cb.setForeground(theme.textPrimary);
            cb.setFont(theme.fontSmall);
            cb.setMinimumSize(new Dimension(60, 24));
            for (var al : cb.getActionListeners()) {
                cb.removeActionListener(al);
            }
        }

        sessionCombo.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object val, int idx, boolean sel, boolean foc) {
                JLabel l = (JLabel) super.getListCellRendererComponent(list, val, idx, sel, foc);
                if (val instanceof SessionHistoryStore.SavedSession s) {
                    l.setText(s.displayLabel());
                    l.setToolTipText(s.title + (s.workspaceRoot.isBlank() ? "" : " — " + s.workspaceRoot));
                }
                return l;
            }
        });
        sessionCombo.addActionListener(e -> {
            if (updatingControls || isRunning) return;
            Object sel = sessionCombo.getSelectedItem();
            if (sel instanceof SessionHistoryStore.SavedSession s) {
                flushDraftAutosaveNow();
                SessionHistoryStore.SavedSession activated = historyStore.selectSession(s.id);
                applySavedSessionToUi(activated, true);
            }
        });

        JPanel sessionRow = new JPanel(new BorderLayout(6, 0));
        sessionRow.setOpaque(false);
        sessionRow.add(barLabel("HISTORY"), BorderLayout.WEST);
        sessionRow.add(sessionCombo, BorderLayout.CENTER);

        JPanel sessionBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        sessionBtns.setOpaque(false);
        newSessionBtn = theme.styleCompactButton(new JButton("+ New"));
        newSessionBtn.setToolTipText("Start a fresh persistent chat session (Cmd/Ctrl+N)");
        newSessionBtn.addActionListener(e -> startNewChatSession());

        deleteSessionBtn = theme.styleCompactButton(new JButton("Delete"));
        deleteSessionBtn.setToolTipText("Delete selected chat session from disk history");
        deleteSessionBtn.addActionListener(e -> deleteActiveChatSession());

        sessionBtns.add(newSessionBtn);
        sessionBtns.add(deleteSessionBtn);
        sessionRow.add(sessionBtns, BorderLayout.EAST);
        section.add(sessionRow, BorderLayout.NORTH);

        turnCombo.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object val, int idx, boolean sel, boolean foc) {
                JLabel l = (JLabel) super.getListCellRendererComponent(list, val, idx, sel, foc);
                if (val instanceof SessionHistoryStore.SavedTurn t) {
                    l.setText(formatSavedTurnLabel(t));
                    l.setToolTipText(t.prompt == null ? "" : (t.prompt.length() > 140 ? t.prompt.substring(0, 140) + "…" : t.prompt));
                }
                return l;
            }
        });
        turnCombo.addActionListener(e -> {
            if (updatingControls || isRunning) return;
            Object sel = turnCombo.getSelectedItem();
            if (sel instanceof SessionHistoryStore.SavedTurn t) {
                applySavedTurnToUi(t, false);
            }
        });

        turnHistoryRow = new JPanel(new BorderLayout(6, 0));
        turnHistoryRow.setOpaque(false);
        turnHistoryRow.add(barLabel("RUNS"), BorderLayout.WEST);
        turnHistoryRow.add(turnCombo, BorderLayout.CENTER);

        retryRunBtn = theme.styleCompactButton(new JButton("↻ Retry"));
        retryRunBtn.setToolTipText("Restore this run's prompt & workflow mode and re-execute with self-healing");
        retryRunBtn.addActionListener(e -> retrySelectedSavedTurn());
        turnHistoryRow.add(retryRunBtn, BorderLayout.EAST);
        turnHistoryRow.setVisible(turnComboModel.getSize() > 0);

        section.add(turnHistoryRow, BorderLayout.SOUTH);
        return section;
    }

    private JPanel buildLeftComposerPane() {
        JPanel pane = new JPanel(new BorderLayout(0, 0));
        pane.setBackground(theme.bgSurface);
        pane.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, theme.borderSubtle));

        // Top section: Persistent Session Switcher + Heading + Quick Templates
        JPanel top = new JPanel(new BorderLayout(0, 7));
        top.setOpaque(false);
        top.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(9, 12, 9, 12)
        ));

        JPanel hdr = new JPanel(new BorderLayout());
        hdr.setOpaque(false);
        JLabel heading = barLabel("TASK & WORKSPACE CONTEXT");
        JLabel shortcutHint = new JLabel(isMac() ? "⌘+Enter to run" : "Ctrl+Enter to run");
        shortcutHint.setFont(theme.fontMonoSmall);
        shortcutHint.setForeground(theme.textMuted);
        hdr.add(heading, BorderLayout.WEST);
        hdr.add(shortcutHint, BorderLayout.EAST);
        top.add(hdr, BorderLayout.NORTH);

        JPanel templates = new JPanel(new java.awt.GridLayout(2, 3, 5, 5));
        templates.setOpaque(false);
        templates.add(templateButton("Pipeline Feature", OrchestrationMode.PIPELINE,
                "Design and implement a production-ready module with error handling, boundary checks, and unit tests for:\n\n"));
        templates.add(templateButton("Deep 3-Lens Audit", OrchestrationMode.DEEP_ANALYSIS,
                "Perform a deep 3-lens code audit (Logic/Types, Security/Concurrency, Architecture/Performance) of this workspace. Cite exact file paths, symbols, concrete failure scenarios, and proposed fixes."));
        templates.add(templateButton("Iterative Bug Fix", OrchestrationMode.ITERATIVE_LOOP,
                "Diagnose the root cause, implement a surgical fix, and add regression tests for:\n\n"));
        templates.add(templateButton("Council Debate", OrchestrationMode.PARALLEL_COUNCIL,
                "Propose, cross-critique, and synthesize the strongest engineering design and implementation for:\n\n"));
        templates.add(templateButton("Side-by-Side", OrchestrationMode.SIDE_BY_SIDE,
                "Compare approaches, trade-offs, and implementations across Claude, ChatGPT, and Gemini for:\n\n"));
        JButton clearPromptBtn = theme.styleCompactButton(new JButton("Clear Prompt"));
        clearPromptBtn.addActionListener(e -> promptArea.setText(""));
        templates.add(clearPromptBtn);
        top.add(templates, BorderLayout.SOUTH);

        JPanel composerNorth = new JPanel(new BorderLayout());
        composerNorth.setOpaque(false);
        composerNorth.add(buildSessionHistorySection(), BorderLayout.NORTH);
        composerNorth.add(top, BorderLayout.SOUTH);
        pane.add(composerNorth, BorderLayout.NORTH);

        // Center: Prompt Editor + Context Controls + Chips
        JPanel body = new JPanel(new BorderLayout(0, 8));
        body.setOpaque(false);
        body.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));

        promptArea.setFont(theme.fontSans.deriveFont(13.5f));
        promptArea.setLineWrap(true);
        promptArea.setWrapStyleWord(true);
        promptArea.setBackground(theme.bgInput);
        promptArea.setForeground(theme.textPrimary);
        promptArea.setCaretColor(theme.textPrimary);
        promptArea.setBorder(BorderFactory.createEmptyBorder(9, 10, 9, 10));

        // Bind Cmd/Ctrl + Enter directly on promptArea
        KeyStroke runStroke = KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, getShortcutMask());
        promptArea.getInputMap(JComponent.WHEN_FOCUSED).put(runStroke, "trimodel.run");
        promptArea.getActionMap().put("trimodel.run", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!isRunning) {
                    startOrchestrationRun();
                }
            }
        });

        JScrollPane promptScroll = new JScrollPane(promptArea);
        promptScroll.setBorder(BorderFactory.createLineBorder(theme.borderDefault, 1));
        body.add(promptScroll, BorderLayout.CENTER);

        JPanel ctxStack = new JPanel(new BorderLayout(0, 6));
        ctxStack.setOpaque(false);

        JPanel ctxControls = new JPanel(new BorderLayout(6, 2));
        ctxControls.setOpaque(false);
        JPanel checkStack = new JPanel(new java.awt.GridLayout(2, 1, 0, 1));
        checkStack.setOpaque(false);
        authorizeWorkspaceCheck.setOpaque(false);
        authorizeWorkspaceCheck.setFont(theme.fontSmall);
        authorizeWorkspaceCheck.setForeground(theme.textSecondary);
        authorizeWorkspaceCheck.addActionListener(e -> {
            configStore.setAuthorizeWorkspaceByDefault(authorizeWorkspaceCheck.isSelected());
            configStore.saveToDisk();
        });
        pauseBeforeCoderCheck.setOpaque(false);
        pauseBeforeCoderCheck.setFont(theme.fontSmall);
        pauseBeforeCoderCheck.setForeground(theme.textSecondary);
        pauseBeforeCoderCheck.setToolTipText("In Role Pipeline mode, pause after Stage 1 (Architecture & Plan) so you can approve before Coder modifies code");
        pauseBeforeCoderCheck.addActionListener(e -> {
            configStore.setPauseForApprovalBeforeCoder(pauseBeforeCoderCheck.isSelected());
            configStore.saveToDisk();
        });
        checkStack.add(authorizeWorkspaceCheck);
        checkStack.add(pauseBeforeCoderCheck);
        ctxControls.add(checkStack, BorderLayout.WEST);

        JPanel attachBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        attachBtns.setOpaque(false);
        JButton attachFilesBtn = theme.styleCompactButton(new JButton("+ Attach Files"));
        attachFilesBtn.addActionListener(e -> openAttachFilesDialog());
        JButton pasteSnippetBtn = theme.styleCompactButton(new JButton("+ Snippet"));
        pasteSnippetBtn.addActionListener(e -> openPasteSnippetDialog());
        attachBtns.add(attachFilesBtn);
        attachBtns.add(pasteSnippetBtn);
        ctxControls.add(attachBtns, BorderLayout.EAST);
        ctxStack.add(ctxControls, BorderLayout.NORTH);

        attachmentChipsPanel.setOpaque(false);
        ctxStack.add(attachmentChipsPanel, BorderLayout.CENTER);
        body.add(ctxStack, BorderLayout.SOUTH);
        pane.add(body, BorderLayout.CENTER);

        // Bottom Footer: Session counter + Run / Stop buttons
        JPanel footer = new JPanel(new BorderLayout(8, 0));
        footer.setBackground(theme.bgElevated);
        footer.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(9, 12, 9, 12)
        ));

        JPanel sessionLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        sessionLeft.setOpaque(false);
        sessionTurnsLabel.setFont(theme.fontSmall);
        sessionTurnsLabel.setForeground(theme.textMuted);
        JButton clearBtn = theme.styleCompactButton(new JButton("Clear"));
        clearBtn.addActionListener(e -> clearSessionHistory());
        sessionLeft.add(sessionTurnsLabel);
        sessionLeft.add(clearBtn);
        footer.add(sessionLeft, BorderLayout.WEST);

        JPanel runRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        runRight.setOpaque(false);
        stopBtn = theme.styleDangerButton(new JButton("Stop"));
        stopBtn.setVisible(false);
        stopBtn.addActionListener(e -> stopOrchestrationRun());

        runBtn = theme.stylePrimaryButton(new JButton("Run Orchestration"));
        runBtn.addActionListener(e -> startOrchestrationRun());
        runRight.add(stopBtn);
        runRight.add(runBtn);
        footer.add(runRight, BorderLayout.EAST);

        pane.add(footer, BorderLayout.SOUTH);
        return pane;
    }

    private JPanel buildRightResultsPane() {
        JPanel pane = new JPanel(new BorderLayout());
        pane.setBackground(theme.bgApp);

        // Status & Telemetry banner
        JPanel banner = new JPanel(new BorderLayout(10, 0));
        banner.setBackground(theme.bgSurface);
        banner.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(7, 14, 7, 14)
        ));

        JPanel statusLeft = new JPanel(new BorderLayout(8, 0));
        statusLeft.setOpaque(false);
        runProgressBar.setIndeterminate(true);
        runProgressBar.setPreferredSize(new Dimension(85, 8));
        runProgressBar.setVisible(false);
        statusLabel.setFont(theme.fontSmall);
        statusLabel.setForeground(theme.textSecondary);
        statusLabel.setMinimumSize(new Dimension(60, 18));
        statusLeft.add(runProgressBar, BorderLayout.WEST);
        statusLeft.add(statusLabel, BorderLayout.CENTER);
        banner.add(statusLeft, BorderLayout.CENTER);

        JPanel statusRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        statusRight.setOpaque(false);
        telemetryLabel.setFont(theme.fontMonoSmall);
        telemetryLabel.setForeground(theme.textMuted);

        approveOutputHeaderBtn = new JButton("✓ Send to Coder & Worktree");
        styleGreenApproveHeaderButton(approveOutputHeaderBtn);
        approveOutputHeaderBtn.setToolTipText("Send current output to Coder & Worktree to implement file changes (Cmd/Ctrl+Shift+G)");
        approveOutputHeaderBtn.setEnabled(!lastFinalMarkdown.isBlank() || pendingGateFuture != null);
        approveOutputHeaderBtn.addActionListener(e -> handleApprovalAndRunCoder(coderVisualizerPanel.getDirectiveNotes()));

        JButton copyMdBtn = theme.styleCompactButton(new JButton("Copy Markdown"));
        copyMdBtn.addActionListener(e -> copyActiveMarkdownToClipboard());
        statusRight.add(telemetryLabel);
        statusRight.add(approveOutputHeaderBtn);
        statusRight.add(copyMdBtn);
        banner.add(statusRight, BorderLayout.EAST);

        // Mid-pipeline interactive approval gate strip (shown automatically when paused after Stage 1)
        midRunApprovalBanner = new JPanel(new BorderLayout(8, 0));
        midRunApprovalBanner.setBackground(theme.dark ? new Color(0x1E2A22) : new Color(0xECFDF5));
        midRunApprovalBanner.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.statusOk),
                BorderFactory.createEmptyBorder(7, 14, 7, 14)
        ));
        midRunApprovalBanner.setVisible(pendingGateFuture != null);

        midRunApprovalLabel = new JLabel("◆ Review Plan below — approve to let Coder modify code:");
        midRunApprovalLabel.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        midRunApprovalLabel.setForeground(theme.statusOk);

        midRunApprovalNotesField = new JTextField();
        midRunApprovalNotesField.setFont(theme.fontSmall);
        midRunApprovalNotesField.setBackground(theme.bgInput);
        midRunApprovalNotesField.setForeground(theme.textPrimary);
        midRunApprovalNotesField.setCaretColor(theme.textPrimary);
        midRunApprovalNotesField.setBorder(theme.inputBorder());
        midRunApprovalNotesField.setToolTipText("Optional instructions for Coder (e.g. 'Also add unit tests')");

        JPanel gateActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        gateActions.setOpaque(false);
        JButton gateApproveBtn = new JButton("✓ Approve & Run Coder");
        styleGreenApproveHeaderButton(gateApproveBtn);
        gateApproveBtn.addActionListener(e -> {
            String note = midRunApprovalNotesField.getText() == null ? "" : midRunApprovalNotesField.getText().trim();
            if (!note.isEmpty()) {
                coderVisualizerPanel.setDirectiveNotes(note);
            }
            handleApprovalAndRunCoder(coderVisualizerPanel.getDirectiveNotes());
        });
        JButton gateDeclineBtn = theme.styleDangerButton(new JButton("✕ Decline"));
        gateDeclineBtn.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        gateDeclineBtn.setBorder(BorderFactory.createEmptyBorder(4, 10, 4, 10));
        gateDeclineBtn.addActionListener(e -> declinePendingApprovalGate());
        gateActions.add(gateDeclineBtn);
        gateActions.add(gateApproveBtn);

        midRunApprovalBanner.add(midRunApprovalLabel, BorderLayout.WEST);
        midRunApprovalBanner.add(midRunApprovalNotesField, BorderLayout.CENTER);
        midRunApprovalBanner.add(gateActions, BorderLayout.EAST);

        JPanel northBanners = new JPanel(new BorderLayout());
        northBanners.setOpaque(false);
        northBanners.add(banner, BorderLayout.NORTH);
        northBanners.add(flightDeckPanel, BorderLayout.CENTER);
        northBanners.add(midRunApprovalBanner, BorderLayout.SOUTH);
        pane.add(northBanners, BorderLayout.NORTH);

        // Output Tabs (indices 0..5 preserved; index 6 = Coder & Worktree)
        outputTabs = new JTabbedPane();
        outputTabs.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        outputTabs.setBackground(theme.bgElevated);
        outputTabs.setForeground(theme.textPrimary);

        finalOutputPane = createMarkdownHtmlPane();
        timelinePane = createMarkdownHtmlPane();
        outputTabs.addTab(" Final Synthesis ", wrapHtmlScroll(finalOutputPane));
        outputTabs.addTab(" Timeline (0) ", wrapHtmlScroll(timelinePane));

        providerOutputPanes.clear();
        for (ModelProviderType type : ModelProviderType.values()) {
            JEditorPane pPane = createMarkdownHtmlPane();
            providerOutputPanes.put(type, pPane);
            outputTabs.addTab(" " + type.getShortName() + " ", wrapHtmlScroll(pPane));
        }

        outputTabs.addTab(" Code Changes (0) ", buildChangesAndDiffTab());
        outputTabs.addTab(" Coder & Worktree ", coderVisualizerPanel);
        outputTabs.addChangeListener(e -> {
            boolean onCoderTab = outputTabs.getSelectedIndex() == CODER_LIVE_TAB_INDEX;
            approveOutputHeaderBtn.setVisible(!onCoderTab);
            flushSelectedMarkdownTabHtml();
        });
        pane.add(outputTabs, BorderLayout.CENTER);
        return pane;
    }

    private void styleGreenApproveHeaderButton(JButton btn) {
        theme.styleSuccessButton(btn);
        btn.setFont(theme.fontSmall.deriveFont(Font.BOLD));
    }

    private JComponent buildChangesAndDiffTab() {
        JPanel leftSidebar = new JPanel(new BorderLayout());
        leftSidebar.setBackground(theme.bgSurface);
        leftSidebar.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, theme.borderSubtle));

        JPanel sideHeader = new JPanel(new BorderLayout(6, 0));
        sideHeader.setOpaque(false);
        sideHeader.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(8, 10, 8, 10)
        ));
        sideHeader.add(barLabel("EXTRACTED FILES"), BorderLayout.WEST);
        applyAllBtn = theme.stylePrimaryButton(new JButton("Apply All"));
        applyAllBtn.setFont(theme.fontSmall);
        applyAllBtn.setBorder(BorderFactory.createEmptyBorder(4, 10, 4, 10));
        applyAllBtn.setEnabled(false);
        applyAllBtn.addActionListener(e -> applyAllProposedChanges());
        sideHeader.add(applyAllBtn, BorderLayout.EAST);
        leftSidebar.add(sideHeader, BorderLayout.NORTH);

        changeList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        changeList.setBackground(theme.bgSurface);
        changeList.setForeground(theme.textPrimary);
        changeList.setCellRenderer(new ChangeListRenderer());
        changeList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                renderSelectedChangeDiff();
            }
        });
        JScrollPane listScroll = new JScrollPane(changeList);
        listScroll.setBorder(BorderFactory.createEmptyBorder());
        leftSidebar.add(listScroll, BorderLayout.CENTER);

        // Right Diff & Code Inspector
        JPanel inspector = new JPanel(new BorderLayout());
        inspector.setBackground(theme.bgApp);

        JPanel toolbar = new JPanel(new BorderLayout(8, 0));
        toolbar.setBackground(theme.bgSurface);
        toolbar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(7, 12, 7, 12)
        ));
        activeChangePathLabel = new JLabel("No file changes extracted yet");
        activeChangePathLabel.setFont(theme.fontMono);
        activeChangePathLabel.setForeground(theme.textPrimary);
        toolbar.add(activeChangePathLabel, BorderLayout.WEST);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        actions.setOpaque(false);
        viewDiffModeBtn = theme.styleCompactButton(new JButton("Unified Diff"));
        viewCodeModeBtn = theme.styleCompactButton(new JButton("Full Proposed File"));
        copyChangeBtn = theme.styleCompactButton(new JButton("Copy Code"));
        applySingleBtn = theme.stylePrimaryButton(new JButton("Apply File"));
        applySingleBtn.setFont(theme.fontSmall);
        applySingleBtn.setBorder(BorderFactory.createEmptyBorder(4, 11, 4, 11));

        viewDiffModeBtn.addActionListener(e -> {
            showRawProposedCode = false;
            renderSelectedChangeDiff();
        });
        viewCodeModeBtn.addActionListener(e -> {
            showRawProposedCode = true;
            renderSelectedChangeDiff();
        });
        copyChangeBtn.addActionListener(e -> {
            ProposedChangeEntry sel = changeList.getSelectedValue();
            if (sel != null) {
                copyStringToClipboard(sel.change().code());
                statusLabel.setText("Copied " + sel.change().displayName() + " to clipboard.");
            }
        });
        applySingleBtn.addActionListener(e -> {
            ProposedChangeEntry sel = changeList.getSelectedValue();
            if (sel != null && sel.change().hasExplicitPath()) {
                applyProposedFileList(List.of(new StudioWorkspaceService.FileWriteRequest(
                        sel.change().filePath(), sel.change().code()
                )));
            }
        });

        actions.add(viewDiffModeBtn);
        actions.add(viewCodeModeBtn);
        actions.add(copyChangeBtn);
        actions.add(applySingleBtn);
        toolbar.add(actions, BorderLayout.EAST);
        inspector.add(toolbar, BorderLayout.NORTH);

        diffTable = new JTable(diffTableModel);
        diffTable.setFont(theme.fontMonoSmall);
        diffTable.setRowHeight(21);
        diffTable.setShowGrid(false);
        diffTable.setIntercellSpacing(new Dimension(0, 0));
        diffTable.setTableHeader(null);
        diffTable.setBackground(theme.bgCode);
        diffTable.setDefaultRenderer(Object.class, new DiffTableCellRenderer());
        diffTable.getColumnModel().getColumn(0).setMaxWidth(54);
        diffTable.getColumnModel().getColumn(0).setPreferredWidth(48);
        diffTable.getColumnModel().getColumn(1).setMaxWidth(54);
        diffTable.getColumnModel().getColumn(1).setPreferredWidth(48);

        JScrollPane diffScroll = new JScrollPane(diffTable);
        diffScroll.setBorder(BorderFactory.createEmptyBorder());
        diffScroll.getViewport().setBackground(theme.bgCode);

        rawProposedCodeArea.setEditable(false);
        rawProposedCodeArea.setFont(theme.fontMono);
        rawProposedCodeArea.setBackground(theme.bgCode);
        rawProposedCodeArea.setForeground(theme.textPrimary);
        rawProposedCodeArea.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
        JScrollPane rawScroll = new JScrollPane(rawProposedCodeArea);
        rawScroll.setBorder(BorderFactory.createEmptyBorder());

        inspectorCardPanel.removeAll();
        inspectorCardPanel.add(diffScroll, "DIFF");
        inspectorCardPanel.add(rawScroll, "CODE");
        inspector.add(inspectorCardPanel, BorderLayout.CENTER);

        JSplitPane changesSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftSidebar, inspector);
        changesSplit.setDividerLocation(265);
        changesSplit.setDividerSize(5);
        changesSplit.setBorder(BorderFactory.createEmptyBorder());
        return changesSplit;
    }

    /* ------------------------------------------------------------------------
       Actions & State Sync
       ------------------------------------------------------------------------ */
    public void loadConfigIntoControls() {
        updatingControls = true;
        try {
            modeCombo.setSelectedItem(configStore.getDefaultMode());
            skillPresetCombo.setSelectedItem(configStore.getAgentSkills().detectPreset());
            RoleAssignment roles = configStore.getRoleAssignment();
            architectCombo.setSelectedItem(roles.getArchitect());
            coderCombo.setSelectedItem(roles.getCoder());
            reviewerCombo.setSelectedItem(roles.getReviewer());
            chairCombo.setSelectedItem(roles.getSynthesizer());
            authorizeWorkspaceCheck.setSelected(configStore.isAuthorizeWorkspaceByDefault());
            pauseBeforeCoderCheck.setSelected(configStore.isPauseForApprovalBeforeCoder());
            coderVisualizerPanel.setAutoApplySelected(configStore.isAutoApplyApprovedCoderChanges());
            updateRoleVisibilityForMode(configStore.getDefaultMode());
        } finally {
            updatingControls = false;
        }
    }

    public void refreshHeaderBadges() {
        String wsRoot = configStore.getWorkspaceRoot();
        SshMountService.ActiveSshMount activeSsh = sshMountService.getActiveMount();
        boolean sshActive = activeSsh != null && sshMountService.isMountedWorkspace(wsRoot);

        if (sshActive) {
            workspaceBtn.setVisible(false);

            Path remPath = Path.of(activeSsh.resolvedRemotePath());
            String remName = remPath.getFileName() != null ? remPath.getFileName().toString() : activeSsh.resolvedRemotePath();
            String hostOnly = activeSsh.profile().host == null ? activeSsh.profile().userAtHost() : activeSsh.profile().host.trim();
            int at = hostOnly.indexOf('@');
            if (at >= 0 && at + 1 < hostOnly.length()) {
                hostOnly = hostOnly.substring(at + 1);
            }
            String shortSpec = hostOnly + ":" + remName;
            if (shortSpec.length() > 22) {
                shortSpec = shortSpec.substring(0, 21) + "…";
            }
            sshMountBtn.setIcon(new StatusDotIcon(theme.statusOk, 8));
            sshMountBtn.setText("SSH: " + shortSpec);
            sshMountBtn.setToolTipText("Mounted " + activeSsh.displayBadge() + " (" + activeSsh.effectiveMode().getDisplayName() + ")");
            sshSyncBtn.setVisible(activeSsh.effectiveMode() == SshMountService.MountMode.OPENSSH_MIRROR);
            sshSyncBtn.setToolTipText("Re-sync files from " + activeSsh.displayBadge());
            sshUnmountBtn.setVisible(true);
            sshUnmountBtn.setToolTipText("Unmount " + activeSsh.displayBadge() + " and return to local folder");
        } else {
            workspaceBtn.setVisible(true);
            if (wsRoot.isBlank()) {
                workspaceBtn.setText("Folder: (Select Workspace...)");
                workspaceBtn.setToolTipText("Click to authorize a local project folder");
            } else {
                Path p = Path.of(wsRoot);
                String folderName = p.getFileName() != null ? p.getFileName().toString() : wsRoot;
                workspaceBtn.setText("Folder: " + folderName);
                workspaceBtn.setToolTipText(wsRoot);
            }
            sshMountBtn.setIcon(null);
            sshMountBtn.setText("SSH Mount...");
            sshMountBtn.setToolTipText("Mount a remote server directory over SSH (Cmd/Ctrl+Shift+M)");
            sshSyncBtn.setVisible(false);
            sshUnmountBtn.setVisible(false);
        }

        int undoDepth = workspaceService.getUndoDepth();
        undoHeaderBtn.setText("Undo (" + undoDepth + ")");
        undoHeaderBtn.setEnabled(undoDepth > 0);
        sessionTurnsLabel.setText("Session: " + (conversationHistory.size() / 2) + " turn"
                + ((conversationHistory.size() / 2) == 1 ? "" : "s"));

        for (ModelProviderType type : ModelProviderType.values()) {
            ProviderConfig cfg = configStore.getProviderConfig(type);
            boolean customReady = customClientSupplier != null && customClientSupplier.get().containsKey(type);
            boolean ready = customReady || ModelClientFactory.isReady(type, cfg);
            Color dotColor = !cfg.enabled ? theme.borderStrong : (ready ? theme.statusOk : theme.statusWarn);

            String meta;
            if (!cfg.enabled) {
                meta = "Off";
            } else if (ready) {
                String mid = cfg.effectiveModelId(type);
                if (!mid.isBlank()) {
                    meta = mid.length() > 18 ? mid.substring(0, 17) + "…" : mid;
                } else {
                    meta = cfg.connectionMode == ConnectionMode.LOCAL_CLI
                            ? "CLI:" + cfg.effectiveCliExecutable(type)
                            : (cfg.connectionMode == ConnectionMode.OAUTH_BROWSER ? "OAuth" : "API");
                }
            } else {
                meta = "Set up";
            }

            JButton pill = providerPills.get(type);
            if (pill != null) {
                String accentHex = DesktopTheme.toHex(theme.providerAccent(type));
                String mutedHex = DesktopTheme.toHex(theme.textMuted);
                pill.setIcon(new StatusDotIcon(dotColor, 8));
                pill.setText("<html><b style='color:" + accentHex + ";'>" + type.getShortName()
                        + "</b> <span style='color:" + mutedHex + ";'>"
                        + DesktopMarkdownRenderer.escapeHtml(meta) + "</span></html>");
                pill.setToolTipText(type.getFullName() + " — " + ModelClientFactory.readinessLabel(type, cfg));
            }
        }
    }

    private void persistHeaderSelections() {
        if (updatingControls) return;
        OrchestrationMode m = (OrchestrationMode) modeCombo.getSelectedItem();
        if (m != null) configStore.setDefaultMode(m);

        AgentSkillConfig.Preset preset = (AgentSkillConfig.Preset) skillPresetCombo.getSelectedItem();
        if (preset != null && preset != AgentSkillConfig.Preset.CUSTOM) {
            configStore.setAgentSkills(AgentSkillConfig.forPreset(preset));
        }

        configStore.setRoleAssignment(new RoleAssignment(
                (ModelProviderType) architectCombo.getSelectedItem(),
                (ModelProviderType) coderCombo.getSelectedItem(),
                (ModelProviderType) reviewerCombo.getSelectedItem(),
                (ModelProviderType) chairCombo.getSelectedItem()
        ));
        configStore.saveToDisk();
    }

    private void updateRoleVisibilityForMode(OrchestrationMode mode) {
        if (mode == null) return;
        archRoleChip.setVisible(mode == OrchestrationMode.PIPELINE);
        coderRoleChip.setVisible(mode == OrchestrationMode.PIPELINE || mode == OrchestrationMode.ITERATIVE_LOOP);
        reviewerRoleChip.setVisible(mode == OrchestrationMode.PIPELINE);
        chairRoleChip.setVisible(mode == OrchestrationMode.PIPELINE
                || mode == OrchestrationMode.PARALLEL_COUNCIL
                || mode == OrchestrationMode.DEEP_ANALYSIS);
    }

    public void toggleTheme() {
        this.theme = theme.dark ? DesktopTheme.LIGHT : DesktopTheme.DARK;
        rebuildUiForCurrentTheme();
    }

    private void chooseWorkspaceFolderDialog() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Select Local Project / Repository Folder");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        String cur = !previousLocalWorkspaceRoot.isBlank() ? previousLocalWorkspaceRoot : configStore.getWorkspaceRoot();
        if (!cur.isBlank() && new File(cur).isDirectory()) {
            chooser.setCurrentDirectory(new File(cur));
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION && chooser.getSelectedFile() != null) {
            String path = chooser.getSelectedFile().getAbsolutePath();
            String err = workspaceService.validateWorkspaceRoot(path);
            if (err != null) {
                JOptionPane.showMessageDialog(this, err, "Invalid Workspace Folder", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (sshMountService.getActiveMount() != null) {
                sshMountService.unmountCurrent();
            }
            previousLocalWorkspaceRoot = path;
            configStore.setWorkspaceRoot(path);
            configStore.saveToDisk();
            attachedRelFiles.clear();
            renderAttachmentChips();
            refreshHeaderBadges();
            coderVisualizerPanel.syncMainWorkspaceRoot(path);
            recomputeCurrentChangeDiffs();
        }
    }

    public void openSshMountDialog() {
        String curWs = configStore.getWorkspaceRoot();
        if (sshMountService.getActiveMount() == null && !curWs.isBlank()) {
            previousLocalWorkspaceRoot = curWs;
        }
        boolean changed = DesktopDialogs.showSshMountDialog(this, theme, configStore, sshMountService);
        if (changed) {
            activateMountedOrRestoreLocalWorkspace();
        }
    }

    public void activateMountedOrRestoreLocalWorkspace() {
        SshMountService.ActiveSshMount active = sshMountService.getActiveMount();
        if (active != null) {
            configStore.setWorkspaceRoot(active.localMountDir().toString());
            attachedRelFiles.clear();
            renderAttachmentChips();
            refreshHeaderBadges();
            coderVisualizerPanel.syncMainWorkspaceRoot(active.localMountDir().toString());
            recomputeCurrentChangeDiffs();
            statusLabel.setForeground(theme.statusOk);
            statusLabel.setText("Mounted remote SSH directory: " + active.displayBadge());
        } else {
            restoreLocalWorkspaceAfterUnmount();
        }
    }

    public void syncActiveSshMount() {
        SshMountService.ActiveSshMount active = sshMountService.getActiveMount();
        if (active == null) {
            statusLabel.setForeground(theme.statusWarn);
            statusLabel.setText("No remote SSH directory is currently mounted.");
            return;
        }
        sshSyncBtn.setEnabled(false);
        statusLabel.setForeground(theme.textSecondary);
        statusLabel.setText("Syncing files from " + active.displayBadge() + "...");
        Thread worker = new Thread(() -> {
            SshMountService.MountOutcome outcome = sshMountService.syncFromRemote(
                    note -> SwingUtilities.invokeLater(() -> statusLabel.setText(note))
            );
            SwingUtilities.invokeLater(() -> {
                sshSyncBtn.setEnabled(true);
                if (outcome.success()) {
                    statusLabel.setForeground(theme.statusOk);
                    statusLabel.setText(outcome.message());
                    refreshHeaderBadges();
                    coderVisualizerPanel.refreshWorkspaceExplorer();
                    recomputeCurrentChangeDiffs();
                } else {
                    statusLabel.setForeground(theme.statusErr);
                    statusLabel.setText(outcome.message());
                }
            });
        }, "TriModelDesktop-SshSync");
        worker.setDaemon(true);
        worker.start();
    }

    public void unmountActiveSshWorkspace() {
        if (sshMountService.getActiveMount() == null) {
            return;
        }
        String msg = sshMountService.unmountCurrent();
        restoreLocalWorkspaceAfterUnmount();
        statusLabel.setForeground(theme.textSecondary);
        statusLabel.setText(msg);
    }

    private void restoreLocalWorkspaceAfterUnmount() {
        if (!previousLocalWorkspaceRoot.isBlank() && Files.isDirectory(Path.of(previousLocalWorkspaceRoot))) {
            configStore.setWorkspaceRoot(previousLocalWorkspaceRoot);
        } else {
            configStore.setWorkspaceRoot("");
        }
        configStore.saveToDisk();
        attachedRelFiles.clear();
        renderAttachmentChips();
        refreshHeaderBadges();
        coderVisualizerPanel.syncMainWorkspaceRoot(configStore.getWorkspaceRoot());
        recomputeCurrentChangeDiffs();
    }

    private void openAttachFilesDialog() {
        String root = configStore.getWorkspaceRoot();
        if (root.isBlank()) {
            chooseWorkspaceFolderDialog();
            root = configStore.getWorkspaceRoot();
            if (root.isBlank()) return;
        }
        List<String> picked = DesktopDialogs.showWorkspaceFilePickerDialog(
                this, theme, workspaceService, root, attachedRelFiles);
        if (picked != null) {
            attachedRelFiles.clear();
            attachedRelFiles.addAll(picked);
            renderAttachmentChips();
        }
    }

    private void openPasteSnippetDialog() {
        ContextAttachment sn = DesktopDialogs.showPasteSnippetDialog(this, theme, inlineSnippets.size() + 1);
        if (sn != null) {
            inlineSnippets.add(sn);
            renderAttachmentChips();
        }
    }

    private void openProviderDialog(ModelProviderType initialProvider) {
        if (DesktopDialogs.showProviderSetupDialog(this, theme, configStore, initialProvider)) {
            refreshHeaderBadges();
        }
    }

    private void openOrchestrationSettingsDialog() {
        if (DesktopDialogs.showOrchestrationSettingsDialog(this, theme, configStore)) {
            loadConfigIntoControls();
        }
    }

    private void renderAttachmentChips() {
        attachmentChipsPanel.removeAll();
        for (int i = 0; i < attachedRelFiles.size(); i++) {
            final int idx = i;
            String rel = attachedRelFiles.get(i);
            JButton chip = theme.styleCompactButton(new JButton(rel + "  ×"));
            chip.setFont(theme.fontMonoSmall);
            chip.setToolTipText("Click to detach " + rel);
            chip.addActionListener(e -> {
                attachedRelFiles.remove(idx);
                renderAttachmentChips();
            });
            attachmentChipsPanel.add(chip);
        }
        for (int i = 0; i < inlineSnippets.size(); i++) {
            final int idx = i;
            ContextAttachment sn = inlineSnippets.get(i);
            JButton chip = theme.styleCompactButton(new JButton("[Snippet] " + sn.relativePath() + "  ×"));
            chip.setFont(theme.fontMonoSmall);
            chip.addActionListener(e -> {
                inlineSnippets.remove(idx);
                renderAttachmentChips();
            });
            attachmentChipsPanel.add(chip);
        }
        attachmentChipsPanel.revalidate();
        attachmentChipsPanel.repaint();
    }

    /* ------------------------------------------------------------------------
       Live Orchestration Execution & Developer-Approved Coder Visualization
       ------------------------------------------------------------------------ */
    private OrchestrationEngine.RunOptions buildCurrentRunOptions(
            Map<ModelProviderType, ModelClient> clients,
            String wsRoot
    ) {
        boolean authWs = authorizeWorkspaceCheck.isSelected()
                && !wsRoot.isBlank()
                && workspaceService.validateWorkspaceRoot(wsRoot) == null;
        String primaryWorkDir = authWs ? wsRoot : "";
        List<String> authDirs = authWs ? List.of(wsRoot) : List.of();

        List<ContextAttachment> attachments = new ArrayList<>();
        Set<String> seenPaths = new LinkedHashSet<>();
        if (!wsRoot.isBlank()) {
            for (String rel : attachedRelFiles) {
                if (seenPaths.add(rel)) {
                    try {
                        String code = workspaceService.readWorkspaceFile(wsRoot, rel, 60_000);
                        attachments.add(new ContextAttachment(rel, detectLang(rel), code, false, 0, 0, List.of()));
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        attachments.addAll(inlineSnippets);

        String workspaceTreeMd = "";
        if (!primaryWorkDir.isBlank()) {
            boolean anyRest = clients.values().stream().anyMatch(c -> !(c instanceof CliModelClient));
            int maxFiles = (anyRest && attachments.isEmpty()) ? 14 : 0;
            int maxChars = (anyRest && attachments.isEmpty()) ? 80_000 : 0;
            WorkspacePathService.DirectorySnapshot snap = WorkspacePathService.collectDirectorySnapshot(
                    Path.of(primaryWorkDir), maxFiles, maxChars);
            workspaceTreeMd = snap.treeMarkdown();
            for (ContextAttachment att : snap.attachments()) {
                if (seenPaths.add(att.relativePath())) {
                    attachments.add(att);
                }
            }
        }

        OrchestrationMode mode = (OrchestrationMode) modeCombo.getSelectedItem();
        if (mode == null) mode = OrchestrationMode.PIPELINE;
        RoleAssignment roles = new RoleAssignment(
                (ModelProviderType) architectCombo.getSelectedItem(),
                (ModelProviderType) coderCombo.getSelectedItem(),
                (ModelProviderType) reviewerCombo.getSelectedItem(),
                (ModelProviderType) chairCombo.getSelectedItem()
        );
        List<ChatMessage> historySnap;
        synchronized (conversationHistory) {
            historySnap = new ArrayList<>(conversationHistory);
        }

        return new OrchestrationEngine.RunOptions(
                mode,
                roles,
                attachments,
                historySnap,
                configStore.getMaxReviewRounds(),
                configStore.isCouncilCrossCritique(),
                configStore.getMaxOutputTokens(),
                configStore.getRequestTimeoutSeconds(),
                configStore.getCustomSystemInstructions(),
                configStore.getAgentSkills(),
                primaryWorkDir,
                authDirs,
                workspaceTreeMd,
                configStore.getVerificationTestCommand(),
                configStore.getMaxRunCostUsd()
        );
    }

    public void startOrchestrationRun() {
        if (isRunning) return;
        String prompt = promptArea.getText() == null ? "" : promptArea.getText().trim();
        if (prompt.isEmpty()) {
            statusLabel.setForeground(theme.statusWarn);
            statusLabel.setText("Enter a prompt or coding task on the left before running orchestration.");
            promptArea.requestFocusInWindow();
            return;
        }

        Map<ModelProviderType, ModelClient> clients = customClientSupplier != null
                ? new LinkedHashMap<>(customClientSupplier.get())
                : ModelClientFactory.createConfiguredClients(configStore);
        if (clients.isEmpty()) {
            statusLabel.setForeground(theme.statusWarn);
            statusLabel.setText("No AI models connected yet — configuring providers...");
            openProviderDialog(ModelProviderType.GEMINI);
            return;
        }

        String wsRoot = configStore.getWorkspaceRoot();
        OrchestrationEngine.RunOptions options = buildCurrentRunOptions(clients, wsRoot);
        OrchestrationMode mode = options.mode();
        RoleAssignment roles = options.roles();

        // Reset live views
        lastUserPromptText = prompt;
        liveStages.clear();
        liveNotes.clear();
        lastFinalMarkdown = "";
        lastProviderMarkdown.clear();
        changeListModel.clear();
        stagedVisualizerChanges.clear();
        refreshChangesInspector();

        isRunning = true;
        midPipelineApprovedInThisRun = false;
        pendingGateFuture = null;
        midRunApprovalBanner.setVisible(false);
        approveOutputHeaderBtn.setEnabled(false);
        setHistoryControlsEnabled(false);
        cancelFlag = new AtomicBoolean(false);
        runStartMillis = System.currentTimeMillis();
        activeBannerBase = "Running " + mode.getDisplayName();
        runProgressBar.setVisible(true);
        stopBtn.setVisible(true);
        runBtn.setEnabled(false);
        statusLabel.setForeground(theme.textSecondary);
        statusLabel.setText(activeBannerBase);
        telemetryLabel.setText("");
        flightDeckPanel.resetForNewRun();
        activeHistoryTurnId = historyStore.beginInProgressTurn(prompt, mode, wsRoot);
        refreshHistoryCombos();
        elapsedTimer.start();

        outputTabs.setSelectedIndex(1); // Focus Stage Timeline live
        renderLiveTimelineHtml();

        final AtomicBoolean thisRunCancel = cancelFlag;
        final String runWsRoot = wsRoot;
        final String thisTurnId = activeHistoryTurnId;
        final boolean gateBeforeCoder = pauseBeforeCoderCheck.isSelected() && mode == OrchestrationMode.PIPELINE;

        OrchestrationEngine.ApprovalGate approvalGate = !gateBeforeCoder ? null : (gateTitle, planStage, planMd) -> {
            CompletableFuture<OrchestrationEngine.ApprovalDecision> gateFuture = new CompletableFuture<>();
            pendingGateFuture = gateFuture;
            String archName = planStage.provider() != null ? planStage.provider().getShortName() : "Architect";
            String coderName = roles.getCoder() != null ? roles.getCoder().getShortName() : "Coder";

            SwingUtilities.invokeLater(() -> {
                lastFinalMarkdown = planMd;
                finalOutputPane.setText(DesktopMarkdownRenderer.toHtmlDocument(planMd, theme));
                finalOutputPane.setCaretPosition(0);
                outputTabs.setSelectedIndex(0); // Show blueprint immediately for review

                midRunApprovalLabel.setText("◆ " + archName + " Blueprint ready — approve to let " + coderName + " modify code:");
                midRunApprovalNotesField.setText(coderVisualizerPanel.getDirectiveNotes());
                midRunApprovalBanner.setVisible(true);
                approveOutputHeaderBtn.setEnabled(true);
                runProgressBar.setVisible(false);
                statusLabel.setForeground(theme.statusWarn);
                statusLabel.setText("Paused for your approval — review Blueprint below and click '✓ Approve & Run Coder'.");

                coderVisualizerPanel.enterMidPipelineApprovalGate(archName, coderName);
            });

            try {
                return gateFuture.get();
            } catch (Exception e) {
                return OrchestrationEngine.ApprovalDecision.reject();
            } finally {
                pendingGateFuture = null;
            }
        };

        Thread worker = new Thread(() -> {
            OrchestrationEngine engine = new OrchestrationEngine(clients);
            activeEngine = engine;
            OrchestrationResult result = engine.execute(prompt, options, new OrchestrationListener() {
                @Override
                public void onStageStarted(String stageId, String stageName, ModelProviderType provider, String modelId) {
                    SwingUtilities.invokeLater(() -> {
                        activeBannerBase = stageName + " — " + provider.getShortName()
                                + (modelId == null || modelId.isBlank() ? "" : " (" + modelId + ")");
                        statusLabel.setForeground(theme.textSecondary);
                        statusLabel.setText(activeBannerBase);
                        upsertLiveStage(new StageResult(
                                stageId, stageName, "", provider, modelId, StageResult.Status.RUNNING, null, ""
                        ));
                        refreshFlightDeckNow(engine);
                        updateLiveProviderPane(provider);
                        if (midPipelineApprovedInThisRun) {
                            coderVisualizerPanel.appendCoderStageNote("Started " + stageName + " (" + provider.getShortName() + ")");
                        }
                    });
                }

                @Override
                public void onStageProgress(
                        String stageId,
                        String stageName,
                        ModelProviderType provider,
                        String modelId,
                        ModelProgressEvent event
                ) {
                    handleStageProgressEvent(engine, stageName, provider, event);
                }

                @Override
                public void onStageCompleted(StageResult stageResult) {
                    SwingUtilities.invokeLater(() -> {
                        upsertLiveStage(stageResult);
                        updateLiveProviderPane(stageResult.provider());
                        refreshFlightDeckNow(engine);
                        historyStore.checkpointStage(thisTurnId, stageResult, new EnumMap<>(lastProviderMarkdown));
                        if (midPipelineApprovedInThisRun) {
                            coderVisualizerPanel.appendCoderStageNote("Completed " + stageResult.stageName()
                                    + " (" + stageResult.provider().getShortName() + ")");
                        }
                    });
                }

                @Override
                public void onLog(String message) {
                    SwingUtilities.invokeLater(() -> {
                        liveNotes.add(message);
                        activeBannerBase = message;
                        statusLabel.setText(message);
                        refreshFlightDeckNow(engine);
                        renderLiveTimelineHtml();
                        if (midPipelineApprovedInThisRun) {
                            coderVisualizerPanel.appendCoderStageNote(message);
                        }
                    });
                }
            }, thisRunCancel::get, approvalGate);

            List<ProposedChangeEntry> computedChanges = computeChangeEntries(runWsRoot, result.proposedChanges());

            if (!result.cancelled() && !result.finalOutput().isBlank()) {
                synchronized (conversationHistory) {
                    conversationHistory.add(ChatMessage.user(prompt));
                    String clipped = result.finalOutput().length() > 16_000
                            ? result.finalOutput().substring(0, 16_000) + "\n...[truncated]"
                            : result.finalOutput();
                    conversationHistory.add(ChatMessage.assistant(clipped));
                    while (conversationHistory.size() > MAX_CONVERSATION_TURNS * 2) {
                        conversationHistory.remove(0);
                    }
                }
            }

            String coderName = roles.getCoder() != null ? roles.getCoder().getShortName() : "Coder";
            SwingUtilities.invokeLater(() -> finishOrchestrationOnEdt(result, computedChanges, runWsRoot, coderName, false));
        }, "TriModelDesktop-Orchestrator");
        worker.setDaemon(true);
        worker.start();
    }

    public void handleApprovalAndRunCoder(String developerNotes) {
        String cleanNotes = developerNotes == null ? "" : developerNotes.trim();
        CompletableFuture<OrchestrationEngine.ApprovalDecision> gate = pendingGateFuture;
        if (gate != null) {
            pendingGateFuture = null;
            midPipelineApprovedInThisRun = true;
            midRunApprovalBanner.setVisible(false);
            approveOutputHeaderBtn.setEnabled(false);
            runProgressBar.setVisible(true);
            runStartMillis = System.currentTimeMillis();

            List<String> focused = coderVisualizerPanel.getFocusedRelativePaths();
            String effectiveGateNotes = appendFocusFilesDirective(cleanNotes, focused);

            ModelProviderType coderType = (ModelProviderType) coderCombo.getSelectedItem();
            String coderName = coderType != null ? coderType.getShortName() : "Coder";
            coderVisualizerPanel.markApprovedAndCoderStarted(coderName, currentCoderTargetLabel(), cleanNotes);
            outputTabs.setSelectedIndex(CODER_LIVE_TAB_INDEX);
            gate.complete(OrchestrationEngine.ApprovalDecision.approve(effectiveGateNotes));
            return;
        }

        if (isRunning) {
            return;
        }
        String approvedMd = getActiveApprovableMarkdown();
        if (approvedMd.isBlank()) {
            // Allow running Coder directly on checked files or workspace instructions without a prior orchestration run
            String promptText = promptArea.getText() == null ? "" : promptArea.getText().trim();
            if (!cleanNotes.isEmpty()) {
                approvedMd = cleanNotes;
            } else if (!promptText.isEmpty()) {
                approvedMd = promptText;
            }
        }
        if (approvedMd.isBlank()) {
            statusLabel.setForeground(theme.statusWarn);
            statusLabel.setText("Enter instructions in 'Coder Instructions:' (or run an audit/plan first) before running Coder.");
            outputTabs.setSelectedIndex(CODER_LIVE_TAB_INDEX);
            return;
        }
        startApprovedCoderPass(approvedMd, cleanNotes);
    }

    public void declinePendingApprovalGate() {
        CompletableFuture<OrchestrationEngine.ApprovalDecision> gate = pendingGateFuture;
        if (gate != null) {
            pendingGateFuture = null;
            midRunApprovalBanner.setVisible(false);
            coderVisualizerPanel.markGateDeclined();
            gate.complete(OrchestrationEngine.ApprovalDecision.reject());
        }
    }

    private static String appendFocusFilesDirective(String baseNotes, List<String> focusedFiles) {
        String base = baseNotes == null ? "" : baseNotes.trim();
        if (focusedFiles == null || focusedFiles.isEmpty()) {
            return base;
        }
        String focusBlock = "Focus your inspection and modifications strictly on these developer-checked target file(s) "
                + "(plus direct tests/callers only if required): " + String.join(", ", focusedFiles);
        return base.isEmpty() ? focusBlock : (base + "\n\n" + focusBlock);
    }

    private OrchestrationEngine.RunOptions buildCoderRunOptions(
            Map<ModelProviderType, ModelClient> clients,
            String targetDir,
            List<String> focusedRelFiles
    ) {
        OrchestrationEngine.RunOptions base = buildCurrentRunOptions(clients, targetDir);
        if (focusedRelFiles == null || focusedRelFiles.isEmpty() || targetDir == null || targetDir.isBlank()) {
            return base;
        }
        List<ContextAttachment> merged = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String rel : focusedRelFiles) {
            if (seen.add(rel)) {
                try {
                    String code = workspaceService.readWorkspaceFile(targetDir, rel, 65_000);
                    merged.add(new ContextAttachment(rel, detectLang(rel), code, false, 0, 0, List.of()));
                } catch (IOException ignored) {
                }
            }
        }
        for (ContextAttachment existing : base.attachments()) {
            if (seen.add(existing.relativePath())) {
                merged.add(existing);
            }
        }
        return new OrchestrationEngine.RunOptions(
                base.mode(),
                base.roles(),
                merged,
                base.history(),
                base.maxReviewRounds(),
                base.councilCrossCritique(),
                base.maxOutputTokens(),
                base.timeoutSeconds(),
                base.customSystemInstructions(),
                base.agentSkills(),
                base.workingDirectory(),
                base.authorizedDirectories(),
                base.workspaceSummaryMarkdown(),
                base.verificationCommand(),
                base.maxRunCostUsd()
        );
    }

    private void startApprovedCoderPass(String approvedMarkdown, String developerNotes) {
        Map<ModelProviderType, ModelClient> clients = customClientSupplier != null
                ? new LinkedHashMap<>(customClientSupplier.get())
                : ModelClientFactory.createConfiguredClients(configStore);
        if (clients.isEmpty()) {
            statusLabel.setForeground(theme.statusWarn);
            statusLabel.setText("No AI models connected yet — configuring providers...");
            openProviderDialog(ModelProviderType.CLAUDE);
            return;
        }

        // Prepare target directory (automatically creates/switches to an isolated Git worktree if enabled!)
        String targetDir = coderVisualizerPanel.prepareTargetDirectoryForCoderRun();
        boolean inLinkedWorktree = coderVisualizerPanel.isActiveLinkedWorktree();
        List<String> focusedFiles = coderVisualizerPanel.getFocusedRelativePaths();
        String effectiveNotes = appendFocusFilesDirective(developerNotes, focusedFiles);

        OrchestrationEngine.RunOptions options = buildCoderRunOptions(clients, targetDir, focusedFiles);
        ModelProviderType coderPref = options.roles().getCoder();
        String coderName = coderPref != null ? coderPref.getShortName() : "Coder";
        String targetLabel = currentCoderTargetLabel();

        final String origTask = !lastUserPromptText.isBlank()
                ? lastUserPromptText
                : (promptArea.getText() == null || promptArea.getText().trim().isEmpty()
                ? "Approved Coder Implementation (" + targetLabel + ")"
                : promptArea.getText().trim());

        isRunning = true;
        midPipelineApprovedInThisRun = false;
        approveOutputHeaderBtn.setEnabled(false);
        midRunApprovalBanner.setVisible(false);
        setHistoryControlsEnabled(false);
        cancelFlag = new AtomicBoolean(false);
        runStartMillis = System.currentTimeMillis();
        activeBannerBase = coderName + " Implementing Changes (" + targetLabel + ")";
        runProgressBar.setVisible(true);
        stopBtn.setVisible(true);
        runBtn.setEnabled(false);
        statusLabel.setForeground(theme.textSecondary);
        statusLabel.setText(activeBannerBase);
        flightDeckPanel.resetForNewRun();
        activeHistoryTurnId = historyStore.beginInProgressTurn(
                "[Coder Pass] " + origTask,
                options.mode(),
                configStore.getWorkspaceRoot()
        );
        refreshHistoryCombos();
        elapsedTimer.start();

        coderVisualizerPanel.markApprovedAndCoderStarted(coderName, targetLabel, developerNotes);
        outputTabs.setSelectedIndex(CODER_LIVE_TAB_INDEX);

        final AtomicBoolean thisRunCancel = cancelFlag;
        final String runTargetDir = targetDir;
        final String thisTurnId = activeHistoryTurnId;
        final boolean allowDirectWorktreeEdits = inLinkedWorktree;

        Thread worker = new Thread(() -> {
            OrchestrationEngine engine = new OrchestrationEngine(clients);
            activeEngine = engine;
            OrchestrationResult result = engine.executeApprovedCoderPass(
                    origTask,
                    approvedMarkdown,
                    effectiveNotes,
                    options,
                    new OrchestrationListener() {
                        @Override
                        public void onStageStarted(String stageId, String stageName, ModelProviderType provider, String modelId) {
                            SwingUtilities.invokeLater(() -> {
                                String label = stageName + " — " + provider.getShortName()
                                        + (modelId == null || modelId.isBlank() ? "" : " (" + modelId + ")");
                                activeBannerBase = label;
                                statusLabel.setText(label);
                                upsertLiveStage(new StageResult(
                                        stageId, stageName, "", provider, modelId, StageResult.Status.RUNNING, null, ""
                                ));
                                refreshFlightDeckNow(engine);
                                updateLiveProviderPane(provider);
                                coderVisualizerPanel.appendCoderStageNote("Running " + label);
                            });
                        }

                        @Override
                        public void onStageProgress(
                                String stageId,
                                String stageName,
                                ModelProviderType provider,
                                String modelId,
                                ModelProgressEvent event
                        ) {
                            handleStageProgressEvent(engine, stageName, provider, event);
                        }

                        @Override
                        public void onStageCompleted(StageResult stageResult) {
                            SwingUtilities.invokeLater(() -> {
                                upsertLiveStage(stageResult);
                                updateLiveProviderPane(stageResult.provider());
                                refreshFlightDeckNow(engine);
                                historyStore.checkpointStage(thisTurnId, stageResult, new EnumMap<>(lastProviderMarkdown));
                            });
                        }

                        @Override
                        public void onLog(String message) {
                            SwingUtilities.invokeLater(() -> {
                                liveNotes.add(message);
                                activeBannerBase = message;
                                statusLabel.setText(message);
                                refreshFlightDeckNow(engine);
                                renderLiveTimelineHtml();
                                coderVisualizerPanel.appendCoderStageNote(message);
                            });
                        }
                    },
                    thisRunCancel::get,
                    allowDirectWorktreeEdits,
                    coderVisualizerPanel::onCoderProgressEvent
            );

            List<ProposedChangeEntry> computedChanges = computeChangeEntries(runTargetDir, result.proposedChanges());
            SwingUtilities.invokeLater(() -> finishOrchestrationOnEdt(result, computedChanges, runTargetDir, coderName, true));
        }, "TriModelDesktop-ApprovedCoder");
        worker.setDaemon(true);
        worker.start();
    }

    private void handleStageProgressEvent(
            OrchestrationEngine engine,
            String stageName,
            ModelProviderType provider,
            ModelProgressEvent event
    ) {
        if (event == null) return;
        boolean milestone = switch (event.kind()) {
            case CONNECTED, DELIVERED, ACKNOWLEDGED, SELF_HEALING, FAILOVER, READING_FILE, EDITING_FILE, SEARCHING -> true;
            default -> false;
        };
        boolean urgent = event.kind() == ModelProgressEvent.Kind.SELF_HEALING
                || event.kind() == ModelProgressEvent.Kind.FAILOVER;
        if (milestone && !event.message().isBlank()) {
            String provShort = provider != null ? provider.getShortName() : "Model";
            activeBannerBase = stageName + " (" + provShort + ") — " + event.message();
        }
        long now = System.currentTimeMillis();
        if (!urgent && (now - lastProgressUiRefreshMs) < 420L) {
            return;
        }
        lastProgressUiRefreshMs = now;
        SwingUtilities.invokeLater(() -> {
            if (!isRunning) return;
            if (milestone && pendingGateFuture == null) {
                statusLabel.setForeground(urgent ? theme.statusWarn : theme.textSecondary);
                statusLabel.setText(activeBannerBase);
            }
            refreshFlightDeckNow(engine);
            renderLiveTimelineHtml();
            if (provider != null) {
                updateLiveProviderPane(provider);
            }
        });
    }

    private void refreshFlightDeckNow(OrchestrationEngine engine) {
        if (engine != null && engine.getActiveSupervisor() != null) {
            flightDeckPanel.updateSnapshots(engine.getActiveSupervisor().snapshotAllStages(), isRunning);
        }
    }

    private Map<String, SelfHealingSupervisor.StageFlightSnapshot> currentFlightSnapshotMap() {
        OrchestrationEngine eng = activeEngine;
        if (eng == null || eng.getActiveSupervisor() == null) {
            return Map.of();
        }
        Map<String, SelfHealingSupervisor.StageFlightSnapshot> map = new HashMap<>();
        for (SelfHealingSupervisor.StageFlightSnapshot s : eng.getActiveSupervisor().snapshotAllStages()) {
            map.put(s.stageId(), s);
        }
        return map;
    }

    public boolean triggerManualStageHeal(String stageId) {
        OrchestrationEngine eng = activeEngine;
        if (eng == null || eng.getActiveSupervisor() == null) {
            return false;
        }
        boolean triggered = eng.getActiveSupervisor().triggerManualHeal(stageId);
        if (triggered) {
            SwingUtilities.invokeLater(() -> {
                statusLabel.setForeground(theme.statusWarn);
                statusLabel.setText("Manual self-heal triggered — recovering stage with compact anti-crawl request...");
                refreshFlightDeckNow(eng);
                renderLiveTimelineHtml();
            });
        }
        return triggered;
    }

    private List<ProposedChangeEntry> computeChangeEntries(String wsRoot, List<ProposedFileChange> changes) {
        List<ProposedChangeEntry> out = new ArrayList<>();
        if (changes == null) return out;
        for (ProposedFileChange ch : changes) {
            StudioWorkspaceService.FileDiffResult diff = (ch.hasExplicitPath() && !ch.filePath().isBlank())
                    ? workspaceService.computeDiff(wsRoot, ch.filePath(), ch.code())
                    : null;
            out.add(new ProposedChangeEntry(ch, diff));
        }
        return out;
    }

    private String getActiveApprovableMarkdown() {
        if (outputTabs != null) {
            int tab = outputTabs.getSelectedIndex();
            String candidate = switch (tab) {
                case 2 -> lastProviderMarkdown.getOrDefault(ModelProviderType.CLAUDE, "");
                case 3 -> lastProviderMarkdown.getOrDefault(ModelProviderType.CHATGPT, "");
                case 4 -> lastProviderMarkdown.getOrDefault(ModelProviderType.GEMINI, "");
                default -> lastFinalMarkdown;
            };
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return lastFinalMarkdown == null ? "" : lastFinalMarkdown;
    }

    private String currentCoderTargetLabel() {
        if (coderVisualizerPanel.isActiveLinkedWorktree()) {
            String wtDir = coderVisualizerPanel.getActiveWorkingDirectory();
            GitWorktreeService.RepoStatus st = gitWorktreeService.inspectRepository(wtDir);
            if (st.isGitRepo() && !st.branch().isBlank()) {
                return "Worktree: " + st.branch();
            }
            Path p = Path.of(wtDir);
            return "Worktree: " + (p.getFileName() != null ? p.getFileName() : wtDir);
        }
        return currentWorkspaceTargetLabel();
    }

    private String currentWorkspaceTargetLabel() {
        String wsRoot = configStore.getWorkspaceRoot();
        SshMountService.ActiveSshMount activeSsh = sshMountService.getActiveMount();
        if (activeSsh != null && sshMountService.isMountedWorkspace(wsRoot)) {
            return "SSH " + activeSsh.displayBadge();
        }
        if (wsRoot == null || wsRoot.isBlank()) {
            return "(No workspace selected)";
        }
        Path p = Path.of(wsRoot);
        return p.getFileName() != null ? "Local: " + p.getFileName() : wsRoot;
    }

    private void upsertLiveStage(StageResult incoming) {
        int existingIdx = -1;
        for (int i = 0; i < liveStages.size(); i++) {
            if (liveStages.get(i).stageId().equals(incoming.stageId())) {
                existingIdx = i;
                break;
            }
        }
        if (existingIdx >= 0) {
            liveStages.set(existingIdx, incoming);
        } else {
            liveStages.add(incoming);
        }
        outputTabs.setTitleAt(1, " Timeline (" + liveStages.size() + ") ");
        renderLiveTimelineHtml();
    }

    private void updateLiveProviderPane(ModelProviderType provider) {
        if (provider == null) return;
        Map<String, SelfHealingSupervisor.StageFlightSnapshot> flightMap = currentFlightSnapshotMap();
        StringBuilder completedSb = new StringBuilder();
        StringBuilder liveRunningSb = new StringBuilder();

        for (StageResult sr : liveStages) {
            SelfHealingSupervisor.StageFlightSnapshot snap = flightMap.get(sr.stageId());
            ModelProviderType effectiveProv = (snap != null && snap.activeProvider() != null)
                    ? snap.activeProvider()
                    : sr.provider();
            if (effectiveProv != provider) {
                continue;
            }
            if (sr.status() == StageResult.Status.RUNNING) {
                if (liveRunningSb.length() > 0) liveRunningSb.append("\n\n---\n\n");
                liveRunningSb.append("### [IN PROGRESS] ").append(sr.stageName());
                String mid = (snap != null && !snap.activeModelId().isBlank()) ? snap.activeModelId() : sr.modelId();
                if (!mid.isBlank()) liveRunningSb.append(" (`").append(mid).append("`)");
                liveRunningSb.append("\n\n");
                if (snap != null) {
                    liveRunningSb.append(String.format(Locale.US,
                            "**Delivery:** `%s` | **Attempt:** `%d/%d` | **Heartbeat:** `%ds ago` | **Elapsed:** `%ds` | **Received:** `%.1f KB`\n\n",
                            snap.phase().name(), snap.attempt(), snap.maxAttempts(),
                            snap.secondsSinceHeartbeat(), snap.elapsedSeconds(),
                            snap.charsReceived() / 1024.0));
                    if (!snap.latestActivity().isBlank()) {
                        liveRunningSb.append("> **Live Activity:** ").append(snap.latestActivity()).append("\n\n");
                    }
                    if (!snap.streamPreview().isBlank()) {
                        String preview = snap.streamPreview();
                        if (preview.length() > 8_000) {
                            preview = "...[streaming]...\n" + preview.substring(preview.length() - 8_000);
                        }
                        liveRunningSb.append(preview).append("\n");
                    }
                } else {
                    liveRunningSb.append("> *Dispatching request to ").append(provider.getShortName()).append("...*\n");
                }
            } else {
                if (completedSb.length() > 0) completedSb.append("\n\n---\n\n");
                completedSb.append("### ").append(sr.stageName());
                if (!sr.modelId().isBlank()) completedSb.append(" (`").append(sr.modelId()).append("`)");
                completedSb.append("\n\n");
                if (sr.roleDescription() != null && sr.roleDescription().contains("[Self-healed")) {
                    completedSb.append("> *").append(sr.roleDescription()).append("*\n\n");
                }
                if (sr.response() != null && sr.response().success()) {
                    completedSb.append(sr.response().content());
                } else if (sr.response() != null) {
                    completedSb.append("> **Error:** ").append(sr.response().errorMessage());
                }
            }
        }

        String completedMd = completedSb.toString();
        if (!completedMd.isBlank() || !isRunning) {
            lastProviderMarkdown.put(provider, completedMd);
        }
        int providerTabIdx = 2 + provider.ordinal();
        if (outputTabs != null && outputTabs.getSelectedIndex() != providerTabIdx) {
            dirtyProviderHtmlTabs.add(provider);
            if (!isRunning) {
                releaseEditorPaneDomIfLarge(providerOutputPanes.get(provider));
            }
            return;
        }
        dirtyProviderHtmlTabs.remove(provider);
        String displayMd = completedMd;
        if (liveRunningSb.length() > 0) {
            displayMd = displayMd.isBlank()
                    ? liveRunningSb.toString()
                    : (displayMd + "\n\n---\n\n" + liveRunningSb);
        }
        if (displayMd.isBlank()) {
            displayMd = "### " + provider.getFullName() + "\n\nResponses from " + provider.getShortName() + " will appear here.";
        }
        JEditorPane pane = providerOutputPanes.get(provider);
        if (pane != null) {
            pane.setText(DesktopMarkdownRenderer.toHtmlDocument(displayMd, theme));
            if (!isRunning) {
                pane.setCaretPosition(0);
            }
        }
    }

    private void renderLiveTimelineHtml() {
        if (outputTabs != null && outputTabs.getSelectedIndex() != 1) {
            timelineHtmlDirty = true;
            if (!isRunning) {
                releaseEditorPaneDomIfLarge(timelinePane);
            }
            return;
        }
        timelineHtmlDirty = false;
        renderTimelineHtmlNow();
    }

    private void renderTimelineHtmlNow() {
        if (liveStages.isEmpty() && liveNotes.isEmpty()) {
            timelinePane.setText(DesktopMarkdownRenderer.toHtmlDocument(
                    "### Stage Timeline\n\nLive request delivery, first-byte ACKs, heartbeats, self-healing events, reasoning traces, and verdicts stream here in real time.",
                    theme
            ));
            return;
        }
        Map<String, SelfHealingSupervisor.StageFlightSnapshot> flightMap = currentFlightSnapshotMap();
        StringBuilder md = new StringBuilder();
        for (StageResult sr : liveStages) {
            SelfHealingSupervisor.StageFlightSnapshot snap = flightMap.get(sr.stageId());
            ModelProviderType displayProv = (sr.status() == StageResult.Status.RUNNING && snap != null && snap.activeProvider() != null)
                    ? snap.activeProvider()
                    : sr.provider();
            String prov = displayProv != null ? displayProv.getShortName() : "Model";
            String mid = (sr.status() == StageResult.Status.RUNNING && snap != null && !snap.activeModelId().isBlank())
                    ? snap.activeModelId()
                    : sr.modelId();
            String statusBadge = switch (sr.status()) {
                case COMPLETED -> "[VERIFIED]";
                case FAILED -> "[CRITICAL]";
                default -> "[MAJOR]";
            };
            md.append("## ").append(statusBadge).append(" ").append(sr.stageName())
                    .append(" — ").append(prov);
            if (!mid.isBlank()) {
                md.append(" (`").append(mid).append("`)");
            }
            md.append("\n\n");

            if (sr.status() == StageResult.Status.RUNNING) {
                if (snap != null) {
                    md.append(String.format(Locale.US,
                            "**Delivery:** `%s` | **Attempt:** `%d/%d` | **Heartbeat:** `%ds ago` | **Elapsed:** `%ds` | **Received:** `%.1f KB`\n\n",
                            snap.phase().name(), snap.attempt(), snap.maxAttempts(),
                            snap.secondsSinceHeartbeat(), snap.elapsedSeconds(),
                            snap.charsReceived() / 1024.0));
                    if (snap.failedOver() && snap.assignedProvider() != snap.activeProvider()) {
                        md.append("> **Self-Heal Failover:** Routed from `")
                                .append(snap.assignedProvider().getShortName())
                                .append("` to healthy peer `")
                                .append(snap.activeProvider().getShortName())
                                .append("`\n\n");
                    }
                    md.append("> **Live Activity:** ").append(snap.latestActivity()).append("\n\n");
                    if (!snap.streamPreview().isBlank()) {
                        String preview = snap.streamPreview();
                        if (preview.length() > 6_000) {
                            preview = "...[live stream]...\n" + preview.substring(preview.length() - 6_000);
                        }
                        md.append(preview).append("\n\n");
                    }
                } else {
                    md.append("> *Dispatching request to ").append(prov).append("...*\n\n");
                }
                md.append("---\n\n");
                continue;
            }
            if (sr.roleDescription() != null && sr.roleDescription().contains("[Self-healed")) {
                md.append("> **Recovery Provenance:** ").append(sr.roleDescription()).append("\n\n");
            }
            if (sr.response() != null) {
                String metaLine = String.format(Locale.US, "**Status:** `%s` | **Latency:** `%.1fs` | **Tokens:** `%d in / %d out`",
                        sr.status().name(), sr.response().latencyMs() / 1000.0,
                        sr.response().inputTokens(), sr.response().outputTokens());
                if (!sr.verdict().isBlank()) {
                    metaLine += " | VERDICT: " + sr.verdict();
                }
                md.append(metaLine).append("\n\n");

                if (!sr.response().thinking().isBlank()) {
                    md.append("#### Internal Reasoning / Thought Trace\n```\n")
                            .append(sr.response().thinking().trim())
                            .append("\n```\n\n");
                }
                if (sr.response().success()) {
                    md.append(sr.response().content()).append("\n\n");
                } else {
                    md.append("> **Error:** ").append(sr.response().errorMessage()).append("\n\n");
                }
            }
            md.append("---\n\n");
        }
        if (!liveNotes.isEmpty()) {
            md.append("### Orchestrator & Self-Healing Event Log\n");
            int start = Math.max(0, liveNotes.size() - 12);
            for (int i = start; i < liveNotes.size(); i++) {
                md.append("- ").append(liveNotes.get(i)).append("\n");
            }
            md.append("\n");
        }
        timelinePane.setText(DesktopMarkdownRenderer.toHtmlDocument(md.toString(), theme));
        if (!isRunning) {
            timelinePane.setCaretPosition(0);
        }
    }

    private void finishOrchestrationOnEdt(
            OrchestrationResult result,
            List<ProposedChangeEntry> preApplyComputedChanges,
            String runWsRoot,
            String coderName,
            boolean wasDedicatedApprovedCoderPass
    ) {
        elapsedTimer.stop();
        isRunning = false;
        pendingGateFuture = null;
        midRunApprovalBanner.setVisible(false);
        runProgressBar.setVisible(false);
        stopBtn.setVisible(false);
        runBtn.setEnabled(true);
        setHistoryControlsEnabled(true);

        OrchestrationEngine finishedEngine = activeEngine;
        this.activeEngine = null;
        if (finishedEngine != null && finishedEngine.getActiveSupervisor() != null) {
            flightDeckPanel.updateSnapshots(finishedEngine.getActiveSupervisor().snapshotAllStages(), false);
        }

        boolean anySelfHealed = result.stages().stream()
                .anyMatch(s -> s.roleDescription() != null && s.roleDescription().contains("[Self-healed"));
        double secs = result.totalLatencyMs() / 1000.0;
        if (result.cancelled()) {
            statusLabel.setForeground(theme.statusWarn);
            statusLabel.setText("Orchestration stopped by user.");
        } else if (result.hasErrors() && result.finalOutput().isBlank()) {
            statusLabel.setForeground(theme.statusErr);
            statusLabel.setText("Failed: " + result.errorSummary());
        } else if (anySelfHealed) {
            statusLabel.setForeground(theme.statusOk);
            statusLabel.setText(String.format(Locale.US,
                    "Completed %d stage(s) in %.1fs (auto-recovered via Self-Healing Supervisor)",
                    result.stages().size(), secs));
        } else {
            statusLabel.setForeground(theme.statusOk);
            statusLabel.setText(String.format(Locale.US, "Completed %d stage(s) in %.1fs", result.stages().size(), secs));
        }
        String cachePart = result.totalCachedInputTokens() > 0
                ? String.format(Locale.US, " (%d cached)", result.totalCachedInputTokens())
                : "";
        String costPart = result.estimatedCostUsd() > 0.0
                ? " • " + result.formattedCostSummary()
                : "";
        telemetryLabel.setText(String.format(Locale.US, "%.1fs • %d in%s / %d out tokens%s",
                secs, result.totalInputTokens(), cachePart, result.totalOutputTokens(), costPart));

        if (!wasDedicatedApprovedCoderPass) {
            liveStages.clear();
            liveStages.addAll(result.stages());
        }
        outputTabs.setTitleAt(1, " Timeline (" + liveStages.size() + ") ");
        renderLiveTimelineHtml();

        for (ModelProviderType p : ModelProviderType.values()) {
            updateLiveProviderPane(p);
        }

        if (!result.finalOutput().isBlank()) {
            lastFinalMarkdown = result.finalOutput();
            finalHtmlDirty = true;
            flushSelectedMarkdownTabHtml();
        }

        changeListModel.clear();
        for (ProposedChangeEntry entry : preApplyComputedChanges) {
            changeListModel.addElement(entry);
        }
        outputTabs.setTitleAt(5, " Code Changes (" + changeListModel.size() + ") ");
        if (!changeListModel.isEmpty()) {
            changeList.setSelectedIndex(0);
        }
        refreshChangesInspector();

        List<ChatMessage> historyCopy;
        synchronized (conversationHistory) {
            historyCopy = new ArrayList<>(conversationHistory);
        }
        historyStore.finalizeTurn(activeHistoryTurnId, result, new EnumMap<>(lastProviderMarkdown), historyCopy);
        activeHistoryTurnId = null;
        refreshHistoryCombos();

        boolean approvedFlow = wasDedicatedApprovedCoderPass || midPipelineApprovedInThisRun;
        midPipelineApprovedInThisRun = false;

        if (approvedFlow) {
            if (result.cancelled() || (result.hasErrors() && result.finalOutput().isBlank())) {
                coderVisualizerPanel.markCoderFailed(result.cancelled() ? "Cancelled by user." : result.errorSummary());
            } else {
                visualizeAndApplyApprovedChanges(coderName, preApplyComputedChanges, runWsRoot);
            }
            outputTabs.setSelectedIndex(CODER_LIVE_TAB_INDEX);
        } else {
            if (!lastFinalMarkdown.isBlank()) {
                outputTabs.setSelectedIndex(0);
                coderVisualizerPanel.notifyOutputReadyForApproval(result.mode().getDisplayName(), preApplyComputedChanges.size());
            }
        }

        approveOutputHeaderBtn.setEnabled(!getActiveApprovableMarkdown().isBlank());
        coderVisualizerPanel.refreshActionButtons();
        refreshHeaderBadges();
    }

    private void visualizeAndApplyApprovedChanges(
            String coderName,
            List<ProposedChangeEntry> preApplyEntries,
            String wsRoot
    ) {
        stagedVisualizerChanges.clear();
        List<StudioWorkspaceService.FileWriteRequest> writeReqs = new ArrayList<>();
        for (ProposedChangeEntry e : preApplyEntries) {
            ProposedFileChange ch = e.change();
            if (ch.hasExplicitPath() && !ch.filePath().isBlank()) {
                stagedVisualizerChanges.add(ch);
                if (e.diff() == null || (!e.diff().identical() && (e.diff().error() == null || e.diff().error().isBlank()))) {
                    writeReqs.add(new StudioWorkspaceService.FileWriteRequest(ch.filePath(), ch.code()));
                }
            }
        }

        boolean writingToLinkedWorktree = coderVisualizerPanel.isActiveLinkedWorktree()
                && wsRoot != null && wsRoot.equals(coderVisualizerPanel.getActiveWorkingDirectory());
        String targetBadge = writingToLinkedWorktree ? currentCoderTargetLabel() : currentWorkspaceTargetLabel();
        boolean canWriteWs = wsRoot != null && !wsRoot.isBlank() && workspaceService.validateWorkspaceRoot(wsRoot) == null;
        // Inside an isolated Git worktree, always write extracted ### FILE: blocks into the worktree so git diff shows them!
        boolean autoWrite = (writingToLinkedWorktree || coderVisualizerPanel.isAutoApplySelected())
                && canWriteWs && !writeReqs.isEmpty();

        StudioWorkspaceService.ApplyOutcome applyOut = null;
        if (autoWrite) {
            applyOut = workspaceService.applyChanges(wsRoot, writeReqs);
        }

        List<CoderExecutionVisualizerPanel.FileOperationCard> cards = new ArrayList<>();
        for (ProposedChangeEntry e : preApplyEntries) {
            ProposedFileChange ch = e.change();
            StudioWorkspaceService.FileDiffResult d = e.diff();
            CoderExecutionVisualizerPanel.FileApplyStatus cardStatus;
            if (d != null && d.error() != null && !d.error().isBlank()) {
                cardStatus = CoderExecutionVisualizerPanel.FileApplyStatus.BLOCKED;
            } else if (d != null && d.identical()) {
                cardStatus = CoderExecutionVisualizerPanel.FileApplyStatus.IDENTICAL;
            } else if (applyOut != null && applyOut.success() && applyOut.appliedFiles().contains(ch.filePath())) {
                cardStatus = CoderExecutionVisualizerPanel.FileApplyStatus.WRITTEN;
            } else {
                cardStatus = CoderExecutionVisualizerPanel.FileApplyStatus.STAGED;
            }
            cards.add(new CoderExecutionVisualizerPanel.FileOperationCard(ch, d, cardStatus, targetBadge));
        }

        String applyErr = (applyOut != null && !applyOut.success()) ? applyOut.error() : null;
        coderVisualizerPanel.presentCoderFileOperations(
                coderName,
                cards,
                applyOut != null && applyOut.success(),
                targetBadge,
                applyErr
        );

        if (applyOut != null && applyOut.success()) {
            statusLabel.setForeground(theme.statusOk);
            statusLabel.setText("Coder updated " + applyOut.appliedFiles().size() + " file(s) in " + targetBadge);
            recomputeCurrentChangeDiffs();
        }
    }

    private void writeStagedVisualizerChanges() {
        if (stagedVisualizerChanges.isEmpty()) {
            return;
        }
        String targetRoot = coderVisualizerPanel.getActiveWorkingDirectory();
        if (targetRoot.isBlank()) {
            chooseWorkspaceFolderDialog();
            targetRoot = coderVisualizerPanel.getActiveWorkingDirectory();
            if (targetRoot.isBlank()) return;
        }
        List<ProposedChangeEntry> preApply = computeChangeEntries(targetRoot, stagedVisualizerChanges);
        ModelProviderType coderType = (ModelProviderType) coderCombo.getSelectedItem();
        String coderName = coderType != null ? coderType.getShortName() : "Coder";

        boolean prevAuto = coderVisualizerPanel.isAutoApplySelected();
        coderVisualizerPanel.setAutoApplySelected(true);
        try {
            visualizeAndApplyApprovedChanges(coderName, preApply, targetRoot);
        } finally {
            coderVisualizerPanel.setAutoApplySelected(prevAuto);
        }
        coderVisualizerPanel.refreshActionButtons();
        refreshHeaderBadges();
    }

    public void stopOrchestrationRun() {
        CompletableFuture<OrchestrationEngine.ApprovalDecision> gate = pendingGateFuture;
        if (gate != null) {
            pendingGateFuture = null;
            midRunApprovalBanner.setVisible(false);
            coderVisualizerPanel.markGateDeclined();
            gate.complete(OrchestrationEngine.ApprovalDecision.reject());
        }
        if (isRunning) {
            cancelFlag.set(true);
            statusLabel.setForeground(theme.statusWarn);
            statusLabel.setText("Stopping active orchestration...");
        }
    }

    /* ------------------------------------------------------------------------
       Persistent Disk Session & Run History Management
       ------------------------------------------------------------------------ */
    private void scheduleDraftAutosave() {
        if (updatingControls || isRunning) {
            return;
        }
        draftSaveTimer.restart();
    }

    private void flushDraftAutosaveNow() {
        if (draftSaveTimer.isRunning()) {
            draftSaveTimer.stop();
        }
        saveCurrentDraftToHistory();
    }

    private void saveCurrentDraftToHistory() {
        if (updatingControls || historyStore == null) {
            return;
        }
        String draft = promptArea.getText() == null ? "" : promptArea.getText();
        historyStore.updateDraftPrompt(draft, configStore.getWorkspaceRoot());
    }

    private void setHistoryControlsEnabled(boolean enabled) {
        sessionCombo.setEnabled(enabled);
        turnCombo.setEnabled(enabled);
        if (newSessionBtn != null) newSessionBtn.setEnabled(enabled);
        if (deleteSessionBtn != null) deleteSessionBtn.setEnabled(enabled);
        if (retryRunBtn != null) retryRunBtn.setEnabled(enabled);
    }

    private static String formatSavedTurnLabel(SessionHistoryStore.SavedTurn turn) {
        String ts = TURN_TIME_FMT.format(Instant.ofEpochMilli(turn.timestampMs));
        String icon = switch (turn.status == null ? "" : turn.status) {
            case "SELF_HEALED" -> "✓↻ ";
            case "COMPLETED" -> "✓ ";
            case "FAILED" -> "✕ ";
            case "INTERRUPTED", "CANCELLED" -> "⚠ ";
            default -> "● ";
        };
        String p = (turn.prompt == null || turn.prompt.isBlank()) ? "(run)" : turn.prompt.trim().split("\\R")[0].trim();
        if (p.length() > 30) {
            p = p.substring(0, 29) + "…";
        }
        return icon + "[" + ts + "] " + p;
    }

    private void refreshHistoryCombos() {
        if (historyStore == null) return;
        boolean prev = updatingControls;
        updatingControls = true;
        try {
            SessionHistoryStore.SavedSession active = historyStore.getOrCreateActiveSession(configStore.getWorkspaceRoot());
            List<SessionHistoryStore.SavedSession> allSessions = historyStore.listSessions();
            sessionComboModel.removeAllElements();
            SessionHistoryStore.SavedSession toSelectSession = null;
            for (SessionHistoryStore.SavedSession s : allSessions) {
                sessionComboModel.addElement(s);
                if (s.id.equals(active.id)) {
                    toSelectSession = s;
                }
            }
            if (toSelectSession != null) {
                sessionComboModel.setSelectedItem(toSelectSession);
            }

            turnComboModel.removeAllElements();
            if (active.turns != null) {
                for (int i = active.turns.size() - 1; i >= 0; i--) {
                    turnComboModel.addElement(active.turns.get(i));
                }
            }
            if (turnComboModel.getSize() > 0) {
                turnComboModel.setSelectedItem(turnComboModel.getElementAt(0));
            }
            if (turnHistoryRow != null) {
                turnHistoryRow.setVisible(turnComboModel.getSize() > 0);
            }
        } finally {
            updatingControls = prev;
        }
    }

    private void restoreActiveSessionFromDisk() {
        SessionHistoryStore.SavedSession active = historyStore.getOrCreateActiveSession(configStore.getWorkspaceRoot());
        applySavedSessionToUi(active, false);
    }

    private void applySavedSessionToUi(SessionHistoryStore.SavedSession session, boolean interactiveSwitch) {
        if (session == null) return;
        synchronized (conversationHistory) {
            conversationHistory.clear();
            if (session.conversationHistory != null) {
                conversationHistory.addAll(session.conversationHistory);
            }
        }

        boolean hasTurns = session.turns != null && !session.turns.isEmpty();
        if (hasTurns) {
            if (session.lastMode != null) {
                boolean prev = updatingControls;
                updatingControls = true;
                try {
                    modeCombo.setSelectedItem(session.lastMode);
                    updateRoleVisibilityForMode(session.lastMode);
                } finally {
                    updatingControls = prev;
                }
            }
            SessionHistoryStore.SavedTurn latest = session.turns.get(session.turns.size() - 1);
            applySavedTurnToUi(latest, false);
        } else {
            liveStages.clear();
            liveNotes.clear();
            lastFinalMarkdown = "";
            lastUserPromptText = "";
            lastProviderMarkdown.clear();
            changeListModel.clear();
            stagedVisualizerChanges.clear();
            flightDeckPanel.setVisible(false);
            telemetryLabel.setText("");
            outputTabs.setTitleAt(1, " Timeline (0) ");
            outputTabs.setTitleAt(5, " Code Changes (0) ");
            rerenderAllMarkdownPanes();
            refreshChangesInspector();
            if (interactiveSwitch) {
                statusLabel.setForeground(theme.textSecondary);
                statusLabel.setText("Switched to session: " + session.title);
            }
        }

        boolean prev = updatingControls;
        updatingControls = true;
        try {
            promptArea.setText(session.draftPrompt == null ? "" : session.draftPrompt);
        } finally {
            updatingControls = prev;
        }

        refreshHistoryCombos();
        refreshHeaderBadges();
        if (approveOutputHeaderBtn != null) {
            approveOutputHeaderBtn.setEnabled(!getActiveApprovableMarkdown().isBlank());
        }
    }

    private void applySavedTurnToUi(SessionHistoryStore.SavedTurn turn, boolean copyTurnPromptToEditor) {
        if (turn == null) return;
        lastUserPromptText = turn.prompt == null ? "" : turn.prompt;
        if (copyTurnPromptToEditor && !lastUserPromptText.isBlank()) {
            boolean prev = updatingControls;
            updatingControls = true;
            try {
                promptArea.setText(lastUserPromptText);
            } finally {
                updatingControls = prev;
            }
        }

        liveStages.clear();
        liveNotes.clear();
        liveStages.addAll(turn.toStageResults());
        lastFinalMarkdown = turn.finalMarkdown == null ? "" : turn.finalMarkdown;

        lastProviderMarkdown.clear();
        if (turn.providerMarkdown != null) {
            lastProviderMarkdown.putAll(turn.providerMarkdown);
        }
        for (ModelProviderType p : ModelProviderType.values()) {
            if (!lastProviderMarkdown.containsKey(p) || lastProviderMarkdown.get(p).isBlank()) {
                updateLiveProviderPane(p);
            }
        }

        List<ProposedChangeEntry> entries = computeChangeEntries(configStore.getWorkspaceRoot(), turn.proposedChanges);
        changeListModel.clear();
        for (ProposedChangeEntry entry : entries) {
            changeListModel.addElement(entry);
        }
        outputTabs.setTitleAt(1, " Timeline (" + liveStages.size() + ") ");
        outputTabs.setTitleAt(5, " Code Changes (" + changeListModel.size() + ") ");
        rerenderAllMarkdownPanes();
        if (!changeListModel.isEmpty()) {
            changeList.setSelectedIndex(0);
        }
        refreshChangesInspector();

        double secs = turn.latencyMs / 1000.0;
        if (turn.latencyMs > 0 || turn.inputTokens > 0 || turn.outputTokens > 0) {
            telemetryLabel.setText(String.format(Locale.US, "%.1fs • %d in / %d out tokens",
                    secs, turn.inputTokens, turn.outputTokens));
        } else {
            telemetryLabel.setText("");
        }
        statusLabel.setForeground("FAILED".equals(turn.status) || "INTERRUPTED".equals(turn.status)
                ? theme.statusWarn
                : theme.statusOk);
        statusLabel.setText("Restored saved run [" + turn.status + "] — " + liveStages.size()
                + " stage(s) (click '↻ Retry' to re-run)");
        if (approveOutputHeaderBtn != null) {
            approveOutputHeaderBtn.setEnabled(!getActiveApprovableMarkdown().isBlank());
        }
    }

    public void startNewChatSession() {
        if (isRunning) return;
        flushDraftAutosaveNow();
        SessionHistoryStore.SavedSession fresh = historyStore.createNewSession(configStore.getWorkspaceRoot());
        applySavedSessionToUi(fresh, true);
        statusLabel.setForeground(theme.textSecondary);
        statusLabel.setText("Started new persistent chat session — previous sessions remain saved in HISTORY.");
    }

    public void deleteActiveChatSession() {
        if (isRunning) return;
        SessionHistoryStore.SavedSession active = historyStore.getOrCreateActiveSession(configStore.getWorkspaceRoot());
        SessionHistoryStore.SavedSession next = historyStore.deleteSession(active.id, configStore.getWorkspaceRoot());
        applySavedSessionToUi(next, true);
        statusLabel.setForeground(theme.textSecondary);
        statusLabel.setText("Deleted session from history.");
    }

    public void retrySelectedSavedTurn() {
        if (isRunning) return;
        Object sel = turnCombo.getSelectedItem();
        if (!(sel instanceof SessionHistoryStore.SavedTurn turn) || turn.prompt == null || turn.prompt.isBlank()) {
            return;
        }
        if (turn.mode != null) {
            modeCombo.setSelectedItem(turn.mode);
        }
        promptArea.setText(turn.prompt);
        startOrchestrationRun();
    }

    private void clearSessionHistory() {
        conversationHistory.clear();
        historyStore.clearActiveSessionTurns();
        liveStages.clear();
        liveNotes.clear();
        lastFinalMarkdown = "";
        lastProviderMarkdown.clear();
        changeListModel.clear();
        flightDeckPanel.setVisible(false);
        outputTabs.setTitleAt(1, " Timeline (0) ");
        outputTabs.setTitleAt(5, " Code Changes (0) ");
        rerenderAllMarkdownPanes();
        refreshChangesInspector();
        refreshHistoryCombos();
        refreshHeaderBadges();
        statusLabel.setForeground(theme.textSecondary);
        statusLabel.setText("Cleared current session history.");
    }

    private void rerenderAllMarkdownPanes() {
        finalHtmlDirty = true;
        timelineHtmlDirty = true;
        dirtyProviderHtmlTabs.addAll(EnumSet.allOf(ModelProviderType.class));

        int sel = outputTabs == null ? 0 : outputTabs.getSelectedIndex();
        if (sel != 0) releaseEditorPaneDomIfLarge(finalOutputPane);
        if (sel != 1) releaseEditorPaneDomIfLarge(timelinePane);
        for (ModelProviderType p : ModelProviderType.values()) {
            if (sel != (2 + p.ordinal())) {
                releaseEditorPaneDomIfLarge(providerOutputPanes.get(p));
            }
        }
        flushSelectedMarkdownTabHtml();
    }

    private void flushSelectedMarkdownTabHtml() {
        if (outputTabs == null) return;
        int sel = outputTabs.getSelectedIndex();
        if (sel == 0 && finalHtmlDirty) {
            finalHtmlDirty = false;
            String md = lastFinalMarkdown == null || lastFinalMarkdown.isBlank()
                    ? welcomeMarkdown()
                    : lastFinalMarkdown;
            finalOutputPane.setText(DesktopMarkdownRenderer.toHtmlDocument(md, theme));
            finalOutputPane.setCaretPosition(0);
        } else if (sel == 1 && timelineHtmlDirty) {
            timelineHtmlDirty = false;
            renderTimelineHtmlNow();
        } else if (sel >= 2 && sel < 2 + ModelProviderType.values().length) {
            ModelProviderType p = ModelProviderType.values()[sel - 2];
            if (dirtyProviderHtmlTabs.remove(p)) {
                if (isRunning) {
                    updateLiveProviderPane(p);
                } else {
                    String md = lastProviderMarkdown.get(p);
                    if (md == null || md.isBlank()) {
                        md = "### " + p.getFullName() + "\n\nResponses from " + p.getShortName() + " will appear here.";
                    }
                    JEditorPane pane = providerOutputPanes.get(p);
                    if (pane != null) {
                        pane.setText(DesktopMarkdownRenderer.toHtmlDocument(md, theme));
                        pane.setCaretPosition(0);
                    }
                }
            }
        }
    }

    private static void releaseEditorPaneDomIfLarge(JEditorPane pane) {
        if (pane == null) return;
        try {
            if (pane.getDocument() != null && pane.getDocument().getLength() > 2_048) {
                pane.setDocument(pane.getEditorKit().createDefaultDocument());
            }
        } catch (Exception ignored) {
        }
    }

    private static String welcomeMarkdown() {
        return """
                # Tri-Model AI Studio (Native Desktop Application)
                
                Coordinate **Anthropic Claude**, **OpenAI ChatGPT**, and **Google Gemini** together in a dedicated desktop workspace — **no web browser UI required**.
                
                ### Quick Start
                1. **Connect Models:** Click **Claude**, **ChatGPT**, or **Gemini** in the top bar to use your installed official CLI (`claude`, `codex`, `agy`) or paste an API key.
                2. **Select Project Folder:** Click **Folder** in the top-left header to authorize your local repository and attach project files.
                3. **Run & Inspect Diffs:** Pick any of the 5 multi-model workflows, run with `Cmd/Ctrl + Enter`, inspect live unified diffs in **Code Changes & Diff**, and apply or undo atomically.
                """;
    }

    /* ------------------------------------------------------------------------
       Diff, Atomic Apply & Undo
       ------------------------------------------------------------------------ */
    private void refreshChangesInspector() {
        boolean anyExplicit = false;
        for (int i = 0; i < changeListModel.size(); i++) {
            if (changeListModel.get(i).change().hasExplicitPath()) {
                anyExplicit = true;
                break;
            }
        }
        applyAllBtn.setEnabled(anyExplicit);
        renderSelectedChangeDiff();
    }

    private void renderSelectedChangeDiff() {
        ProposedChangeEntry sel = changeList.getSelectedValue();
        if (sel == null) {
            activeChangePathLabel.setText("No file selected");
            copyChangeBtn.setEnabled(false);
            applySingleBtn.setEnabled(false);
            diffTableModel.setLines(List.of());
            rawProposedCodeArea.setText("");
            inspectorCards.show(inspectorCardPanel, "DIFF");
            return;
        }

        ProposedFileChange ch = sel.change();
        StudioWorkspaceService.FileDiffResult diff = sel.diff();
        activeChangePathLabel.setText(ch.displayName() + (ch.sourceLabel().isBlank() ? "" : "  (" + ch.sourceLabel() + ")"));
        copyChangeBtn.setEnabled(true);
        applySingleBtn.setEnabled(ch.hasExplicitPath() && !ch.filePath().isBlank());
        rawProposedCodeArea.setText(ch.code());
        rawProposedCodeArea.setCaretPosition(0);

        if (showRawProposedCode || diff == null) {
            inspectorCards.show(inspectorCardPanel, "CODE");
            return;
        }

        if (diff.identical()) {
            diffTableModel.setLines(List.of(new StudioWorkspaceService.DiffLine(
                    "hunk", 0, 0, "✓ Workspace file matches proposed code (0 diff lines)"
            )));
        } else if (diff.error() != null && !diff.error().isBlank()) {
            diffTableModel.setLines(List.of(new StudioWorkspaceService.DiffLine(
                    "del", 0, 0, "Diff error: " + diff.error()
            )));
        } else {
            diffTableModel.setLines(diff.lines());
        }
        inspectorCards.show(inspectorCardPanel, "DIFF");
    }

    private void recomputeCurrentChangeDiffs() {
        if (changeListModel.isEmpty()) return;
        int selected = changeList.getSelectedIndex();
        String wsRoot = configStore.getWorkspaceRoot();
        List<ProposedChangeEntry> refreshed = new ArrayList<>();
        for (int i = 0; i < changeListModel.size(); i++) {
            ProposedFileChange ch = changeListModel.get(i).change();
            StudioWorkspaceService.FileDiffResult diff = (ch.hasExplicitPath() && !ch.filePath().isBlank())
                    ? workspaceService.computeDiff(wsRoot, ch.filePath(), ch.code())
                    : null;
            refreshed.add(new ProposedChangeEntry(ch, diff));
        }
        changeListModel.clear();
        for (ProposedChangeEntry e : refreshed) {
            changeListModel.addElement(e);
        }
        if (selected >= 0 && selected < changeListModel.size()) {
            changeList.setSelectedIndex(selected);
        }
        refreshChangesInspector();
    }

    private void applyAllProposedChanges() {
        List<StudioWorkspaceService.FileWriteRequest> reqs = new ArrayList<>();
        for (int i = 0; i < changeListModel.size(); i++) {
            ProposedFileChange ch = changeListModel.get(i).change();
            if (ch.hasExplicitPath() && !ch.filePath().isBlank()) {
                reqs.add(new StudioWorkspaceService.FileWriteRequest(ch.filePath(), ch.code()));
            }
        }
        applyProposedFileList(reqs);
    }

    private void applyProposedFileList(List<StudioWorkspaceService.FileWriteRequest> reqs) {
        if (reqs.isEmpty()) return;
        String wsRoot = configStore.getWorkspaceRoot();
        if (wsRoot.isBlank()) {
            chooseWorkspaceFolderDialog();
            wsRoot = configStore.getWorkspaceRoot();
            if (wsRoot.isBlank()) return;
        }
        StudioWorkspaceService.ApplyOutcome outcome = workspaceService.applyChanges(wsRoot, reqs);
        if (outcome.success()) {
            SshMountService.ActiveSshMount activeSsh = sshMountService.getActiveMount();
            String targetDesc = (activeSsh != null && sshMountService.isMountedWorkspace(wsRoot))
                    ? "remote SSH " + activeSsh.displayBadge()
                    : wsRoot;
            statusLabel.setForeground(theme.statusOk);
            statusLabel.setText("Applied " + outcome.appliedFiles().size() + " file(s) to " + targetDesc);
            refreshHeaderBadges();
            recomputeCurrentChangeDiffs();
        } else {
            JOptionPane.showMessageDialog(this, outcome.error(), "Apply Failed", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void undoLastApply() {
        StudioWorkspaceService.UndoOutcome outcome = workspaceService.undoLastApply();
        if (outcome.success()) {
            SshMountService.ActiveSshMount activeSsh = sshMountService.getActiveMount();
            String suffix = (activeSsh != null && sshMountService.isMountedWorkspace(configStore.getWorkspaceRoot()))
                    ? " on remote SSH " + activeSsh.displayBadge()
                    : "";
            statusLabel.setForeground(theme.statusOk);
            statusLabel.setText("Undid last apply" + suffix + ": " + String.join(", ", outcome.restoredFiles()));
            coderVisualizerPanel.markChangesUndone(outcome.restoredFiles(), currentWorkspaceTargetLabel());
            refreshHeaderBadges();
            recomputeCurrentChangeDiffs();
        } else {
            statusLabel.setForeground(theme.statusWarn);
            statusLabel.setText(outcome.error());
        }
    }

    private void copyActiveMarkdownToClipboard() {
        int tab = outputTabs.getSelectedIndex();
        String text = switch (tab) {
            case 2 -> lastProviderMarkdown.getOrDefault(ModelProviderType.CLAUDE, "");
            case 3 -> lastProviderMarkdown.getOrDefault(ModelProviderType.CHATGPT, "");
            case 4 -> lastProviderMarkdown.getOrDefault(ModelProviderType.GEMINI, "");
            default -> lastFinalMarkdown;
        };
        if (text == null || text.isBlank()) {
            statusLabel.setText("No Markdown output to copy yet.");
            return;
        }
        copyStringToClipboard(text);
        statusLabel.setForeground(theme.statusOk);
        statusLabel.setText("Copied Markdown output to clipboard.");
    }

    private static void copyStringToClipboard(String text) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
        } catch (Throwable ignored) {
        }
    }

    /* ------------------------------------------------------------------------
       Helper Widgets & Renderers
       ------------------------------------------------------------------------ */
    private JLabel barLabel(String text) {
        JLabel l = new JLabel(text);
        l.setFont(theme.fontSmall.deriveFont(java.awt.Font.BOLD));
        l.setForeground(theme.textMuted);
        return l;
    }

    private JPanel roleChip(String label, JComboBox<ModelProviderType> combo) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 1));
        p.setBackground(theme.bgSurface);
        p.setBorder(BorderFactory.createLineBorder(theme.borderSubtle, 1));
        combo.setFont(theme.fontSmall.deriveFont(java.awt.Font.BOLD));
        p.add(barLabel(label));
        p.add(combo);
        return p;
    }

    private JButton templateButton(String title, OrchestrationMode mode, String templateText) {
        JButton b = theme.styleCompactButton(new JButton(title));
        b.addActionListener(e -> {
            modeCombo.setSelectedItem(mode);
            if (promptArea.getText().isBlank() || promptArea.getText().startsWith("Design and implement")
                    || promptArea.getText().startsWith("Perform a deep 3-lens")
                    || promptArea.getText().startsWith("Diagnose the root cause")
                    || promptArea.getText().startsWith("Propose, cross-critique")
                    || promptArea.getText().startsWith("Compare approaches")) {
                promptArea.setText(templateText);
            }
            promptArea.requestFocusInWindow();
        });
        return b;
    }

    private JEditorPane createMarkdownHtmlPane() {
        JEditorPane pane = new JEditorPane("text/html", "");
        pane.setEditable(false);
        pane.setBackground(theme.bgSurface);
        pane.setForeground(theme.textPrimary);
        pane.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
        return pane;
    }

    private JScrollPane wrapHtmlScroll(JEditorPane pane) {
        JScrollPane sp = new JScrollPane(pane);
        sp.setBorder(BorderFactory.createEmptyBorder());
        sp.getViewport().setBackground(theme.bgSurface);
        return sp;
    }

    private static int getShortcutMask() {
        try {
            return Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        } catch (Throwable ignored) {
            return isMac() ? InputEvent.META_DOWN_MASK : InputEvent.CTRL_DOWN_MASK;
        }
    }

    private static boolean isMac() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("mac") || os.contains("darwin");
    }

    private static String detectLang(String relPath) {
        String lower = relPath == null ? "" : relPath.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String ext = dot >= 0 ? lower.substring(dot + 1) : "";
        return switch (ext) {
            case "py" -> "python";
            case "java" -> "java";
            case "kt", "kts" -> "kotlin";
            case "ts", "tsx" -> "typescript";
            case "js", "jsx" -> "javascript";
            case "go" -> "go";
            case "rs" -> "rust";
            case "json" -> "json";
            case "md" -> "markdown";
            case "sh" -> "bash";
            default -> ext;
        };
    }

    // Exposed package/test accessors for automated desktop verification
    public JTextArea getPromptAreaForTest() {
        return promptArea;
    }

    public JTabbedPane getOutputTabsForTest() {
        return outputTabs;
    }

    public boolean isRunningForTest() {
        return isRunning;
    }

    public int getExtractedChangeCountForTest() {
        return changeListModel.size();
    }

    public CoderExecutionVisualizerPanel getCoderVisualizerForTest() {
        return coderVisualizerPanel;
    }

    public void setPauseBeforeCoderForTest(boolean pause) {
        pauseBeforeCoderCheck.setSelected(pause);
        configStore.setPauseForApprovalBeforeCoder(pause);
    }

    public boolean isAwaitingApprovalGateForTest() {
        return pendingGateFuture != null;
    }

    public SessionHistoryStore getHistoryStoreForTest() {
        return historyStore;
    }

    public FlightDeckMonitorPanel getFlightDeckForTest() {
        return flightDeckPanel;
    }

    public String getLastFinalMarkdownForTest() {
        return lastFinalMarkdown;
    }

    public int getConversationTurnCountForTest() {
        synchronized (conversationHistory) {
            return conversationHistory.size() / 2;
        }
    }

    public void setOrchestrationModeForTest(OrchestrationMode mode) {
        modeCombo.setSelectedItem(mode);
    }

    private static final class StatusDotIcon implements Icon {
        private final Color color;
        private final int diameter;

        StatusDotIcon(Color color, int diameter) {
            this.color = color;
            this.diameter = diameter;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(color);
            g2.fillOval(x, y, diameter, diameter);
            g2.dispose();
        }

        @Override
        public int getIconWidth() {
            return diameter;
        }

        @Override
        public int getIconHeight() {
            return diameter;
        }
    }

    private final class ChangeListRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
            JLabel lbl = (JLabel) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            lbl.setBorder(BorderFactory.createEmptyBorder(7, 10, 7, 10));
            lbl.setBackground(isSelected ? theme.accentPrimarySoft : theme.bgSurface);
            lbl.setForeground(theme.textPrimary);
            if (value instanceof ProposedChangeEntry entry) {
                ProposedFileChange ch = entry.change();
                StudioWorkspaceService.FileDiffResult d = entry.diff();
                String stat;
                if (d == null) {
                    stat = "<span style='color:" + DesktopTheme.toHex(theme.textMuted) + ";'>Snippet</span>";
                } else if (d.identical()) {
                    stat = "<span style='color:" + DesktopTheme.toHex(theme.statusOk) + ";'>Identical</span>";
                } else {
                    String kind = d.existsOnDisk() ? "MODIFIED" : "NEW FILE";
                    stat = "<span style='color:" + DesktopTheme.toHex(theme.textMuted) + ";'>" + kind + "</span> "
                            + "<span style='color:" + DesktopTheme.toHex(theme.statusOk) + ";'>+" + d.addedLines() + "</span> "
                            + "<span style='color:" + DesktopTheme.toHex(theme.statusErr) + ";'>-" + d.removedLines() + "</span>";
                }
                lbl.setText("<html><div style='font-family:monospace;font-size:11.5px;'><b>"
                        + DesktopMarkdownRenderer.escapeHtml(ch.displayName())
                        + "</b><br/>" + stat + "</div></html>");
            }
            return lbl;
        }
    }

    private static final class DiffTableModel extends AbstractTableModel {
        private List<StudioWorkspaceService.DiffLine> lines = List.of();

        void setLines(List<StudioWorkspaceService.DiffLine> newLines) {
            this.lines = newLines == null ? List.of() : List.copyOf(newLines);
            fireTableDataChanged();
        }

        StudioWorkspaceService.DiffLine getLine(int row) {
            return lines.get(row);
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
                case 0 -> "hunk".equals(dl.type()) ? "..." : (dl.oldLine() > 0 ? String.valueOf(dl.oldLine()) : "");
                case 1 -> "hunk".equals(dl.type()) ? "..." : (dl.newLine() > 0 ? String.valueOf(dl.newLine()) : "");
                default -> {
                    if ("hunk".equals(dl.type())) yield dl.text();
                    String prefix = "add".equals(dl.type()) ? "+ " : ("del".equals(dl.type()) ? "- " : "  ");
                    yield prefix + dl.text();
                }
            };
        }
    }

    private final class DiffTableCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(
                JTable table, Object value, boolean isSelected, boolean hasFocus, int row, int column
        ) {
            JLabel c = (JLabel) super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            c.setFont(theme.fontMonoSmall);
            StudioWorkspaceService.DiffLine dl = diffTableModel.getLine(row);
            c.setHorizontalAlignment(column < 2 ? JLabel.RIGHT : JLabel.LEFT);
            c.setBorder(BorderFactory.createEmptyBorder(1, 8, 1, 8));

            switch (dl.type()) {
                case "add" -> {
                    c.setBackground(theme.diffAddBg);
                    c.setForeground(column < 2 ? theme.textMuted : theme.diffAddFg);
                }
                case "del" -> {
                    c.setBackground(theme.diffDelBg);
                    c.setForeground(column < 2 ? theme.textMuted : theme.diffDelFg);
                }
                case "hunk" -> {
                    c.setBackground(theme.diffHunkBg);
                    c.setForeground(theme.diffHunkFg);
                }
                default -> {
                    c.setBackground(theme.bgCode);
                    c.setForeground(column < 2 ? theme.textMuted : theme.textPrimary);
                }
            }
            return c;
        }
    }
}

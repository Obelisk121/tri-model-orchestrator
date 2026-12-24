package io.github.obelisk121.trimodel.app.desktop;

import io.github.obelisk121.trimodel.app.StudioWorkspaceService;
import io.github.obelisk121.trimodel.model.ProposedFileChange;

import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.Timer;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Interactive visual dashboard in Tri-Model AI Studio showing the live progression from
 * developer output approval -> Coder model implementation -> diff & safety verification ->
 * atomic workspace / SSH file modification (with 1-click Undo).
 */
public final class CoderExecutionVisualizerPanel extends JPanel {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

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

    public record FileOperationCard(
            ProposedFileChange change,
            StudioWorkspaceService.FileDiffResult diff,
            FileApplyStatus status,
            String targetBadge
    ) {
    }

    private DesktopTheme theme;
    private final PipelineCanvas pipelineCanvas;

    private final JTextField directiveField = new JTextField();
    private final JCheckBox autoApplyCheck = new JCheckBox("Auto-write Coder changes to workspace (Undoable)", true);
    private final JButton approveAndCodeBtn = new JButton("✓ Approve & Let Coder Make Changes");
    private final JButton declineGateBtn = new JButton("✕ Decline");
    private final JButton writeStagedBtn = new JButton("✓ Write Staged Files");
    private final JButton undoChangesBtn = new JButton("↶ Undo");

    private final JLabel opsSummaryLabel = new JLabel("0 files");
    private final DefaultListModel<FileOperationCard> fileOpsModel = new DefaultListModel<>();
    private final JList<FileOperationCard> fileOpsList = new JList<>(fileOpsModel);

    private final JTextArea activityLogArea = new JTextArea(5, 40);
    private final VisualizerDiffTableModel diffModel = new VisualizerDiffTableModel();
    private final JTable diffTable = new JTable(diffModel);
    private final JLabel diffHeaderLabel = new JLabel("Select a file operation on the left to inspect exact line changes");

    // Pipeline 4-stage live state
    private final NodeState[] nodeStates = {
            NodeState.IDLE, NodeState.IDLE, NodeState.IDLE, NodeState.IDLE
    };
    private final String[] nodeTitles = {
            "1. Plan / Output",
            "2. Coder Agent",
            "3. Diff & Safety",
            "4. Workspace Code"
    };
    private final String[] nodeSubtitles = {
            "Run a task to review",
            "Idle",
            "Waiting for code",
            "No files touched"
    };

    private long activeStageStartMs = 0L;
    private int activeTimedNodeIndex = -1;
    private String activeTimedBaseText = "";
    private int pulseTick = 0;
    private final Timer pulseTimer;

    // Callbacks wired by TriModelDesktopFrame
    private Consumer<String> onApproveTriggered = notes -> {};
    private Runnable onDeclineGateTriggered = () -> {};
    private Runnable onWriteStagedTriggered = () -> {};
    private Runnable onUndoTriggered = () -> {};
    private Consumer<Boolean> onAutoApplyToggled = enabled -> {};
    private BooleanSupplier canUndoSupplier = () -> false;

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
            }
            pipelineCanvas.repaint();
        });

        buildLayout();
        wireInternalListeners();
        refreshActionButtons();
    }

    public void disposeTimers() {
        pulseTimer.stop();
    }

    public void setTheme(DesktopTheme newTheme) {
        this.theme = newTheme;
        removeAll();
        buildLayout();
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

    public String getDirectiveNotes() {
        return directiveField.getText() == null ? "" : directiveField.getText().trim();
    }

    public void setDirectiveNotes(String notes) {
        directiveField.setText(notes == null ? "" : notes);
    }

    public int getFileOperationCount() {
        return fileOpsModel.size();
    }

    private void buildLayout() {
        setBackground(theme.bgApp);

        // North: Visual 4-Node Pipeline Canvas + Interactive Approval & Directive Bar
        JPanel northWrap = new JPanel(new BorderLayout());
        northWrap.setBackground(theme.bgSurface);
        northWrap.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle));

        pipelineCanvas.setPreferredSize(new Dimension(720, 94));
        pipelineCanvas.setBackground(theme.bgSurface);
        northWrap.add(pipelineCanvas, BorderLayout.NORTH);

        JPanel controlBar = new JPanel(new BorderLayout(8, 6));
        controlBar.setBackground(theme.bgElevated);
        controlBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(8, 12, 8, 12)
        ));

        JPanel directiveBox = new JPanel(new BorderLayout(6, 0));
        directiveBox.setOpaque(false);
        JLabel dirLbl = new JLabel("Coder Note:");
        dirLbl.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        dirLbl.setForeground(theme.textSecondary);
        directiveField.setFont(theme.fontSans);
        directiveField.setBackground(theme.bgInput);
        directiveField.setForeground(theme.textPrimary);
        directiveField.setCaretColor(theme.textPrimary);
        directiveField.setBorder(theme.inputBorder());
        directiveField.setToolTipText("Optional steering note when approving output for Coder (e.g. 'Update service.py and add unit tests')");
        directiveBox.add(dirLbl, BorderLayout.WEST);
        directiveBox.add(directiveField, BorderLayout.CENTER);
        controlBar.add(directiveBox, BorderLayout.CENTER);

        JPanel bottomRow = new JPanel(new BorderLayout(8, 0));
        bottomRow.setOpaque(false);

        autoApplyCheck.setOpaque(false);
        autoApplyCheck.setFont(theme.fontSmall);
        autoApplyCheck.setForeground(theme.textSecondary);
        bottomRow.add(autoApplyCheck, BorderLayout.WEST);

        JPanel actionBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        actionBtns.setOpaque(false);
        styleApproveGreenButton(approveAndCodeBtn);
        theme.styleDangerButton(declineGateBtn);
        theme.stylePrimaryButton(writeStagedBtn);
        theme.styleSecondaryButton(undoChangesBtn);

        actionBtns.add(declineGateBtn);
        actionBtns.add(approveAndCodeBtn);
        actionBtns.add(writeStagedBtn);
        actionBtns.add(undoChangesBtn);
        bottomRow.add(actionBtns, BorderLayout.EAST);

        controlBar.add(bottomRow, BorderLayout.SOUTH);
        northWrap.add(controlBar, BorderLayout.SOUTH);
        add(northWrap, BorderLayout.NORTH);

        // Center Split: Left = File Operations Cards, Right = Live Log + Selected Unified Diff
        JPanel leftFilesPane = new JPanel(new BorderLayout());
        leftFilesPane.setBackground(theme.bgSurface);
        leftFilesPane.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, theme.borderSubtle));

        JPanel leftHdr = new JPanel(new BorderLayout(6, 0));
        leftHdr.setBackground(theme.bgElevated);
        leftHdr.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(7, 10, 7, 10)
        ));
        JLabel opsTitle = new JLabel("FILE CHANGES");
        opsTitle.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        opsTitle.setForeground(theme.textMuted);
        opsSummaryLabel.setFont(theme.fontMonoSmall);
        opsSummaryLabel.setForeground(theme.textSecondary);
        leftHdr.add(opsTitle, BorderLayout.WEST);
        leftHdr.add(opsSummaryLabel, BorderLayout.EAST);
        leftFilesPane.add(leftHdr, BorderLayout.NORTH);

        fileOpsList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        fileOpsList.setBackground(theme.bgSurface);
        fileOpsList.setCellRenderer(new FileOpCardRenderer());
        JScrollPane filesScroll = new JScrollPane(fileOpsList);
        filesScroll.setBorder(BorderFactory.createEmptyBorder());
        leftFilesPane.add(filesScroll, BorderLayout.CENTER);

        // Right top: Live Activity Feed
        JPanel logPanel = new JPanel(new BorderLayout());
        logPanel.setBackground(theme.bgSurface);
        JLabel logHdr = new JLabel("  LIVE APPROVAL & CODER EXECUTION FEED");
        logHdr.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        logHdr.setForeground(theme.textMuted);
        logHdr.setOpaque(true);
        logHdr.setBackground(theme.bgElevated);
        logHdr.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(6, 6, 6, 6)
        ));
        logPanel.add(logHdr, BorderLayout.NORTH);

        activityLogArea.setEditable(false);
        activityLogArea.setLineWrap(true);
        activityLogArea.setWrapStyleWord(true);
        activityLogArea.setFont(theme.fontMonoSmall);
        activityLogArea.setBackground(theme.bgCode);
        activityLogArea.setForeground(theme.textSecondary);
        activityLogArea.setBorder(BorderFactory.createEmptyBorder(7, 10, 7, 10));
        if (activityLogArea.getText().isBlank()) {
            activityLogArea.setText("Ready. Run any workflow (or pause before Coder), review the output, and click '✓ Approve & Let Coder Make Changes'.\n");
        }
        JScrollPane logScroll = new JScrollPane(activityLogArea);
        logScroll.setBorder(BorderFactory.createEmptyBorder());
        logPanel.add(logScroll, BorderLayout.CENTER);

        // Right bottom: Live Unified Diff Table for selected file operation
        JPanel diffPanel = new JPanel(new BorderLayout());
        diffPanel.setBackground(theme.bgSurface);
        diffHeaderLabel.setFont(theme.fontMonoSmall.deriveFont(Font.BOLD));
        diffHeaderLabel.setForeground(theme.textPrimary);
        JPanel diffHdr = new JPanel(new BorderLayout());
        diffHdr.setBackground(theme.bgElevated);
        diffHdr.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 1, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(6, 10, 6, 10)
        ));
        diffHdr.add(diffHeaderLabel, BorderLayout.WEST);
        diffPanel.add(diffHdr, BorderLayout.NORTH);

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
        diffPanel.add(diffScroll, BorderLayout.CENTER);

        JSplitPane rightVerticalSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, logPanel, diffPanel);
        rightVerticalSplit.setDividerLocation(135);
        rightVerticalSplit.setDividerSize(5);
        rightVerticalSplit.setBorder(BorderFactory.createEmptyBorder());

        JSplitPane mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftFilesPane, rightVerticalSplit);
        mainSplit.setDividerLocation(285);
        mainSplit.setDividerSize(5);
        mainSplit.setBorder(BorderFactory.createEmptyBorder());
        add(mainSplit, BorderLayout.CENTER);
    }

    private void wireInternalListeners() {
        autoApplyCheck.addActionListener(e -> onAutoApplyToggled.accept(autoApplyCheck.isSelected()));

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

        fileOpsList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                renderSelectedFileDiff();
            }
        });
    }

    private void styleApproveGreenButton(JButton btn) {
        btn.setFont(theme.fontSansBold);
        btn.setBackground(theme.dark ? new Color(0x16A34A) : new Color(0x0D9458));
        btn.setForeground(Color.WHITE);
        btn.setFocusPainted(false);
        btn.setOpaque(true);
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        btn.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(theme.dark ? new Color(0x22C55E) : new Color(0x0A7B48), 1),
                BorderFactory.createEmptyBorder(6, 13, 6, 13)
        ));
    }

    /* ------------------------------------------------------------------------
       Public State Transitions Called by TriModelDesktopFrame
       ------------------------------------------------------------------------ */
    public void notifyOutputReadyForApproval(String sourceTitle, int existingExtractedChanges) {
        this.waitingAtMidPipelineGate = false;
        this.coderBusy = false;
        this.hasApprovableOutput = true;
        stopTimedNode();

        nodeStates[0] = NodeState.AWAITING_APPROVAL;
        nodeSubtitles[0] = sourceTitle + " ready";
        if (existingExtractedChanges > 0) {
            nodeStates[1] = NodeState.DONE;
            nodeSubtitles[1] = existingExtractedChanges + " file(s) drafted";
            nodeStates[2] = NodeState.DONE;
            nodeSubtitles[2] = "Diffs ready";
            nodeStates[3] = NodeState.IDLE;
            nodeSubtitles[3] = "Approve to apply or re-code";
        } else {
            nodeStates[1] = NodeState.IDLE;
            nodeSubtitles[1] = "Waiting for approval";
            nodeStates[2] = NodeState.IDLE;
            nodeSubtitles[2] = "Pending";
            nodeStates[3] = NodeState.IDLE;
            nodeSubtitles[3] = "No files touched";
        }
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void enterMidPipelineApprovalGate(String architectName, String coderName) {
        this.waitingAtMidPipelineGate = true;
        this.coderBusy = false;
        this.hasApprovableOutput = true;
        stopTimedNode();

        nodeStates[0] = NodeState.AWAITING_APPROVAL;
        nodeSubtitles[0] = architectName + " plan awaits OK";
        nodeStates[1] = NodeState.IDLE;
        nodeSubtitles[1] = coderName + " paused";
        nodeStates[2] = NodeState.IDLE;
        nodeSubtitles[2] = "Pending";
        nodeStates[3] = NodeState.IDLE;
        nodeSubtitles[3] = "Untouched";

        appendLog("⏸ Paused before Coder (" + coderName + ") — review Architecture & Plan, then click '✓ Approve & Let Coder Make Changes'.");
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void markApprovedAndCoderStarted(String coderDisplayName, String targetWorkspaceLabel, String notes) {
        this.waitingAtMidPipelineGate = false;
        this.coderBusy = true;
        this.hasApprovableOutput = true;

        nodeStates[0] = NodeState.DONE;
        nodeSubtitles[0] = "Approved by you";
        nodeStates[1] = NodeState.ACTIVE;
        startTimedNode(1, coderDisplayName + " coding");
        nodeStates[2] = NodeState.IDLE;
        nodeSubtitles[2] = "Waiting for files";
        nodeStates[3] = NodeState.IDLE;
        nodeSubtitles[3] = targetWorkspaceLabel;

        fileOpsModel.clear();
        opsSummaryLabel.setText("Coding...");
        diffModel.setLines(List.of());
        diffHeaderLabel.setText("Coder (" + coderDisplayName + ") is generating file changes...");

        appendLog("✓ Output approved" + (notes.isBlank() ? "" : " (note: \"" + notes + "\")")
                + " -> " + coderDisplayName + " started implementing changes for " + targetWorkspaceLabel + "...");
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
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

        fileOpsModel.clear();
        int totalAdd = 0;
        int totalDel = 0;
        int writtenCount = 0;
        int stagedCount = 0;
        for (FileOperationCard c : cards) {
            fileOpsModel.addElement(c);
            if (c.diff() != null) {
                totalAdd += c.diff().addedLines();
                totalDel += c.diff().removedLines();
            }
            if (c.status() == FileApplyStatus.WRITTEN) writtenCount++;
            if (c.status() == FileApplyStatus.STAGED) stagedCount++;
        }

        if (cards.isEmpty()) {
            nodeStates[1] = NodeState.WARN;
            nodeSubtitles[1] = coderName + ": 0 file blocks";
            nodeStates[2] = NodeState.IDLE;
            nodeSubtitles[2] = "No diffs extracted";
            nodeStates[3] = NodeState.IDLE;
            nodeSubtitles[3] = "No files modified";
            opsSummaryLabel.setText("0 files");
            appendLog("⚠ " + coderName + " finished without emitting `### FILE: path` blocks. Check Final Synthesis.");
        } else {
            nodeStates[1] = NodeState.DONE;
            nodeSubtitles[1] = coderName + " • " + cards.size() + " file(s)";
            nodeStates[2] = NodeState.DONE;
            nodeSubtitles[2] = "+" + totalAdd + " / -" + totalDel + " lines";

            if (applyError != null && !applyError.isBlank()) {
                nodeStates[3] = NodeState.ERROR;
                nodeSubtitles[3] = "Write rolled back";
                appendLog("✕ Workspace write failed (rolled back cleanly): " + applyError);
            } else if (appliedToWorkspace && writtenCount > 0) {
                nodeStates[3] = NodeState.DONE;
                nodeSubtitles[3] = "Wrote " + writtenCount + " file(s) • Undo ready";
                appendLog("✓ Wrote " + writtenCount + " file(s) (+" + totalAdd + " / -" + totalDel
                        + " lines) to " + targetDesc + " with atomic Undo backup.");
            } else {
                nodeStates[3] = NodeState.AWAITING_APPROVAL;
                nodeSubtitles[3] = stagedCount + " file(s) staged";
                appendLog("✦ Staged " + cards.size() + " file change(s) (+" + totalAdd + " / -" + totalDel
                        + " lines). Review diffs below and click '✓ Write Staged Files' to apply.");
            }
            opsSummaryLabel.setText(cards.size() + " file(s) • +" + totalAdd + " -" + totalDel);
            fileOpsList.setSelectedIndex(0);
            renderSelectedFileDiff();
        }

        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void markCoderFailed(String errorMsg) {
        this.coderBusy = false;
        this.waitingAtMidPipelineGate = false;
        stopTimedNode();

        nodeStates[1] = NodeState.ERROR;
        nodeSubtitles[1] = "Coder failed";
        appendLog("✕ Coder stage failed: " + errorMsg);
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void markGateDeclined() {
        this.waitingAtMidPipelineGate = false;
        this.coderBusy = false;
        stopTimedNode();

        nodeStates[0] = NodeState.WARN;
        nodeSubtitles[0] = "Paused before Coder";
        nodeStates[1] = NodeState.IDLE;
        nodeSubtitles[1] = "Skipped";
        appendLog("⏹ Stopped at approval gate — no workspace files were modified.");
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void markChangesUndone(List<String> restoredSummary, String targetDesc) {
        List<FileOperationCard> updated = new ArrayList<>();
        for (int i = 0; i < fileOpsModel.size(); i++) {
            FileOperationCard old = fileOpsModel.get(i);
            FileApplyStatus nextStatus = old.status() == FileApplyStatus.WRITTEN
                    ? FileApplyStatus.REVERTED
                    : old.status();
            updated.add(new FileOperationCard(old.change(), old.diff(), nextStatus, old.targetBadge()));
        }
        int sel = fileOpsList.getSelectedIndex();
        fileOpsModel.clear();
        for (FileOperationCard c : updated) {
            fileOpsModel.addElement(c);
        }
        if (sel >= 0 && sel < fileOpsModel.size()) {
            fileOpsList.setSelectedIndex(sel);
        }

        nodeStates[3] = NodeState.WARN;
        nodeSubtitles[3] = "Reverted via Undo";
        appendLog("↶ Undid file changes on " + targetDesc + ": " + String.join(", ", restoredSummary));
        syncPulseTimer();
        refreshActionButtons();
        pipelineCanvas.repaint();
    }

    public void refreshActionButtons() {
        boolean hasStaged = false;
        for (int i = 0; i < fileOpsModel.size(); i++) {
            FileApplyStatus st = fileOpsModel.get(i).status();
            if (st == FileApplyStatus.STAGED || st == FileApplyStatus.REVERTED) {
                hasStaged = true;
                break;
            }
        }

        declineGateBtn.setVisible(waitingAtMidPipelineGate);
        declineGateBtn.setEnabled(waitingAtMidPipelineGate && !coderBusy);

        if (coderBusy) {
            approveAndCodeBtn.setText("● Coder Implementing...");
            approveAndCodeBtn.setEnabled(false);
        } else if (waitingAtMidPipelineGate) {
            approveAndCodeBtn.setText("✓ Approve Plan & Run Coder");
            approveAndCodeBtn.setEnabled(true);
        } else {
            approveAndCodeBtn.setText("✓ Approve Output & Run Coder");
            approveAndCodeBtn.setEnabled(hasApprovableOutput);
        }

        writeStagedBtn.setEnabled(!coderBusy && hasStaged);
        int canUndo = canUndoSupplier.getAsBoolean() ? 1 : 0;
        undoChangesBtn.setEnabled(!coderBusy && canUndo > 0);
    }

    public void appendLog(String msg) {
        String ts = LocalTime.now().format(TIME_FMT);
        activityLogArea.append(ts + "  " + msg + "\n");
        activityLogArea.setCaretPosition(activityLogArea.getDocument().getLength());
    }

    private void renderSelectedFileDiff() {
        FileOperationCard card = fileOpsList.getSelectedValue();
        if (card == null) {
            diffHeaderLabel.setText("Select a file operation on the left to inspect exact line changes");
            diffModel.setLines(List.of());
            return;
        }
        StudioWorkspaceService.FileDiffResult d = card.diff();
        String statusTag = switch (card.status()) {
            case WRITTEN -> "[WRITTEN TO WORKSPACE]";
            case STAGED -> "[STAGED FOR APPLY]";
            case REVERTED -> "[REVERTED VIA UNDO]";
            case IDENTICAL -> "[IDENTICAL]";
            case BLOCKED -> "[BLOCKED]";
        };
        diffHeaderLabel.setText(card.change().filePath() + "   " + statusTag + "   (" + card.targetBadge() + ")");

        if (d == null) {
            diffModel.setLines(List.of(new StudioWorkspaceService.DiffLine("hunk", 0, 0, card.change().code())));
        } else if (d.identical()) {
            diffModel.setLines(List.of(new StudioWorkspaceService.DiffLine(
                    "hunk", 0, 0, "✓ Workspace file now matches Coder output (0 remaining diff lines)"
            )));
        } else if (d.error() != null && !d.error().isBlank()) {
            diffModel.setLines(List.of(new StudioWorkspaceService.DiffLine("del", 0, 0, "Error: " + d.error())));
        } else {
            diffModel.setLines(d.lines());
        }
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
        boolean needAnim = false;
        for (NodeState st : nodeStates) {
            if (st == NodeState.ACTIVE || st == NodeState.AWAITING_APPROVAL) {
                needAnim = true;
                break;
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
            int padX = 14;
            int gap = 26;
            int count = 4;
            int cardW = Math.max(110, (w - padX * 2 - gap * (count - 1)) / count);
            int cardH = 66;
            int cardY = (h - cardH) / 2;

            for (int i = 0; i < count; i++) {
                int cx = padX + i * (cardW + gap);
                NodeState st = nodeStates[i];
                Color borderCol = stateBorderColor(st);
                Color fillCol = stateFillColor(st);
                Color badgeCol = stateBadgeColor(st);

                // Pulse halo on ACTIVE or AWAITING_APPROVAL stage
                if (st == NodeState.ACTIVE || st == NodeState.AWAITING_APPROVAL) {
                    float alpha = 0.14f + 0.12f * (float) Math.sin(pulseTick * 0.35);
                    g2.setColor(withAlpha(badgeCol, Math.max(20, Math.min(90, (int) (alpha * 255)))));
                    g2.fill(new RoundRectangle2D.Float(cx - 3, cardY - 3, cardW + 6, cardH + 6, 16, 16));
                }

                // Card body & border
                RoundRectangle2D.Float rect = new RoundRectangle2D.Float(cx, cardY, cardW, cardH, 12, 12);
                g2.setColor(fillCol);
                g2.fill(rect);
                g2.setStroke(new BasicStroke(st == NodeState.ACTIVE || st == NodeState.AWAITING_APPROVAL ? 1.8f : 1.1f));
                g2.setColor(borderCol);
                g2.draw(rect);

                // Status indicator dot / glyph on top-left of card
                int dotX = cx + 11;
                int dotY = cardY + 13;
                g2.setColor(badgeCol);
                g2.fillOval(dotX, dotY, 10, 10);

                // Stage title
                g2.setFont(theme.fontSansBold);
                g2.setColor(theme.textPrimary);
                String title = clipText(g2.getFontMetrics(), nodeTitles[i], cardW - 32);
                g2.drawString(title, dotX + 16, dotY + 9);

                // Stage status tag & subtitle
                g2.setFont(theme.fontSmall);
                g2.setColor(st == NodeState.IDLE ? theme.textMuted : badgeCol);
                String sub = clipText(g2.getFontMetrics(), statePrefix(st) + nodeSubtitles[i], cardW - 22);
                g2.drawString(sub, cx + 11, cardY + 48);

                // Connector arrow to next stage
                if (i + 1 < count) {
                    int ax1 = cx + cardW + 4;
                    int ax2 = cx + cardW + gap - 5;
                    int ay = cardY + cardH / 2;
                    boolean completedLink = (st == NodeState.DONE);
                    Color arrowCol = completedLink ? theme.statusOk : theme.borderStrong;
                    g2.setColor(arrowCol);
                    g2.setStroke(new BasicStroke(completedLink ? 2.0f : 1.4f));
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
                case DONE -> withAlpha(theme.statusOk, theme.dark ? 28 : 22);
                case ACTIVE -> theme.accentPrimarySoft;
                case AWAITING_APPROVAL, WARN -> withAlpha(theme.statusWarn, theme.dark ? 30 : 24);
                case ERROR -> withAlpha(theme.statusErr, theme.dark ? 30 : 22);
                case IDLE -> theme.bgElevated;
            };
        }

        private Color stateBadgeColor(NodeState st) {
            return switch (st) {
                case DONE -> theme.statusOk;
                case ACTIVE -> theme.accentPrimary;
                case AWAITING_APPROVAL, WARN -> theme.statusWarn;
                case ERROR -> theme.statusErr;
                case IDLE -> theme.textMuted;
            };
        }

        private String statePrefix(NodeState st) {
            return switch (st) {
                case DONE -> "✓ ";
                case ACTIVE -> "● ";
                case AWAITING_APPROVAL -> "◆ ";
                case WARN -> "↶ ";
                case ERROR -> "✕ ";
                case IDLE -> "";
            };
        }

        private String clipText(FontMetrics fm, String text, int maxPx) {
            if (text == null) return "";
            if (fm.stringWidth(text) <= maxPx || text.length() <= 4) {
                return text;
            }
            String ell = "…";
            int hi = text.length() - 1;
            while (hi > 3 && fm.stringWidth(text.substring(0, hi) + ell) > maxPx) {
                hi--;
            }
            return text.substring(0, hi) + ell;
        }

        private Color withAlpha(Color base, int alpha) {
            return new Color(base.getRed(), base.getGreen(), base.getBlue(), Math.max(0, Math.min(255, alpha)));
        }
    }

    private final class FileOpCardRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
            JLabel lbl = (JLabel) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            lbl.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle),
                    BorderFactory.createEmptyBorder(8, 10, 8, 10)
            ));
            lbl.setBackground(isSelected ? theme.accentPrimarySoft : theme.bgSurface);
            lbl.setForeground(theme.textPrimary);

            if (value instanceof FileOperationCard card) {
                String badgeHex = switch (card.status()) {
                    case WRITTEN -> DesktopTheme.toHex(theme.statusOk);
                    case STAGED -> DesktopTheme.toHex(theme.accentPrimary);
                    case REVERTED -> DesktopTheme.toHex(theme.statusWarn);
                    case IDENTICAL -> DesktopTheme.toHex(theme.textMuted);
                    case BLOCKED -> DesktopTheme.toHex(theme.statusErr);
                };
                String badgeLabel = switch (card.status()) {
                    case WRITTEN -> "WRITTEN ✓";
                    case STAGED -> "STAGED";
                    case REVERTED -> "REVERTED ↶";
                    case IDENTICAL -> "IDENTICAL";
                    case BLOCKED -> "BLOCKED ✕";
                };
                StudioWorkspaceService.FileDiffResult d = card.diff();
                String actionKind = (d != null && !d.existsOnDisk()) ? "CREATE" : "MODIFY";
                String deltaHtml = d == null ? "" : (
                        "<span style='color:" + DesktopTheme.toHex(theme.statusOk) + ";'>+" + d.addedLines() + "</span> "
                                + "<span style='color:" + DesktopTheme.toHex(theme.statusErr) + ";'>-" + d.removedLines() + "</span>"
                );
                lbl.setText("<html><div style='font-family:monospace;font-size:11.5px;'>"
                        + "<b style='color:" + badgeHex + ";'>[" + badgeLabel + "]</b> "
                        + "<b>" + DesktopMarkdownRenderer.escapeHtml(card.change().displayName()) + "</b><br/>"
                        + "<span style='color:" + DesktopTheme.toHex(theme.textMuted) + ";'>"
                        + actionKind + " • " + DesktopMarkdownRenderer.escapeHtml(card.targetBadge())
                        + "</span>  " + deltaHtml
                        + "</div></html>");
            }
            return lbl;
        }
    }

    private static final class VisualizerDiffTableModel extends AbstractTableModel {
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

    private final class VisualizerDiffCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(
                JTable table, Object value, boolean isSelected, boolean hasFocus, int row, int column
        ) {
            JLabel c = (JLabel) super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            c.setFont(theme.fontMonoSmall);
            StudioWorkspaceService.DiffLine dl = diffModel.getLine(row);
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

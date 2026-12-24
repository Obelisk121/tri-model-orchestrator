package io.github.obelisk121.trimodel.app.desktop;

import io.github.obelisk121.trimodel.orchestration.SelfHealingSupervisor;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Live Request Delivery, Heartbeat & Self-Healing Flight-Deck strip displayed above the output tabs.
 * Shows every active stage's delivery state (Dispatching -> Delivered -> ACKed -> Active -> Done),
 * heartbeat freshness, streamed KB, automatic retry/failover badges, and a per-stage "↻ Self-Heal" button.
 */
public final class FlightDeckMonitorPanel extends JPanel {

    private DesktopTheme theme;
    private Consumer<String> onManualHealStage = stageId -> {};

    private final JLabel headerSummaryLabel = new JLabel("LIVE REQUEST DELIVERY & SELF-HEALING MONITOR");
    private final JLabel countsLabel = new JLabel("");
    private final JButton dismissBtn = new JButton("Hide");
    private final JPanel rowsContainer = new JPanel();
    private final Map<String, StageRowRefs> rowMap = new LinkedHashMap<>();

    private static final class StageRowRefs {
        final JPanel rowPanel;
        final JLabel badgeLabel;
        final JLabel detailLabel;
        final JLabel metricsLabel;
        final JButton healBtn;

        StageRowRefs(JPanel rowPanel, JLabel badgeLabel, JLabel detailLabel, JLabel metricsLabel, JButton healBtn) {
            this.rowPanel = rowPanel;
            this.badgeLabel = badgeLabel;
            this.detailLabel = detailLabel;
            this.metricsLabel = metricsLabel;
            this.healBtn = healBtn;
        }
    }

    public FlightDeckMonitorPanel(DesktopTheme initialTheme) {
        super(new BorderLayout());
        this.theme = initialTheme;
        buildChrome();
        setVisible(false);
    }

    public void setOnManualHealStage(Consumer<String> callback) {
        this.onManualHealStage = callback != null ? callback : id -> {};
    }

    public void setTheme(DesktopTheme newTheme) {
        this.theme = newTheme;
        rowMap.clear();
        removeAll();
        buildChrome();
        revalidate();
        repaint();
    }

    public void resetForNewRun() {
        rowMap.clear();
        rowsContainer.removeAll();
        dismissBtn.setVisible(false);
        countsLabel.setText("Dispatching...");
        setVisible(true);
        revalidate();
        repaint();
    }

    public void updateSnapshots(List<SelfHealingSupervisor.StageFlightSnapshot> snapshots, boolean runStillActive) {
        if (snapshots == null || snapshots.isEmpty()) {
            if (!runStillActive) {
                setVisible(false);
            }
            return;
        }

        int activeCount = 0;
        int doneCount = 0;
        int healedCount = 0;
        int failedCount = 0;

        for (SelfHealingSupervisor.StageFlightSnapshot snap : snapshots) {
            if (snap.phase() == SelfHealingSupervisor.DeliveryPhase.COMPLETED) {
                doneCount++;
            } else if (snap.phase() == SelfHealingSupervisor.DeliveryPhase.FAILED) {
                failedCount++;
            } else {
                activeCount++;
            }
            if (snap.selfHealed() || snap.failedOver()) {
                healedCount++;
            }

            StageRowRefs refs = rowMap.computeIfAbsent(snap.stageId(), this::createStageRow);
            updateStageRow(refs, snap, runStillActive);
        }

        StringBuilder summary = new StringBuilder();
        if (activeCount > 0) {
            summary.append(activeCount).append(" active");
        }
        if (doneCount > 0) {
            if (summary.length() > 0) summary.append("  •  ");
            summary.append(doneCount).append(" verified");
        }
        if (healedCount > 0) {
            if (summary.length() > 0) summary.append("  •  ");
            summary.append(healedCount).append(" self-healed");
        }
        if (failedCount > 0) {
            if (summary.length() > 0) summary.append("  •  ");
            summary.append(failedCount).append(" failed");
        }
        countsLabel.setText(summary.toString());
        dismissBtn.setVisible(!runStillActive);

        if (!runStillActive && healedCount == 0 && failedCount == 0) {
            // Auto-collapse cleanly after a 100% nominal run so full vertical space goes to output,
            // while remaining visible whenever self-healing or failures occurred so recovery is transparent!
            setVisible(false);
        } else {
            setVisible(true);
        }

        rowsContainer.revalidate();
        rowsContainer.repaint();
    }

    public int getDisplayedStageCountForTest() {
        return rowMap.size();
    }

    private void buildChrome() {
        setBackground(theme.bgElevated);
        setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, theme.borderSubtle));

        JPanel hdr = new JPanel(new BorderLayout(8, 0));
        hdr.setBackground(theme.bgElevated);
        hdr.setBorder(BorderFactory.createEmptyBorder(4, 14, 4, 14));

        headerSummaryLabel.setFont(theme.fontSmall.deriveFont(Font.BOLD));
        headerSummaryLabel.setForeground(theme.textMuted);
        hdr.add(headerSummaryLabel, BorderLayout.WEST);

        JPanel hdrRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        hdrRight.setOpaque(false);
        countsLabel.setFont(theme.fontMonoSmall);
        countsLabel.setForeground(theme.textSecondary);
        theme.styleCompactButton(dismissBtn);
        dismissBtn.addActionListener(e -> setVisible(false));
        hdrRight.add(countsLabel);
        hdrRight.add(dismissBtn);
        hdr.add(hdrRight, BorderLayout.EAST);

        rowsContainer.removeAll();
        rowsContainer.setLayout(new BoxLayout(rowsContainer, BoxLayout.Y_AXIS));
        rowsContainer.setBackground(theme.bgSurface);

        add(hdr, BorderLayout.NORTH);
        add(rowsContainer, BorderLayout.CENTER);
    }

    private StageRowRefs createStageRow(String stageId) {
        JPanel row = new JPanel(new BorderLayout(10, 0));
        row.setBackground(theme.bgSurface);
        row.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, theme.borderSubtle),
                BorderFactory.createEmptyBorder(4, 14, 4, 14)
        ));

        JLabel badge = new JLabel();
        badge.setFont(theme.fontMonoSmall.deriveFont(Font.BOLD));
        badge.setOpaque(true);
        badge.setBorder(BorderFactory.createEmptyBorder(2, 7, 2, 7));

        JLabel detail = new JLabel();
        detail.setFont(theme.fontSmall);
        detail.setForeground(theme.textPrimary);
        detail.setMinimumSize(new Dimension(80, 18));

        JPanel eastBox = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        eastBox.setOpaque(false);
        JLabel metrics = new JLabel();
        metrics.setFont(theme.fontMonoSmall);
        metrics.setForeground(theme.textMuted);

        JButton healBtn = theme.styleCompactButton(new JButton("↻ Self-Heal"));
        healBtn.setToolTipText("Force immediate self-healing compact retry / healthy-peer failover for this stage");
        healBtn.addActionListener(e -> onManualHealStage.accept(stageId));

        eastBox.add(metrics);
        eastBox.add(healBtn);

        row.add(badge, BorderLayout.WEST);
        row.add(detail, BorderLayout.CENTER);
        row.add(eastBox, BorderLayout.EAST);

        rowsContainer.add(row);
        return new StageRowRefs(row, badge, detail, metrics, healBtn);
    }

    private void updateStageRow(
            StageRowRefs refs,
            SelfHealingSupervisor.StageFlightSnapshot snap,
            boolean runStillActive
    ) {
        Color badgeBg;
        Color badgeFg;
        String badgeText;

        switch (snap.phase()) {
            case DISPATCHING -> {
                badgeBg = theme.accentPrimarySoft;
                badgeFg = theme.accentPrimary;
                badgeText = "▸ SENDING";
            }
            case DELIVERED -> {
                badgeBg = theme.accentPrimarySoft;
                badgeFg = theme.accentPrimary;
                badgeText = "✓ DELIVERED";
            }
            case ACKNOWLEDGED -> {
                badgeBg = theme.dark ? new Color(0x132F23) : new Color(0xE6F7ED);
                badgeFg = theme.statusOk;
                badgeText = "● ACKED";
            }
            case ACTIVE -> {
                badgeBg = theme.dark ? new Color(0x132F23) : new Color(0xE6F7ED);
                badgeFg = theme.statusOk;
                badgeText = "● ACTIVE";
            }
            case SELF_HEALING -> {
                badgeBg = theme.dark ? new Color(0x362812) : new Color(0xFEF3C7);
                badgeFg = theme.statusWarn;
                badgeText = "↻ HEALING " + snap.attempt() + "/" + snap.maxAttempts();
            }
            case FAILOVER -> {
                badgeBg = theme.dark ? new Color(0x362812) : new Color(0xFEF3C7);
                badgeFg = theme.statusWarn;
                badgeText = "⇄ FAILOVER";
            }
            case COMPLETED -> {
                badgeBg = theme.dark ? new Color(0x132F23) : new Color(0xE6F7ED);
                badgeFg = theme.statusOk;
                badgeText = snap.failedOver() ? "✓ HEALED (PEER)" : (snap.selfHealed() ? "✓ SELF-HEALED" : "✓ DONE");
            }
            default -> {
                badgeBg = theme.dark ? new Color(0x38191D) : new Color(0xFEECEB);
                badgeFg = theme.statusErr;
                badgeText = "✕ FAILED";
            }
        }

        refs.badgeLabel.setBackground(badgeBg);
        refs.badgeLabel.setForeground(badgeFg);
        refs.badgeLabel.setText(badgeText);

        String provInfo = snap.activeProvider().getShortName();
        if (snap.failedOver() && snap.assignedProvider() != snap.activeProvider()) {
            provInfo = snap.assignedProvider().getShortName() + " → " + snap.activeProvider().getShortName();
        }
        String activity = snap.latestActivity() == null ? "" : snap.latestActivity();
        refs.detailLabel.setText(snap.stageName() + "  [" + provInfo + "]  —  " + activity);

        StringBuilder m = new StringBuilder();
        if (snap.charsReceived() > 0) {
            m.append(String.format(Locale.US, "%.1f KB  •  ", snap.charsReceived() / 1024.0));
        }
        if (!snap.isFinished()) {
            long hb = snap.secondsSinceHeartbeat();
            m.append("hb ").append(hb).append("s ago  •  ");
        }
        m.append(snap.elapsedSeconds()).append("s");
        refs.metricsLabel.setText(m.toString());

        boolean showManualHeal = runStillActive && !snap.isFinished();
        refs.healBtn.setVisible(showManualHeal);
        refs.healBtn.setEnabled(showManualHeal);
    }
}

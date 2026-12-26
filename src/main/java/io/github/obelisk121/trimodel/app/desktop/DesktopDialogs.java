package io.github.obelisk121.trimodel.app.desktop;

import io.github.obelisk121.trimodel.app.SshMountService;
import io.github.obelisk121.trimodel.app.StudioConfigStore;
import io.github.obelisk121.trimodel.app.StudioWorkspaceService;
import io.github.obelisk121.trimodel.auth.OAuthPkceService;
import io.github.obelisk121.trimodel.auth.OAuthSessionStore;
import io.github.obelisk121.trimodel.model.AgentSkill;
import io.github.obelisk121.trimodel.model.AgentSkillConfig;
import io.github.obelisk121.trimodel.model.ConnectionMode;
import io.github.obelisk121.trimodel.model.ContextAttachment;
import io.github.obelisk121.trimodel.model.GeminiApiStyle;
import io.github.obelisk121.trimodel.model.ModelProviderType;
import io.github.obelisk121.trimodel.model.ModelRequest;
import io.github.obelisk121.trimodel.model.ModelResponse;
import io.github.obelisk121.trimodel.model.OpenAiApiStyle;
import io.github.obelisk121.trimodel.provider.CliModelClient;
import io.github.obelisk121.trimodel.provider.EnvironmentAutoDetector;
import io.github.obelisk121.trimodel.provider.ModelClient;
import io.github.obelisk121.trimodel.provider.ModelClientFactory;
import io.github.obelisk121.trimodel.provider.ModelDiscoveryService;
import io.github.obelisk121.trimodel.settings.ProviderConfig;
import io.github.obelisk121.trimodel.settings.SecretStorageService;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.Window;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Native modal desktop dialogs for configuring AI providers, agent verification skills,
 * and workspace file/snippet attachments without opening any web browser UI.
 */
public final class DesktopDialogs {

    private DesktopDialogs() {
    }

    public static boolean showProviderSetupDialog(
            Window owner,
            DesktopTheme theme,
            StudioConfigStore configStore,
            ModelProviderType initialProvider
    ) {
        JDialog dialog = new JDialog(owner, "Configure AI Models — Claude, ChatGPT & Gemini", JDialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);

        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(theme.bgSurface);
        root.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));

        JPanel topBar = new JPanel(new BorderLayout(10, 0));
        topBar.setOpaque(false);
        JLabel subtitle = new JLabel("Connect via local CLI (claude / codex / agy), direct API Key, or OAuth 2.0 PKCE.");
        subtitle.setFont(theme.fontSmall);
        subtitle.setForeground(theme.textSecondary);
        topBar.add(subtitle, BorderLayout.WEST);

        JButton autoDetectBtn = theme.styleSecondaryButton(new JButton("Auto-Detect Installed CLIs & Env Keys"));
        JLabel globalFeedback = new JLabel(" ");
        globalFeedback.setFont(theme.fontSmall);
        globalFeedback.setForeground(theme.textMuted);
        topBar.add(autoDetectBtn, BorderLayout.EAST);
        root.add(topBar, BorderLayout.NORTH);

        JTabbedPane tabs = new JTabbedPane();
        tabs.setFont(theme.fontSansBold);
        tabs.setBackground(theme.bgSurface);
        tabs.setForeground(theme.textPrimary);

        Map<ModelProviderType, ProviderEditorTab> editors = new EnumMap<>(ModelProviderType.class);
        int selectedTabIdx = 0;
        int idx = 0;
        for (ModelProviderType type : ModelProviderType.values()) {
            ProviderEditorTab tab = new ProviderEditorTab(type, theme, configStore.getProviderConfig(type));
            editors.put(type, tab);
            tabs.addTab("  " + type.getFullName() + "  ", tab.panel);
            if (type == initialProvider) {
                selectedTabIdx = idx;
            }
            idx++;
        }
        tabs.setSelectedIndex(selectedTabIdx);
        root.add(tabs, BorderLayout.CENTER);

        autoDetectBtn.addActionListener(e -> {
            autoDetectBtn.setEnabled(false);
            globalFeedback.setForeground(theme.textSecondary);
            globalFeedback.setText("Scanning installed CLIs and environment variables...");
            Thread worker = new Thread(() -> {
                Map<ModelProviderType, ProviderConfig> drafts = new EnumMap<>(ModelProviderType.class);
                for (ModelProviderType t : ModelProviderType.values()) {
                    drafts.put(t, editors.get(t).buildDraftConfig());
                }
                EnvironmentAutoDetector.EnvironmentReport rep =
                        new EnvironmentAutoDetector().detectAll(drafts, Map.of(), true, () -> false);
                SwingUtilities.invokeLater(() -> {
                    for (ModelProviderType t : ModelProviderType.values()) {
                        var det = rep.providers().get(t);
                        if (det != null) {
                            editors.get(t).applyDetected(det);
                        }
                    }
                    globalFeedback.setForeground(theme.statusOk);
                    globalFeedback.setText(rep.summary());
                    autoDetectBtn.setEnabled(true);
                });
            }, "TriModelDesktop-AutoDetect");
            worker.setDaemon(true);
            worker.start();
        });

        final boolean[] saved = {false};
        JPanel footer = new JPanel(new BorderLayout(10, 0));
        footer.setOpaque(false);
        footer.add(globalFeedback, BorderLayout.WEST);

        JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btnRow.setOpaque(false);
        JButton cancelBtn = theme.styleSecondaryButton(new JButton("Cancel"));
        JButton saveBtn = theme.stylePrimaryButton(new JButton("Save & Done"));
        cancelBtn.addActionListener(e -> dialog.dispose());
        saveBtn.addActionListener(e -> {
            for (ModelProviderType t : ModelProviderType.values()) {
                editors.get(t).commitTo(configStore);
            }
            configStore.saveToDisk();
            saved[0] = true;
            dialog.dispose();
        });
        btnRow.add(cancelBtn);
        btnRow.add(saveBtn);
        footer.add(btnRow, BorderLayout.EAST);
        root.add(footer, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.setMinimumSize(new Dimension(700, 520));
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
        return saved[0];
    }

    private static final class ProviderEditorTab {
        final ModelProviderType type;
        final DesktopTheme theme;
        final JPanel panel;

        final JCheckBox enabledCheck;
        final JComboBox<ConnectionMode> modeCombo;
        final CardLayout modeCards = new CardLayout();
        final JPanel modeCardContainer = new JPanel(modeCards);

        final JLabel cliStatusLabel;
        final JTextField cliExeField;
        final JTextField cliArgsField;

        final JPasswordField apiKeyField = new JPasswordField();
        final JLabel apiKeyHintLabel;
        final JTextField baseUrlField;
        final JComboBox<OpenAiApiStyle> openAiStyleCombo = new JComboBox<>(OpenAiApiStyle.values());
        final JComboBox<GeminiApiStyle> geminiStyleCombo = new JComboBox<>(GeminiApiStyle.values());
        boolean clearStoredKey = false;

        final JTextField oauthClientIdField;
        final JPasswordField oauthSecretField = new JPasswordField();
        final JLabel oauthStatusLabel;

        final JComboBox<String> modelCombo = new JComboBox<>();
        final JLabel modelSourceLabel;
        final JLabel testResultLabel;

        ProviderEditorTab(ModelProviderType type, DesktopTheme theme, ProviderConfig initial) {
            this.type = type;
            this.theme = theme;
            this.panel = new JPanel(new BorderLayout(0, 10));
            this.panel.setBackground(theme.bgSurface);
            this.panel.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

            enabledCheck = new JCheckBox("Enable " + type.getFullName() + " for orchestration", initial.enabled);
            enabledCheck.setOpaque(false);
            enabledCheck.setFont(theme.fontSansBold);
            enabledCheck.setForeground(theme.providerAccent(type));

            modeCombo = new JComboBox<>(ConnectionMode.values());
            modeCombo.setFont(theme.fontSans);
            modeCombo.setSelectedItem(initial.connectionMode);

            // Top controls
            JPanel topGrid = new JPanel(new GridBagLayout());
            topGrid.setOpaque(false);
            GridBagConstraints gbc = baseGbc();
            gbc.gridx = 0;
            gbc.gridy = 0;
            gbc.gridwidth = 2;
            topGrid.add(enabledCheck, gbc);

            gbc.gridy = 1;
            gbc.gridwidth = 1;
            gbc.weightx = 0;
            topGrid.add(styledLabel("Connection Mode:", theme), gbc);
            gbc.gridx = 1;
            gbc.weightx = 1;
            topGrid.add(modeCombo, gbc);
            panel.add(topGrid, BorderLayout.NORTH);

            // Card 1: Local CLI
            cliExeField = styledTextField(initial.effectiveCliExecutable(type), theme, true);
            cliArgsField = styledTextField(initial.effectiveCliArgs(type), theme, true);
            cliStatusLabel = new JLabel();
            cliStatusLabel.setFont(theme.fontSmall);
            refreshCliStatusLabel();

            JPanel cliCard = new JPanel(new GridBagLayout());
            cliCard.setOpaque(false);
            cliCard.setBorder(theme.cardBorder());
            GridBagConstraints c = baseGbc();
            c.gridx = 0;
            c.gridy = 0;
            c.gridwidth = 2;
            cliCard.add(cliStatusLabel, c);

            JPanel cliBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            cliBtns.setOpaque(false);
            JButton cliLoginBtn = theme.stylePrimaryButton(new JButton("Sign In via Official CLI"));
            JButton cliLogoutBtn = theme.styleSecondaryButton(new JButton("Sign Out CLI"));
            cliLogoutBtn.setVisible(CliModelClient.supportsCliLogout(type, cliExeField.getText()));
            cliBtns.add(cliLoginBtn);
            cliBtns.add(cliLogoutBtn);

            c.gridy = 1;
            cliCard.add(cliBtns, c);

            c.gridy = 2;
            c.gridwidth = 1;
            c.weightx = 0;
            cliCard.add(styledLabel("CLI Executable:", theme), c);
            c.gridx = 1;
            c.weightx = 1;
            cliCard.add(cliExeField, c);

            c.gridx = 0;
            c.gridy = 3;
            c.weightx = 0;
            cliCard.add(styledLabel("CLI Arguments:", theme), c);
            c.gridx = 1;
            c.weightx = 1;
            cliCard.add(cliArgsField, c);

            // Card 2: REST API Key
            apiKeyField.setFont(theme.fontMono);
            apiKeyField.setBackground(theme.bgInput);
            apiKeyField.setForeground(theme.textPrimary);
            apiKeyField.setCaretColor(theme.textPrimary);
            apiKeyField.setBorder(theme.inputBorder());

            String storedKey = SecretStorageService.getStoredApiKey(type);
            boolean hasEnv = SecretStorageService.hasEnvironmentKey(type);
            apiKeyHintLabel = new JLabel(!storedKey.isBlank()
                    ? "Saved key present locally (leave blank to keep, or enter new key to replace)."
                    : (hasEnv ? "Detected " + type.getEnvVarName() + " in environment."
                    : "Paste your " + type.getShortName() + " API key (saved with 0600 permissions) or set " + type.getEnvVarName() + "."));
            apiKeyHintLabel.setFont(theme.fontSmall);
            apiKeyHintLabel.setForeground(!storedKey.isBlank() || hasEnv ? theme.statusOk : theme.textMuted);

            baseUrlField = styledTextField(initial.effectiveBaseUrl(type), theme, true);
            openAiStyleCombo.setSelectedItem(initial.openAiApiStyle);
            geminiStyleCombo.setSelectedItem(initial.geminiApiStyle);

            JPanel apiCard = new JPanel(new GridBagLayout());
            apiCard.setOpaque(false);
            apiCard.setBorder(theme.cardBorder());
            GridBagConstraints a = baseGbc();
            a.gridx = 0;
            a.gridy = 0;
            a.weightx = 0;
            apiCard.add(styledLabel("API Key:", theme), a);

            JPanel keyRow = new JPanel(new BorderLayout(6, 0));
            keyRow.setOpaque(false);
            keyRow.add(apiKeyField, BorderLayout.CENTER);
            JButton clearKeyBtn = theme.styleCompactButton(new JButton("Clear Saved Key"));
            clearKeyBtn.addActionListener(ev -> {
                clearStoredKey = true;
                apiKeyField.setText("");
                apiKeyHintLabel.setForeground(theme.statusWarn);
                apiKeyHintLabel.setText("Saved key will be cleared when you click Save & Done.");
            });
            keyRow.add(clearKeyBtn, BorderLayout.EAST);
            a.gridx = 1;
            a.weightx = 1;
            apiCard.add(keyRow, a);

            a.gridx = 1;
            a.gridy = 1;
            apiCard.add(apiKeyHintLabel, a);

            a.gridx = 0;
            a.gridy = 2;
            a.weightx = 0;
            apiCard.add(styledLabel("API Base URL:", theme), a);
            a.gridx = 1;
            a.weightx = 1;
            apiCard.add(baseUrlField, a);

            if (type == ModelProviderType.CHATGPT) {
                a.gridx = 0;
                a.gridy = 3;
                a.weightx = 0;
                apiCard.add(styledLabel("OpenAI Protocol:", theme), a);
                a.gridx = 1;
                a.weightx = 1;
                apiCard.add(openAiStyleCombo, a);
            } else if (type == ModelProviderType.GEMINI) {
                a.gridx = 0;
                a.gridy = 3;
                a.weightx = 0;
                apiCard.add(styledLabel("Gemini Protocol:", theme), a);
                a.gridx = 1;
                a.weightx = 1;
                apiCard.add(geminiStyleCombo, a);
            }

            // Card 3: Custom OAuth 2.0 PKCE
            oauthClientIdField = styledTextField(initial.effectiveOAuthClientId(), theme, true);
            oauthSecretField.setFont(theme.fontMono);
            oauthSecretField.setBackground(theme.bgInput);
            oauthSecretField.setForeground(theme.textPrimary);
            oauthSecretField.setCaretColor(theme.textPrimary);
            oauthSecretField.setBorder(theme.inputBorder());
            oauthStatusLabel = new JLabel(OAuthSessionStore.hasUsableSession(type)
                    ? "Active OAuth session ready" : "Not authorized");
            oauthStatusLabel.setFont(theme.fontSmall);
            oauthStatusLabel.setForeground(OAuthSessionStore.hasUsableSession(type) ? theme.statusOk : theme.textMuted);

            JPanel oauthCard = new JPanel(new GridBagLayout());
            oauthCard.setOpaque(false);
            oauthCard.setBorder(theme.cardBorder());
            GridBagConstraints o = baseGbc();
            o.gridx = 0;
            o.gridy = 0;
            o.weightx = 0;
            oauthCard.add(styledLabel("OAuth Client ID:", theme), o);
            o.gridx = 1;
            o.weightx = 1;
            oauthCard.add(oauthClientIdField, o);

            o.gridx = 0;
            o.gridy = 1;
            o.weightx = 0;
            oauthCard.add(styledLabel("Client Secret:", theme), o);
            o.gridx = 1;
            o.weightx = 1;
            oauthCard.add(oauthSecretField, o);

            JPanel oauthBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            oauthBtns.setOpaque(false);
            JButton oauthLoginBtn = theme.stylePrimaryButton(new JButton("Authorize OAuth 2.0 (PKCE)"));
            JButton oauthLogoutBtn = theme.styleSecondaryButton(new JButton("Clear OAuth Session"));
            oauthBtns.add(oauthLoginBtn);
            oauthBtns.add(oauthLogoutBtn);
            oauthBtns.add(oauthStatusLabel);

            o.gridx = 0;
            o.gridy = 2;
            o.gridwidth = 2;
            oauthCard.add(oauthBtns, o);

            modeCardContainer.setOpaque(false);
            modeCardContainer.add(cliCard, ConnectionMode.LOCAL_CLI.name());
            modeCardContainer.add(apiCard, ConnectionMode.REST_API.name());
            modeCardContainer.add(oauthCard, ConnectionMode.OAUTH_BROWSER.name());
            modeCards.show(modeCardContainer, initial.connectionMode.name());

            modeCombo.addActionListener(ev -> {
                ConnectionMode m = (ConnectionMode) modeCombo.getSelectedItem();
                if (m != null) {
                    modeCards.show(modeCardContainer, m.name());
                }
            });

            // Model Discovery & Test Connection bottom block
            modelCombo.setEditable(true);
            modelCombo.setFont(theme.fontMono);
            DefaultComboBoxModel<String> initModels = new DefaultComboBoxModel<>();
            if (!initial.effectiveModelId(type).isBlank()) {
                initModels.addElement(initial.effectiveModelId(type));
            } else {
                initModels.addElement("");
            }
            modelCombo.setModel(initModels);
            modelCombo.setSelectedItem(initial.effectiveModelId(type));

            modelSourceLabel = new JLabel("Click 'Refresh Models' to load live available models from your account.");
            modelSourceLabel.setFont(theme.fontSmall);
            modelSourceLabel.setForeground(theme.textMuted);

            testResultLabel = new JLabel(" ");
            testResultLabel.setFont(theme.fontSmall);
            testResultLabel.setForeground(theme.textSecondary);

            JButton refreshModelsBtn = theme.styleSecondaryButton(new JButton("Refresh Models"));
            JButton testConnBtn = theme.styleSecondaryButton(new JButton("Test Connection"));

            JPanel bottomGrid = new JPanel(new GridBagLayout());
            bottomGrid.setOpaque(false);
            GridBagConstraints b = baseGbc();
            b.gridx = 0;
            b.gridy = 0;
            b.weightx = 0;
            bottomGrid.add(styledLabel("Model ID:", theme), b);

            JPanel modelRow = new JPanel(new BorderLayout(6, 0));
            modelRow.setOpaque(false);
            modelRow.add(modelCombo, BorderLayout.CENTER);
            JPanel modelActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
            modelActions.setOpaque(false);
            modelActions.add(refreshModelsBtn);
            modelActions.add(testConnBtn);
            modelRow.add(modelActions, BorderLayout.EAST);

            b.gridx = 1;
            b.weightx = 1;
            bottomGrid.add(modelRow, b);

            b.gridx = 1;
            b.gridy = 1;
            bottomGrid.add(modelSourceLabel, b);

            b.gridx = 0;
            b.gridy = 2;
            b.gridwidth = 2;
            bottomGrid.add(testResultLabel, b);

            JPanel centerWrap = new JPanel(new BorderLayout(0, 10));
            centerWrap.setOpaque(false);
            centerWrap.add(modeCardContainer, BorderLayout.CENTER);
            centerWrap.add(bottomGrid, BorderLayout.SOUTH);
            panel.add(centerWrap, BorderLayout.CENTER);

            // Wire CLI Login / Logout / OAuth / Refresh Models / Test
            cliLoginBtn.addActionListener(ev -> {
                cliLoginBtn.setEnabled(false);
                testResultLabel.setForeground(theme.textSecondary);
                testResultLabel.setText("Starting official CLI sign-in...");
                String exe = cliExeField.getText().trim();
                Thread t = new Thread(() -> {
                    String msg = CliModelClient.launchOfficialCliLogin(type, exe,
                            note -> SwingUtilities.invokeLater(() -> testResultLabel.setText(note)));
                    SwingUtilities.invokeLater(() -> {
                        refreshCliStatusLabel();
                        testResultLabel.setForeground(msg.toLowerCase(Locale.ROOT).contains("success")
                                ? theme.statusOk : theme.textSecondary);
                        testResultLabel.setText(msg);
                        cliLoginBtn.setEnabled(true);
                    });
                }, "TriModelDesktop-CliLogin");
                t.setDaemon(true);
                t.start();
            });

            cliLogoutBtn.addActionListener(ev -> {
                String msg = CliModelClient.launchOfficialCliLogout(type, cliExeField.getText().trim());
                refreshCliStatusLabel();
                testResultLabel.setForeground(theme.textSecondary);
                testResultLabel.setText(msg);
            });

            oauthLoginBtn.addActionListener(ev -> {
                oauthLoginBtn.setEnabled(false);
                oauthStatusLabel.setText("Waiting for OAuth 2.0 callback...");
                ProviderConfig draft = buildDraftConfig();
                String secret = new String(oauthSecretField.getPassword()).trim();
                Thread t = new Thread(() -> {
                    OAuthPkceService.AuthResult res = new OAuthPkceService().authorizeInBrowser(
                            type, draft, secret.isEmpty() ? SecretStorageService.getOAuthClientSecret(type) : secret,
                            null, s -> {}, () -> false);
                    if (res.success() && res.token() != null) {
                        OAuthSessionStore.saveToken(type, res.token());
                    }
                    SwingUtilities.invokeLater(() -> {
                        oauthStatusLabel.setForeground(res.success() ? theme.statusOk : theme.statusErr);
                        oauthStatusLabel.setText(res.success() ? "Authorized" : res.errorMessage());
                        oauthLoginBtn.setEnabled(true);
                    });
                }, "TriModelDesktop-OAuth");
                t.setDaemon(true);
                t.start();
            });

            oauthLogoutBtn.addActionListener(ev -> {
                OAuthSessionStore.clearSession(type);
                oauthStatusLabel.setForeground(theme.textMuted);
                oauthStatusLabel.setText("Session cleared");
            });

            refreshModelsBtn.addActionListener(ev -> {
                refreshModelsBtn.setEnabled(false);
                modelSourceLabel.setForeground(theme.textSecondary);
                modelSourceLabel.setText("Fetching live models...");
                ProviderConfig draft = buildDraftConfig();
                String draftKey = new String(apiKeyField.getPassword()).trim();
                Thread t = new Thread(() -> {
                    ModelDiscoveryService.DiscoveryResult res = new ModelDiscoveryService()
                            .fetchAvailableModels(type, draft, draftKey.isEmpty() ? null : draftKey, true, () -> false);
                    SwingUtilities.invokeLater(() -> {
                        if (res.success()) {
                            String cur = currentModelText();
                            DefaultComboBoxModel<String> m = new DefaultComboBoxModel<>();
                            for (var dm : res.models()) {
                                m.addElement(dm.id());
                            }
                            modelCombo.setModel(m);
                            if (!cur.isEmpty() && res.containsModelId(cur)) {
                                modelCombo.setSelectedItem(cur);
                            } else if (!res.models().isEmpty()) {
                                modelCombo.setSelectedIndex(0);
                            }
                            modelSourceLabel.setForeground(theme.statusOk);
                            modelSourceLabel.setText("Loaded " + res.models().size() + " model(s) from " + res.source());
                        } else {
                            modelSourceLabel.setForeground(theme.statusErr);
                            modelSourceLabel.setText(res.errorMessage());
                        }
                        refreshModelsBtn.setEnabled(true);
                    });
                }, "TriModelDesktop-Models");
                t.setDaemon(true);
                t.start();
            });

            testConnBtn.addActionListener(ev -> {
                testConnBtn.setEnabled(false);
                testResultLabel.setForeground(theme.textSecondary);
                testResultLabel.setText("Testing live connection...");
                ProviderConfig draft = buildDraftConfig();
                String draftKey = new String(apiKeyField.getPassword()).trim();
                Thread t = new Thread(() -> {
                    ModelClient client = ModelClientFactory.createClient(
                            type, draft, draftKey.isEmpty() ? null : draftKey);
                    ModelResponse resp = client.generate(new ModelRequest(
                            "You are a health check responder.",
                            "Reply with the single word OK.",
                            List.of(),
                            1024,
                            30
                    ), () -> false);
                    SwingUtilities.invokeLater(() -> {
                        if (resp.success()) {
                            testResultLabel.setForeground(theme.statusOk);
                            String mid = resp.modelId().isBlank() ? client.getModelId() : resp.modelId();
                            testResultLabel.setText("Connected to " + mid + " in " + resp.latencyMs() + " ms");
                        } else {
                            testResultLabel.setForeground(theme.statusErr);
                            testResultLabel.setText(resp.errorMessage());
                        }
                        testConnBtn.setEnabled(true);
                    });
                }, "TriModelDesktop-Test");
                t.setDaemon(true);
                t.start();
            });
        }

        private void refreshCliStatusLabel() {
            String exe = cliExeField.getText().trim();
            if (exe.isEmpty()) exe = type.getDefaultCliExecutable();
            boolean installed = CliModelClient.isCliInstalled(type, exe);
            if (installed) {
                cliStatusLabel.setForeground(theme.statusOk);
                cliStatusLabel.setText("Detected '" + exe + "' CLI on local PATH.");
            } else {
                cliStatusLabel.setForeground(theme.statusWarn);
                cliStatusLabel.setText("CLI '" + exe + "' not installed. Install via: " + type.getCliInstallHint());
            }
        }

        private String currentModelText() {
            Object item = modelCombo.getEditor().getItem();
            if (item == null) item = modelCombo.getSelectedItem();
            return item == null ? "" : item.toString().trim();
        }

        ProviderConfig buildDraftConfig() {
            ProviderConfig cfg = ProviderConfig.defaultsFor(type);
            cfg.enabled = enabledCheck.isSelected();
            cfg.connectionMode = (ConnectionMode) modeCombo.getSelectedItem();
            String mid = currentModelText();
            cfg.modelId = "auto".equalsIgnoreCase(mid) ? "" : mid;
            cfg.cliExecutable = cliExeField.getText().trim();
            cfg.cliArgs = cliArgsField.getText().trim();
            cfg.baseUrl = baseUrlField.getText().trim();
            cfg.openAiApiStyle = (OpenAiApiStyle) openAiStyleCombo.getSelectedItem();
            cfg.geminiApiStyle = (GeminiApiStyle) geminiStyleCombo.getSelectedItem();
            cfg.oauthClientId = oauthClientIdField.getText().trim();
            return cfg;
        }

        void applyDetected(EnvironmentAutoDetector.ProviderDetection det) {
            ProviderConfig s = det.suggestedConfig();
            modeCombo.setSelectedItem(s.connectionMode);
            modeCards.show(modeCardContainer, s.connectionMode.name());
            cliExeField.setText(s.effectiveCliExecutable(type));
            cliArgsField.setText(s.effectiveCliArgs(type));
            baseUrlField.setText(s.effectiveBaseUrl(type));
            if (det.discovery() != null && det.discovery().success() && !det.discovery().models().isEmpty()) {
                DefaultComboBoxModel<String> m = new DefaultComboBoxModel<>();
                for (var dm : det.discovery().models()) {
                    m.addElement(dm.id());
                }
                modelCombo.setModel(m);
            }
            if (s.modelId != null && !s.modelId.isBlank()) {
                modelCombo.setSelectedItem(s.modelId);
            }
            refreshCliStatusLabel();
        }

        void commitTo(StudioConfigStore store) {
            store.setProviderConfig(type, buildDraftConfig());
            String newKey = new String(apiKeyField.getPassword()).trim();
            if (!newKey.isEmpty()) {
                SecretStorageService.saveApiKey(type, newKey);
            } else if (clearStoredKey) {
                SecretStorageService.saveApiKey(type, "");
            }
            String newSecret = new String(oauthSecretField.getPassword()).trim();
            if (!newSecret.isEmpty()) {
                SecretStorageService.saveOAuthClientSecret(type, newSecret);
            }
        }
    }

    public static boolean showOrchestrationSettingsDialog(
            Window owner,
            DesktopTheme theme,
            StudioConfigStore configStore
    ) {
        JDialog dialog = new JDialog(owner, "Orchestration Limits & Agent Verification Skills", JDialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);

        JPanel root = new JPanel(new BorderLayout(0, 12));
        root.setBackground(theme.bgSurface);
        root.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));

        JPanel topForm = new JPanel(new GridLayout(1, 3, 12, 0));
        topForm.setOpaque(false);

        JSpinner roundsSpin = new JSpinner(new SpinnerNumberModel(configStore.getMaxReviewRounds(), 1, 4, 1));
        JSpinner timeoutSpin = new JSpinner(new SpinnerNumberModel(configStore.getRequestTimeoutSeconds(), 15, 1800, 15));
        JSpinner tokensSpin = new JSpinner(new SpinnerNumberModel(configStore.getMaxOutputTokens(), 512, 65536, 1024));
        topForm.add(labeledField("Max Review Rounds (1–4)", roundsSpin, theme));
        topForm.add(labeledField("Stage Timeout (seconds)", timeoutSpin, theme));
        topForm.add(labeledField("Max Output Tokens", tokensSpin, theme));
        root.add(topForm, BorderLayout.NORTH);

        JPanel center = new JPanel();
        center.setLayout(new BoxLayout(center, BoxLayout.Y_AXIS));
        center.setOpaque(false);

        JCheckBox crossCritiqueCheck = new JCheckBox(
                "Enable Round-2 Peer Cross-Critique in Parallel Council mode",
                configStore.isCouncilCrossCritique()
        );
        crossCritiqueCheck.setOpaque(false);
        crossCritiqueCheck.setFont(theme.fontSans);
        crossCritiqueCheck.setForeground(theme.textPrimary);
        crossCritiqueCheck.setAlignmentX(Component.LEFT_ALIGNMENT);
        center.add(crossCritiqueCheck);
        center.add(Box.createVerticalStrut(10));

        JLabel skillsHeader = styledLabel("Independent Verification & Anti-Sycophancy Agent Skills:", theme);
        skillsHeader.setAlignmentX(Component.LEFT_ALIGNMENT);
        center.add(skillsHeader);
        center.add(Box.createVerticalStrut(6));

        AgentSkillConfig currentSkills = configStore.getAgentSkills();
        Map<AgentSkill, JCheckBox> skillBoxes = new EnumMap<>(AgentSkill.class);
        JPanel skillsListPanel = new JPanel();
        skillsListPanel.setLayout(new BoxLayout(skillsListPanel, BoxLayout.Y_AXIS));
        skillsListPanel.setBackground(theme.bgElevated);
        skillsListPanel.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));

        for (AgentSkill sk : AgentSkill.values()) {
            JCheckBox cb = new JCheckBox(
                    "<html><b>" + DesktopMarkdownRenderer.escapeHtml(sk.getDisplayName()) + "</b> — "
                            + "<span style='color:" + DesktopTheme.toHex(theme.textMuted) + ";'>"
                            + DesktopMarkdownRenderer.escapeHtml(sk.getDescription()) + "</span></html>",
                    currentSkills.isEnabled(sk)
            );
            cb.setOpaque(false);
            cb.setFont(theme.fontSmall);
            cb.setForeground(theme.textPrimary);
            cb.setBorder(BorderFactory.createEmptyBorder(4, 2, 4, 2));
            skillBoxes.put(sk, cb);
            skillsListPanel.add(cb);
        }
        JScrollPane skillsScroll = new JScrollPane(skillsListPanel);
        skillsScroll.setBorder(BorderFactory.createLineBorder(theme.borderSubtle, 1));
        skillsScroll.setPreferredSize(new Dimension(620, 220));
        skillsScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        center.add(skillsScroll);
        center.add(Box.createVerticalStrut(10));

        JLabel customHeader = styledLabel("Global Project / Coding Instructions (appended to all models):", theme);
        customHeader.setAlignmentX(Component.LEFT_ALIGNMENT);
        center.add(customHeader);
        center.add(Box.createVerticalStrut(4));

        JTextArea customArea = new JTextArea(configStore.getCustomSystemInstructions(), 4, 50);
        customArea.setFont(theme.fontSans);
        customArea.setLineWrap(true);
        customArea.setWrapStyleWord(true);
        customArea.setBackground(theme.bgInput);
        customArea.setForeground(theme.textPrimary);
        customArea.setCaretColor(theme.textPrimary);
        customArea.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        JScrollPane customScroll = new JScrollPane(customArea);
        customScroll.setBorder(BorderFactory.createLineBorder(theme.borderDefault, 1));
        customScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        center.add(customScroll);

        root.add(center, BorderLayout.CENTER);

        final boolean[] saved = {false};
        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        footer.setOpaque(false);
        JButton cancelBtn = theme.styleSecondaryButton(new JButton("Cancel"));
        JButton saveBtn = theme.stylePrimaryButton(new JButton("Save Settings"));
        cancelBtn.addActionListener(e -> dialog.dispose());
        saveBtn.addActionListener(e -> {
            configStore.setMaxReviewRounds(((Number) roundsSpin.getValue()).intValue());
            configStore.setRequestTimeoutSeconds(((Number) timeoutSpin.getValue()).intValue());
            configStore.setMaxOutputTokens(((Number) tokensSpin.getValue()).intValue());
            configStore.setCouncilCrossCritique(crossCritiqueCheck.isSelected());
            configStore.setCustomSystemInstructions(customArea.getText());

            AgentSkillConfig updated = new AgentSkillConfig();
            updated.noBlindAgreement = skillBoxes.get(AgentSkill.NO_BLIND_AGREEMENT).isSelected();
            updated.topicByTopicAudit = skillBoxes.get(AgentSkill.TOPIC_BY_TOPIC_AUDIT).isSelected();
            updated.detailPrecision = skillBoxes.get(AgentSkill.DETAIL_PRECISION).isSelected();
            updated.anonymizedBlindReview = skillBoxes.get(AgentSkill.ANONYMIZED_BLIND_REVIEW).isSelected();
            updated.devilsAdvocate = skillBoxes.get(AgentSkill.DEVILS_ADVOCATE).isSelected();
            updated.surgicalMinimalDiff = skillBoxes.get(AgentSkill.SURGICAL_MINIMAL_DIFF).isSelected();
            updated.securityThreatGuard = skillBoxes.get(AgentSkill.SECURITY_THREAT_GUARD).isSelected();
            updated.regressionTestProof = skillBoxes.get(AgentSkill.REGRESSION_TEST_PROOF).isSelected();
            configStore.setAgentSkills(updated);

            configStore.saveToDisk();
            saved[0] = true;
            dialog.dispose();
        });
        footer.add(cancelBtn);
        footer.add(saveBtn);
        root.add(footer, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
        return saved[0];
    }

    public static List<String> showWorkspaceFilePickerDialog(
            Window owner,
            DesktopTheme theme,
            StudioWorkspaceService workspaceService,
            String workspaceRoot,
            List<String> currentlyAttached
    ) {
        JDialog dialog = new JDialog(owner, "Attach Workspace Files", JDialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);

        List<StudioWorkspaceService.WorkspaceFileEntry> allFiles =
                workspaceService.listWorkspaceFiles(workspaceRoot, 500);
        Set<String> selected = new LinkedHashSet<>(currentlyAttached == null ? List.of() : currentlyAttached);

        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(theme.bgSurface);
        root.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));

        JTextField filterField = styledTextField("", theme, true);
        filterField.setToolTipText("Filter workspace files by path or filename...");
        JPanel top = new JPanel(new BorderLayout(8, 4));
        top.setOpaque(false);
        top.add(styledLabel("Filter files in " + workspaceRoot + ":", theme), BorderLayout.NORTH);
        top.add(filterField, BorderLayout.CENTER);
        root.add(top, BorderLayout.NORTH);

        JPanel listPanel = new JPanel();
        listPanel.setLayout(new BoxLayout(listPanel, BoxLayout.Y_AXIS));
        listPanel.setBackground(theme.bgInput);

        JLabel countLabel = new JLabel();
        countLabel.setFont(theme.fontSmall);
        countLabel.setForeground(theme.textMuted);

        Runnable rebuildList = () -> {
            String q = filterField.getText().trim().toLowerCase(Locale.ROOT);
            listPanel.removeAll();
            for (var f : allFiles) {
                if (!q.isEmpty() && !f.relativePath().toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                double kb = Math.max(0.1, f.sizeBytes() / 1024.0);
                JCheckBox cb = new JCheckBox(
                        String.format("%s   (%.1f KB)", f.relativePath(), kb),
                        selected.contains(f.relativePath())
                );
                cb.setOpaque(false);
                cb.setFont(theme.fontMonoSmall);
                cb.setForeground(theme.textPrimary);
                cb.setBorder(BorderFactory.createEmptyBorder(3, 6, 3, 6));
                cb.addActionListener(ev -> {
                    if (cb.isSelected()) selected.add(f.relativePath());
                    else selected.remove(f.relativePath());
                    countLabel.setText(selected.size() + " file(s) selected");
                });
                listPanel.add(cb);
            }
            countLabel.setText(selected.size() + " file(s) selected");
            listPanel.revalidate();
            listPanel.repaint();
        };
        rebuildList.run();

        filterField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) { rebuildList.run(); }

            @Override
            public void removeUpdate(DocumentEvent e) { rebuildList.run(); }

            @Override
            public void changedUpdate(DocumentEvent e) { rebuildList.run(); }
        });

        JScrollPane scroll = new JScrollPane(listPanel);
        scroll.setBorder(BorderFactory.createLineBorder(theme.borderDefault, 1));
        scroll.setPreferredSize(new Dimension(560, 320));
        root.add(scroll, BorderLayout.CENTER);

        final java.util.concurrent.atomic.AtomicReference<List<String>> result =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        JPanel footer = new JPanel(new BorderLayout());
        footer.setOpaque(false);
        footer.add(countLabel, BorderLayout.WEST);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btns.setOpaque(false);
        JButton cancelBtn = theme.styleSecondaryButton(new JButton("Cancel"));
        JButton attachBtn = theme.stylePrimaryButton(new JButton("Attach Selected"));
        cancelBtn.addActionListener(e -> dialog.dispose());
        attachBtn.addActionListener(e -> {
            result.set(new ArrayList<>(selected));
            dialog.dispose();
        });
        btns.add(cancelBtn);
        btns.add(attachBtn);
        footer.add(btns, BorderLayout.EAST);
        root.add(footer, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
        return result.get();
    }

    public static ContextAttachment showPasteSnippetDialog(Window owner, DesktopTheme theme, int nextIndex) {
        JDialog dialog = new JDialog(owner, "Attach Code or Traceback Snippet", JDialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);

        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(theme.bgSurface);
        root.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));

        JTextField nameField = styledTextField("snippet-" + nextIndex + ".py", theme, true);
        root.add(labeledField("Filename / Label:", nameField, theme), BorderLayout.NORTH);

        JTextArea codeArea = new JTextArea(12, 56);
        codeArea.setFont(theme.fontMono);
        codeArea.setBackground(theme.bgInput);
        codeArea.setForeground(theme.textPrimary);
        codeArea.setCaretColor(theme.textPrimary);
        codeArea.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        JScrollPane scroll = new JScrollPane(codeArea);
        scroll.setBorder(BorderFactory.createLineBorder(theme.borderDefault, 1));
        root.add(scroll, BorderLayout.CENTER);

        final ContextAttachment[] created = {null};
        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        footer.setOpaque(false);
        JButton cancelBtn = theme.styleSecondaryButton(new JButton("Cancel"));
        JButton okBtn = theme.stylePrimaryButton(new JButton("Attach Snippet"));
        cancelBtn.addActionListener(e -> dialog.dispose());
        okBtn.addActionListener(e -> {
            String code = codeArea.getText();
            if (code != null && !code.isBlank()) {
                String label = nameField.getText().trim();
                if (label.isEmpty()) label = "snippet-" + nextIndex + ".txt";
                created[0] = new ContextAttachment(label, "", code, false, 0, 0, List.of());
            }
            dialog.dispose();
        });
        footer.add(cancelBtn);
        footer.add(okBtn);
        root.add(footer, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
        return created[0];
    }

    /**
     * Native desktop modal dialog to connect, browse, test, mount, or unmount remote SSH directories.
     *
     * @return {@code true} if the active SSH mount state changed (mounted or unmounted)
     */
    public static boolean showSshMountDialog(
            Window owner,
            DesktopTheme theme,
            StudioConfigStore configStore,
            SshMountService sshMountService
    ) {
        JDialog dialog = new JDialog(owner, "Mount Remote Directory via SSH", JDialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);

        JPanel root = new JPanel(new BorderLayout(0, 12));
        root.setBackground(theme.bgSurface);
        root.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));

        // Top active mount banner
        SshMountService.ActiveSshMount currentMount = sshMountService.getActiveMount();
        JLabel bannerLbl = new JLabel();
        bannerLbl.setFont(theme.fontSmall);
        if (currentMount != null) {
            String modeDesc = currentMount.effectiveMode() == SshMountService.MountMode.SSHFS_FUSE
                    ? "Native SSHFS FUSE"
                    : "OpenSSH Mirror & Write-Through Sync (" + currentMount.syncedFileCount() + " files)";
            bannerLbl.setForeground(theme.statusOk);
            bannerLbl.setText("Active SSH Mount: " + currentMount.displayBadge() + "  [" + modeDesc + "]");
        } else {
            bannerLbl.setForeground(theme.textSecondary);
            bannerLbl.setText("Mount a remote directory over SSH to analyze, orchestrate, diff, apply, and undo code natively.");
        }
        root.add(bannerLbl, BorderLayout.NORTH);

        // Form fields
        final String newEntrySentinel = "+ New SSH Connection";
        JComboBox<Object> savedCombo = new JComboBox<>();
        savedCombo.setFont(theme.fontSans);
        JButton saveProfileBtn = theme.styleCompactButton(new JButton("Save Bookmark"));
        JButton deleteProfileBtn = theme.styleCompactButton(new JButton("Delete"));

        JTextField labelField = styledTextField("", theme, false);
        labelField.setToolTipText("Optional friendly bookmark name (e.g. Production Backend)");

        JTextField hostField = styledTextField("", theme, true);
        hostField.setToolTipText("Hostname, IP address, or ~/.ssh/config Host alias");

        JSpinner portSpin = new JSpinner(new SpinnerNumberModel(22, 1, 65535, 1));
        portSpin.setFont(theme.fontMono);
        JSpinner.NumberEditor portEditor = new JSpinner.NumberEditor(portSpin, "#");
        portSpin.setEditor(portEditor);

        JTextField userField = styledTextField(System.getProperty("user.name", ""), theme, true);
        userField.setToolTipText("SSH username (leave blank to use ~/.ssh/config User)");

        JTextField remotePathField = styledTextField("~", theme, true);
        remotePathField.setToolTipText("Remote project directory (e.g. /srv/app or ~/projects/my-repo)");
        JButton browseRemoteBtn = theme.styleSecondaryButton(new JButton("Browse Remote..."));

        JTextField keyFileField = styledTextField("", theme, true);
        keyFileField.setToolTipText("Optional private key path (e.g. ~/.ssh/id_ed25519). Leave blank for SSH agent / default keys.");
        JButton chooseKeyBtn = theme.styleCompactButton(new JButton("Choose Key..."));

        JPasswordField secretField = new JPasswordField();
        secretField.setFont(theme.fontMono);
        secretField.setBackground(theme.bgInput);
        secretField.setForeground(theme.textPrimary);
        secretField.setCaretColor(theme.textPrimary);
        secretField.setBorder(theme.inputBorder());
        secretField.setToolTipText("Optional SSH password or key passphrase (kept in memory for this session only; never saved to disk)");

        JTextField jumpHostField = styledTextField("", theme, true);
        jumpHostField.setToolTipText("Optional ProxyJump / bastion host (-J user@bastion:22)");

        JComboBox<SshMountService.MountMode> mountModeCombo = new JComboBox<>(SshMountService.MountMode.values());
        mountModeCombo.setFont(theme.fontSans);

        JCheckBox strictHostCheck = new JCheckBox("Strict known_hosts verification (disable accept-new)", false);
        strictHostCheck.setOpaque(false);
        strictHostCheck.setFont(theme.fontSmall);
        strictHostCheck.setForeground(theme.textSecondary);

        JCheckBox rememberProfileCheck = new JCheckBox("Save connection bookmark (passwords/passphrases are never saved to disk)", true);
        rememberProfileCheck.setOpaque(false);
        rememberProfileCheck.setFont(theme.fontSmall);
        rememberProfileCheck.setForeground(theme.textSecondary);

        final String[] editingProfileId = {""};
        final boolean[] populatingCombo = {false};

        java.util.function.Supplier<SshMountService.SshMountProfile> buildDraftProfile = () -> {
            SshMountService.SshMountProfile p = new SshMountService.SshMountProfile();
            p.id = editingProfileId[0];
            p.label = labelField.getText().trim();
            p.host = hostField.getText().trim();
            p.port = ((Number) portSpin.getValue()).intValue();
            p.user = userField.getText().trim();
            p.remotePath = remotePathField.getText().trim();
            p.identityFile = keyFileField.getText().trim();
            p.jumpHost = jumpHostField.getText().trim();
            p.strictHostKeyChecking = strictHostCheck.isSelected();
            SshMountService.MountMode mm = (SshMountService.MountMode) mountModeCombo.getSelectedItem();
            p.mountMode = mm == null ? SshMountService.MountMode.AUTO : mm;
            return p;
        };

        java.util.function.Consumer<SshMountService.SshMountProfile> loadProfileIntoFields = p -> {
            if (p == null) {
                editingProfileId[0] = "";
                labelField.setText("");
                hostField.setText("");
                portSpin.setValue(22);
                userField.setText(System.getProperty("user.name", ""));
                remotePathField.setText("~");
                keyFileField.setText("");
                jumpHostField.setText("");
                strictHostCheck.setSelected(false);
                mountModeCombo.setSelectedItem(SshMountService.MountMode.AUTO);
                deleteProfileBtn.setEnabled(false);
            } else {
                editingProfileId[0] = p.id == null ? "" : p.id;
                labelField.setText(p.label == null ? "" : p.label);
                hostField.setText(p.host == null ? "" : p.host);
                portSpin.setValue(p.port >= 1 && p.port <= 65535 ? p.port : 22);
                userField.setText(p.user == null ? "" : p.user);
                remotePathField.setText(p.remotePath == null || p.remotePath.isBlank() ? "~" : p.remotePath);
                keyFileField.setText(p.identityFile == null ? "" : p.identityFile);
                jumpHostField.setText(p.jumpHost == null ? "" : p.jumpHost);
                strictHostCheck.setSelected(p.strictHostKeyChecking);
                mountModeCombo.setSelectedItem(p.mountMode == null ? SshMountService.MountMode.AUTO : p.mountMode);
                deleteProfileBtn.setEnabled(p.id != null && !p.id.isBlank());
            }
        };

        Runnable reloadSavedCombo = () -> {
            populatingCombo[0] = true;
            try {
                DefaultComboBoxModel<Object> model = new DefaultComboBoxModel<>();
                model.addElement(newEntrySentinel);
                SshMountService.SshMountProfile match = null;
                for (SshMountService.SshMountProfile sp : configStore.getSshProfiles()) {
                    model.addElement(sp);
                    if (!editingProfileId[0].isBlank() && editingProfileId[0].equals(sp.id)) {
                        match = sp;
                    }
                }
                savedCombo.setModel(model);
                if (match != null) {
                    savedCombo.setSelectedItem(match);
                    deleteProfileBtn.setEnabled(true);
                } else {
                    savedCombo.setSelectedIndex(0);
                    deleteProfileBtn.setEnabled(false);
                }
            } finally {
                populatingCombo[0] = false;
            }
        };

        // Pre-populate from active mount or first saved profile
        List<SshMountService.SshMountProfile> existingProfiles = configStore.getSshProfiles();
        if (currentMount != null && currentMount.profile() != null) {
            loadProfileIntoFields.accept(currentMount.profile());
        } else if (!existingProfiles.isEmpty()) {
            loadProfileIntoFields.accept(existingProfiles.get(0));
        } else {
            loadProfileIntoFields.accept(null);
        }
        reloadSavedCombo.run();

        savedCombo.addActionListener(e -> {
            if (populatingCombo[0]) return;
            Object sel = savedCombo.getSelectedItem();
            if (sel instanceof SshMountService.SshMountProfile p) {
                loadProfileIntoFields.accept(p);
            } else {
                loadProfileIntoFields.accept(null);
            }
        });

        // Build GridBag form
        JPanel form = new JPanel(new GridBagLayout());
        form.setOpaque(false);
        form.setBorder(theme.cardBorder());
        GridBagConstraints g = baseGbc();

        // Row 0: Saved Bookmarks
        g.gridx = 0;
        g.gridy = 0;
        g.weightx = 0;
        form.add(styledLabel("Saved Connections:", theme), g);

        JPanel savedRow = new JPanel(new BorderLayout(6, 0));
        savedRow.setOpaque(false);
        savedRow.add(savedCombo, BorderLayout.CENTER);
        JPanel savedBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        savedBtns.setOpaque(false);
        savedBtns.add(saveProfileBtn);
        savedBtns.add(deleteProfileBtn);
        savedRow.add(savedBtns, BorderLayout.EAST);
        g.gridx = 1;
        g.weightx = 1;
        form.add(savedRow, g);

        // Row 1: Bookmark Label
        g.gridx = 0;
        g.gridy = 1;
        g.weightx = 0;
        form.add(styledLabel("Bookmark Name:", theme), g);
        g.gridx = 1;
        g.weightx = 1;
        form.add(labelField, g);

        // Row 2: Host + Port
        g.gridx = 0;
        g.gridy = 2;
        g.weightx = 0;
        form.add(styledLabel("SSH Host / Alias:", theme), g);

        JPanel hostPortRow = new JPanel(new BorderLayout(8, 0));
        hostPortRow.setOpaque(false);
        hostPortRow.add(hostField, BorderLayout.CENTER);
        JPanel portBox = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        portBox.setOpaque(false);
        portBox.add(styledLabel("Port:", theme));
        portSpin.setPreferredSize(new Dimension(78, 28));
        portBox.add(portSpin);
        hostPortRow.add(portBox, BorderLayout.EAST);
        g.gridx = 1;
        g.weightx = 1;
        form.add(hostPortRow, g);

        // Row 3: Username
        g.gridx = 0;
        g.gridy = 3;
        g.weightx = 0;
        form.add(styledLabel("Username:", theme), g);
        g.gridx = 1;
        g.weightx = 1;
        form.add(userField, g);

        // Row 4: Remote Directory + Browse Remote...
        g.gridx = 0;
        g.gridy = 4;
        g.weightx = 0;
        form.add(styledLabel("Remote Directory:", theme), g);

        JPanel remoteRow = new JPanel(new BorderLayout(6, 0));
        remoteRow.setOpaque(false);
        remoteRow.add(remotePathField, BorderLayout.CENTER);
        remoteRow.add(browseRemoteBtn, BorderLayout.EAST);
        g.gridx = 1;
        g.weightx = 1;
        form.add(remoteRow, g);

        // Row 5: Identity File + Choose Key...
        g.gridx = 0;
        g.gridy = 5;
        g.weightx = 0;
        form.add(styledLabel("SSH Private Key:", theme), g);

        JPanel keyRow = new JPanel(new BorderLayout(6, 0));
        keyRow.setOpaque(false);
        keyRow.add(keyFileField, BorderLayout.CENTER);
        keyRow.add(chooseKeyBtn, BorderLayout.EAST);
        g.gridx = 1;
        g.weightx = 1;
        form.add(keyRow, g);

        // Row 6: Session Password / Passphrase (RAM-only)
        g.gridx = 0;
        g.gridy = 6;
        g.weightx = 0;
        form.add(styledLabel("Password / Passphrase:", theme), g);
        g.gridx = 1;
        g.weightx = 1;
        form.add(secretField, g);

        // Row 7: Jump Host (-J)
        g.gridx = 0;
        g.gridy = 7;
        g.weightx = 0;
        form.add(styledLabel("Jump Host (-J, opt.):", theme), g);
        g.gridx = 1;
        g.weightx = 1;
        form.add(jumpHostField, g);

        // Row 8: Mount Mode
        g.gridx = 0;
        g.gridy = 8;
        g.weightx = 0;
        form.add(styledLabel("Mount Engine:", theme), g);
        g.gridx = 1;
        g.weightx = 1;
        form.add(mountModeCombo, g);

        // Row 9 & 10: Checkboxes
        g.gridx = 1;
        g.gridy = 9;
        form.add(strictHostCheck, g);
        g.gridy = 10;
        form.add(rememberProfileCheck, g);

        root.add(form, BorderLayout.CENTER);

        // Footer with live status label + buttons
        JLabel statusLbl = new JLabel(SshMountService.isSshfsInstalled()
                ? "OpenSSH + SSHFS detected on this machine."
                : "OpenSSH detected — zero-FUSE Mirror & Write-Through Sync ready.");
        statusLbl.setFont(theme.fontSmall);
        statusLbl.setForeground(theme.textMuted);

        JButton testBtn = theme.styleSecondaryButton(new JButton("Test SSH"));
        JButton unmountBtn = theme.styleSecondaryButton(new JButton("Unmount Current"));
        unmountBtn.setEnabled(currentMount != null);
        JButton cancelBtn = theme.styleSecondaryButton(new JButton("Cancel"));
        JButton mountBtn = theme.stylePrimaryButton(new JButton("Mount Remote Folder"));

        final boolean[] stateChanged = {false};
        final boolean[] isBusy = {false};
        final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.atomic.AtomicBoolean> activeOpCancelRef =
                new java.util.concurrent.atomic.AtomicReference<>(null);

        java.util.function.Consumer<Boolean> setBusy = busy -> {
            isBusy[0] = busy;
            testBtn.setEnabled(!busy);
            mountBtn.setEnabled(!busy);
            browseRemoteBtn.setEnabled(!busy);
            saveProfileBtn.setEnabled(!busy);
            unmountBtn.setEnabled(!busy && sshMountService.getActiveMount() != null);
            cancelBtn.setText(busy ? "Stop" : "Cancel");
            if (!busy) {
                activeOpCancelRef.set(null);
            }
        };

        dialog.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e) {
                java.util.concurrent.atomic.AtomicBoolean c = activeOpCancelRef.get();
                if (c != null) {
                    c.set(true);
                }
            }

            @Override
            public void windowClosed(java.awt.event.WindowEvent e) {
                java.util.concurrent.atomic.AtomicBoolean c = activeOpCancelRef.get();
                if (c != null) {
                    c.set(true);
                }
            }
        });

        chooseKeyBtn.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setDialogTitle("Select SSH Private Key File");
            chooser.setFileHidingEnabled(false);
            File sshDir = new File(System.getProperty("user.home", "."), ".ssh");
            if (sshDir.isDirectory()) {
                chooser.setCurrentDirectory(sshDir);
            }
            if (chooser.showOpenDialog(dialog) == JFileChooser.APPROVE_OPTION && chooser.getSelectedFile() != null) {
                keyFileField.setText(chooser.getSelectedFile().getAbsolutePath());
            }
        });

        saveProfileBtn.addActionListener(e -> {
            SshMountService.SshMountProfile draft = buildDraftProfile.get();
            String err = SshMountService.validateProfile(draft);
            if (err != null) {
                statusLbl.setForeground(theme.statusErr);
                statusLbl.setText(err);
                return;
            }
            SshMountService.SshMountProfile saved = configStore.upsertSshProfile(draft);
            editingProfileId[0] = saved.id;
            reloadSavedCombo.run();
            statusLbl.setForeground(theme.statusOk);
            statusLbl.setText("Saved SSH bookmark: " + saved.effectiveLabel());
        });

        deleteProfileBtn.addActionListener(e -> {
            if (!editingProfileId[0].isBlank() && configStore.deleteSshProfile(editingProfileId[0])) {
                loadProfileIntoFields.accept(null);
                reloadSavedCombo.run();
                statusLbl.setForeground(theme.textSecondary);
                statusLbl.setText("Deleted saved SSH bookmark.");
            }
        });

        browseRemoteBtn.addActionListener(e -> {
            SshMountService.SshMountProfile draft = buildDraftProfile.get();
            if (draft.remotePath == null || draft.remotePath.isBlank()) {
                draft.remotePath = "~";
            }
            String err = SshMountService.validateProfile(draft);
            if (err != null) {
                statusLbl.setForeground(theme.statusErr);
                statusLbl.setText(err);
                return;
            }
            String secret = new String(secretField.getPassword());
            String pickedRemote = showRemoteFolderBrowserDialog(dialog, theme, sshMountService, draft, secret);
            if (pickedRemote != null && !pickedRemote.isBlank()) {
                remotePathField.setText(pickedRemote);
                statusLbl.setForeground(theme.statusOk);
                statusLbl.setText("Selected remote directory: " + pickedRemote);
            }
        });

        testBtn.addActionListener(e -> {
            SshMountService.SshMountProfile draft = buildDraftProfile.get();
            String secret = new String(secretField.getPassword());
            java.util.concurrent.atomic.AtomicBoolean opCancel = new java.util.concurrent.atomic.AtomicBoolean(false);
            activeOpCancelRef.set(opCancel);
            setBusy.accept(true);
            statusLbl.setForeground(theme.textSecondary);
            statusLbl.setText("Testing SSH connection to " + draft.userAtHost() + "...");
            Thread worker = new Thread(() -> {
                SshMountService.SshTestResult res = sshMountService.testConnection(draft, secret, opCancel::get);
                SwingUtilities.invokeLater(() -> {
                    statusLbl.setForeground(res.success() ? theme.statusOk : (opCancel.get() ? theme.textMuted : theme.statusErr));
                    statusLbl.setText(res.message());
                    setBusy.accept(false);
                });
            }, "TriModelDesktop-SshTest");
            worker.setDaemon(true);
            worker.start();
        });

        unmountBtn.addActionListener(e -> {
            String msg = sshMountService.unmountCurrent();
            stateChanged[0] = true;
            statusLbl.setForeground(theme.statusOk);
            statusLbl.setText(msg);
            dialog.dispose();
        });

        cancelBtn.addActionListener(e -> {
            java.util.concurrent.atomic.AtomicBoolean runningCancel = activeOpCancelRef.get();
            if (isBusy[0] && runningCancel != null) {
                runningCancel.set(true);
                statusLbl.setForeground(theme.textMuted);
                statusLbl.setText("Stopping SSH operation...");
                return;
            }
            dialog.dispose();
        });

        mountBtn.addActionListener(e -> {
            SshMountService.SshMountProfile draft = buildDraftProfile.get();
            String err = SshMountService.validateProfile(draft);
            if (err != null) {
                statusLbl.setForeground(theme.statusErr);
                statusLbl.setText(err);
                return;
            }
            String secret = new String(secretField.getPassword());
            boolean remember = rememberProfileCheck.isSelected();
            java.util.concurrent.atomic.AtomicBoolean opCancel = new java.util.concurrent.atomic.AtomicBoolean(false);
            activeOpCancelRef.set(opCancel);
            setBusy.accept(true);
            statusLbl.setForeground(theme.textSecondary);
            statusLbl.setText("Connecting to " + draft.userAtHost() + "...");

            Thread worker = new Thread(() -> {
                SshMountService.MountOutcome outcome = sshMountService.mount(
                        draft,
                        secret,
                        note -> SwingUtilities.invokeLater(() -> {
                            if (!opCancel.get()) {
                                statusLbl.setForeground(theme.textSecondary);
                                statusLbl.setText(note);
                            }
                        }),
                        opCancel::get
                );
                SwingUtilities.invokeLater(() -> {
                    if (outcome.success()) {
                        if (remember) {
                            configStore.upsertSshProfile(draft);
                        }
                        stateChanged[0] = true;
                        setBusy.accept(false);
                        dialog.dispose();
                    } else {
                        statusLbl.setForeground(opCancel.get() ? theme.textMuted : theme.statusErr);
                        statusLbl.setText(outcome.message());
                        setBusy.accept(false);
                    }
                });
            }, "TriModelDesktop-SshMount");
            worker.setDaemon(true);
            worker.start();
        });

        JPanel footer = new JPanel(new BorderLayout(10, 6));
        footer.setOpaque(false);
        footer.add(statusLbl, BorderLayout.NORTH);

        JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btnRow.setOpaque(false);
        btnRow.add(testBtn);
        btnRow.add(unmountBtn);
        btnRow.add(cancelBtn);
        btnRow.add(mountBtn);
        footer.add(btnRow, BorderLayout.SOUTH);
        root.add(footer, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.setMinimumSize(new Dimension(680, 520));
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
        return stateChanged[0];
    }

    private static String showRemoteFolderBrowserDialog(
            Window owner,
            DesktopTheme theme,
            SshMountService sshMountService,
            SshMountService.SshMountProfile baseProfile,
            String sessionSecret
    ) {
        JDialog browser = new JDialog(owner, "Browse Remote SSH Directories — " + baseProfile.userAtHost(), JDialog.ModalityType.APPLICATION_MODAL);
        browser.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);

        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(theme.bgSurface);
        root.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

        JTextField pathBar = styledTextField(baseProfile.remotePath, theme, true);
        JButton goBtn = theme.styleCompactButton(new JButton("Go"));
        JButton upBtn = theme.styleCompactButton(new JButton("↑ Parent"));
        upBtn.setEnabled(false);

        JPanel navRow = new JPanel(new BorderLayout(6, 0));
        navRow.setOpaque(false);
        navRow.add(upBtn, BorderLayout.WEST);
        navRow.add(pathBar, BorderLayout.CENTER);
        navRow.add(goBtn, BorderLayout.EAST);
        root.add(navRow, BorderLayout.NORTH);

        DefaultListModel<StudioWorkspaceService.DirectoryEntry> listModel = new DefaultListModel<>();
        JList<StudioWorkspaceService.DirectoryEntry> dirList = new JList<>(listModel);
        dirList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        dirList.setBackground(theme.bgInput);
        dirList.setForeground(theme.textPrimary);
        dirList.setFont(theme.fontMono);
        dirList.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object val, int idx, boolean sel, boolean foc) {
                JLabel lbl = (JLabel) super.getListCellRendererComponent(list, val, idx, sel, foc);
                lbl.setBorder(BorderFactory.createEmptyBorder(5, 8, 5, 8));
                lbl.setBackground(sel ? theme.accentPrimarySoft : theme.bgInput);
                lbl.setForeground(theme.textPrimary);
                if (val instanceof StudioWorkspaceService.DirectoryEntry d) {
                    String badge = d.isRepoRoot()
                            ? "  <span style='color:" + DesktopTheme.toHex(theme.statusOk) + ";'>[repo]</span>"
                            : "";
                    lbl.setText("<html><span style='font-family:monospace;'>📁 "
                            + DesktopMarkdownRenderer.escapeHtml(d.name()) + "/</span>" + badge + "</html>");
                }
                return lbl;
            }
        });

        JScrollPane scroll = new JScrollPane(dirList);
        scroll.setBorder(BorderFactory.createLineBorder(theme.borderDefault, 1));
        scroll.setPreferredSize(new Dimension(540, 310));
        root.add(scroll, BorderLayout.CENTER);

        JLabel infoLbl = new JLabel("Connecting to " + baseProfile.userAtHost() + "...");
        infoLbl.setFont(theme.fontSmall);
        infoLbl.setForeground(theme.textSecondary);

        final String[] currentResolved = {""};
        final String[] parentResolved = {""};
        final String[] chosenPath = {null};
        final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.atomic.AtomicBoolean> browseCancelRef =
                new java.util.concurrent.atomic.AtomicReference<>(null);

        browser.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e) {
                java.util.concurrent.atomic.AtomicBoolean c = browseCancelRef.get();
                if (c != null) c.set(true);
            }

            @Override
            public void windowClosed(java.awt.event.WindowEvent e) {
                java.util.concurrent.atomic.AtomicBoolean c = browseCancelRef.get();
                if (c != null) c.set(true);
            }
        });

        JButton cancelBtn = theme.styleSecondaryButton(new JButton("Cancel"));
        JButton selectBtn = theme.stylePrimaryButton(new JButton("Select This Folder"));
        selectBtn.setEnabled(false);

        java.util.function.Consumer<String> navigateTo = targetDir -> {
            java.util.concurrent.atomic.AtomicBoolean prev = browseCancelRef.get();
            if (prev != null) prev.set(true);
            java.util.concurrent.atomic.AtomicBoolean opCancel = new java.util.concurrent.atomic.AtomicBoolean(false);
            browseCancelRef.set(opCancel);

            upBtn.setEnabled(false);
            goBtn.setEnabled(false);
            selectBtn.setEnabled(false);
            infoLbl.setForeground(theme.textSecondary);
            infoLbl.setText("Listing " + targetDir + " on " + baseProfile.userAtHost() + "...");
            Thread t = new Thread(() -> {
                SshMountService.RemoteBrowseResult res =
                        sshMountService.browseRemoteDirectories(baseProfile, sessionSecret, targetDir, opCancel::get);
                SwingUtilities.invokeLater(() -> {
                    if (opCancel.get()) {
                        return;
                    }
                    goBtn.setEnabled(true);
                    if (res.error() != null && !res.error().isBlank()) {
                        infoLbl.setForeground(theme.statusErr);
                        infoLbl.setText(res.error());
                        upBtn.setEnabled(!parentResolved[0].isBlank());
                        selectBtn.setEnabled(!currentResolved[0].isBlank());
                        return;
                    }
                    currentResolved[0] = res.currentPath();
                    parentResolved[0] = res.parentPath() == null ? "" : res.parentPath();
                    pathBar.setText(res.currentPath());
                    listModel.clear();
                    for (StudioWorkspaceService.DirectoryEntry d : res.directories()) {
                        listModel.addElement(d);
                    }
                    upBtn.setEnabled(!parentResolved[0].isBlank());
                    selectBtn.setEnabled(!currentResolved[0].isBlank());
                    infoLbl.setForeground(theme.textMuted);
                    infoLbl.setText(res.directories().size() + " subfolder(s) — double-click a folder to open, or click Select This Folder.");
                });
            }, "TriModelDesktop-SshBrowse");
            t.setDaemon(true);
            t.start();
        };

        goBtn.addActionListener(e -> navigateTo.accept(pathBar.getText().trim()));
        pathBar.addActionListener(e -> navigateTo.accept(pathBar.getText().trim()));
        upBtn.addActionListener(e -> {
            if (!parentResolved[0].isBlank()) {
                navigateTo.accept(parentResolved[0]);
            }
        });

        dirList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    StudioWorkspaceService.DirectoryEntry sel = dirList.getSelectedValue();
                    if (sel != null) {
                        navigateTo.accept(sel.path());
                    }
                }
            }
        });

        cancelBtn.addActionListener(e -> {
            java.util.concurrent.atomic.AtomicBoolean c = browseCancelRef.get();
            if (c != null) c.set(true);
            browser.dispose();
        });
        selectBtn.addActionListener(e -> {
            java.util.concurrent.atomic.AtomicBoolean c = browseCancelRef.get();
            if (c != null) c.set(true);
            StudioWorkspaceService.DirectoryEntry sel = dirList.getSelectedValue();
            if (sel != null && !sel.path().isBlank()) {
                chosenPath[0] = sel.path();
            } else if (!currentResolved[0].isBlank()) {
                chosenPath[0] = currentResolved[0];
            } else {
                chosenPath[0] = pathBar.getText().trim();
            }
            browser.dispose();
        });

        JPanel footer = new JPanel(new BorderLayout(8, 6));
        footer.setOpaque(false);
        footer.add(infoLbl, BorderLayout.NORTH);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btns.setOpaque(false);
        btns.add(cancelBtn);
        btns.add(selectBtn);
        footer.add(btns, BorderLayout.SOUTH);
        root.add(footer, BorderLayout.SOUTH);

        browser.setContentPane(root);
        browser.pack();
        browser.setLocationRelativeTo(owner);
        SwingUtilities.invokeLater(() -> navigateTo.accept(pathBar.getText().trim()));
        browser.setVisible(true);
        return chosenPath[0];
    }

    private static JLabel styledLabel(String text, DesktopTheme theme) {
        JLabel l = new JLabel(text);
        l.setFont(theme.fontSansBold);
        l.setForeground(theme.textSecondary);
        return l;
    }

    private static JTextField styledTextField(String initial, DesktopTheme theme, boolean mono) {
        JTextField tf = new JTextField(initial == null ? "" : initial);
        tf.setFont(mono ? theme.fontMono : theme.fontSans);
        tf.setBackground(theme.bgInput);
        tf.setForeground(theme.textPrimary);
        tf.setCaretColor(theme.textPrimary);
        tf.setBorder(theme.inputBorder());
        return tf;
    }

    private static JPanel labeledField(String label, Component comp, DesktopTheme theme) {
        JPanel p = new JPanel(new BorderLayout(0, 4));
        p.setOpaque(false);
        p.add(styledLabel(label, theme), BorderLayout.NORTH);
        p.add(comp, BorderLayout.CENTER);
        return p;
    }

    private static GridBagConstraints baseGbc() {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.anchor = GridBagConstraints.WEST;
        return gbc;
    }
}

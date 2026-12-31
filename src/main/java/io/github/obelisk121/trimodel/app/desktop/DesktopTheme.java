package io.github.obelisk121.trimodel.app.desktop;

import io.github.obelisk121.trimodel.model.ModelProviderType;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.UIManager;
import javax.swing.border.Border;
import javax.swing.plaf.ColorUIResource;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Container;
import java.awt.Cursor;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Modern Dark & Light desktop design system, font resolver, UIManager styling,
 * and HiDPI vector application icon generator for the standalone Tri-Model AI Studio desktop app.
 */
public final class DesktopTheme {

    public final boolean dark;
    public final Color bgApp;
    public final Color bgSurface;
    public final Color bgElevated;
    public final Color bgInput;
    public final Color bgCode;
    public final Color bgHover;

    public final Color borderSubtle;
    public final Color borderDefault;
    public final Color borderStrong;

    public final Color textPrimary;
    public final Color textSecondary;
    public final Color textMuted;

    public final Color accentPrimary;
    public final Color accentPrimarySoft;
    public final Color textOnAccent;

    public final Color statusOk;
    public final Color statusWarn;
    public final Color statusErr;

    public final Color diffAddBg;
    public final Color diffAddFg;
    public final Color diffDelBg;
    public final Color diffDelFg;
    public final Color diffHunkBg;
    public final Color diffHunkFg;

    public final Font fontSans;
    public final Font fontSansBold;
    public final Font fontTitle;
    public final Font fontSmall;
    public final Font fontMono;
    public final Font fontMonoSmall;

    public static final DesktopTheme DARK = new DesktopTheme(true);
    public static final DesktopTheme LIGHT = new DesktopTheme(false);

    private static volatile Font cachedSansBase;
    private static volatile Font cachedMonoBase;

    private DesktopTheme(boolean dark) {
        this.dark = dark;
        if (dark) {
            this.bgApp = new Color(0x11141C);
            this.bgSurface = new Color(0x171B24);
            this.bgElevated = new Color(0x1E2430);
            this.bgInput = new Color(0x131720);
            this.bgCode = new Color(0x0E1118);
            this.bgHover = new Color(0x262D3D);

            this.borderSubtle = new Color(0x252B3A);
            this.borderDefault = new Color(0x31394D);
            this.borderStrong = new Color(0x434E68);

            this.textPrimary = new Color(0xECEFF6);
            this.textSecondary = new Color(0xAEB6C8);
            this.textMuted = new Color(0x788298);

            this.accentPrimary = new Color(0x3B82F6);
            this.accentPrimarySoft = new Color(0x1D2E4A);
            this.textOnAccent = Color.WHITE;

            this.statusOk = new Color(0x28C780);
            this.statusWarn = new Color(0xF5A524);
            this.statusErr = new Color(0xF05252);

            this.diffAddBg = new Color(0x142E22);
            this.diffAddFg = new Color(0x86EFAC);
            this.diffDelBg = new Color(0x33181B);
            this.diffDelFg = new Color(0xFCA5A5);
            this.diffHunkBg = new Color(0x19273D);
            this.diffHunkFg = new Color(0x93C5FD);
        } else {
            this.bgApp = new Color(0xF3F5F9);
            this.bgSurface = new Color(0xFFFFFF);
            this.bgElevated = new Color(0xF8FAFC);
            this.bgInput = new Color(0xFFFFFF);
            this.bgCode = new Color(0xF4F6FA);
            this.bgHover = new Color(0xE8ECF4);

            this.borderSubtle = new Color(0xE2E7F0);
            this.borderDefault = new Color(0xCBD3E1);
            this.borderStrong = new Color(0xA6B2C6);

            this.textPrimary = new Color(0x141925);
            this.textSecondary = new Color(0x424B5E);
            this.textMuted = new Color(0x6D778C);

            this.accentPrimary = new Color(0x2563EB);
            this.accentPrimarySoft = new Color(0xE5EEFF);
            this.textOnAccent = Color.WHITE;

            this.statusOk = new Color(0x0D9458);
            this.statusWarn = new Color(0xC67A08);
            this.statusErr = new Color(0xD92D20);

            this.diffAddBg = new Color(0xE6F7ED);
            this.diffAddFg = new Color(0x14532D);
            this.diffDelBg = new Color(0xFEECEB);
            this.diffDelFg = new Color(0x7F1D1D);
            this.diffHunkBg = new Color(0xE8F0FE);
            this.diffHunkFg = new Color(0x1D4ED8);
        }

        Font sans = resolveSansFont();
        Font mono = resolveMonoFont();
        this.fontSans = sans.deriveFont(Font.PLAIN, 13f);
        this.fontSansBold = sans.deriveFont(Font.BOLD, 13f);
        this.fontTitle = sans.deriveFont(Font.BOLD, 15f);
        this.fontSmall = sans.deriveFont(Font.PLAIN, 11.5f);
        this.fontMono = mono.deriveFont(Font.PLAIN, 12.5f);
        this.fontMonoSmall = mono.deriveFont(Font.PLAIN, 11.5f);
    }

    public static void configureSystemProperties() {
        System.setProperty("awt.useSystemAAFontSettings", "on");
        System.setProperty("swing.aatext", "true");
        System.setProperty("apple.laf.useScreenMenuBar", "true");
        System.setProperty("apple.awt.application.name", "Tri-Model AI Studio");
        System.setProperty("apple.awt.application.appearance", "system");
    }

    public void applyToUIManager() {
        try {
            UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName());
        } catch (Exception ignored) {
        }
        ColorUIResource bg = new ColorUIResource(bgSurface);
        ColorUIResource bgAlt = new ColorUIResource(bgElevated);
        ColorUIResource fg = new ColorUIResource(textPrimary);
        ColorUIResource selBg = new ColorUIResource(accentPrimary);
        ColorUIResource selFg = new ColorUIResource(textOnAccent);
        ColorUIResource borderCol = new ColorUIResource(borderDefault);

        UIManager.put("Panel.background", bg);
        UIManager.put("Panel.foreground", fg);
        UIManager.put("OptionPane.background", bg);
        UIManager.put("OptionPane.messageForeground", fg);
        UIManager.put("Viewport.background", bg);
        UIManager.put("ScrollPane.background", bg);
        UIManager.put("SplitPane.background", new ColorUIResource(bgApp));
        UIManager.put("TabbedPane.background", bgAlt);
        UIManager.put("TabbedPane.foreground", fg);
        UIManager.put("TabbedPane.selected", bg);
        UIManager.put("TabbedPane.contentAreaColor", bg);
        UIManager.put("TabbedPane.borderHightlightColor", borderCol);
        UIManager.put("TabbedPane.darkShadow", borderCol);
        UIManager.put("TabbedPane.light", borderCol);
        UIManager.put("TabbedPane.highlight", borderCol);
        UIManager.put("ComboBox.background", new ColorUIResource(bgInput));
        UIManager.put("ComboBox.foreground", fg);
        UIManager.put("ComboBox.disabledBackground", bgAlt);
        UIManager.put("ComboBox.disabledForeground", new ColorUIResource(textSecondary));
        UIManager.put("ComboBox.selectionBackground", selBg);
        UIManager.put("ComboBox.selectionForeground", selFg);
        UIManager.put("ComboBox.buttonBackground", bgAlt);
        UIManager.put("ComboBox.buttonShadow", borderCol);
        UIManager.put("ComboBox.buttonDarkShadow", borderCol);
        UIManager.put("ComboBox.buttonHighlight", bgAlt);
        UIManager.put("TextField.background", new ColorUIResource(bgInput));
        UIManager.put("TextField.foreground", fg);
        UIManager.put("TextField.caretForeground", fg);
        UIManager.put("PasswordField.background", new ColorUIResource(bgInput));
        UIManager.put("PasswordField.foreground", fg);
        UIManager.put("PasswordField.caretForeground", fg);
        UIManager.put("TextArea.background", new ColorUIResource(bgInput));
        UIManager.put("TextArea.foreground", fg);
        UIManager.put("TextArea.caretForeground", fg);
        UIManager.put("List.background", new ColorUIResource(bgInput));
        UIManager.put("List.foreground", fg);
        UIManager.put("List.selectionBackground", new ColorUIResource(accentPrimarySoft));
        UIManager.put("List.selectionForeground", fg);
        UIManager.put("Table.background", new ColorUIResource(bgCode));
        UIManager.put("Table.foreground", fg);
        UIManager.put("Table.gridColor", new ColorUIResource(borderSubtle));
        UIManager.put("CheckBox.background", bg);
        UIManager.put("CheckBox.foreground", fg);
        UIManager.put("Label.foreground", fg);
        UIManager.put("MenuBar.background", bgAlt);
        UIManager.put("MenuBar.foreground", fg);
        UIManager.put("Menu.background", bgAlt);
        UIManager.put("Menu.foreground", fg);
        UIManager.put("MenuItem.background", bg);
        UIManager.put("MenuItem.foreground", fg);
        UIManager.put("PopupMenu.background", bg);
        UIManager.put("ToolTip.background", bgAlt);
        UIManager.put("ToolTip.foreground", fg);
        UIManager.put("Button.select", new ColorUIResource(bgHover));
        UIManager.put("Button.disabledText", new ColorUIResource(textMuted));
    }

    public Color providerAccent(ModelProviderType type) {
        if (type == null) return accentPrimary;
        String hex = dark ? type.getDarkAccentHex() : type.getLightAccentHex();
        return Color.decode(hex);
    }

    public Border cardBorder() {
        return BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderSubtle, 1),
                BorderFactory.createEmptyBorder(10, 12, 10, 12)
        );
    }

    public Border inputBorder() {
        return BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderDefault, 1),
                BorderFactory.createEmptyBorder(5, 8, 5, 8)
        );
    }

    public JButton stylePrimaryButton(JButton btn) {
        btn.setFont(fontSansBold);
        Border enabledBorder = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(accentPrimary.darker(), 1),
                BorderFactory.createEmptyBorder(6, 14, 6, 14)
        );
        Border disabledBorder = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderDefault, 1),
                BorderFactory.createEmptyBorder(6, 14, 6, 14)
        );
        return bindEnabledAwareButtonColors(btn, accentPrimary, textOnAccent, enabledBorder, disabledBorder);
    }

    public JButton styleSuccessButton(JButton btn) {
        btn.setFont(fontSansBold);
        Color okBg = dark ? new Color(0x16A34A) : new Color(0x0D9458);
        Color okBorder = dark ? new Color(0x22C55E) : new Color(0x0A7B48);
        Border enabledBorder = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(okBorder, 1),
                BorderFactory.createEmptyBorder(6, 13, 6, 13)
        );
        Border disabledBorder = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderDefault, 1),
                BorderFactory.createEmptyBorder(6, 13, 6, 13)
        );
        return bindEnabledAwareButtonColors(btn, okBg, Color.WHITE, enabledBorder, disabledBorder);
    }

    public JButton styleSecondaryButton(JButton btn) {
        btn.setFont(fontSans);
        Border enabledBorder = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderDefault, 1),
                BorderFactory.createEmptyBorder(5, 11, 5, 11)
        );
        Border disabledBorder = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderSubtle, 1),
                BorderFactory.createEmptyBorder(5, 11, 5, 11)
        );
        return bindEnabledAwareButtonColors(btn, bgElevated, textPrimary, enabledBorder, disabledBorder);
    }

    public JButton styleCompactButton(JButton btn) {
        btn.setFont(fontSmall);
        btn.setMargin(new Insets(3, 8, 3, 8));
        Border enabledBorder = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderSubtle, 1),
                BorderFactory.createEmptyBorder(3, 8, 3, 8)
        );
        return bindEnabledAwareButtonColors(btn, bgElevated, textSecondary, enabledBorder, enabledBorder);
    }

    public JButton styleDangerButton(JButton btn) {
        btn.setFont(fontSansBold);
        Color errBg = dark ? new Color(0x3B181E) : new Color(0xFEE2E2);
        Border enabledBorder = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(statusErr, 1),
                BorderFactory.createEmptyBorder(6, 13, 6, 13)
        );
        Border disabledBorder = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderSubtle, 1),
                BorderFactory.createEmptyBorder(6, 13, 6, 13)
        );
        return bindEnabledAwareButtonColors(btn, errBg, statusErr, enabledBorder, disabledBorder);
    }

    private JButton bindEnabledAwareButtonColors(
            JButton btn,
            Color enabledBg,
            Color enabledFg,
            Border enabledBorder,
            Border disabledBorder
    ) {
        btn.setOpaque(true);
        btn.setContentAreaFilled(true);
        btn.setFocusPainted(false);
        Object existing = btn.getClientProperty("trimodel.enabledListener");
        if (existing instanceof java.beans.PropertyChangeListener pcl) {
            btn.removePropertyChangeListener("enabled", pcl);
        }
        Color disabledBg = dark ? new Color(0x191E29) : new Color(0xE9EEF6);
        Color disabledFg = textMuted;
        Runnable applyColors = () -> {
            if (btn.isEnabled()) {
                btn.setBackground(enabledBg);
                btn.setForeground(enabledFg);
                btn.setBorder(enabledBorder);
                btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            } else {
                btn.setBackground(disabledBg);
                btn.setForeground(disabledFg);
                btn.setBorder(disabledBorder);
                btn.setCursor(Cursor.getDefaultCursor());
            }
        };
        java.beans.PropertyChangeListener listener = evt -> applyColors.run();
        btn.putClientProperty("trimodel.enabledListener", listener);
        btn.addPropertyChangeListener("enabled", listener);
        applyColors.run();
        return btn;
    }

    public static String toHex(Color c) {
        return String.format("#%02X%02X%02X", c.getRed(), c.getGreen(), c.getBlue());
    }

    public static List<Image> createAppIconImages() {
        List<Image> icons = new ArrayList<>();
        for (int size : List.of(24, 32, 48, 64, 128, 256)) {
            icons.add(renderTriModelIcon(size));
        }
        return icons;
    }

    public static BufferedImage renderTriModelIcon(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

        double s = size / 40.0;
        g.setColor(new Color(0x171B24));
        g.fill(new RoundRectangle2D.Double(0.6 * s, 0.6 * s, 38.8 * s, 38.8 * s, 10 * s, 10 * s));
        g.setColor(new Color(0x343D52));
        g.setStroke(new BasicStroke((float) Math.max(1.0, 1.3 * s)));
        g.draw(new RoundRectangle2D.Double(0.6 * s, 0.6 * s, 38.8 * s, 38.8 * s, 10 * s, 10 * s));

        Path2D tri = new Path2D.Double();
        tri.moveTo(20 * s, 9.5 * s);
        tri.lineTo(10.5 * s, 27.5 * s);
        tri.lineTo(29.5 * s, 27.5 * s);
        tri.closePath();
        g.setColor(new Color(0x8C9AB8));
        g.setStroke(new BasicStroke((float) (1.8 * s), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(tri);

        g.setStroke(new BasicStroke((float) (1.7 * s), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(new Color(0xEA8C6E));
        g.draw(new Line2D.Double(20 * s, 9.5 * s, 20 * s, 17.2 * s));
        g.setColor(new Color(0x2AD1A3));
        g.draw(new Line2D.Double(10.5 * s, 27.5 * s, 17.1 * s, 22.4 * s));
        g.setColor(new Color(0x60A5FA));
        g.draw(new Line2D.Double(29.5 * s, 27.5 * s, 22.9 * s, 22.4 * s));

        fillCircle(g, 20 * s, 20.5 * s, 3.4 * s, new Color(0xF8FAFC));
        fillCircle(g, 20 * s, 9.5 * s, 4.2 * s, new Color(0xEA8C6E));
        fillCircle(g, 10.5 * s, 27.5 * s, 4.2 * s, new Color(0x2AD1A3));
        fillCircle(g, 29.5 * s, 27.5 * s, 4.2 * s, new Color(0x60A5FA));

        g.dispose();
        return img;
    }

    private static void fillCircle(Graphics2D g, double cx, double cy, double r, Color color) {
        g.setColor(color);
        g.fill(new Ellipse2D.Double(cx - r, cy - r, r * 2, r * 2));
    }

    private static Font resolveSansFont() {
        if (cachedSansBase != null) return cachedSansBase;
        cachedSansBase = pickAvailableFont(
                List.of("Inter", "SF Pro Text", "Segoe UI", "Ubuntu", "Cantarell", "DejaVu Sans"),
                Font.SANS_SERIF
        );
        return cachedSansBase;
    }

    private static Font resolveMonoFont() {
        if (cachedMonoBase != null) return cachedMonoBase;
        cachedMonoBase = pickAvailableFont(
                List.of("JetBrains Mono", "SF Mono", "Cascadia Code", "Fira Code", "Menlo", "Consolas", "DejaVu Sans Mono"),
                Font.MONOSPACED
        );
        return cachedMonoBase;
    }

    private static Font pickAvailableFont(List<String> preferred, String fallbackLogical) {
        try {
            String[] names = GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames();
            Set<String> available = new HashSet<>(Arrays.asList(names));
            for (String cand : preferred) {
                if (available.contains(cand)) {
                    return new Font(cand, Font.PLAIN, 13);
                }
            }
        } catch (Throwable ignored) {
        }
        return new Font(fallbackLogical, Font.PLAIN, 13);
    }

    public static void refreshComponentTree(Container root) {
        if (root instanceof JComponent jc) {
            jc.revalidate();
            jc.repaint();
        }
        for (var comp : root.getComponents()) {
            if (comp instanceof Container child) {
                refreshComponentTree(child);
            }
        }
    }
}

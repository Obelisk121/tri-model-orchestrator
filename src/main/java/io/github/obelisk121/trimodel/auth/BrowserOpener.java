package io.github.obelisk121.trimodel.auth;

import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * Opens an HTTPS/HTTP URL in the user's default system browser across both
 * JetBrains IDE runtimes (via reflective BrowserUtil) and standalone desktop/CLI runtimes.
 */
public final class BrowserOpener {
    private BrowserOpener() {
    }

    public static boolean open(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String trimmed = url.trim();
        try {
            Class<?> browserUtil = Class.forName("com.intellij.ide.BrowserUtil");
            Method browse = browserUtil.getMethod("browse", String.class);
            browse.invoke(null, trimmed);
            return true;
        } catch (Throwable ignored) {
            // Not running inside JetBrains IDE runtime; fall back to standard desktop/OS launcher
        }

        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
                return false;
            }
            if (!GraphicsEnvironment.isHeadless() && Desktop.isDesktopSupported()) {
                Desktop desktop = Desktop.getDesktop();
                if (desktop.isSupported(Desktop.Action.BROWSE)) {
                    desktop.browse(uri);
                    return true;
                }
            }
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            List<String> cmd;
            if (os.contains("mac") || os.contains("darwin")) {
                cmd = List.of("open", trimmed);
            } else if (os.contains("win")) {
                cmd = List.of("rundll32", "url.dll,FileProtocolHandler", trimmed);
            } else {
                cmd = List.of("xdg-open", trimmed);
            }
            new ProcessBuilder(cmd).start();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}

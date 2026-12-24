package io.github.obelisk121.trimodel.app;

import io.github.obelisk121.trimodel.app.desktop.DesktopTheme;
import io.github.obelisk121.trimodel.app.desktop.TriModelDesktopFrame;
import io.github.obelisk121.trimodel.provider.EnvironmentAutoDetector;
import io.github.obelisk121.trimodel.settings.SecretStorageService;

import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Standalone launcher for Tri-Model AI Studio — opens a native desktop application window
 * by default (no web browser required), sharing 100% of the Claude + ChatGPT + Gemini
 * orchestration engine with the PyCharm plugin.
 */
public final class TriModelStudioApp {

    public static final int DEFAULT_WEB_PORT = 7860;

    private TriModelStudioApp() {
    }

    public static void main(String[] args) throws Exception {
        DesktopTheme.configureSystemProperties();

        boolean webMode = false;
        String host = "127.0.0.1";
        int port = DEFAULT_WEB_PORT;
        String workspaceArg = "";
        Path configDir = StudioConfigStore.defaultConfigDir();
        String exportIconPath = "";

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--desktop" -> webMode = false;
                case "--web" -> webMode = true;
                case "--port", "-p" -> {
                    if (i + 1 < args.length) {
                        port = Integer.parseInt(args[++i]);
                    }
                }
                case "--host", "-H" -> {
                    if (i + 1 < args.length) {
                        host = args[++i];
                    }
                }
                case "--workspace", "-w" -> {
                    if (i + 1 < args.length) {
                        workspaceArg = args[++i];
                    }
                }
                case "--config-dir" -> {
                    if (i + 1 < args.length) {
                        configDir = Path.of(args[++i]).toAbsolutePath().normalize();
                    }
                }
                case "--export-icon" -> {
                    if (i + 1 < args.length) {
                        exportIconPath = args[++i];
                    }
                }
                case "--help", "-h" -> {
                    printHelp();
                    return;
                }
                default -> {
                    if (arg.startsWith("--workspace=")) {
                        workspaceArg = arg.substring("--workspace=".length());
                    } else if (arg.startsWith("--port=")) {
                        port = Integer.parseInt(arg.substring("--port=".length()));
                    } else if (!arg.startsWith("-") && workspaceArg.isBlank()) {
                        workspaceArg = arg;
                    }
                }
            }
        }

        if (!exportIconPath.isBlank()) {
            Path iconOut = Path.of(exportIconPath).toAbsolutePath().normalize();
            if (iconOut.getParent() != null) {
                Files.createDirectories(iconOut.getParent());
            }
            ImageIO.write(DesktopTheme.renderTriModelIcon(256), "PNG", iconOut.toFile());
            return;
        }

        SecretStorageService.enableStandaloneFileStore(configDir.resolve("secrets.json"));

        SshMountService sshMountService = new SshMountService(configDir.resolve("mounts"));
        StudioWorkspaceService workspaceService = new StudioWorkspaceService(sshMountService);
        String initialWorkspace = workspaceArg;
        if (initialWorkspace.isBlank()) {
            String cwd = System.getProperty("user.dir", "");
            if (workspaceService.validateWorkspaceRoot(cwd) == null) {
                initialWorkspace = cwd;
            }
        }

        StudioConfigStore configStore = new StudioConfigStore(configDir.resolve("studio-config.json"), initialWorkspace);
        if (!workspaceArg.isBlank() && workspaceService.validateWorkspaceRoot(workspaceArg) == null) {
            configStore.setWorkspaceRoot(workspaceArg);
            configStore.saveToDisk();
        }

        if (!webMode) {
            if (GraphicsEnvironment.isHeadless()) {
                System.err.println("ERROR: No graphical desktop display detected (headless environment).");
                System.err.println("Run on a desktop session (macOS / Windows / Linux X11/Wayland) to open the native Tri-Model AI Studio window.");
                System.exit(1);
            }

            final TriModelDesktopFrame[] frameRef = new TriModelDesktopFrame[1];
            SwingUtilities.invokeAndWait(() -> {
                TriModelDesktopFrame frame = new TriModelDesktopFrame(configStore, workspaceService, sshMountService, null);
                frame.setVisible(true);
                frameRef[0] = frame;
            });

            if (!configStore.isAutoDetectedOnce()) {
                Thread autoThread = new Thread(() -> {
                    try {
                        new EnvironmentAutoDetector().applyFirstRunAutoDetect(configStore, () -> false);
                        SwingUtilities.invokeLater(() -> {
                            if (frameRef[0] != null) {
                                frameRef[0].loadConfigIntoControls();
                                frameRef[0].refreshHeaderBadges();
                            }
                        });
                    } catch (Exception ignored) {
                    }
                }, "TriModelDesktop-FirstRunDetect");
                autoThread.setDaemon(true);
                autoThread.start();
            }
            return;
        }

        // Optional headless server mode (only when --web is explicitly passed; restricted to loopback)
        String safeWebHost = io.github.obelisk121.trimodel.provider.HttpTransport.isLoopbackHost(host) ? host : "127.0.0.1";
        Path localDev = Path.of(System.getProperty("user.dir", "."), "src/main/resources/webapp").toAbsolutePath().normalize();
        Path devWebRoot = Files.isDirectory(localDev) ? localDev : null;
        TriModelStudioServer studioServer = new TriModelStudioServer(
                safeWebHost, port, configStore, workspaceService, null, devWebRoot);
        studioServer.start();
        System.out.println("Tri-Model AI Studio headless server listening — open launch link: " + studioServer.getLaunchUrl());

        CountDownLatch keepAlive = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            studioServer.close();
            keepAlive.countDown();
        }, "TriModelStudio-Shutdown"));
        keepAlive.await();
    }

    private static void printHelp() {
        System.out.println("""
                Tri-Model AI Studio — Standalone Native Desktop Application
                
                Usage:
                  ./scripts/run-app.sh [options] [workspace_dir]
                  java -jar tri-model-studio-1.6.3.jar [options] [workspace_dir]
                
                Options:
                  -w, --workspace <dir>    Initial local project/repository folder to open
                      --config-dir <dir>   Custom settings directory (default: ~/.tri-model-orchestrator)
                      --desktop            Launch native desktop GUI window (default; no web browser)
                      --web                Run optional headless HTTP mode instead of native desktop GUI
                  -p, --port <port>        Port when using --web (default: 7860)
                  -h, --help               Show this help message
                """);
    }
}

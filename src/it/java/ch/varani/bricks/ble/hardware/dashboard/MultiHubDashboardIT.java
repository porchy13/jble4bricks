package ch.varani.bricks.ble.hardware.dashboard;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.logging.ConsoleHandler;
import java.util.logging.FileHandler;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.googlecode.lanterna.SGR;
import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.graphics.TextGraphics;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.screen.Screen;
import com.googlecode.lanterna.terminal.DefaultTerminalFactory;

import ch.varani.bricks.ble.api.dsl.BrickDsl;

/**
 * Interactive dashboard controlling any number of hubs at the same time.
 *
 * <p>The run starts with a menu asking for the type of the first hub, then
 * lists the matching devices as they are discovered; menus are driven with
 * {@code ↑}/{@code ↓} and {@code Enter}, or with digits. Once a device is chosen it
 * gets its own panel, which uses the whole screen; every hub added later through
 * the menu ({@code +}) gets its own panel next to, then below, the previous
 * ones. Each hub connects in the background: a hub that is switched off or out
 * of range never blocks the others.
 *
 * <p><b>Keys on the dashboard</b>
 * <ul>
 *   <li>{@code +} / {@code n} — add a hub (menu)</li>
 *   <li>{@code Tab} / {@code 1}..{@code 9} — select the hub receiving the commands</li>
 *   <li>{@code ↑} / {@code ↓} — select the port (only ports with a motor or a light)</li>
 *   <li>{@code ←} / {@code →} — speed ±10 % on the selected port, or rotation ±15° in
 *       position mode</li>
 *   <li>{@code m} — switch a motor with an encoder between speed and position control</li>
 *   <li>{@code Space} — stop every motor of the selected hub</li>
 *   <li>{@code r} — retry a failed connection</li>
 *   <li>{@code x} — disconnect and remove the selected hub</li>
 *   <li>{@code q} — stop all motors, disconnect everything and quit</li>
 * </ul>
 *
 * <p>Supported hub types are listed in {@link HubKind}. Devices whose
 * identifiers are configured in {@code HardwareTestConfig} are listed first and
 * marked with a star.
 *
 * <p>Only messages from the tests and warnings are shown on screen; the
 * complete FINE-level log is written to {@code multihub-dashboard-<date>-<time>.log}
 * in the system temporary directory, one file per run.
 *
 * <p>Run with: {@code mvn verify -Phardware -Dit.test="MultiHubDashboardIT"}
 */
class MultiHubDashboardIT {

    /** Prefix of the complete log file, created in {@code java.io.tmpdir}; one file per run. */
    static final String LOG_FILE_PREFIX = "multihub-dashboard-";

    /** Timestamp added to the log file name, so that a run never overwrites the previous one. */
    private static final DateTimeFormatter LOG_FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** Native os_log capture on macOS, created in {@code java.io.tmpdir}. */
    private static final String OS_LOG_FILE_NAME = "multihub-dashboard-oslog.log";

    /** {@code os_log} subsystem of the native macOS library. */
    private static final String OS_LOG_SUBSYSTEM = "ch.varani.bricks.ble";

    /** Root of the library and test loggers. */
    private static final String LIBRARY_LOGGER = "ch.varani.bricks.ble";

    private static final Logger LOG = Logger.getLogger(MultiHubDashboardIT.class.getName());

    /** Strong reference so that the configured level is not lost to garbage collection. */
    private static final Logger LIBRARY_ROOT_LOGGER = Logger.getLogger(LIBRARY_LOGGER);

    /** Number of log lines shown at the bottom of the screen. */
    private static final int LOG_LINES = 7;

    /** Narrowest panel; below this width panels wrap to the next row. */
    private static final int MIN_PANEL_WIDTH = 52;

    /** Screen refresh period. */
    private static final long FRAME_MILLIS = 50;

    /** Time allowed to stop motors and disconnect every hub when quitting. */
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 10;

    /** Highest hub number reachable with the digit keys. */
    private static final int MAX_DIGIT = 9;

    private enum Mode { DASHBOARD, MENU_KIND, MENU_DEVICE }

    private final List<HubSession> sessions = new CopyOnWriteArrayList<>();
    private final DashboardLog screenLog = new DashboardLog();

    private DashboardContext context;
    private Mode mode = Mode.MENU_KIND;
    private DeviceDiscovery discovery;
    private int selected;
    private int menuCursor;
    private boolean running = true;

    /**
     * Opens the dashboard and returns when the user presses {@code q}.
     *
     * @throws Exception if the terminal or the BLE stack cannot be opened
     */
    @Test
    void dashboard_anyNumberOfHubs_interactiveControl() throws Exception {
        final Path logFile = Path.of(System.getProperty("java.io.tmpdir"),
                LOG_FILE_PREFIX + LocalDateTime.now().format(LOG_FILE_STAMP) + ".log");
        final List<Handler> consoleHandlers = installLogging(logFile);
        final Process osLog = startOsLogStream();
        try (BrickDsl dsl = BrickDsl.open();
             Screen screen = new DefaultTerminalFactory().createScreen()) {
            context = new DashboardContext(dsl);
            screen.startScreen();
            screen.setCursorPosition(null);
            LOG.info(() -> "Tableau de bord démarré — journal complet : " + logFile);

            while (running) {
                render(screen, logFile);
                final KeyStroke key = screen.pollInput();
                if (key == null) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(FRAME_MILLIS));
                } else {
                    handleKey(key);
                }
            }

            LOG.info("Arrêt des moteurs et déconnexion de tous les hubs…");
            render(screen, logFile);
            shutdown();
            screen.stopScreen();
        } finally {
            if (context != null) {
                context.close();
            }
            if (osLog != null) {
                osLog.destroy();
            }
            restoreLogging(consoleHandlers);
        }
    }

    // =========================================================================
    // Keyboard
    // =========================================================================

    private void handleKey(final KeyStroke key) {
        if (key.getKeyType() == KeyType.EOF) {
            running = false;
            return;
        }
        switch (mode) {
            case DASHBOARD -> handleDashboardKey(key);
            case MENU_KIND -> handleKindMenuKey(key);
            case MENU_DEVICE -> handleDeviceMenuKey(key);
        }
    }

    private void handleDashboardKey(final KeyStroke key) {
        final HubSession hub = selectedHub();
        switch (key.getKeyType()) {
            case Tab -> cycle(1);
            case ReverseTab -> cycle(-1);
            case ArrowUp -> ifPresent(hub, h -> h.selectComponent(-1));
            case ArrowDown -> ifPresent(hub, h -> h.selectComponent(1));
            case ArrowLeft -> ifPresent(hub, h -> h.adjust(-1));
            case ArrowRight -> ifPresent(hub, h -> h.adjust(1));
            case Delete -> removeSelected();
            case Character -> {
                final char c = Character.toLowerCase(key.getCharacter());
                if (c == '+' || c == 'n') {
                    openKindMenu();
                } else if (c >= '1' && c <= '0' + MAX_DIGIT) {
                    select(c - '1');
                } else if (c == ' ') {
                    ifPresent(hub, HubSession::stopAll);
                } else if (c == 'm') {
                    ifPresent(hub, HubSession::toggleMode);
                } else if (c == 'r') {
                    ifPresent(hub, HubSession::retry);
                } else if (c == 'x') {
                    removeSelected();
                } else if (c == 'q') {
                    running = false;
                }
            }
            default -> {
                // Other keys are ignored.
            }
        }
    }

    private void handleKindMenuKey(final KeyStroke key) {
        final HubKind[] kinds = HubKind.values();
        switch (key.getKeyType()) {
            case Escape -> mode = Mode.DASHBOARD;
            case ArrowUp -> menuCursor = Math.floorMod(menuCursor - 1, kinds.length);
            case ArrowDown -> menuCursor = Math.floorMod(menuCursor + 1, kinds.length);
            case Enter -> chooseKind(kinds[Math.clamp(menuCursor, 0, kinds.length - 1)]);
            case Character -> {
                final char c = Character.toLowerCase(key.getCharacter());
                if (c >= '1' && c < '1' + kinds.length) {
                    chooseKind(kinds[c - '1']);
                } else if (c == 'q') {
                    running = false;
                }
            }
            default -> {
                // Other keys are ignored.
            }
        }
    }

    private void chooseKind(final HubKind kind) {
        final Set<String> onScreen = sessions.stream()
                .filter(HubSession::isActive)
                .map(HubSession::deviceId)
                .collect(Collectors.toSet());
        discovery = new DeviceDiscovery(context, kind, onScreen);
        menuCursor = 0;
        mode = Mode.MENU_DEVICE;
    }

    private void handleDeviceMenuKey(final KeyStroke key) {
        final List<DeviceDiscovery.Found> devices = discovery.devices();
        final int count = Math.min(MAX_DIGIT, devices.size());
        switch (key.getKeyType()) {
            case Escape -> {
                stopDiscoveryInBackground();
                menuCursor = 0;
                mode = Mode.MENU_KIND;
            }
            case ArrowUp -> menuCursor = count == 0 ? 0 : Math.floorMod(menuCursor - 1, count);
            case ArrowDown -> menuCursor = count == 0 ? 0 : Math.floorMod(menuCursor + 1, count);
            case Enter -> {
                if (count > 0) {
                    chooseDevice(devices.get(Math.clamp(menuCursor, 0, count - 1)));
                }
            }
            case Character -> {
                final char c = key.getCharacter();
                if (c >= '1' && c <= '0' + count) {
                    chooseDevice(devices.get(c - '1'));
                }
            }
            default -> {
                // Other keys are ignored.
            }
        }
    }

    private void chooseDevice(final DeviceDiscovery.Found device) {
        final HubSession hub = discovery.kind().createSession(device.id(), device.name(), context);
        // The hub waits for the scanner gate, which the discovery releases once stopped.
        stopDiscoveryInBackground();
        sessions.removeIf(s -> !s.isActive() && s.deviceId().equals(device.id()));
        sessions.add(hub);
        selected = sessions.size() - 1;
        hub.connect();
        LOG.info(() -> "Ajout de " + hub.label() + "…");
        mode = Mode.DASHBOARD;
    }

    private void openKindMenu() {
        menuCursor = 0;
        mode = Mode.MENU_KIND;
    }

    private void stopDiscoveryInBackground() {
        final DeviceDiscovery current = discovery;
        discovery = null;
        if (current != null) {
            context.background().execute(current::stop);
        }
    }

    private void select(final int index) {
        if (index >= 0 && index < sessions.size()) {
            selected = index;
        }
    }

    private void cycle(final int delta) {
        if (!sessions.isEmpty()) {
            selected = Math.floorMod(selected + delta, sessions.size());
        }
    }

    private HubSession selectedHub() {
        return sessions.isEmpty() ? null : sessions.get(Math.min(selected, sessions.size() - 1));
    }

    private void removeSelected() {
        final HubSession hub = selectedHub();
        if (hub == null) {
            return;
        }
        sessions.remove(hub);
        selected = Math.max(0, Math.min(selected, sessions.size() - 1));
        LOG.info(() -> "Retrait de " + hub.label() + "…");
        hub.closeAsync();
    }

    private static void ifPresent(final HubSession hub, final Consumer<HubSession> action) {
        if (hub != null) {
            action.accept(hub);
        }
    }

    private void shutdown() {
        final DeviceDiscovery current = discovery;
        discovery = null;
        if (current != null) {
            current.stop();
        }
        final CompletableFuture<?>[] closing = sessions.stream()
                .map(HubSession::closeAsync)
                .toArray(CompletableFuture[]::new);
        try {
            CompletableFuture.allOf(closing).get(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException e) {
            LOG.warning(() -> "Tous les hubs n'ont pas pu être déconnectés : " + HubSession.rootMessage(e));
        }
    }

    // =========================================================================
    // Rendering
    // =========================================================================

    private void render(final Screen screen, final Path logFile) throws IOException {
        final TerminalSize resized = screen.doResizeIfNecessary();
        final TerminalSize size = resized != null ? resized : screen.getTerminalSize();
        screen.clear();
        final TextGraphics g = screen.newTextGraphics();
        final int columns = size.getColumns();
        final int rows = size.getRows();

        drawTitle(g, columns);
        final int footerRow = rows - LOG_LINES - 2;
        final int bodyTop = 1;
        final int bodyHeight = Math.max(0, footerRow - bodyTop);
        drawPanels(g, bodyTop, columns, bodyHeight);
        if (mode == Mode.MENU_KIND) {
            drawKindMenu(g, columns, bodyTop, bodyHeight);
        } else if (mode == Mode.MENU_DEVICE && discovery != null) {
            drawDeviceMenu(g, columns, bodyTop, bodyHeight);
        }
        drawHelp(g, footerRow, columns);
        drawLog(g, footerRow + 1, columns, logFile);
        screen.refresh();
    }

    private void drawTitle(final TextGraphics g, final int columns) {
        final long ready = sessions.stream().filter(HubSession::isReady).count();
        final String title = String.format(" Tableau de bord multi-hub — %d hub(s), %d prêt(s)", sessions.size(), ready);
        g.setBackgroundColor(TextColor.ANSI.BLUE);
        g.setForegroundColor(TextColor.ANSI.WHITE_BRIGHT);
        g.enableModifiers(SGR.BOLD);
        g.putString(0, 0, padRight(title, columns));
        g.disableModifiers(SGR.BOLD);
        g.setBackgroundColor(TextColor.ANSI.DEFAULT);
    }

    private void drawPanels(final TextGraphics g, final int top, final int columns, final int height) {
        final List<HubSession> hubs = new ArrayList<>(sessions);
        if (hubs.isEmpty()) {
            g.setForegroundColor(PanelWriter.DIM);
            final String hint = "Aucun hub. Appuyez sur + pour en ajouter un.";
            g.putString(Math.max(0, (columns - hint.length()) / 2), top + height / 2, PanelWriter.fit(hint, columns));
            return;
        }
        final int perRow = Math.clamp(columns / MIN_PANEL_WIDTH, 1, hubs.size());
        final int panelRows = (hubs.size() + perRow - 1) / perRow;
        final int panelHeight = height / panelRows;
        for (int i = 0; i < hubs.size(); i++) {
            final int row = i / perRow;
            final int col = i % perRow;
            final int inRow = Math.min(perRow, hubs.size() - row * perRow);
            final int panelWidth = columns / inRow;
            final PanelWriter writer = new PanelWriter(g, col * panelWidth, top + row * panelHeight,
                    panelWidth, panelHeight);
            hubs.get(i).render(writer, i + 1, i == selected && mode == Mode.DASHBOARD);
        }
    }

    private void drawKindMenu(final TextGraphics g, final int columns, final int top, final int height) {
        final List<String> lines = new ArrayList<>();
        lines.add("Quel type de hub voulez-vous connecter ?");
        lines.add("");
        final List<Integer> highlighted = new ArrayList<>();
        final HubKind[] kinds = HubKind.values();
        for (int i = 0; i < kinds.length; i++) {
            if (i == menuCursor) {
                highlighted.add(lines.size());
            }
            lines.add((i == menuCursor ? "> " : "  ") + (i + 1) + "   " + kinds[i].label());
        }
        lines.add("");
        lines.add("↑/↓ puis Entrée, ou chiffre    "
                + (sessions.isEmpty() ? "q = quitter" : "Échap = retour au tableau de bord"));
        drawMenu(g, columns, top, height, "Ajouter un hub", lines, highlighted);
    }

    private void drawDeviceMenu(final TextGraphics g, final int columns, final int top, final int height) {
        final DeviceDiscovery current = discovery;
        final List<DeviceDiscovery.Found> devices = current.devices();
        final List<String> lines = new ArrayList<>();
        final List<Integer> highlighted = new ArrayList<>();
        lines.add("Allumez le hub s'il n'apparaît pas. État : " + current.status()
                + " (" + current.elapsedSeconds() + " s)");
        lines.add("");
        if (devices.isEmpty()) {
            lines.add("  Aucun appareil trouvé pour l'instant…");
        }
        final int count = Math.min(MAX_DIGIT, devices.size());
        final int cursor = count == 0 ? -1 : Math.clamp(menuCursor, 0, count - 1);
        for (int i = 0; i < count; i++) {
            final DeviceDiscovery.Found d = devices.get(i);
            if (i == cursor) {
                highlighted.add(lines.size());
            }
            lines.add(String.format("%s%d   %-24s %4d dBm  %s%s", i == cursor ? "> " : "  ", i + 1,
                    d.name().isBlank() ? "(sans nom)" : d.name(), d.rssi(),
                    d.configured() ? "★ " : "", d.id()));
        }
        lines.add("");
        lines.add("↑/↓ puis Entrée, ou chiffre = connecter    ★ = configuré    Échap = changer de type");
        drawMenu(g, columns, top, height, "Ajouter un " + current.kind().label(), lines, highlighted);
    }

    private static void drawMenu(final TextGraphics g, final int columns, final int top, final int height,
                                 final String title, final List<String> lines, final List<Integer> highlighted) {
        final int width = Math.min(columns - 2, Math.max(60, lines.stream().mapToInt(String::length).max().orElse(0) + 6));
        final int boxHeight = Math.min(height, lines.size() + 4);
        final int left = Math.max(0, (columns - width) / 2);
        final int boxTop = top + Math.max(0, (height - boxHeight) / 2);
        g.setBackgroundColor(TextColor.ANSI.BLACK);
        for (int r = 0; r < boxHeight; r++) {
            g.putString(left, boxTop + r, " ".repeat(width));
        }
        final PanelWriter writer = new PanelWriter(g, left, boxTop, width, boxHeight);
        writer.frame(title, true);
        writer.blank();
        for (int i = 0; i < lines.size(); i++) {
            writer.line(lines.get(i), highlighted.contains(i) ? TextColor.ANSI.YELLOW_BRIGHT : PanelWriter.NORMAL);
        }
        g.setBackgroundColor(TextColor.ANSI.DEFAULT);
    }

    private void drawHelp(final TextGraphics g, final int row, final int columns) {
        final String help = switch (mode) {
            case DASHBOARD -> " + ajouter  Tab/1-9 hub  ↑/↓ port  ←/→ vitesse  m vitesse/position"
                    + "  espace stop  r réessayer  x retirer  q quitter";
            case MENU_KIND -> " ↑/↓ Entrée ou 1-" + HubKind.values().length + " choisir le type  Échap retour  q quitter";
            case MENU_DEVICE -> " ↑/↓ Entrée ou 1-9 choisir l'appareil  Échap changer de type";
        };
        g.setBackgroundColor(TextColor.ANSI.WHITE);
        g.setForegroundColor(TextColor.ANSI.BLACK);
        g.putString(0, row, padRight(help, columns));
        g.setBackgroundColor(TextColor.ANSI.DEFAULT);
    }

    private void drawLog(final TextGraphics g, final int top, final int columns, final Path logFile) {
        final List<DashboardLog.Entry> entries = screenLog.last(LOG_LINES - 1);
        for (int i = 0; i < entries.size(); i++) {
            final DashboardLog.Entry entry = entries.get(i);
            g.setForegroundColor(entry.warning() ? TextColor.ANSI.YELLOW_BRIGHT : PanelWriter.NORMAL);
            g.putString(1, top + i, PanelWriter.fit(entry.text(), columns - 2));
        }
        g.setForegroundColor(PanelWriter.DIM);
        g.putString(1, top + LOG_LINES - 1, PanelWriter.fit("Journal complet : " + logFile, columns - 2));
    }

    private static String padRight(final String text, final int width) {
        return text.length() >= width ? text.substring(0, width) : text + " ".repeat(width - text.length());
    }

    // =========================================================================
    // Logging
    // =========================================================================

    /**
     * Routes logs to the file and to the dashboard, and detaches the console
     * handlers: anything written to stderr would be drawn over the dashboard.
     *
     * @return the detached console handlers, to restore at the end
     */
    private List<Handler> installLogging(final Path logFile) throws IOException {
        final Logger root = Logger.getLogger("");
        final List<Handler> consoleHandlers = new ArrayList<>();
        for (final Handler handler : root.getHandlers()) {
            if (handler instanceof ConsoleHandler) {
                consoleHandlers.add(handler);
                root.removeHandler(handler);
            }
        }
        final FileHandler file = new FileHandler(logFile.toString(), false);
        file.setLevel(Level.ALL);
        file.setFormatter(new SimpleFormatter());
        root.addHandler(file);
        screenLog.setLevel(Level.ALL);
        root.addHandler(screenLog);
        LIBRARY_ROOT_LOGGER.setLevel(Level.FINE);
        return consoleHandlers;
    }

    private void restoreLogging(final List<Handler> consoleHandlers) {
        final Logger root = Logger.getLogger("");
        for (final Handler handler : root.getHandlers()) {
            if (handler instanceof FileHandler || handler == screenLog) {
                root.removeHandler(handler);
                handler.close();
            }
        }
        consoleHandlers.forEach(root::addHandler);
    }

    /**
     * Captures the native {@code os_log} output of the macOS library to a file.
     * Does nothing on other platforms.
     *
     * @return the {@code log stream} process, or {@code null}
     */
    private static Process startOsLogStream() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
            return null;
        }
        final Path target = Path.of(System.getProperty("java.io.tmpdir"), OS_LOG_FILE_NAME);
        try {
            final Process process = new ProcessBuilder("log", "stream",
                    "--predicate", "subsystem == \"" + OS_LOG_SUBSYSTEM + "\"", "--level", "debug")
                    .redirectErrorStream(true)
                    .start();
            final Thread pump = new Thread(() -> {
                try (var in = process.getInputStream(); var out = new FileOutputStream(target.toFile())) {
                    in.transferTo(out);
                } catch (IOException ignored) {
                    // The process is destroyed at the end of the run.
                }
            }, "os-log-pump");
            pump.setDaemon(true);
            pump.start();
            LOG.info(() -> "os_log natif → " + target);
            return process;
        } catch (IOException e) {
            LOG.warning(() -> "Impossible de lancer 'log stream' : " + e.getMessage());
            return null;
        }
    }
}

package ch.varani.bricks.ble.hardware.dashboard;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.DefaultTerminalFactory;
import com.googlecode.lanterna.terminal.Terminal;
import com.googlecode.lanterna.terminal.ansi.UnixLikeTerminal;
import com.googlecode.lanterna.terminal.ansi.UnixTerminal;

import ch.varani.bricks.ble.api.dsl.BrickDsl;

/**
 * Interactive dashboard controlling any number of hubs at the same time.
 *
 * <p>The run starts with a menu asking for the type of the first hub, then
 * lists the matching devices as they are discovered; menus are driven with
 * {@code ↑}/{@code ↓} and {@code Enter}, or with digits. Once a device is chosen it
 * gets its own panel, which uses the whole screen; every hub added later through
 * the menu ({@code +}) gets its own panel next to, then below, the previous
 * ones. The layout follows the size of the terminal: panels take the height
 * they need, sit side by side only when every panel still fits, and scroll
 * their port list when the terminal is too small; the log and the key help
 * shrink on short or narrow terminals. Each hub connects in the background: a hub that is switched off or out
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
 *   <li>{@code q} / {@code Ctrl+C} — stop all motors, disconnect everything and quit</li>
 * </ul>
 *
 * <p>Supported hub types are listed in {@link HubKind}. Devices whose
 * identifiers are configured in {@code HardwareTestConfig} are listed first and
 * marked with a star.
 *
 * <p>Only messages from the tests and warnings are shown on screen; the
 * complete FINE-level log is written to {@code multihub-dashboard-<date>-<time>.log}
 * in the system temporary directory, one file per run. While the dashboard is
 * on screen, the standard error of the process (including the native
 * {@code [BLE]} messages) goes to {@code multihub-dashboard-<date>-<time>-stderr.log}
 * next to it: Failsafe would otherwise print it in the middle of the screen.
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

    /** Controlling terminal of the process on Unix-like systems. */
    private static final String CONTROLLING_TERMINAL = "/dev/tty";

    /** Most log lines shown at the bottom of the screen, on a tall terminal. */
    private static final int MAX_LOG_LINES = 6;

    /** Rows of hub panels kept free per log line: the log shrinks before the panels do. */
    private static final int ROWS_PER_LOG_LINE = 6;

    /** Below this height the log file path is not shown. */
    private static final int MIN_ROWS_FOR_LOG_PATH = 30;

    /** Narrowest panel; below this width panels wrap to the next row. */
    private static final int MIN_PANEL_WIDTH = 50;

    /** Lowest panel: borders, status and one port. */
    private static final int MIN_PANEL_HEIGHT = 4;

    /** Screen refresh period. */
    private static final long FRAME_MILLIS = 50;

    /** Suffix of the file receiving the standard error (native {@code [BLE]} messages) during a run. */
    static final String STDERR_FILE_SUFFIX = "-stderr.log";

    /** Output buffer of the terminal: large enough for a whole frame. */
    private static final int TERMINAL_BUFFER_BYTES = 64 * 1024;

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
        final String stamp = LocalDateTime.now().format(LOG_FILE_STAMP);
        final Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        final Path logFile = tmp.resolve(LOG_FILE_PREFIX + stamp + ".log");
        final Path stderrFile = tmp.resolve(LOG_FILE_PREFIX + stamp + STDERR_FILE_SUFFIX);
        final List<Handler> consoleHandlers = installLogging(logFile);
        final Process osLog = startOsLogStream();
        try (StderrCapture stderr = StderrCapture.start(stderrFile);
             BrickDsl dsl = BrickDsl.open();
             Screen screen = openScreen()) {
            context = new DashboardContext(dsl);
            screen.startScreen();
            screen.setCursorPosition(null);
            LOG.info(() -> "Tableau de bord démarré — journal complet : " + logFile);
            LOG.fine(() -> "Sortie d'erreur (messages natifs [BLE]) : " + stderr.file());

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
            shutdown(screen, logFile);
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

    /**
     * Opens the screen in the terminal Maven was started from.
     *
     * <p>Failsafe runs the test in a forked JVM whose standard streams are pipes,
     * so Lanterna's default factory would open its own Swing window, with its own
     * font. On Unix-like systems the forked JVM still has the controlling
     * terminal of Maven, reachable through {@value #CONTROLLING_TERMINAL}: the
     * dashboard draws there, with the font, colours and size of the user's
     * terminal. {@code Ctrl+C} is delivered as a key, so that quitting with it
     * still stops the motors. When there is no controlling terminal (Windows, an
     * IDE run), the default factory is used.
     *
     * @return the screen, not started yet
     * @throws IOException if no terminal at all can be opened
     */
    private static Screen openScreen() throws IOException {
        final File tty = new File(CONTROLLING_TERMINAL);
        if (tty.exists()) {
            try {
                // Buffered: Lanterna writes every escape sequence separately and flushes once per frame;
                // unbuffered, the terminal would show half-drawn frames.
                final Terminal terminal = new UnixTerminal(new FileInputStream(tty),
                        new BufferedOutputStream(new FileOutputStream(tty), TERMINAL_BUFFER_BYTES),
                        StandardCharsets.UTF_8, UnixLikeTerminal.CtrlCBehaviour.TRAP);
                return new TerminalScreen(terminal);
            } catch (IOException e) {
                LOG.warning(() -> "Terminal " + CONTROLLING_TERMINAL + " inutilisable (" + e.getMessage()
                        + "), ouverture d'une fenêtre à la place");
            }
        }
        return new DefaultTerminalFactory().createScreen();
    }

    // =========================================================================
    // Keyboard
    // =========================================================================

    private void handleKey(final KeyStroke key) {
        if (key.getKeyType() == KeyType.EOF
                || key.isCtrlDown() && key.getKeyType() == KeyType.Character
                        && Character.toLowerCase(key.getCharacter()) == 'c') {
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

    /**
     * Stops the motors and disconnects every hub, redrawing the screen until
     * they are all disconnected so that the progress stays visible.
     */
    private void shutdown(final Screen screen, final Path logFile) throws IOException {
        final DeviceDiscovery current = discovery;
        discovery = null;
        if (current != null) {
            current.stop();
        }
        final CompletableFuture<Void> closing = CompletableFuture.allOf(sessions.stream()
                .map(HubSession::closeAsync)
                .toArray(CompletableFuture[]::new));
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SHUTDOWN_TIMEOUT_SECONDS);
        while (!closing.isDone() && System.nanoTime() < deadline) {
            render(screen, logFile);
            try {
                closing.get(FRAME_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (TimeoutException | ExecutionException e) {
                // Not finished yet (closeAsync never completes exceptionally): draw the next frame.
            }
        }
        if (!closing.isDone()) {
            LOG.warning("Tous les hubs n'ont pas pu être déconnectés à temps.");
        }
        render(screen, logFile);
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
        final List<String> help = wrap(helpItems(), columns - 1);
        final boolean showLogPath = rows >= MIN_ROWS_FOR_LOG_PATH;
        final int logLines = Math.clamp((rows - 1 - help.size()) / ROWS_PER_LOG_LINE - 1, 0, MAX_LOG_LINES);
        final int footerRows = help.size() + logLines + (showLogPath ? 1 : 0);
        final int bodyTop = 1;
        final int bodyHeight = Math.max(0, rows - bodyTop - footerRows);
        drawPanels(g, bodyTop, columns, bodyHeight);
        if (mode == Mode.MENU_KIND) {
            drawKindMenu(g, columns, bodyTop, bodyHeight);
        } else if (mode == Mode.MENU_DEVICE && discovery != null) {
            drawDeviceMenu(g, columns, bodyTop, bodyHeight);
        }
        final int footerTop = bodyTop + bodyHeight;
        drawHelp(g, footerTop, columns, help);
        drawLog(g, footerTop + help.size(), columns, logLines, showLogPath ? logFile : null);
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

    /**
     * Lays the hub panels out in rows.
     *
     * <p>Panels sit side by side as long as each keeps at least
     * {@value #MIN_PANEL_WIDTH} columns. Each row of panels takes the height of
     * its tallest panel. When the rows do not fit, the panels switch to their
     * compact layout; when they still do not fit, the row of the selected hub
     * keeps the height it needs and the other rows share what is left, their
     * port lists scrolling.
     */
    private void drawPanels(final TextGraphics g, final int top, final int columns, final int height) {
        final List<HubSession> hubs = new ArrayList<>(sessions);
        if (hubs.isEmpty()) {
            g.setForegroundColor(PanelWriter.DIM);
            final String hint = "Aucun hub. Appuyez sur + pour en ajouter un.";
            g.putString(Math.max(0, (columns - hint.length()) / 2), top + height / 2, PanelWriter.fit(hint, columns));
            return;
        }
        final int perRow = Math.clamp(columns / MIN_PANEL_WIDTH, 1, hubs.size());
        boolean compact = false;
        int[] rowHeights = rowHeights(hubs, perRow, columns, false);
        if (sum(rowHeights) > height) {
            compact = true;
            rowHeights = rowHeights(hubs, perRow, columns, true);
        }
        final boolean dashboard = mode == Mode.DASHBOARD;
        fitHeights(rowHeights, height, Math.min(selected, hubs.size() - 1) / perRow);
        int rowTop = top;
        for (int row = 0; row * perRow < hubs.size(); row++) {
            final int inRow = Math.min(perRow, hubs.size() - row * perRow);
            final int panelWidth = columns / inRow;
            for (int col = 0; col < inRow; col++) {
                final int index = row * perRow + col;
                final int width = col == inRow - 1 ? columns - col * panelWidth : panelWidth;
                final PanelWriter writer = new PanelWriter(g, col * panelWidth, rowTop, width, rowHeights[row]);
                hubs.get(index).render(writer, index + 1, index == selected && dashboard, compact);
                writer.draw();
            }
            rowTop += rowHeights[row];
        }
    }

    /** Height needed by each row of panels when {@code perRow} panels share a row. */
    private static int[] rowHeights(final List<HubSession> hubs, final int perRow, final int columns,
                                    final boolean compact) {
        final int rowCount = (hubs.size() + perRow - 1) / perRow;
        final int[] heights = new int[rowCount];
        for (int i = 0; i < hubs.size(); i++) {
            final int row = i / perRow;
            final int inRow = Math.min(perRow, hubs.size() - row * perRow);
            heights[row] = Math.max(heights[row], hubs.get(i).neededHeight(columns / inRow, i + 1, compact));
        }
        return heights;
    }

    /**
     * Shrinks the row heights until they fit. The row of the selected hub keeps
     * what it needs as far as possible; the other rows share the rest in
     * proportion to their needs, never below {@value #MIN_PANEL_HEIGHT} rows.
     */
    private static void fitHeights(final int[] heights, final int available, final int selectedRow) {
        final int total = sum(heights);
        if (total <= available) {
            return;
        }
        final int others = heights.length - 1;
        heights[selectedRow] = Math.max(MIN_PANEL_HEIGHT,
                Math.min(heights[selectedRow], available - others * MIN_PANEL_HEIGHT));
        final int otherNeeds = sum(heights) - heights[selectedRow];
        int left = available - heights[selectedRow];
        int needsLeft = otherNeeds;
        for (int i = 0; i < heights.length; i++) {
            if (i == selectedRow) {
                continue;
            }
            final int share = needsLeft == 0 ? 0 : (int) ((long) heights[i] * left / needsLeft);
            needsLeft -= heights[i];
            heights[i] = Math.clamp(share, MIN_PANEL_HEIGHT, Math.max(MIN_PANEL_HEIGHT, heights[i]));
            left -= heights[i];
        }
    }

    private static int sum(final int[] values) {
        int total = 0;
        for (final int value : values) {
            total += value;
        }
        return total;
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
        final int width = Math.min(columns - 2, Math.max(Math.min(60, columns - 2), lines.stream().mapToInt(String::length).max().orElse(0) + 6));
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
            if (highlighted.contains(i)) {
                writer.anchor();
            }
            writer.line(lines.get(i), highlighted.contains(i) ? TextColor.ANSI.YELLOW_BRIGHT : PanelWriter.NORMAL);
        }
        writer.draw();
        g.setBackgroundColor(TextColor.ANSI.DEFAULT);
    }

    /** Key hints of the current mode, each kept on one line when the help wraps. */
    private List<String> helpItems() {
        return switch (mode) {
            case DASHBOARD -> List.of("+ ajouter", "Tab/1-9 hub", "↑/↓ port", "←/→ régler", "m vitesse/position",
                    "espace stop", "r réessayer", "x retirer", "q quitter");
            case MENU_KIND -> List.of("↑/↓ Entrée ou 1-" + HubKind.values().length + " choisir le type",
                    "Échap retour", "q quitter");
            case MENU_DEVICE -> List.of("↑/↓ Entrée ou 1-9 choisir l'appareil", "Échap changer de type");
        };
    }

    /** Joins the items into as few lines of at most {@code width} columns as possible. */
    private static List<String> wrap(final List<String> items, final int width) {
        final List<String> lines = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (final String item : items) {
            if (!current.isEmpty() && current.length() + 2 + item.length() > width) {
                lines.add(current.toString());
                current = new StringBuilder();
            }
            current.append(current.isEmpty() ? " " : "  ").append(item);
        }
        lines.add(current.toString());
        return lines;
    }

    private void drawHelp(final TextGraphics g, final int row, final int columns, final List<String> lines) {
        g.setBackgroundColor(TextColor.ANSI.WHITE);
        g.setForegroundColor(TextColor.ANSI.BLACK);
        for (int i = 0; i < lines.size(); i++) {
            g.putString(0, row + i, padRight(lines.get(i), columns));
        }
        g.setBackgroundColor(TextColor.ANSI.DEFAULT);
    }

    private void drawLog(final TextGraphics g, final int top, final int columns, final int lines, final Path logFile) {
        final List<DashboardLog.Entry> entries = lines == 0 ? List.of() : screenLog.last(lines);
        for (int i = 0; i < entries.size(); i++) {
            final DashboardLog.Entry entry = entries.get(i);
            g.setForegroundColor(entry.warning() ? TextColor.ANSI.YELLOW_BRIGHT : PanelWriter.NORMAL);
            g.putString(1, top + i, PanelWriter.fit(entry.text(), columns - 2));
        }
        if (logFile != null) {
            g.setForegroundColor(PanelWriter.DIM);
            g.putString(1, top + lines, PanelWriter.fit("Journal complet : " + logFile, columns - 2));
        }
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

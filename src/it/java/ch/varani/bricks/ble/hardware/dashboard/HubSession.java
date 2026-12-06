package ch.varani.bricks.ble.hardware.dashboard;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.logging.Logger;

import com.googlecode.lanterna.TextColor;

import ch.varani.bricks.ble.api.BleException;
import ch.varani.bricks.ble.api.dsl.ConnectionDsl;
import ch.varani.bricks.ble.api.dsl.DeviceDsl;
import ch.varani.bricks.ble.hardware.HardwareTestConfig;

/**
 * One hub shown on the dashboard: its connection lifecycle, the components
 * plugged into its ports and its panel.
 *
 * <p>Every BLE operation of a hub runs on the hub's own single-threaded
 * executor. Commands to one hub are therefore sent in the order of the key
 * presses, while hubs never wait for each other: connecting a hub that is
 * switched off does not block the hubs that are already in use.
 *
 * <p>The list of {@link Component components} follows what the hub reports:
 * subclasses call {@link #component(int, String)} and {@link #describe} when the
 * hub announces that a motor or a sensor was plugged in or removed. The
 * controls offered on the panel follow the kind of each component.
 *
 * <p>Thread safety: state is read by the rendering thread and written by the
 * hub executor and the notification threads; all of it is {@code volatile} or
 * held in concurrent collections.
 */
abstract class HubSession {

    /** Connection status shown on the panel. */
    enum Status {
        /** Waiting for the scanner or looking the device up. */
        SEARCHING("Recherche de l'appareil…", TextColor.ANSI.YELLOW_BRIGHT),
        /** GATT connection and service discovery in progress. */
        CONNECTING("Connexion en cours…", TextColor.ANSI.YELLOW_BRIGHT),
        /** Connected; subscribing to notifications and stopping motors. */
        INITIALISING("Initialisation…", TextColor.ANSI.YELLOW_BRIGHT),
        /** Ready to receive commands. */
        READY("Prêt", TextColor.ANSI.GREEN_BRIGHT),
        /** Connection or initialisation failed. */
        FAILED("Échec", TextColor.ANSI.RED_BRIGHT),
        /** Disconnected on request. */
        CLOSED("Déconnecté", TextColor.ANSI.WHITE);

        private final String text;
        private final TextColor color;

        Status(final String text, final TextColor color) {
            this.text = text;
            this.color = color;
        }
    }

    /** What is plugged into a port, which decides the controls offered. */
    enum Kind {
        /** Motor driven by power only (no encoder). */
        MOTOR(true),
        /** Motor with an encoder: speed or position control. */
        SERVO_MOTOR(true),
        /** Light driven like a motor (brightness = power). */
        LIGHT(true),
        /** Built-in hub device stepped through a list of values (LED colour, buzzer note). */
        SETTING(true),
        /** Read-only sensor. */
        SENSOR(false),
        /** Nothing plugged in. */
        EMPTY(false),
        /** Detection still in progress. */
        DETECTING(false),
        /** The hub did not report this port; driven like a plain motor. */
        UNDETECTED(true);

        private final boolean controllable;

        Kind(final boolean controllable) {
            this.controllable = controllable;
        }
    }

    /** A port of the hub and what is plugged into it. */
    static final class Component {
        private final int portId;
        private final String portName;
        private volatile Kind kind = Kind.DETECTING;
        private volatile String description = "détection…";
        private volatile int speed;
        private volatile boolean positionMode;
        private volatile Integer position;
        private volatile String reading;

        Component(final int portId, final String portName) {
            this.portId = portId;
            this.portName = portName;
        }

        /** Protocol port identifier. */
        int portId() {
            return portId;
        }

        /** Display name of the port (A, B…). */
        String portName() {
            return portName;
        }

        /** Kind of the plugged-in component. */
        Kind kind() {
            return kind;
        }

        /** {@code true} if the component accepts commands. */
        boolean controllable() {
            return kind.controllable;
        }

        /** Sets the last measured position, in degrees. */
        void position(final int degrees) {
            position = degrees;
        }

        /** Sets the text shown for a sensor reading. */
        void reading(final String text) {
            reading = text;
        }
    }

    /** Speed change applied by one arrow key press, in percent. */
    static final int SPEED_STEP = 10;

    /** Maximum speed magnitude, in percent. */
    static final int SPEED_MAX = 100;

    /** Rotation applied by one arrow key press in position mode, in degrees. */
    static final int POSITION_STEP_DEGREES = 15;

    /** Timeout of a single BLE command. */
    static final long COMMAND_TIMEOUT_SECONDS = 5;

    /** Time the hub has to report its ports before the remaining ones are marked undetected. */
    static final long DETECTION_TIMEOUT_SECONDS = 3;

    /** Pause before disconnecting, so that the last stop commands leave the radio. */
    private static final long DRAIN_BEFORE_DISCONNECT_MILLIS = 300;

    /** Width of the port name column (A, B, LED…). */
    private static final int PORT_NAME_WIDTH = 5;

    /** Width of the component description column. */
    private static final int DESCRIPTION_WIDTH = 20;

    /** Logger shared by all sessions; its messages appear on the dashboard. */
    protected static final Logger LOG = Logger.getLogger(HubSession.class.getName());

    private final HubKind kind;
    private final String deviceId;
    private final String deviceName;
    private final List<Component> components = new CopyOnWriteArrayList<>();
    private final ExecutorService commands;

    /** Resources shared with the dashboard. */
    protected final DashboardContext context;

    private volatile int selectedPortId = -1;
    private volatile Status status = Status.SEARCHING;
    private volatile String detail = "en attente du scanner";
    private volatile long statusSinceNanos = System.nanoTime();
    private volatile ConnectionDsl connection;

    /**
     * Creates a session; call {@link #connect()} to start it.
     *
     * @param kind       hub type
     * @param deviceId   platform device identifier
     * @param deviceName advertised name
     * @param context    shared dashboard resources
     */
    HubSession(final HubKind kind, final String deviceId, final String deviceName,
               final DashboardContext context) {
        this.kind = kind;
        this.deviceId = deviceId;
        this.deviceName = deviceName.isBlank() ? "(sans nom)" : deviceName;
        this.context = context;
        this.commands = Executors.newSingleThreadExecutor(runnable -> {
            final Thread thread = new Thread(runnable, "hub-" + this.deviceName);
            thread.setDaemon(true);
            return thread;
        });
    }

    // =========================================================================
    // Brand-specific behaviour
    // =========================================================================

    /**
     * Subscribes to notifications, reads the battery and stops every motor.
     * Runs on the hub executor right after the connection is established.
     *
     * @param conn the open connection
     * @throws Exception if the hub cannot be initialised
     */
    protected abstract void initialise(ConnectionDsl conn) throws Exception;

    /**
     * Sends a speed (or power) command to a component. Runs on the hub executor.
     *
     * @param component the component
     * @param speed     signed speed in percent (−100..100)
     * @throws Exception if the command fails
     */
    protected abstract void applySpeed(Component component, int speed) throws Exception;

    /**
     * Turns a {@link Kind#SERVO_MOTOR} by a relative angle. Runs on the hub executor.
     *
     * @param component the component
     * @param degrees   signed angle
     * @throws Exception if the command fails
     */
    protected void applyRotation(final Component component, final int degrees) throws Exception {
        throw new UnsupportedOperationException("pas de commande de position sur ce hub");
    }

    /**
     * Moves a {@link Kind#SETTING} component to its next or previous value and
     * updates its {@link Component#reading(String) reading}. Runs on the hub executor.
     *
     * @param component the component
     * @param direction +1 or −1
     * @throws Exception if the command fails
     */
    protected void applyStep(final Component component, final int direction) throws Exception {
        throw new UnsupportedOperationException("réglage non pris en charge sur ce hub");
    }

    /**
     * Brings a {@link Kind#SETTING} component back to rest (stop all, disconnect).
     * Runs on the hub executor. Does nothing by default.
     *
     * @param component the component
     * @throws Exception if the command fails
     */
    protected void resetSetting(final Component component) throws Exception {
        // nothing to reset by default
    }

    /**
     * Writes the battery line of the panel.
     *
     * @param writer the panel being drawn
     */
    protected abstract void renderBattery(PanelWriter writer);

    /**
     * Writes brand-specific lines below the components (LED…).
     *
     * @param writer the panel being drawn
     */
    protected void renderExtras(final PanelWriter writer) {
        // No extra lines by default.
    }

    /** Releases brand-specific resources (scheduled tasks…). Runs on the hub executor. */
    protected void onClose() {
        // Nothing to release by default.
    }

    // =========================================================================
    // Components
    // =========================================================================

    /**
     * Returns the component of a port, creating it if needed. Components are
     * kept sorted by port identifier.
     *
     * @param portId   protocol port identifier
     * @param portName display name
     * @return the component
     */
    protected final synchronized Component component(final int portId, final String portName) {
        for (final Component c : components) {
            if (c.portId == portId) {
                return c;
            }
        }
        final Component created = new Component(portId, portName);
        components.add(created);
        components.sort(Comparator.comparingInt(Component::portId));
        return created;
    }

    /**
     * Records what is plugged into a port. Resets the speed and the mode when
     * the component changes.
     *
     * @param component   the port
     * @param newKind     kind of the plugged-in component
     * @param description display name of the component
     */
    protected final void describe(final Component component, final Kind newKind, final String description) {
        final boolean changed = component.kind != newKind || !component.description.equals(description);
        component.kind = newKind;
        component.description = description;
        if (changed) {
            component.speed = 0;
            component.positionMode = false;
            component.position = null;
            component.reading = null;
            if (newKind != Kind.DETECTING) {
                LOG.info(() -> label() + " : port " + component.portName + " → " + description);
            }
        }
    }

    /**
     * Marks the ports still being detected as undetected after
     * {@link #DETECTION_TIMEOUT_SECONDS}. They can then be driven as plain motors.
     */
    protected final void scheduleDetectionTimeout() {
        context.scheduler().schedule(() -> {
            for (final Component c : components) {
                if (c.kind == Kind.DETECTING) {
                    describe(c, Kind.UNDETECTED, "non signalé (commandé comme moteur)");
                }
            }
        }, DETECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Finds a component by port identifier.
     *
     * @param portId protocol port identifier
     * @return the component, or {@code null}
     */
    protected final Component findComponent(final int portId) {
        for (final Component c : components) {
            if (c.portId == portId) {
                return c;
            }
        }
        return null;
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    /** Looks the device up and connects to it in the background. */
    final void connect() {
        commands.execute(this::doConnect);
    }

    /** Retries the connection if it failed. */
    final void retry() {
        if (status != Status.FAILED) {
            LOG.info(() -> label() + " : rien à réessayer (" + status.text + ")");
            return;
        }
        setStatus(Status.SEARCHING, "en attente du scanner");
        connect();
    }

    /**
     * Stops every motor, disconnects and shuts the hub executor down.
     *
     * @return a future completing once the hub is disconnected
     */
    final CompletableFuture<Void> closeAsync() {
        final CompletableFuture<Void> done = CompletableFuture.runAsync(this::doClose, commands);
        commands.shutdown();
        return done.exceptionally(error -> null);
    }

    private void doConnect() {
        Status phase = Status.SEARCHING;
        try {
            final DeviceDsl device;
            context.acquireScanner();
            try {
                setStatus(Status.SEARCHING, "");
                device = context.dsl().scan()
                        .forService(null)
                        .withDeviceId(deviceId)
                        .timeoutSeconds(HardwareTestConfig.SCAN_TIMEOUT_SECONDS)
                        .first();
            } finally {
                context.releaseScanner();
            }

            phase = Status.CONNECTING;
            setStatus(Status.CONNECTING, "");
            LOG.info(() -> label() + " : connexion…");
            final ConnectionDsl conn = CompletableFuture.supplyAsync(() -> {
                try {
                    return device.thenConnect();
                } catch (BleException e) {
                    throw new CompletionException(e);
                }
            }, context.background()).get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            connection = conn;

            phase = Status.INITIALISING;
            setStatus(Status.INITIALISING, "");
            initialise(conn);
            setStatus(Status.READY, "");
            LOG.info(() -> label() + " : prêt.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(phase, "interrompu");
        } catch (TimeoutException e) {
            fail(phase, "délai dépassé (" + HardwareTestConfig.CONNECT_TIMEOUT_SECONDS + " s)");
        } catch (Exception e) {
            fail(phase, rootMessage(e));
        }
    }

    private void fail(final Status phase, final String reason) {
        final String what = switch (phase) {
            case SEARCHING -> "introuvable (éteint ou hors de portée ?)";
            case CONNECTING -> "connexion impossible : " + reason;
            default -> "initialisation impossible : " + reason;
        };
        setStatus(Status.FAILED, what);
        LOG.warning(() -> label() + " : " + what + " — r = réessayer, x = retirer");
    }

    private void doClose() {
        final ConnectionDsl conn = connection;
        if (status == Status.READY) {
            for (final Component c : components) {
                if (c.controllable()) {
                    stop(c);
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(DRAIN_BEFORE_DISCONNECT_MILLIS));
        }
        onClose();
        if (conn != null) {
            try {
                conn.done();
            } catch (BleException e) {
                LOG.warning(() -> label() + " : erreur de déconnexion : " + e.getMessage());
            }
        }
        connection = null;
        setStatus(Status.CLOSED, "");
        LOG.info(() -> label() + " : déconnecté.");
    }

    // =========================================================================
    // Controls (called from the UI thread)
    // =========================================================================

    /**
     * Moves the selection to the next or previous controllable component.
     *
     * @param delta +1 for the next component, −1 for the previous one
     */
    final void selectComponent(final int delta) {
        final List<Component> controllable = components.stream().filter(Component::controllable).toList();
        if (controllable.isEmpty()) {
            return;
        }
        final int current = controllable.indexOf(selectedComponent());
        final int next = Math.floorMod(Math.max(current, 0) + delta, controllable.size());
        selectedPortId = controllable.get(next).portId;
    }

    /**
     * Adjusts the selected component: speed ±{@value #SPEED_STEP} %, or
     * rotation ±{@value #POSITION_STEP_DEGREES}° in position mode.
     *
     * @param direction +1 or −1
     */
    final void adjust(final int direction) {
        final Component c = selectedComponent();
        if (!isReady() || c == null) {
            return;
        }
        if (c.kind == Kind.SETTING) {
            commands.execute(() -> {
                try {
                    applyStep(c, direction);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    LOG.warning(() -> label() + " : réglage " + c.portName + " refusé : " + rootMessage(e));
                }
            });
            return;
        }
        if (c.positionMode) {
            final int degrees = direction * POSITION_STEP_DEGREES;
            commands.execute(() -> {
                try {
                    applyRotation(c, degrees);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    LOG.warning(() -> label() + " : rotation port " + c.portName + " refusée : " + rootMessage(e));
                }
            });
            return;
        }
        final int speed = Math.clamp(c.speed + (long) direction * SPEED_STEP, -SPEED_MAX, SPEED_MAX);
        c.speed = speed;
        commands.execute(() -> sendSpeed(c, speed));
    }

    /** Switches the selected servo motor between speed and position control. */
    final void toggleMode() {
        final Component c = selectedComponent();
        if (!isReady() || c == null) {
            return;
        }
        if (c.kind != Kind.SERVO_MOTOR) {
            LOG.info(() -> label() + " : port " + c.portName + " — pas de mode position (" + c.description + ")");
            return;
        }
        c.speed = 0;
        commands.execute(() -> sendSpeed(c, 0));
        c.positionMode = !c.positionMode;
        LOG.info(() -> label() + " : port " + c.portName + " en mode " + (c.positionMode ? "position" : "vitesse"));
    }

    /** Stops every motor of this hub. */
    final void stopAll() {
        if (!isReady()) {
            return;
        }
        for (final Component c : components) {
            if (c.controllable()) {
                commands.execute(() -> stop(c));
            }
        }
        LOG.info(() -> label() + " : tous les moteurs arrêtés.");
    }

    private Component selectedComponent() {
        Component first = null;
        for (final Component c : components) {
            if (c.controllable()) {
                if (c.portId == selectedPortId) {
                    return c;
                }
                if (first == null) {
                    first = c;
                }
            }
        }
        return first;
    }

    /** Stops a motor or resets a setting. Runs on the hub executor. */
    private void stop(final Component c) {
        if (c.kind != Kind.SETTING) {
            c.speed = 0;
            sendSpeed(c, 0);
            return;
        }
        try {
            resetSetting(c);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warning(() -> label() + " : arrêt " + c.portName + " refusé : " + rootMessage(e));
        }
    }

    private void sendSpeed(final Component c, final int speed) {
        try {
            applySpeed(c, speed);
            LOG.fine(() -> label() + " port " + c.portName + " : " + speed + " %");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warning(() -> label() + " : commande port " + c.portName + " refusée : " + rootMessage(e));
        }
    }

    // =========================================================================
    // Accessors
    // =========================================================================

    /** {@code true} once the hub accepts commands. */
    final boolean isReady() {
        return status == Status.READY;
    }

    /** Hub type. */
    final HubKind kind() {
        return kind;
    }

    /** Platform device identifier. */
    final String deviceId() {
        return deviceId;
    }

    /** {@code true} while the session holds, or is acquiring, the device. */
    final boolean isActive() {
        return status != Status.FAILED && status != Status.CLOSED;
    }

    /** Short label used in log messages, e.g. {@code WeDo 2.0 'LPF2 Smart Hub'}. */
    final String label() {
        return kind.label() + " '" + deviceName + "'";
    }

    /** Current connection, or {@code null} if not connected. */
    protected final ConnectionDsl connection() {
        return connection;
    }

    /**
     * Runs a task on the hub executor, unless the hub is being closed.
     *
     * @param task the task
     */
    protected final void runOnHub(final Runnable task) {
        if (!commands.isShutdown()) {
            commands.execute(task);
        }
    }

    private void setStatus(final Status newStatus, final String newDetail) {
        status = newStatus;
        detail = newDetail;
        statusSinceNanos = System.nanoTime();
    }

    // =========================================================================
    // Rendering (UI thread)
    // =========================================================================

    /**
     * Draws the whole panel.
     *
     * @param writer  the panel area
     * @param number  1-based position of the hub (its selection key)
     * @param active  {@code true} if this hub receives the keyboard commands
     */
    final void render(final PanelWriter writer, final int number, final boolean active) {
        writer.frame(number + " · " + kind.label() + " — " + deviceName, active);

        final Status current = status;
        final StringBuilder state = new StringBuilder("État : ").append(current.text);
        if (current == Status.SEARCHING || current == Status.CONNECTING || current == Status.INITIALISING) {
            final long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - statusSinceNanos);
            state.append(' ').append(seconds).append(" s");
        }
        if (!detail.isEmpty()) {
            state.append(" — ").append(detail);
        }
        writer.line(state.toString(), current.color);
        if (current == Status.FAILED) {
            writer.line("r = réessayer   x = retirer ce hub", TextColor.ANSI.YELLOW);
        }
        writer.line("ID : " + deviceId, PanelWriter.DIM);
        renderBattery(writer);
        writer.blank();

        if (current != Status.READY && current != Status.INITIALISING) {
            return;
        }
        writer.line(active ? "Ports  (↑/↓ choisir, ←/→ régler, m vitesse/position, espace stop)" : "Ports",
                PanelWriter.DIM);
        if (components.isEmpty()) {
            writer.line("  détection des composants…", PanelWriter.DIM);
        }
        final Component selectedOne = active ? selectedComponent() : null;
        final int barWidth = Math.clamp(writer.innerWidth() - DESCRIPTION_WIDTH - PORT_NAME_WIDTH - 18, 4, 24);
        for (final Component c : components) {
            final boolean selected = c == selectedOne;
            final String head = (selected ? "> " : "  ") + String.format("%-" + PORT_NAME_WIDTH + "s", c.portName)
                    + String.format("%-" + DESCRIPTION_WIDTH + "s", PanelWriter.fit(c.description, DESCRIPTION_WIDTH));
            writer.line(head + " " + control(c, barWidth), componentColor(c, selected));
        }
        renderExtras(writer);
    }

    private static String control(final Component c, final int barWidth) {
        final Integer pos = c.position;
        final String angle = pos == null ? "" : String.format("  %d°", pos);
        if (c.positionMode) {
            return "[position]" + (pos == null ? " --°" : angle) + "  (←/→ ±" + POSITION_STEP_DEGREES + "°)";
        }
        if (c.controllable() && c.kind != Kind.SETTING) {
            return PanelWriter.speedBar(c.speed, barWidth) + String.format(" %+4d %%", c.speed) + angle;
        }
        final String reading = c.reading;
        return reading == null ? "" : reading;
    }

    private static TextColor componentColor(final Component c, final boolean selected) {
        if (selected) {
            return TextColor.ANSI.CYAN_BRIGHT;
        }
        if (!c.controllable() || c.kind == Kind.SETTING) {
            return c.kind == Kind.SENSOR || c.kind == Kind.SETTING ? PanelWriter.NORMAL : PanelWriter.DIM;
        }
        if (c.speed == 0) {
            return PanelWriter.NORMAL;
        }
        return c.speed < 0 ? TextColor.ANSI.YELLOW : TextColor.ANSI.GREEN_BRIGHT;
    }

    /**
     * Formats a battery percentage line.
     *
     * @param writer  the panel
     * @param percent battery level, or negative when not yet known
     * @param suffix  extra text after the percentage (may be empty)
     */
    protected static void renderBatteryPercent(final PanelWriter writer, final int percent, final String suffix) {
        final int barWidth = Math.clamp(writer.innerWidth() - 24, 4, 30);
        final String value = percent < 0 ? "--- %" : String.format("%3d %%", percent);
        writer.line("Batterie " + PanelWriter.percentBar(percent, barWidth) + " " + value + suffix,
                batteryColor(percent));
    }

    private static TextColor batteryColor(final int percent) {
        if (percent < 0) {
            return PanelWriter.DIM;
        }
        if (percent <= 20) {
            return TextColor.ANSI.RED_BRIGHT;
        }
        return percent <= 50 ? TextColor.ANSI.YELLOW : TextColor.ANSI.GREEN;
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    /**
     * Returns the most specific message of an exception chain.
     *
     * @param error the error
     * @return a short, human-readable message
     */
    static String rootMessage(final Throwable error) {
        Throwable cause = error;
        while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        final String message = cause.getMessage();
        return message == null ? cause.getClass().getSimpleName() : message;
    }

    /**
     * Formats bytes as hexadecimal, for FINE-level diagnostics.
     *
     * @param data bytes
     * @return e.g. {@code 01 00 02}
     */
    static String hex(final byte[] data) {
        final StringBuilder sb = new StringBuilder();
        for (final byte b : data) {
            sb.append(String.format("%02X ", b & 0xFF));
        }
        return sb.toString().trim();
    }

    /**
     * Subscriber that forwards every item to a consumer and logs errors.
     *
     * @param owner  session owning the subscription (for log messages)
     * @param what   short description of the stream
     * @param onItem consumer of the received payloads
     * @return a subscriber requesting an unbounded number of items
     */
    protected static Flow.Subscriber<byte[]> subscriber(final HubSession owner, final String what,
                                                       final Consumer<byte[]> onItem) {
        return new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(final Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(final byte[] item) {
                if (item != null) {
                    LOG.fine(() -> owner.label() + " : notification " + what + " = " + hex(item));
                    onItem.accept(item);
                }
            }

            @Override
            public void onError(final Throwable throwable) {
                LOG.warning(() -> owner.label() + " : notifications " + what + " interrompues : "
                        + rootMessage(throwable));
            }

            @Override
            public void onComplete() {
                LOG.fine(() -> owner.label() + " : notifications " + what + " terminées");
            }
        };
    }
}

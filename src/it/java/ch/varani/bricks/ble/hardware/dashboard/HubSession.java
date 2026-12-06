package ch.varani.bricks.ble.hardware.dashboard;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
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
 * <p>The library reports no disconnection event. A hub that switches itself
 * off (flat battery) or goes out of range is noticed by the first command it
 * rejects: every {@value #KEEP_ALIVE_SECONDS} s a {@link #keepAlive()} request
 * (a battery query, which also refreshes the level shown) is sent for that
 * purpose. The session then releases the connection, stops sending commands
 * and offers to reconnect, instead of reporting every rejected command.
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

    /** Interval between two {@link #keepAlive()} requests. */
    static final long KEEP_ALIVE_SECONDS = 5;

    /** Pause before disconnecting, so that the last stop commands leave the radio. */
    private static final long DRAIN_BEFORE_DISCONNECT_MILLIS = 300;

    /** Separator between the status and the device identifier on the first line. */
    private static final String ID_SEPARATOR = "   ID ";

    /** Width of the selection marker ({@code "> "}) in front of a port. */
    private static final int SELECTION_MARK_WIDTH = 2;

    /** Room kept for the gauge and its value before a description column is shown. */
    private static final int CONTROL_MIN_WIDTH = 22;

    /** Narrowest useful description column; below this it is left out. */
    private static final int DESCRIPTION_MIN_WIDTH = 7;

    /** Width of the text after a speed gauge: {@code " +100 %  360°"}. */
    private static final int CONTROL_TEXT_WIDTH = 13;

    /** Narrowest speed gauge. */
    private static final int BAR_MIN_WIDTH = 6;

    /** Widest speed gauge. */
    private static final int BAR_MAX_WIDTH = 20;

    /** Width of the text around a battery gauge: label, percentage and voltage. */
    private static final int BATTERY_TEXT_WIDTH = 32;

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
    private volatile ScheduledFuture<?> keepAliveTask;
    private volatile boolean portsReported;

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
     * Battery level shown on the panel.
     *
     * @return level in percent, or a negative number while it is not known
     */
    protected abstract int batteryPercent();

    /**
     * Extra battery information shown after the percentage when there is room,
     * e.g. the measured voltage.
     *
     * @return the text, possibly empty
     */
    protected String batteryDetail() {
        return "";
    }


    /**
     * Sends a request the hub accepts only while it is connected, typically a
     * battery query. Called every {@value #KEEP_ALIVE_SECONDS} s on the hub
     * executor while the hub is ready; a failure means the connection is lost.
     * Does nothing by default.
     *
     * @throws Exception if the request fails
     */
    protected void keepAlive() throws Exception {
        // No request by default: the loss is then noticed by the next command.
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
                    onDetectionTimeout(c);
                }
            }
        }, DETECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Records that the hub reports what is plugged into its ports. Subclasses
     * call it on every attached-I/O message, internal ports included.
     */
    protected final void portsReported() {
        portsReported = true;
    }

    /**
     * Decides what a port the hub did not report within
     * {@link #DETECTION_TIMEOUT_SECONDS} becomes.
     *
     * <p>A hub that reports its ports announces only those with something
     * plugged in: once it has reported at least one port (internal ones
     * included), a port it kept silent about is empty. A hub that reported
     * nothing at all may simply not report its ports, so the port is then
     * offered as a plain motor.
     *
     * @param component a port still being detected
     */
    protected void onDetectionTimeout(final Component component) {
        if (portsReported) {
            describe(component, Kind.EMPTY, "rien de branché");
        } else {
            describe(component, Kind.UNDETECTED, "non signalé (commandé comme moteur)");
        }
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
            components.clear();
            portsReported = false;
            setStatus(Status.INITIALISING, "");
            initialise(conn);
            setStatus(Status.READY, "");
            keepAliveTask = context.scheduler().scheduleAtFixedRate(() -> runOnHub(this::doKeepAlive),
                    KEEP_ALIVE_SECONDS, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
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
        release();
    }

    /** Sends the keep-alive request. Runs on the hub executor. */
    private void doKeepAlive() {
        if (!isReady()) {
            return;
        }
        try {
            keepAlive();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            connectionLost(rootMessage(e));
        }
    }

    /**
     * Reports a command the hub rejected. Runs on the hub executor.
     *
     * <p>A command the session itself does not support is only reported. Any
     * other failure means that the hub no longer answers: the connection is
     * released once, and the commands still queued are dropped.
     */
    private void commandFailed(final String what, final Exception e) {
        if (e instanceof UnsupportedOperationException) {
            LOG.warning(() -> label() + " : " + what + " : " + e.getMessage());
            return;
        }
        connectionLost(what + " refusée : " + rootMessage(e));
    }

    /** Marks a ready hub as lost and releases its connection. Runs on the hub executor. */
    private void connectionLost(final String reason) {
        if (status != Status.READY) {
            return;
        }
        setStatus(Status.FAILED, "connexion perdue (pile vide, hub éteint ou hors de portée ?)");
        LOG.warning(() -> label() + " : connexion perdue (pile vide, hub éteint ou hors de portée ?) — "
                + reason + " — r = reconnecter, x = retirer");
        release();
    }

    /**
     * Stops the keep-alive requests, releases brand-specific resources and
     * closes the connection, if any. Runs on the hub executor.
     */
    private void release() {
        final ScheduledFuture<?> task = keepAliveTask;
        keepAliveTask = null;
        if (task != null) {
            task.cancel(false);
        }
        onClose();
        final ConnectionDsl conn = connection;
        connection = null;
        if (conn != null) {
            try {
                conn.done();
            } catch (BleException e) {
                LOG.fine(() -> label() + " : erreur de déconnexion : " + e.getMessage());
            }
        }
    }

    private void doClose() {
        if (status == Status.READY) {
            for (final Component c : components) {
                if (c.controllable()) {
                    stop(c);
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(DRAIN_BEFORE_DISCONNECT_MILLIS));
        }
        release();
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
                    if (isReady()) {
                        applyStep(c, direction);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    commandFailed("réglage " + c.portName, e);
                }
            });
            return;
        }
        if (c.positionMode) {
            final int degrees = direction * POSITION_STEP_DEGREES;
            commands.execute(() -> {
                try {
                    if (isReady()) {
                        applyRotation(c, degrees);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    commandFailed("rotation port " + c.portName, e);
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
        if (!isReady()) {
            return;
        }
        try {
            resetSetting(c);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            commandFailed("arrêt " + c.portName, e);
        }
    }

    /** Sends a speed command, unless the hub is no longer ready. Runs on the hub executor. */
    private void sendSpeed(final Component c, final int speed) {
        if (!isReady()) {
            return;
        }
        try {
            applySpeed(c, speed);
            LOG.fine(() -> label() + " port " + c.portName + " : " + speed + " %");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            commandFailed("commande port " + c.portName, e);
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
     * Collects the lines of the panel; the caller draws them with
     * {@link PanelWriter#draw()}.
     *
     * <p>The layout follows the panel width: the device identifier joins the
     * status line only when there is room for it, and the description and gauge
     * columns of the ports shrink, then the description disappears, on narrow
     * panels. The port list scrolls when the panel is too short for it. In
     * compact mode the status and a short battery gauge share the first line.
     *
     * @param writer  the panel area
     * @param number  1-based position of the hub (its selection key)
     * @param active  {@code true} if this hub receives the keyboard commands
     * @param compact {@code true} to use as few lines as possible
     */
    final void render(final PanelWriter writer, final int number, final boolean active, final boolean compact) {
        writer.frame(number + " · " + kind.label() + " — " + deviceName, active);
        final int inner = writer.innerWidth();

        final Status current = status;
        final StringBuilder state = new StringBuilder(current.text);
        if (current == Status.SEARCHING || current == Status.CONNECTING || current == Status.INITIALISING) {
            final long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - statusSinceNanos);
            state.append(' ').append(seconds).append(" s");
        }
        if (!detail.isEmpty()) {
            state.append(" — ").append(detail);
        }
        final int percent = batteryPercent();
        final List<PanelWriter.Segment> header = new ArrayList<>();
        if (compact) {
            header.add(new PanelWriter.Segment("Bat. " + batteryPercentText(percent).strip() + "   ", batteryColor(percent)));
        }
        header.add(new PanelWriter.Segment(state.toString(), current.color));
        if (!compact && state.length() + ID_SEPARATOR.length() + deviceId.length() <= inner) {
            header.add(new PanelWriter.Segment(ID_SEPARATOR + deviceId, PanelWriter.DIM));
        }
        writer.segments(header);
        if (current == Status.FAILED) {
            writer.line("r = réessayer   x = retirer ce hub", TextColor.ANSI.YELLOW);
        }
        if (!compact) {
            final int barWidth = Math.clamp(inner - BATTERY_TEXT_WIDTH, BAR_MIN_WIDTH, BAR_MAX_WIDTH);
            writer.line("Batterie " + PanelWriter.percentBar(percent, barWidth) + " " + batteryPercentText(percent)
                    + batteryDetail(), batteryColor(percent));
        }

        if (current != Status.READY && current != Status.INITIALISING) {
            return;
        }
        writer.startScrolling();
        if (components.isEmpty()) {
            writer.line("détection des composants…", PanelWriter.DIM);
            return;
        }
        final int portWidth = components.stream().mapToInt(c -> c.portName.length()).max().orElse(1) + 1;
        final int longest = components.stream().mapToInt(c -> c.description.length()).max().orElse(0);
        final int room = inner - SELECTION_MARK_WIDTH - portWidth - CONTROL_MIN_WIDTH;
        final int descriptionWidth = room < DESCRIPTION_MIN_WIDTH ? 0 : Math.min(longest + 1, room);
        final int barWidth = Math.clamp(
                inner - SELECTION_MARK_WIDTH - portWidth - descriptionWidth - CONTROL_TEXT_WIDTH,
                BAR_MIN_WIDTH, BAR_MAX_WIDTH);
        final Component selectedOne = active ? selectedComponent() : null;
        for (final Component c : components) {
            final boolean selected = c == selectedOne;
            if (selected) {
                writer.anchor();
            }
            final String description = descriptionWidth == 0 ? ""
                    : String.format("%-" + descriptionWidth + "s", PanelWriter.fit(c.description, descriptionWidth - 1));
            writer.line((selected ? "> " : "  ") + String.format("%-" + portWidth + "s", c.portName)
                    + description + control(c, barWidth), componentColor(c, selected));
        }
    }

    /**
     * Height the panel needs to show all its lines at a given width.
     *
     * @param width  panel width, borders included
     * @param number  1-based position of the hub
     * @param compact {@code true} for the compact layout
     * @return number of rows, borders included
     */
    final int neededHeight(final int width, final int number, final boolean compact) {
        final PanelWriter probe = PanelWriter.measure(width);
        render(probe, number, false, compact);
        return probe.neededHeight();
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
     * Formats a battery percentage.
     *
     * @param percent battery level, or negative when not yet known
     * @return e.g. {@code " 80 %"} or {@code "--- %"}
     */
    private static String batteryPercentText(final int percent) {
        return percent < 0 ? "--- %" : String.format("%3d %%", percent);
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

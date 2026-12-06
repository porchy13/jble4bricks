package ch.varani.bricks.ble.hardware.dashboard;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import ch.varani.bricks.ble.api.dsl.ConnectionDsl;
import ch.varani.bricks.ble.api.dsl.LegoDsl;
import ch.varani.bricks.ble.device.lego.LegoColor;
import ch.varani.bricks.ble.device.lego.LegoProtocolConstants;

/**
 * LEGO Powered Up hub speaking LWP3 (City Hub, Technic Hub, Boost Move Hub).
 *
 * <p>The ports follow the hub's <em>Hub Attached I/O</em> messages:
 * <ul>
 *   <li>motors with an encoder (Technic L/XL, angular motors, Boost motor) are
 *       {@link Kind#SERVO_MOTOR servo motors}: speed control with
 *       {@code StartSpeed}, or position control with {@code StartSpeedForDegrees};
 *       their position (mode {@value #POSITION_MODE}) is reported continuously;</li>
 *   <li>motors without an encoder (train motor, Power Functions M) and lights are
 *       driven by power with {@code WriteDirectModeData} mode {@value #POWER_MODE};</li>
 *   <li>sensors are listed but not read.</li>
 * </ul>
 *
 * <p>Internal devices are shown as well when the hub reports them: the hub
 * RGB LED is a {@link Kind#SETTING} row cycling through the LWP3 colours, and
 * the internal motion sensors (tilt, accelerometer, gyroscope) and the
 * temperature sensor are listed. The current and voltage sensors are not
 * shown: the battery level already covers them.
 *
 * <p>Battery level comes from the Battery Voltage hub property, requested
 * again by every {@linkplain #keepAlive() keep-alive request}.
 */
final class LegoHubSession extends HubSession {

    /** Port identifiers from this value upwards are internal to the hub (LED, current, voltage…). */
    private static final int FIRST_INTERNAL_PORT = LegoProtocolConstants.CITY_HUB_PORT_LED;

    /** Ports shown before the hub reports them (City Hub A and B). */
    private static final int[] EXPECTED_PORTS = {
        LegoProtocolConstants.CITY_HUB_PORT_A,
        LegoProtocolConstants.CITY_HUB_PORT_B,
    };

    /** LWP3 output mode of the plain power command (WriteDirectModeData). */
    private static final int POWER_MODE = 0;

    /** LWP3 input mode reporting the encoder position in degrees on tacho motors. */
    private static final int POSITION_MODE = 2;

    /** Minimum position change (degrees) that triggers a Port Value notification. */
    private static final int POSITION_DELTA = 1;

    /** Speed used for position moves, in percent. */
    private static final int ROTATION_SPEED = 30;

    /** Maximum power for speed and position commands, in percent. */
    private static final int MAX_POWER = 100;

    /** Length of a Hub Attached I/O "attached" message up to the IO type ID. */
    private static final int ATTACHED_IO_LENGTH = 7;

    /** Length of a Battery Voltage update: header (3), property, operation, value. */
    private static final int BATTERY_UPDATE_LENGTH = 6;

    /** Length of a Port Value (Single) message carrying a 32-bit value. */
    private static final int PORT_VALUE_INT32_LENGTH = 8;

    /** Hub Attached I/O event: detached. */
    private static final int EVENT_DETACHED = 0;

    /** Hub Attached I/O event: attached. */
    private static final int EVENT_ATTACHED = 1;

    /** IO types of motors with an encoder (servo motors). */
    private static final Set<Integer> SERVO_TYPES = Set.of(
            LegoProtocolConstants.DEVICE_TYPE_MEDIUM_LINEAR_MOTOR,
            LegoProtocolConstants.DEVICE_TYPE_MOVE_HUB_MEDIUM_LINEAR_MOTOR,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_LARGE_LINEAR_MOTOR,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_XLARGE_LINEAR_MOTOR,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_SMALL_ANGULAR_MOTOR,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_ANGULAR_MOTOR,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_LARGE_ANGULAR_MOTOR,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_ANGULAR_MOTOR_GREY,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_LARGE_ANGULAR_MOTOR_GREY);

    /** IO types of motors without an encoder. */
    private static final Set<Integer> PLAIN_MOTOR_TYPES = Set.of(
            LegoProtocolConstants.DEVICE_TYPE_SIMPLE_MEDIUM_LINEAR_MOTOR,
            LegoProtocolConstants.DEVICE_TYPE_TRAIN_MOTOR,
            LegoProtocolConstants.DEVICE_TYPE_DUPLO_TRAIN_BASE_MOTOR);

    /** Display names of the internal sensors shown on the panel. */
    private static final Map<Integer, String> INTERNAL_SENSORS = Map.of(
            LegoProtocolConstants.DEVICE_TYPE_MOVE_HUB_TILT_SENSOR, "capteur d'inclinaison interne",
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_TILT_SENSOR, "capteur d'inclinaison interne",
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_ACCELEROMETER, "accéléromètre interne",
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_GYRO_SENSOR, "gyroscope interne",
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_TEMPERATURE_SENSOR, "température interne");

    /** Value of {@link #ledIndex} until the LED colour is changed from the dashboard. */
    private static final int LED_UNCHANGED = -1;

    /** Display names of the known IO types. */
    private static final Map<Integer, String> NAMES = Map.ofEntries(
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_SIMPLE_MEDIUM_LINEAR_MOTOR, "moteur M (simple)"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TRAIN_MOTOR, "moteur de train"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_DUPLO_TRAIN_BASE_MOTOR, "moteur train Duplo"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_LIGHT, "éclairage LED"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_MEDIUM_LINEAR_MOTOR, "moteur M (Boost)"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_MOVE_HUB_MEDIUM_LINEAR_MOTOR, "moteur interne Boost"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_LARGE_LINEAR_MOTOR, "moteur L"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_XLARGE_LINEAR_MOTOR, "moteur XL"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_SMALL_ANGULAR_MOTOR, "moteur angulaire S"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_ANGULAR_MOTOR, "moteur angulaire M"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_LARGE_ANGULAR_MOTOR, "moteur angulaire L"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_ANGULAR_MOTOR_GREY, "moteur angulaire M"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_LARGE_ANGULAR_MOTOR_GREY, "moteur angulaire L"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TILT_SENSOR, "capteur d'inclinaison"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_MOTION_SENSOR, "capteur de mouvement"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_COLOR_DISTANCE_SENSOR, "capteur couleur/distance"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_COLOR_SENSOR, "capteur de couleur"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_DISTANCE_SENSOR, "capteur de distance"),
            Map.entry(LegoProtocolConstants.DEVICE_TYPE_TECHNIC_FORCE_SENSOR, "capteur de force"));

    private final AtomicInteger battery = new AtomicInteger(-1);
    private volatile LegoDsl lego;
    private volatile int ledIndex = LED_UNCHANGED;

    LegoHubSession(final String deviceId, final String deviceName, final DashboardContext context) {
        super(HubKind.LEGO_HUB, deviceId, deviceName, context);
    }

    @Override
    protected void initialise(final ConnectionDsl conn) throws Exception {
        final LegoDsl dsl = conn.asLego();
        lego = dsl;
        ledIndex = LED_UNCHANGED;
        for (final int portId : EXPECTED_PORTS) {
            component(portId, portName(portId));
        }
        dsl.notifications().subscribe(subscriber(this, "LWP3", this::onMessage));
        scheduleDetectionTimeout();
        dsl.enableBatteryVoltageUpdates().get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        dsl.requestBatteryVoltage().get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /** Requests the Battery Voltage property; the answer arrives as a Hub Properties update. */
    @Override
    protected void keepAlive() throws Exception {
        lego.requestBatteryVoltage().get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private void onMessage(final byte[] msg) {
        if (msg.length < 4) {
            return;
        }
        final int type = msg[2] & 0xFF;
        if (type == LegoProtocolConstants.MSG_HUB_ATTACHED_IO) {
            onAttachedIo(msg);
        } else if (type == LegoProtocolConstants.MSG_PORT_VALUE_SINGLE && msg.length >= PORT_VALUE_INT32_LENGTH) {
            final Component c = findComponent(msg[3] & 0xFF);
            if (c != null && c.kind() == Kind.SERVO_MOTOR) {
                c.position((msg[4] & 0xFF) | (msg[5] & 0xFF) << 8 | (msg[6] & 0xFF) << 16 | msg[7] << 24);
            }
        } else if (type == LegoProtocolConstants.MSG_HUB_PROPERTIES
                && msg.length >= BATTERY_UPDATE_LENGTH
                && (msg[3] & 0xFF) == LegoProtocolConstants.HUB_PROP_BATTERY_VOLTAGE
                && (msg[4] & 0xFF) == LegoProtocolConstants.HUB_PROP_OP_UPDATE) {
            final int level = msg[5] & 0xFF;
            final int previous = battery.getAndSet(level);
            if (previous < 0) {
                LOG.info(() -> label() + " : batterie " + level + " %");
            } else if (previous != level) {
                LOG.fine(() -> label() + " : batterie " + level + " %");
            }
        }
    }

    private void onAttachedIo(final byte[] msg) {
        if (msg.length < 5) {
            return;
        }
        portsReported();
        final int portId = msg[3] & 0xFF;
        if (portId >= FIRST_INTERNAL_PORT) {
            onInternalDevice(portId, msg);
            return;
        }
        final Component c = component(portId, portName(portId));
        final int event = msg[4] & 0xFF;
        if (event == EVENT_DETACHED) {
            describe(c, Kind.EMPTY, "rien de branché");
            return;
        }
        if (event != EVENT_ATTACHED || msg.length < ATTACHED_IO_LENGTH) {
            return;
        }
        final int ioType = (msg[5] & 0xFF) | (msg[6] & 0xFF) << 8;
        final String name = NAMES.getOrDefault(ioType, String.format("composant type 0x%02X", ioType));
        if (SERVO_TYPES.contains(ioType)) {
            describe(c, Kind.SERVO_MOTOR, name);
            runOnHub(() -> subscribePosition(c));
        } else if (PLAIN_MOTOR_TYPES.contains(ioType)) {
            describe(c, Kind.MOTOR, name);
        } else if (ioType == LegoProtocolConstants.DEVICE_TYPE_LIGHT) {
            describe(c, Kind.LIGHT, name);
        } else {
            describe(c, Kind.SENSOR, name + " (non lu)");
        }
    }

    /** Shows the internal devices worth a row: the hub LED and the motion and temperature sensors. */
    private void onInternalDevice(final int portId, final byte[] msg) {
        if ((msg[4] & 0xFF) != EVENT_ATTACHED || msg.length < ATTACHED_IO_LENGTH) {
            return;
        }
        final int ioType = (msg[5] & 0xFF) | (msg[6] & 0xFF) << 8;
        if (ioType == LegoProtocolConstants.IO_TYPE_RGB_LIGHT) {
            final Component led = component(portId, "LED");
            describe(led, Kind.SETTING, "lumière du hub");
            led.reading(ledText());
        } else if (INTERNAL_SENSORS.containsKey(ioType)) {
            describe(component(portId, String.format("%02X", portId)), Kind.SENSOR,
                    INTERNAL_SENSORS.get(ioType) + " (non lu)");
        }
    }

    @Override
    protected void applyStep(final Component component, final int direction) throws Exception {
        final LegoColor[] colors = LegoColor.values();
        final int next = ledIndex == LED_UNCHANGED
                ? (direction > 0 ? 0 : colors.length - 1)
                : Math.floorMod(ledIndex + direction, colors.length);
        lego.setHubLedColor(component.portId(), colors[next]).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        ledIndex = next;
        component.reading(ledText());
    }

    private String ledText() {
        final int index = ledIndex;
        return (index == LED_UNCHANGED ? "couleur du hub" : LegoColor.values()[index].name().toLowerCase(Locale.ROOT))
                + "  (←/→)";
    }

    private void subscribePosition(final Component c) {
        try {
            lego.setupPortInputFormatSingle(c.portId(), POSITION_MODE, POSITION_DELTA, true)
                    .get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warning(() -> label() + " : suivi de position port " + c.portName() + " : " + rootMessage(e));
        }
    }

    @Override
    protected void applySpeed(final Component component, final int speed) throws Exception {
        final LegoDsl.MotorBuilder motor = lego.motor(component.portId());
        if (component.kind() == Kind.SERVO_MOTOR) {
            motor.startSpeed(speed, MAX_POWER).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } else {
            motor.writeDirectModeData(POWER_MODE, (byte) speed).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Override
    protected void applyRotation(final Component component, final int degrees) throws Exception {
        final int speed = degrees < 0 ? -ROTATION_SPEED : ROTATION_SPEED;
        lego.motor(component.portId())
                .startSpeedForDegrees(Math.abs(degrees), speed, MAX_POWER)
                .get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    protected int batteryPercent() {
        return battery.get();
    }

    private static String portName(final int portId) {
        return String.valueOf((char) ('A' + portId));
    }
}

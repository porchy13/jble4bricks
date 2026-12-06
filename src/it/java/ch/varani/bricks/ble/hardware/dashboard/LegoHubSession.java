package ch.varani.bricks.ble.hardware.dashboard;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import ch.varani.bricks.ble.api.dsl.ConnectionDsl;
import ch.varani.bricks.ble.api.dsl.LegoDsl;
import ch.varani.bricks.ble.device.lego.LegoColor;
import ch.varani.bricks.ble.device.lego.LegoProtocolConstants;

/**
 * LEGO Powered Up hub speaking LWP3 (City Hub, Technic Hub, Boost Move Hub).
 *
 * <p>The external ports expected on the hub (A–B on a City Hub, A–D on a
 * Technic Hub) are shown as soon as the connection is up, before the hub
 * reports what is plugged in.
 *
 * <p>The ports follow the hub's <em>Hub Attached I/O</em> messages:
 * <ul>
 *   <li>motors with an encoder (Technic L/XL, angular motors, Boost motor) are
 *       {@link Kind#SERVO_MOTOR servo motors}: speed control with
 *       {@code StartSpeed}, or position control with {@code StartSpeedForDegrees};
 *       their position (mode {@value #POSITION_MODE}) is reported continuously;</li>
 *   <li>motors without an encoder (train motor, Power Functions M) and lights are
 *       driven by power with {@code WriteDirectModeData} mode {@value #POWER_MODE};</li>
 *   <li>external sensors are listed but not read.</li>
 * </ul>
 *
 * <p>Internal devices are shown as well when the hub reports them: the hub
 * RGB LED is a {@link Kind#SETTING} row cycling through the LWP3 colours
 * ({@link LegoColor#NONE} excluded: the hub ignores it), and the internal
 * motion sensors (tilt, accelerometer, gyroscope) and temperature sensors of
 * the Technic Hub are read continuously in their mode
 * {@value #INTERNAL_SENSOR_MODE} (the Boost Move Hub tilt sensor is listed but
 * not read). The current
 * and voltage sensors are not shown: the battery level already covers them.
 *
 * <p>Decoding of the internal sensor values follows nathankellenicki/node-poweredup
 * (MIT) — src/devices/technicmediumhub*sensor.ts.
 *
 * <p>Battery level comes from the Battery Voltage hub property, requested
 * again by every {@linkplain #keepAlive() keep-alive request}.
 */
final class LegoHubSession extends HubSession {

    /** Port identifiers from this value upwards are internal to the hub (LED, current, voltage…). */
    private static final int FIRST_INTERNAL_PORT = LegoProtocolConstants.CITY_HUB_PORT_LED;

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

    /**
     * Port of the Technic Hub temperature sensor numbered next to the current (0x3B) and
     * voltage (0x3C) sensors, assumed to sit on the power side. Observed on a real hub.
     */
    private static final int TECHNIC_PORT_TEMPERATURE_POWER = 0x3D;

    /**
     * Port of the Technic Hub temperature sensor numbered next to the accelerometer (0x61),
     * gyroscope (0x62) and tilt (0x63) sensors, assumed to be the motion sensor chip.
     * Observed on a real hub.
     */
    private static final int TECHNIC_PORT_TEMPERATURE_IMU = 0x60;

    /**
     * Display names of the temperature sensors, by port: the Technic Hub has two.
     * Which component each one measures is not documented; the names follow the port grouping.
     */
    private static final Map<Integer, String> TEMPERATURE_NAMES = Map.of(
            TECHNIC_PORT_TEMPERATURE_POWER, "température interne (alimentation)",
            TECHNIC_PORT_TEMPERATURE_IMU, "température interne (centrale inertielle)");

    /** Display names of the internal sensors shown on the panel. */
    private static final Map<Integer, String> INTERNAL_SENSORS = Map.of(
            LegoProtocolConstants.DEVICE_TYPE_MOVE_HUB_TILT_SENSOR, "capteur d'inclinaison interne",
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_TILT_SENSOR, "capteur d'inclinaison interne",
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_ACCELEROMETER, "accéléromètre interne",
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_GYRO_SENSOR, "gyroscope interne",
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_TEMPERATURE_SENSOR, "température interne");

    /** LWP3 input mode of the internal sensors: tilt, acceleration, rotation speed, temperature. */
    private static final int INTERNAL_SENSOR_MODE = 0;

    /** Length of a Port Value (Single) message carrying three 16-bit values (x, y, z). */
    private static final int PORT_VALUE_XYZ_LENGTH = 10;

    /** Length of a Port Value (Single) message carrying one 16-bit value. */
    private static final int PORT_VALUE_INT16_LENGTH = 6;

    /** Raw accelerometer units per milli-g. */
    private static final double ACCEL_UNITS_PER_MG = 4.096;

    /** Milli-g per g. */
    private static final double MG_PER_G = 1000.0;

    /** Gyroscope scale: raw value × {@value} / {@value #GYRO_DIVISOR} gives degrees per second. */
    private static final int GYRO_FACTOR = 7;

    /** Gyroscope scale divisor, see {@link #GYRO_FACTOR}. */
    private static final double GYRO_DIVISOR = 400.0;

    /** Temperature sensor resolution: raw value in tenths of a degree Celsius (checked on a Technic Hub). */
    private static final double TEMPERATURE_DIVISOR = 10.0;

    /** Notification threshold (raw units) per internal sensor type, to keep the BLE traffic reasonable. */
    private static final Map<Integer, Integer> SENSOR_DELTAS = Map.of(
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_TILT_SENSOR, 1,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_ACCELEROMETER, 40,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_GYRO_SENSOR, 60,
            LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_TEMPERATURE_SENSOR, 2);

    /** Colours offered for the hub LED: every LWP3 colour except {@link LegoColor#NONE}, which the hub ignores. */
    private static final LegoColor[] LED_COLORS = Arrays.stream(LegoColor.values())
            .filter(color -> color != LegoColor.NONE)
            .toArray(LegoColor[]::new);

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

    private final int[] expectedPorts;
    private final AtomicInteger battery = new AtomicInteger(-1);
    private final Map<Integer, Integer> internalSensorTypes = new ConcurrentHashMap<>();
    private volatile LegoDsl lego;
    private volatile int ledIndex = LED_UNCHANGED;

    /**
     * Creates a not-yet-connected session.
     *
     * @param kind          dashboard hub type ({@link HubKind#LEGO_HUB} or {@link HubKind#TECHNIC_HUB})
     * @param deviceId      platform identifier
     * @param deviceName    advertised name
     * @param context       shared resources
     * @param expectedPorts external ports shown before the hub reports them
     */
    LegoHubSession(final HubKind kind, final String deviceId, final String deviceName,
                   final DashboardContext context, final int[] expectedPorts) {
        super(kind, deviceId, deviceName, context);
        this.expectedPorts = expectedPorts.clone();
    }

    @Override
    protected void initialise(final ConnectionDsl conn) throws Exception {
        final LegoDsl dsl = conn.asLego();
        lego = dsl;
        ledIndex = LED_UNCHANGED;
        internalSensorTypes.clear();
        for (final int portId : expectedPorts) {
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
        } else if (type == LegoProtocolConstants.MSG_PORT_VALUE_SINGLE) {
            final Component c = findComponent(msg[3] & 0xFF);
            if (c != null && c.kind() == Kind.SERVO_MOTOR && msg.length >= PORT_VALUE_INT32_LENGTH) {
                c.position((msg[4] & 0xFF) | (msg[5] & 0xFF) << 8 | (msg[6] & 0xFF) << 16 | msg[7] << 24);
            } else if (msg.length >= PORT_VALUE_INT16_LENGTH) {
                onInternalSensorValue(msg);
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
            final Component sensor = component(portId, String.format("%02X", portId));
            final Integer delta = SENSOR_DELTAS.get(ioType);
            if (delta == null) {
                // Boost Move Hub tilt sensor: different value format, not decoded.
                describe(sensor, Kind.SENSOR, INTERNAL_SENSORS.get(ioType) + " (non lu)");
                return;
            }
            final String name = ioType == LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_TEMPERATURE_SENSOR
                    ? TEMPERATURE_NAMES.getOrDefault(portId, INTERNAL_SENSORS.get(ioType))
                    : INTERNAL_SENSORS.get(ioType);
            describe(sensor, Kind.SENSOR, name);
            internalSensorTypes.put(portId, ioType);
            runOnHub(() -> subscribeInternalSensor(sensor, delta));
        }
    }

    /** Asks the hub to report an internal sensor in mode {@value #INTERNAL_SENSOR_MODE}. */
    private void subscribeInternalSensor(final Component c, final int delta) {
        try {
            lego.setupPortInputFormatSingle(c.portId(), INTERNAL_SENSOR_MODE, delta, true)
                    .get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warning(() -> label() + " : lecture du capteur " + c.portName() + " : " + rootMessage(e));
        }
    }

    /** Shows the value of an internal sensor reported by a Port Value (Single) message. */
    private void onInternalSensorValue(final byte[] msg) {
        final int portId = msg[3] & 0xFF;
        final Integer ioType = internalSensorTypes.get(portId);
        final Component c = findComponent(portId);
        if (ioType == null || c == null) {
            return;
        }
        if (ioType == LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_TEMPERATURE_SENSOR) {
            c.reading(String.format(Locale.ROOT, "%.1f °C", int16(msg, 4) / TEMPERATURE_DIVISOR));
            return;
        }
        if (msg.length < PORT_VALUE_XYZ_LENGTH) {
            return;
        }
        final int a = int16(msg, 4);
        final int b = int16(msg, 6);
        final int d = int16(msg, 8);
        if (ioType == LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_ACCELEROMETER) {
            c.reading(String.format(Locale.ROOT, "x %+.2f g  y %+.2f g  z %+.2f g",
                    a / ACCEL_UNITS_PER_MG / MG_PER_G, b / ACCEL_UNITS_PER_MG / MG_PER_G,
                    d / ACCEL_UNITS_PER_MG / MG_PER_G));
        } else if (ioType == LegoProtocolConstants.DEVICE_TYPE_TECHNIC_MEDIUM_HUB_GYRO_SENSOR) {
            c.reading(String.format(Locale.ROOT, "x %+d °/s  y %+d °/s  z %+d °/s",
                    Math.round(a * GYRO_FACTOR / GYRO_DIVISOR), Math.round(b * GYRO_FACTOR / GYRO_DIVISOR),
                    Math.round(d * GYRO_FACTOR / GYRO_DIVISOR)));
        } else {
            // Tilt: the hub sends z, y, x (z inverted), in degrees.
            c.reading(String.format(Locale.ROOT, "x %+d°  y %+d°  z %+d°", d, b, -a));
        }
    }

    /** Reads a signed little-endian 16-bit value. */
    private static int int16(final byte[] msg, final int offset) {
        return (short) ((msg[offset] & 0xFF) | (msg[offset + 1] & 0xFF) << 8);
    }

    @Override
    protected void applyStep(final Component component, final int direction) throws Exception {
        final LegoColor[] colors = LED_COLORS;
        final int next = ledIndex == LED_UNCHANGED
                ? (direction > 0 ? 0 : colors.length - 1)
                : Math.floorMod(ledIndex + direction, colors.length);
        lego.setHubLedColor(component.portId(), colors[next]).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        ledIndex = next;
        component.reading(ledText());
    }

    private String ledText() {
        final int index = ledIndex;
        return (index == LED_UNCHANGED ? "couleur du hub" : LED_COLORS[index].name().toLowerCase(Locale.ROOT))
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

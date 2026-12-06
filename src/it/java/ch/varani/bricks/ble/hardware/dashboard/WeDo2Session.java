package ch.varani.bricks.ble.hardware.dashboard;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ch.varani.bricks.ble.api.dsl.ConnectionDsl;
import ch.varani.bricks.ble.api.dsl.WeDo2Dsl;
import ch.varani.bricks.ble.device.lego.LegoProtocolConstants;
import ch.varani.bricks.ble.device.lego.WeDo2DeviceType;
import ch.varani.bricks.ble.device.lego.WeDo2LedColor;
import ch.varani.bricks.ble.device.lego.WeDo2Port;
import ch.varani.bricks.ble.device.lego.WeDo2SensorMode;

/**
 * WeDo 2.0 hub: ports A and B, built-in RGB LED and piezo buzzer, and battery.
 *
 * <p>The external ports follow the hub's attached-I/O notifications: a motor gets
 * a speed control, a motion sensor is subscribed in distance mode and shows its
 * reading. The LED and the buzzer are always present as {@link Kind#SETTING}
 * rows: the LED cycles through the colours and an {@code auto} mode in which it
 * turns red when an object is closer than {@link #DISTANCE_CLOSE_CM}; the buzzer
 * plays the previous or next note of a C major scale.
 *
 * <p><b>Battery:</b> the level comes from the standard Battery Service
 * (0x180F / 0x2A19), notified by the hub and read again by every
 * {@linkplain #keepAlive() keep-alive request}. As a cross-check, the hub's internal voltage sensor
 * (port {@link LegoProtocolConstants#WEDO2_PORT_VOLTAGE_SENSOR}) is subscribed
 * too and its reading is shown in volts next to the percentage.
 */
final class WeDo2Session extends HubSession {

    /** Distance (cm) under which the LED turns red in {@code auto} mode. */
    private static final int DISTANCE_CLOSE_CM = 5;

    /** Minimum length of an attached-I/O notification: port, attached flag, unused, device type. */
    private static final int ATTACHED_IO_MIN_LENGTH = 4;

    /** Minimum length of a sensor-value notification: unused, port, value. */
    private static final int SENSOR_VALUE_MIN_LENGTH = 3;

    /** Length of a voltage notification in SI format: unused, port, float32 value. */
    private static final int VOLTAGE_SI_LENGTH = 6;

    /** Offset of the value in a sensor-value notification. */
    private static final int VALUE_OFFSET = 2;

    /** Above this, an SI voltage reading is taken to be in millivolts rather than volts. */
    private static final double MILLIVOLT_THRESHOLD = 100.0;

    /** Value added to the raw distance when the overflow flag is set. */
    private static final int DISTANCE_OVERFLOW_OFFSET = 255;

    /**
     * Input-format command header written to the port-type characteristic:
     * command type 0x01 (input format), length 0x02. Same layout as
     * {@link WeDo2Dsl#subscribeSensor}, which only accepts the external ports.
     */
    private static final byte[] INPUT_FORMAT_HEADER = {0x01, 0x02};

    /**
     * Input format tail: delta interval 1 (uint32 LE), unit SI (0x02), notifications enabled.
     * In SI format the hub converts the reading itself and sends a float32. The raw
     * format is not used: on a hub with two AA cells (about 3 V) it reported 2220,
     * which matches no published scale (node-poweredup divides by 40, giving 55 V).
     */
    private static final byte[] INPUT_FORMAT_NOTIFY_SI = {0x01, 0x00, 0x00, 0x00, 0x02, 0x01};

    /** Voltage sensor mode 0 (voltage). */
    private static final int VOLTAGE_MODE = 0;

    /** Length of a buzzer note. */
    private static final int NOTE_DURATION_MS = 400;

    /** A note of the buzzer scale. */
    private record Note(String name, int hertz) {
    }

    /** C major scale, C4 to C6. */
    private static final List<Note> NOTES = List.of(
            new Note("Do4", 262), new Note("Ré4", 294), new Note("Mi4", 330), new Note("Fa4", 349),
            new Note("Sol4", 392), new Note("La4", 440), new Note("Si4", 494), new Note("Do5", 523),
            new Note("Ré5", 587), new Note("Mi5", 659), new Note("Fa5", 698), new Note("Sol5", 784),
            new Note("La5", 880), new Note("Si5", 988), new Note("Do6", 1047));

    /** Note selected when the hub connects (La4, 440 Hz). */
    private static final int FIRST_NOTE = 5;

    /** LED choice meaning "follow the distance sensor"; other choices are {@code colour.ordinal() + 1}. */
    private static final int LED_AUTO = 0;

    private static final int LED_PORT = LegoProtocolConstants.WEDO2_PORT_LED;
    private static final int BUZZER_PORT = LegoProtocolConstants.WEDO2_PORT_PIEZO_BUZZER;

    private final AtomicInteger battery = new AtomicInteger(-1);
    private final AtomicReference<WeDo2LedColor> ledColor = new AtomicReference<>(WeDo2LedColor.GREEN);
    private volatile double volts = Double.NaN;
    private volatile int ledChoice = LED_AUTO;
    private volatile int noteIndex = FIRST_NOTE;
    private volatile int lastDistanceCm = -1;
    private volatile WeDo2Dsl wedo;
    private volatile Component ledComponent;

    WeDo2Session(final String deviceId, final String deviceName, final DashboardContext context) {
        super(HubKind.WEDO2, deviceId, deviceName, context);
    }

    @Override
    protected void initialise(final ConnectionDsl conn) throws Exception {
        final WeDo2Dsl dsl = conn.asWeDo2();
        wedo = dsl;
        for (final WeDo2Port port : WeDo2Port.values()) {
            component(port.code(), port.name());
        }
        final Component buzzer = component(BUZZER_PORT, "SON");
        describe(buzzer, Kind.SETTING, "buzzer");
        buzzer.reading(noteText());
        final Component led = component(LED_PORT, "LED");
        describe(led, Kind.SETTING, "lumière du hub");
        led.reading(ledText());
        ledComponent = led;

        // Battery: standard Battery Service (0x180F / 0x2A19), read once then notified.
        conn.notifications(LegoProtocolConstants.WEDO2_BATTERY_SERVICE_UUID,
                        LegoProtocolConstants.WEDO2_BATTERY_LEVEL_UUID)
                .subscribe(subscriber(this, "batterie", data -> onBatteryLevel(data, "notification")));
        conn.read(LegoProtocolConstants.WEDO2_BATTERY_SERVICE_UUID,
                        LegoProtocolConstants.WEDO2_BATTERY_LEVEL_UUID)
                .whenComplete((data, error) -> {
                    if (error != null) {
                        LOG.warning(() -> label() + " : lecture batterie impossible : " + rootMessage(error));
                    } else if (data == null || data.length == 0) {
                        LOG.warning(() -> label() + " : lecture batterie sans réponse (service 0x180F absent ?)");
                    } else {
                        onBatteryLevel(data, "lecture");
                    }
                });

        dsl.sensorNotifications().subscribe(subscriber(this, "capteur", this::onSensorValue));
        // Attached I/O: the hub reports what is plugged into each port when notifications start.
        conn.notifications(LegoProtocolConstants.WEDO2_SERVICE_UUID,
                        LegoProtocolConstants.WEDO2_PORT_TYPE_UUID)
                .subscribe(subscriber(this, "ports", this::onAttachedIo));
        scheduleDetectionTimeout();

        dsl.setLedColor(WeDo2LedColor.GREEN).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        for (final WeDo2Port port : WeDo2Port.values()) {
            dsl.stopMotor(port).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        subscribeVoltage(conn);
    }

    private void subscribeVoltage(final ConnectionDsl conn) {
        final byte[] msg = new byte[INPUT_FORMAT_HEADER.length + 3 + INPUT_FORMAT_NOTIFY_SI.length];
        System.arraycopy(INPUT_FORMAT_HEADER, 0, msg, 0, INPUT_FORMAT_HEADER.length);
        int i = INPUT_FORMAT_HEADER.length;
        msg[i++] = (byte) LegoProtocolConstants.WEDO2_PORT_VOLTAGE_SENSOR;
        msg[i++] = (byte) LegoProtocolConstants.DEVICE_TYPE_VOLTAGE_SENSOR;
        msg[i++] = (byte) VOLTAGE_MODE;
        System.arraycopy(INPUT_FORMAT_NOTIFY_SI, 0, msg, i, INPUT_FORMAT_NOTIFY_SI.length);
        try {
            conn.writeWithoutResponse(LegoProtocolConstants.WEDO2_SERVICE_2_UUID,
                    LegoProtocolConstants.WEDO2_PORT_TYPE_WRITE_UUID, msg).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warning(() -> label() + " : abonnement tension : " + rootMessage(e));
        }
    }

    private void onBatteryLevel(final byte[] data, final String source) {
        if (data.length < 1) {
            return;
        }
        final int level = data[0] & 0xFF;
        final int previous = battery.getAndSet(level);
        if (previous < 0) {
            LOG.info(() -> label() + " : batterie " + level + " % (" + source + " 0x2A19, brut " + hex(data) + ")");
        } else if (previous != level) {
            LOG.fine(() -> label() + " : batterie " + level + " % (" + source + " 0x2A19, brut " + hex(data) + ")");
        }
    }

    /** Reads the battery level (0x2A19), which the hub answers only while connected. */
    @Override
    protected void keepAlive() throws Exception {
        final ConnectionDsl conn = connection();
        if (conn == null) {
            return;
        }
        final byte[] data = conn.read(LegoProtocolConstants.WEDO2_BATTERY_SERVICE_UUID,
                LegoProtocolConstants.WEDO2_BATTERY_LEVEL_UUID).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (data != null) {
            onBatteryLevel(data, "lecture");
        }
    }

    private void onAttachedIo(final byte[] msg) {
        if (msg.length < 2) {
            return;
        }
        portsReported();
        final int portId = msg[0] & 0xFF;
        final WeDo2Port port = externalPort(portId);
        if (port == null) {
            return; // internal ports (LED, piezo, voltage, current) are handled separately
        }
        final Component c = component(port.code(), port.name());
        final boolean attached = (msg[1] & 0xFF) != 0;
        if (!attached) {
            describe(c, Kind.EMPTY, "rien de branché");
            return;
        }
        if (msg.length < ATTACHED_IO_MIN_LENGTH) {
            return;
        }
        final int type = msg[3] & 0xFF;
        if (type == WeDo2DeviceType.MOTOR.code()) {
            describe(c, Kind.MOTOR, "moteur");
        } else if (type == WeDo2DeviceType.MOTION_SENSOR.code()) {
            describe(c, Kind.SENSOR, "capteur de distance");
            runOnHub(() -> subscribeDistance(port));
        } else if (type == LegoProtocolConstants.DEVICE_TYPE_TILT_SENSOR) {
            describe(c, Kind.SENSOR, "capteur d'inclinaison (non lu)");
        } else {
            describe(c, Kind.SENSOR, String.format("composant type 0x%02X", type));
        }
    }

    private void subscribeDistance(final WeDo2Port port) {
        try {
            wedo.subscribeSensor(port, WeDo2DeviceType.MOTION_SENSOR, WeDo2SensorMode.MOTION_DISTANCE)
                    .get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warning(() -> label() + " : abonnement capteur port " + port.name() + " : " + rootMessage(e));
        }
    }

    private void onSensorValue(final byte[] msg) {
        if (msg.length < SENSOR_VALUE_MIN_LENGTH) {
            return;
        }
        final int portId = msg[1] & 0xFF;
        if (portId == LegoProtocolConstants.WEDO2_PORT_VOLTAGE_SENSOR) {
            onVoltage(msg);
            return;
        }
        final Component c = findComponent(portId);
        if (c == null || c.kind() != Kind.SENSOR) {
            return;
        }
        final boolean overflow = msg.length > SENSOR_VALUE_MIN_LENGTH && (msg[3] & 0xFF) == 1;
        final int cm = (msg[2] & 0xFF) + (overflow ? DISTANCE_OVERFLOW_OFFSET : 0);
        c.reading(cm + " cm");
        lastDistanceCm = cm;
        if (ledChoice == LED_AUTO) {
            final WeDo2LedColor wanted = autoColor();
            if (ledColor.get() != wanted) {
                // Never block the notification thread: queue the LED change on the hub executor.
                runOnHub(() -> sendLed(wanted));
            }
        }
    }

    private void onVoltage(final byte[] msg) {
        if (msg.length < VOLTAGE_SI_LENGTH) {
            LOG.fine(() -> label() + " : tension au format inattendu : " + hex(msg));
            return;
        }
        final float value = ByteBuffer.wrap(msg, VALUE_OFFSET, Float.BYTES).order(ByteOrder.LITTLE_ENDIAN).getFloat();
        final boolean first = Double.isNaN(volts);
        // The SI unit is not documented: accept volts or millivolts.
        volts = value > MILLIVOLT_THRESHOLD ? value / 1000.0 : value;
        if (first) {
            LOG.info(() -> label() + String.format(" : tension mesurée %.2f V (brut %s)", volts, hex(msg)));
        }
    }

    @Override
    protected void applySpeed(final Component component, final int speed) throws Exception {
        final WeDo2Port port = externalPort(component.portId());
        if (speed == 0) {
            wedo.stopMotor(port).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } else {
            wedo.motorPower(port, speed).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Override
    protected void applyStep(final Component component, final int direction) throws Exception {
        if (component.portId() == LED_PORT) {
            ledChoice = Math.floorMod(ledChoice + direction, WeDo2LedColor.values().length + 1);
            component.reading(ledText());
            sendLed(ledChoice == LED_AUTO ? autoColor() : WeDo2LedColor.values()[ledChoice - 1]);
        } else if (component.portId() == BUZZER_PORT) {
            noteIndex = Math.clamp(noteIndex + (long) direction, 0, NOTES.size() - 1);
            component.reading(noteText());
            wedo.playTone(NOTES.get(noteIndex).hertz(), NOTE_DURATION_MS)
                    .get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Override
    protected void resetSetting(final Component component) throws Exception {
        if (component.portId() == BUZZER_PORT) {
            wedo.stopTone().get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void sendLed(final WeDo2LedColor color) {
        try {
            wedo.setLedColor(color).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            ledColor.set(color);
            final Component led = ledComponent;
            if (led != null) {
                led.reading(ledText());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warning(() -> label() + " : LED : " + rootMessage(e));
        }
    }

    /** Colour of the {@code auto} mode: red when an object is close, green otherwise. */
    private WeDo2LedColor autoColor() {
        final int cm = lastDistanceCm;
        return cm >= 0 && cm <= DISTANCE_CLOSE_CM ? WeDo2LedColor.RED : WeDo2LedColor.GREEN;
    }

    private String ledText() {
        final String shown = ledColor.get().name().toLowerCase();
        return ledChoice == LED_AUTO
                ? "auto: " + shown
                : shown;
    }


    private String noteText() {
        final Note note = NOTES.get(noteIndex);
        return note.name() + "  " + note.hertz() + " Hz  (←/→)";
    }

    @Override
    protected int batteryPercent() {
        return battery.get();
    }

    @Override
    protected String batteryDetail() {
        final double v = volts;
        return Double.isNaN(v) ? "" : String.format("  (%.2f V mesurés)", v);
    }


    private static WeDo2Port externalPort(final int portId) {
        for (final WeDo2Port port : WeDo2Port.values()) {
            if (port.code() == portId) {
                return port;
            }
        }
        return null;
    }

}

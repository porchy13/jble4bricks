package ch.varani.bricks.ble.hardware.dashboard;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ch.varani.bricks.ble.api.dsl.CircuitCubesDsl;
import ch.varani.bricks.ble.api.dsl.ConnectionDsl;
import ch.varani.bricks.ble.device.circuitcubes.CircuitCubesChannel;
import ch.varani.bricks.ble.device.circuitcubes.CircuitCubesProtocolConstants;

/**
 * Circuit Cubes Bluetooth cube: motor outputs A, B and C and battery level.
 *
 * <p>The cube cannot report what is plugged into its outputs, so all three are
 * always offered as motors.
 *
 * <p><b>Battery:</b> writing the ASCII byte {@code 'b'} to the NUS TX
 * characteristic makes the cube send the battery voltage as an ASCII decimal
 * string in volts (e.g. {@code "3.96"}) as a notification on NUS RX. The cube
 * also sends empty notifications after motor commands; those are ignored. The
 * voltage is turned into a percentage by linear interpolation between
 * {@link #BATTERY_EMPTY_VOLTS} and {@link #BATTERY_FULL_VOLTS}. The query is
 * repeated every {@link #BATTERY_POLL_SECONDS} seconds.
 */
final class CircuitCubesSession extends HubSession {

    /**
     * Voltage reported by a fully charged cube. Highest value of the discharge
     * measurement in made-by-simon/circuit-cubes-python-interface
     * ({@code Voltage_Curve_Analysis.ipynb}), and the value reported by a charged
     * cube during the hardware tests of this project.
     */
    private static final double BATTERY_FULL_VOLTS = 3.96;

    /**
     * Voltage reported by an empty cube. Lowest value of the same discharge
     * measurement ({@code Voltage_Curve_Analysis.ipynb}).
     */
    private static final double BATTERY_EMPTY_VOLTS = 2.49;

    /** Interval between two battery queries. */
    private static final long BATTERY_POLL_SECONDS = 10;

    /** First decimal number of the answer, e.g. {@code 3.96} in {@code "3.96"}. */
    private static final Pattern DECIMAL = Pattern.compile("(\\d+(?:[.,]\\d+)?)");

    private volatile CircuitCubesDsl cube;
    private volatile double batteryVolts = Double.NaN;
    private volatile ScheduledFuture<?> pollTask;

    CircuitCubesSession(final String deviceId, final String deviceName, final DashboardContext context) {
        super(HubKind.CIRCUIT_CUBES, deviceId, deviceName, context);
    }

    @Override
    protected void initialise(final ConnectionDsl conn) throws Exception {
        final CircuitCubesDsl dsl = conn.asCircuitCubes();
        cube = dsl;
        for (final CircuitCubesChannel channel : CircuitCubesChannel.values()) {
            describe(component(channel.ordinal(), channel.name()), Kind.MOTOR, "sortie moteur");
        }
        dsl.notifications().subscribe(subscriber(this, "RX", this::onAnswer));
        for (final CircuitCubesChannel channel : CircuitCubesChannel.values()) {
            dsl.motorStop(channel).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        queryBattery();
        pollTask = context.scheduler().scheduleAtFixedRate(() -> runOnHub(this::queryBattery),
                BATTERY_POLL_SECONDS, BATTERY_POLL_SECONDS, TimeUnit.SECONDS);
    }

    private void queryBattery() {
        try {
            cube.queryBattery().get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warning(() -> label() + " : requête batterie refusée : " + rootMessage(e));
        }
    }

    private void onAnswer(final byte[] data) {
        final String text = new String(data, StandardCharsets.US_ASCII).trim();
        final Matcher matcher = DECIMAL.matcher(text);
        if (!matcher.find()) {
            return; // empty acknowledgement after a motor command
        }
        final boolean first = Double.isNaN(batteryVolts);
        batteryVolts = Double.parseDouble(matcher.group(1).replace(',', '.'));
        if (first) {
            LOG.info(() -> label() + " : batterie " + text + " V (" + percent(batteryVolts) + " %)");
        }
    }

    @Override
    protected void applySpeed(final Component component, final int speed) throws Exception {
        final int velocity = Math.round(speed * (float) CircuitCubesProtocolConstants.MAX_INTERNAL_VELOCITY / SPEED_MAX);
        cube.sendMotorCommand(CircuitCubesChannel.values()[component.portId()], velocity)
                .get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    protected void onClose() {
        final ScheduledFuture<?> task = pollTask;
        if (task != null) {
            task.cancel(false);
        }
    }

    @Override
    protected void renderBattery(final PanelWriter writer) {
        final double volts = batteryVolts;
        if (Double.isNaN(volts)) {
            renderBatteryPercent(writer, -1, "");
        } else {
            renderBatteryPercent(writer, percent(volts), String.format("  (%.2f V)", volts));
        }
    }

    private static int percent(final double volts) {
        final double ratio = (volts - BATTERY_EMPTY_VOLTS) / (BATTERY_FULL_VOLTS - BATTERY_EMPTY_VOLTS);
        return (int) Math.round(Math.clamp(ratio, 0.0, 1.0) * 100);
    }
}

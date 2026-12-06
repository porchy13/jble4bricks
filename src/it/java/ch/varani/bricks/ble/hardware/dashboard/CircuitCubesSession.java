package ch.varani.bricks.ble.hardware.dashboard;

import java.nio.charset.StandardCharsets;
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
 * repeated as the {@linkplain #keepAlive() keep-alive request}, every
 * {@value HubSession#KEEP_ALIVE_SECONDS} seconds.
 *
 * <p>The cube measures its voltage coarsely: during the hardware tests it only
 * ever reported 3.96, 3.82, 3.67, 3.52 and 3.38 V, steps of about 0.145 V, i.e.
 * about 10 % of the scale above. The level therefore stays put for a long time
 * and then jumps by one step; under motor load it drops by a step or two and
 * comes back when the motors stop.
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

    /** First decimal number of the answer, e.g. {@code 3.96} in {@code "3.96"}. */
    private static final Pattern DECIMAL = Pattern.compile("(\\d+(?:[.,]\\d+)?)");

    private volatile CircuitCubesDsl cube;
    private volatile double batteryVolts = Double.NaN;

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
        dsl.queryBattery().get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /** Queries the battery voltage; the answer arrives as an RX notification. */
    @Override
    protected void keepAlive() throws Exception {
        cube.queryBattery().get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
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
    protected int batteryPercent() {
        final double volts = batteryVolts;
        return Double.isNaN(volts) ? -1 : percent(volts);
    }

    @Override
    protected String batteryDetail() {
        final double volts = batteryVolts;
        return Double.isNaN(volts) ? "" : String.format("  (%.2f V)", volts);
    }

    private static int percent(final double volts) {
        final double ratio = (volts - BATTERY_EMPTY_VOLTS) / (BATTERY_FULL_VOLTS - BATTERY_EMPTY_VOLTS);
        return (int) Math.round(Math.clamp(ratio, 0.0, 1.0) * 100);
    }
}

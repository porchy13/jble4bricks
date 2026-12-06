package ch.varani.bricks.ble.hardware.dashboard;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import ch.varani.bricks.ble.api.dsl.ConnectionDsl;
import ch.varani.bricks.ble.api.dsl.SBrickDsl;
import ch.varani.bricks.ble.device.sbrick.SBrickChannel;
import ch.varani.bricks.ble.device.sbrick.SBrickDirection;
import ch.varani.bricks.ble.device.sbrick.SBrickProtocolConstants;

/**
 * SBrick / SBrick Plus: motor outputs A, B, C and D and battery voltage.
 *
 * <p>The SBrick cannot report what is plugged into its outputs, so all four are
 * always offered as motors.
 *
 * <p><b>Watchdog:</b> the SBrick brakes every channel when it receives no command
 * for {@link #WATCHDOG_TIMEOUT} × 0.1 s. The dashboard only sends a speed when it
 * changes, so every {@value #REFRESH_MILLIS} ms the speed of the running channels
 * is sent again and the stopped channels are braked again. A command is needed
 * even when every channel is stopped: when the watchdog expires the SBrick does
 * not only brake, it also drops the connection. If the dashboard stops, the
 * motors therefore stop by themselves.
 *
 * <p><b>Battery:</b> a Query ADC command on channel
 * {@link SBrickProtocolConstants#ADC_CHANNEL_BATTERY} is written, then the answer
 * (2 bytes little-endian, 12-bit value in bits 15–4) is read back from the Remote
 * Control Commands characteristic. The query is repeated as the
 * {@linkplain #keepAlive() keep-alive request}. The percentage is an approximation
 * for the 6 × AA LEGO battery box, interpolated between {@link #BATTERY_EMPTY_VOLTS}
 * and {@link #BATTERY_FULL_VOLTS}.
 */
final class SBrickSession extends HubSession {

    /** Watchdog timeout in units of 0.1 s: the 0.5 s recommended by the protocol. */
    private static final int WATCHDOG_TIMEOUT = 5;

    /** Period of the speed refresh, well below the watchdog timeout. */
    private static final long REFRESH_MILLIS = 200;

    /** Highest power value of a Drive command. */
    private static final int POWER_MAX = 0xFF;

    /** Six AA cells at 1.5 V. */
    private static final double BATTERY_FULL_VOLTS = 9.0;

    /** Six AA cells at 1.1 V, where alkaline cells are practically empty. */
    private static final double BATTERY_EMPTY_VOLTS = 6.6;

    /** Number of bits the 12-bit ADC value is shifted left by in the answer. */
    private static final int ADC_SHIFT = 4;

    /** Mask of the 12-bit ADC value once shifted back. */
    private static final int ADC_MASK = 0x0FFF;

    private volatile SBrickDsl sbrick;
    private volatile ScheduledFuture<?> refreshTask;
    private volatile double batteryVolts = Double.NaN;

    /** Last speed sent to each channel. Only used on the hub executor. */
    private final int[] speeds = new int[SBrickChannel.values().length];

    SBrickSession(final String deviceId, final String deviceName, final DashboardContext context) {
        super(HubKind.SBRICK, deviceId, deviceName, context);
    }

    @Override
    protected void initialise(final ConnectionDsl conn) throws Exception {
        final SBrickDsl dsl = conn.asSBrick();
        sbrick = dsl;
        Arrays.fill(speeds, 0); // after a reconnection, never resend the old speeds
        for (final SBrickChannel channel : SBrickChannel.values()) {
            describe(component(channel.ordinal(), channel.name()), Kind.MOTOR, "sortie moteur");
        }
        dsl.brake(SBrickChannel.values()).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        dsl.setWatchdogTimeout(WATCHDOG_TIMEOUT).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        readBattery();
        LOG.info(() -> label() + " : batterie " + String.format("%.2f", batteryVolts)
                + " V (" + percent(batteryVolts) + " %)");
        refreshTask = context.scheduler().scheduleAtFixedRate(() -> runOnHub(this::refresh),
                REFRESH_MILLIS, REFRESH_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** Reads the battery voltage; a failure means the connection is lost. */
    @Override
    protected void keepAlive() throws Exception {
        readBattery();
    }

    private void readBattery() throws Exception {
        final SBrickDsl dsl = sbrick;
        dsl.queryBatteryVoltage().get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        final byte[] answer = dsl.connection().read(
                SBrickProtocolConstants.REMOTE_CONTROL_SERVICE_UUID,
                SBrickProtocolConstants.REMOTE_CONTROL_COMMANDS_UUID)
                .get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (answer.length < 2) {
            LOG.fine(() -> label() + " : réponse ADC trop courte " + hex(answer));
            return;
        }
        final int raw = (answer[0] & 0xFF) | (answer[1] & 0xFF) << Byte.SIZE;
        final int adc = (raw >> ADC_SHIFT) & ADC_MASK;
        batteryVolts = adc * SBrickProtocolConstants.ADC_VOLTAGE_MULTIPLIER
                / SBrickProtocolConstants.ADC_VOLTAGE_DIVISOR;
    }

    @Override
    protected void applySpeed(final Component component, final int speed) throws Exception {
        speeds[component.portId()] = speed;
        send(SBrickChannel.values()[component.portId()], speed);
    }

    /**
     * Feeds the watchdog: brakes the stopped channels and sends the speed of the
     * running ones again. A command is sent even when every channel is stopped,
     * because the SBrick drops the connection when its watchdog expires. Runs on
     * the hub executor.
     */
    private void refresh() {
        if (!isReady()) {
            return;
        }
        final SBrickDsl dsl = sbrick;
        final List<SBrickChannel> stopped = new ArrayList<>();
        try {
            for (final SBrickChannel channel : SBrickChannel.values()) {
                final int speed = speeds[channel.ordinal()];
                if (speed == 0) {
                    stopped.add(channel);
                } else {
                    send(channel, speed);
                }
            }
            if (!stopped.isEmpty()) {
                dsl.brake(stopped.toArray(SBrickChannel[]::new))
                        .get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
        } catch (final Exception e) {
            // The keep-alive request reports the lost connection.
            LOG.fine(() -> label() + " : rafraîchissement : " + rootMessage(e));
        }
    }

    private void send(final SBrickChannel channel, final int speed) throws Exception {
        final SBrickDsl dsl = sbrick;
        if (speed == 0) {
            dsl.brake(channel).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return;
        }
        final SBrickDirection direction = speed > 0
                ? SBrickDirection.CLOCKWISE
                : SBrickDirection.COUNTER_CLOCKWISE;
        final int power = Math.round(Math.abs(speed) * (float) POWER_MAX / SPEED_MAX);
        dsl.drive(channel, direction, power).get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    protected void onClose() {
        final ScheduledFuture<?> task = refreshTask;
        if (task != null) {
            task.cancel(false);
        }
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

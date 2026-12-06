package ch.varani.bricks.ble.hardware;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import ch.varani.bricks.ble.api.BleConnection;
import ch.varani.bricks.ble.api.BleDevice;
import ch.varani.bricks.ble.api.BleException;
import ch.varani.bricks.ble.api.BleScanner;
import ch.varani.bricks.ble.api.BleScannerFactory;
import ch.varani.bricks.ble.device.sbrick.SBrickProtocolConstants;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hardware integration tests for SBrick and SBrick Plus controllers.
 *
 * <p>These tests require a real SBrick device to be powered on and within BLE
 * range.
 *
 * <p><b>Before running:</b> set {@link HardwareTestConfig#SBRICK_DEVICE_ID} to
 * the platform identifier of your SBrick. Discover it by running
 * {@link #scan_sbrick_isDiscovered()} first.
 *
 * <p>Remove the {@link Disabled} annotation on each test you want to run.
 */
@Disabled("Hardware tests are disabled by default — remove @Disabled when hardware is present")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SBrickIT {

    private BleScanner scanner;

    @BeforeEach
    void setUp() throws BleException {
        scanner = BleScannerFactory.create();
    }

    @AfterEach
    void tearDown() throws BleException {
        if (scanner != null) {
            scanner.close();
        }
    }

    /**
     * Verifies that at least one SBrick device is visible over BLE.
     *
     * <p>SBricks do not advertise the Remote Control service UUID, so the scan
     * runs without a service filter and keeps only advertisements carrying the
     * Vengit Limited manufacturer ID ({@code 0x0198}). Waits up to
     * {@link HardwareTestConfig#SCAN_TIMEOUT_SECONDS} seconds and prints the
     * discovered device IDs so you can populate
     * {@link HardwareTestConfig#SBRICK_DEVICE_ID}.
     */
    @Test
    void scan_sbrick_isDiscovered() throws Exception {
        final var found = new CopyOnWriteArrayList<BleDevice>();
        final var latch = new CountDownLatch(1);

        scanner.startScan(null, device -> {
            if (!isSBrickAdvertisement(device.manufacturerData())) {
                return;
            }
            found.add(device);
            System.out.println("[SBrickIT] Discovered: id=" + device.id()
                    + " name=" + device.name()
                    + " rssi=" + device.rssi());
            latch.countDown();
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean discovered = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);

        assertTrue(discovered,
                "No SBrick was discovered within "
                + HardwareTestConfig.SCAN_TIMEOUT_SECONDS + " seconds.");
        assertFalse(found.isEmpty(), "Device list must not be empty after discovery");
    }

    /**
     * Tells whether manufacturer data starts with the Vengit Limited company ID
     * ({@code 0x0198}, little-endian).
     *
     * @param data manufacturer data as reported by the scanner; may be {@code null}
     * @return {@code true} for an SBrick advertisement
     */
    private static boolean isSBrickAdvertisement(final byte[] data) {
        return data != null
                && data.length >= 2
                && ((data[0] & 0xFF) | (data[1] & 0xFF) << 8)
                        == SBrickProtocolConstants.MANUFACTURER_ID;
    }

    /**
     * Verifies that a connection to the configured SBrick can be established.
     *
     * <p>Requires {@link HardwareTestConfig#SBRICK_DEVICE_ID} to be set.
     */
    @Test
    void connect_sbrick_serviceDiscoverySucceeds() throws Exception {
        Assumptions.assumeTrue(HardwareTestConfig.SBRICK_DEVICE_ID != null,
                "HardwareTestConfig.SBRICK_DEVICE_ID is not set — skipping connection test");

        final var targetId = HardwareTestConfig.SBRICK_DEVICE_ID;
        final var latch = new CountDownLatch(1);
        final var devices = new CopyOnWriteArrayList<BleDevice>();

        scanner.startScan(null, device -> {
            if (targetId.equals(device.id())) {
                devices.add(device);
                latch.countDown();
            }
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean found = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);

        Assumptions.assumeTrue(found,
                "Target SBrick '" + targetId + "' was not found during scan");

        try (BleConnection connection = devices.get(0).connect()
                .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

            assertAll(
                    () -> assertNotNull(connection, "Connection must not be null"),
                    () -> assertNotNull(connection.device(), "Connected device must not be null"),
                    () -> assertTrue(targetId.equals(connection.device().id()),
                            "Connected device id must match the target")
            );
        }
    }

    /**
     * Verifies that the battery voltage can be read from the SBrick via the
     * Query ADC command (0x0F, channel 0x08).
     *
     * <p>Requires {@link HardwareTestConfig#SBRICK_DEVICE_ID} to be set.
     */
    @Test
    void queryBatteryVoltage_sbrick_returnsValidReading() throws Exception {
        Assumptions.assumeTrue(HardwareTestConfig.SBRICK_DEVICE_ID != null,
                "HardwareTestConfig.SBRICK_DEVICE_ID is not set — skipping");

        final var targetId = HardwareTestConfig.SBRICK_DEVICE_ID;
        final var latch = new CountDownLatch(1);
        final var devices = new CopyOnWriteArrayList<BleDevice>();

        scanner.startScan(null, device -> {
            if (targetId.equals(device.id())) {
                devices.add(device);
                latch.countDown();
            }
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean found = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);
        Assumptions.assumeTrue(found, "Target SBrick not found during scan");

        try (BleConnection connection = devices.get(0).connect()
                .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

            // Query ADC command: [CMD_QUERY_ADC, channel=0x08 (battery)]
            final byte[] adcRequest = {
                    (byte) SBrickProtocolConstants.CMD_QUERY_ADC,
                    SBrickProtocolConstants.ADC_CHANNEL_BATTERY
            };

            connection.writeWithoutResponse(
                    SBrickProtocolConstants.REMOTE_CONTROL_SERVICE_UUID,
                    SBrickProtocolConstants.REMOTE_CONTROL_COMMANDS_UUID,
                    adcRequest).get(5, TimeUnit.SECONDS);

            final byte[] response = connection.read(
                    SBrickProtocolConstants.REMOTE_CONTROL_SERVICE_UUID,
                    SBrickProtocolConstants.REMOTE_CONTROL_COMMANDS_UUID)
                    .get(10, TimeUnit.SECONDS);

            assertNotNull(response, "ADC response must not be null");
            assertTrue(response.length >= 2,
                    "ADC response must be at least 2 bytes, got: " + response.length);

            // Voltage formula: V = (adcValue * 0.83875) / 127.0
            final int adcValue = ((response[1] & 0xFF) << 8) | (response[0] & 0xFF);
            final int adcMagnitude = (adcValue >> 4) & 0x0FFF;
            final double voltage = (adcMagnitude * 0.83875) / 127.0;
            System.out.println("[SBrickIT] Battery voltage: " + String.format("%.2f", voltage) + " V");

            assertTrue(voltage > 0.0 && voltage < 10.0,
                    "Battery voltage must be in a plausible range (0–10 V), got: " + voltage);
        }
    }

    /**
     * Verifies that a brake command can be sent to all four channels without
     * error. Does not verify motor movement — only that the write is accepted.
     *
     * <p>Requires {@link HardwareTestConfig#SBRICK_DEVICE_ID} to be set.
     */
    @Test
    void sendBrake_allChannels_writesWithoutError() throws Exception {
        Assumptions.assumeTrue(HardwareTestConfig.SBRICK_DEVICE_ID != null,
                "HardwareTestConfig.SBRICK_DEVICE_ID is not set — skipping");

        final var targetId = HardwareTestConfig.SBRICK_DEVICE_ID;
        final var latch = new CountDownLatch(1);
        final var devices = new CopyOnWriteArrayList<BleDevice>();

        scanner.startScan(null, device -> {
            if (targetId.equals(device.id())) {
                devices.add(device);
                latch.countDown();
            }
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean found = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);
        Assumptions.assumeTrue(found, "Target SBrick not found during scan");

        try (BleConnection connection = devices.get(0).connect()
                .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

            // Brake all four channels: [CMD_BRAKE, ch_A, ch_B, ch_C, ch_D]
            final byte[] brakeAll = {
                    (byte) SBrickProtocolConstants.CMD_BRAKE,
                    SBrickProtocolConstants.CHANNEL_A,
                    SBrickProtocolConstants.CHANNEL_B,
                    SBrickProtocolConstants.CHANNEL_C,
                    SBrickProtocolConstants.CHANNEL_D
            };

            connection.writeWithoutResponse(
                    SBrickProtocolConstants.REMOTE_CONTROL_SERVICE_UUID,
                    SBrickProtocolConstants.REMOTE_CONTROL_COMMANDS_UUID,
                    brakeAll).get(5, TimeUnit.SECONDS);

            // If we reach here without exception, the write was accepted
            assertTrue(true, "Brake command sent successfully");
        }
    }
}

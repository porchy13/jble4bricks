package ch.varani.bricks.ble.hardware;

import java.nio.charset.StandardCharsets;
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
import ch.varani.bricks.ble.device.circuitcubes.CircuitCubesProtocolConstants;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hardware integration tests for Circuit Cubes (advertised as "Tenka").
 *
 * <p>These tests require a real Circuit Cubes Bluetooth Cube to be powered on
 * and within BLE range.
 *
 * <p><b>Before running:</b> set {@link HardwareTestConfig#CIRCUIT_CUBES_DEVICE_ID}
 * to the platform identifier of your device. Discover it by running
 * {@link #scan_circuitCubes_isDiscovered()} first.
 *
 * <p>Remove the {@link Disabled} annotation on each test you want to run.
 */
@Disabled("Hardware tests are disabled by default — remove @Disabled when hardware is present")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CircuitCubesIT {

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
     * Verifies that at least one Circuit Cubes device is visible over BLE.
     *
     * <p>Scans for devices advertising the NUS (Nordic UART Service) UUID used
     * by Circuit Cubes and waits up to
     * {@link HardwareTestConfig#SCAN_TIMEOUT_SECONDS} seconds.
     * Prints discovered device IDs so you can populate
     * {@link HardwareTestConfig#CIRCUIT_CUBES_DEVICE_ID}.
     */
    @Test
    void scan_circuitCubes_isDiscovered() throws Exception {
        final var found = new CopyOnWriteArrayList<BleDevice>();
        final var latch = new CountDownLatch(1);

        scanner.startScan(CircuitCubesProtocolConstants.NUS_SERVICE_UUID, device -> {
            // Circuit Cubes advertise as "Tenka"
            if (CircuitCubesProtocolConstants.DEVICE_NAME.equals(device.name())
                    || device.name().contains("Tenka")) {
                found.add(device);
                System.out.println("[CircuitCubesIT] Discovered: id=" + device.id()
                        + " name=" + device.name()
                        + " rssi=" + device.rssi());
                latch.countDown();
            }
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean discovered = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);

        assertTrue(discovered,
                "No Circuit Cubes device was discovered within "
                + HardwareTestConfig.SCAN_TIMEOUT_SECONDS + " seconds.");
        assertFalse(found.isEmpty(), "Device list must not be empty after discovery");
    }

    /**
     * Verifies that a connection to the configured Circuit Cubes device can be
     * established and service discovery completes.
     *
     * <p>Requires {@link HardwareTestConfig#CIRCUIT_CUBES_DEVICE_ID} to be set.
     */
    @Test
    void connect_circuitCubes_serviceDiscoverySucceeds() throws Exception {
        Assumptions.assumeTrue(HardwareTestConfig.CIRCUIT_CUBES_DEVICE_ID != null,
                "HardwareTestConfig.CIRCUIT_CUBES_DEVICE_ID is not set — skipping");

        final var targetId = HardwareTestConfig.CIRCUIT_CUBES_DEVICE_ID;
        final var latch = new CountDownLatch(1);
        final var devices = new CopyOnWriteArrayList<BleDevice>();

        scanner.startScan(CircuitCubesProtocolConstants.NUS_SERVICE_UUID, device -> {
            if (targetId.equals(device.id())) {
                devices.add(device);
                latch.countDown();
            }
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean found = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);

        Assumptions.assumeTrue(found,
                "Target Circuit Cubes device '" + targetId + "' was not found during scan");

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
     * Verifies that the battery voltage can be read by sending the ASCII
     * command {@code "b"} to the TX characteristic and reading the response
     * from the RX characteristic.
     *
     * <p>Requires {@link HardwareTestConfig#CIRCUIT_CUBES_DEVICE_ID} to be set.
     */
    @Test
    void readBatteryVoltage_circuitCubes_returnsResponse() throws Exception {
        Assumptions.assumeTrue(HardwareTestConfig.CIRCUIT_CUBES_DEVICE_ID != null,
                "HardwareTestConfig.CIRCUIT_CUBES_DEVICE_ID is not set — skipping");

        final var targetId = HardwareTestConfig.CIRCUIT_CUBES_DEVICE_ID;
        final var latch = new CountDownLatch(1);
        final var devices = new CopyOnWriteArrayList<BleDevice>();

        scanner.startScan(CircuitCubesProtocolConstants.NUS_SERVICE_UUID, device -> {
            if (targetId.equals(device.id())) {
                devices.add(device);
                latch.countDown();
            }
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean found = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);
        Assumptions.assumeTrue(found, "Target Circuit Cubes device not found during scan");

        try (BleConnection connection = devices.get(0).connect()
                .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

            final var responseLatch = new CountDownLatch(1);
            final var responseHolder = new CopyOnWriteArrayList<String>();

            connection.notifications(
                    CircuitCubesProtocolConstants.NUS_SERVICE_UUID,
                    CircuitCubesProtocolConstants.RX_CHARACTERISTIC_UUID)
                    .subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                        private java.util.concurrent.Flow.Subscription sub;

                        @Override
                        public void onSubscribe(final java.util.concurrent.Flow.Subscription s) {
                            sub = s;
                            s.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(final byte[] item) {
                            final String text = new String(item, StandardCharsets.UTF_8).trim();
                            responseHolder.add(text);
                            System.out.println("[CircuitCubesIT] Battery response: " + text);
                            sub.cancel();
                            responseLatch.countDown();
                        }

                        @Override
                        public void onError(final Throwable throwable) {
                            responseLatch.countDown();
                        }

                        @Override
                        public void onComplete() {
                            responseLatch.countDown();
                        }
                    });

            // Send the single ASCII byte 'b' to query battery voltage
            connection.writeWithoutResponse(
                    CircuitCubesProtocolConstants.NUS_SERVICE_UUID,
                    CircuitCubesProtocolConstants.TX_CHARACTERISTIC_UUID,
                    new byte[]{CircuitCubesProtocolConstants.BATTERY_QUERY_COMMAND})
                    .get(5, TimeUnit.SECONDS);

            final boolean responded = responseLatch.await(10, TimeUnit.SECONDS);
            assertTrue(responded, "Circuit Cubes did not respond to battery query");
            assertFalse(responseHolder.isEmpty(), "Response must not be empty");
        }
    }

    /**
     * Verifies that a stop command can be sent to motor channel A without error.
     *
     * <p>The stop command is the ASCII string {@code "+000a"} per the
     * Circuit Cubes protocol. Does not verify motor state physically.
     *
     * <p>Requires {@link HardwareTestConfig#CIRCUIT_CUBES_DEVICE_ID} to be set.
     */
    @Test
    void stopMotorA_circuitCubes_writesWithoutError() throws Exception {
        Assumptions.assumeTrue(HardwareTestConfig.CIRCUIT_CUBES_DEVICE_ID != null,
                "HardwareTestConfig.CIRCUIT_CUBES_DEVICE_ID is not set — skipping");

        final var targetId = HardwareTestConfig.CIRCUIT_CUBES_DEVICE_ID;
        final var latch = new CountDownLatch(1);
        final var devices = new CopyOnWriteArrayList<BleDevice>();

        scanner.startScan(CircuitCubesProtocolConstants.NUS_SERVICE_UUID, device -> {
            if (targetId.equals(device.id())) {
                devices.add(device);
                latch.countDown();
            }
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean found = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);
        Assumptions.assumeTrue(found, "Target Circuit Cubes device not found during scan");

        try (BleConnection connection = devices.get(0).connect()
                .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

            // Stop motor A: "+000a"
            final String stopCmd = String.valueOf(CircuitCubesProtocolConstants.SIGN_FORWARD)
                    + "000"
                    + CircuitCubesProtocolConstants.CHANNEL_A;
            connection.writeWithoutResponse(
                    CircuitCubesProtocolConstants.NUS_SERVICE_UUID,
                    CircuitCubesProtocolConstants.TX_CHARACTERISTIC_UUID,
                    stopCmd.getBytes(StandardCharsets.US_ASCII))
                    .get(5, TimeUnit.SECONDS);

            assertTrue(true, "Stop motor A command sent successfully");
        }
    }
}

package ch.varani.bricks.ble.hardware;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import ch.varani.bricks.ble.api.BleConnection;
import ch.varani.bricks.ble.api.BleDevice;
import ch.varani.bricks.ble.api.BleException;
import ch.varani.bricks.ble.api.BleScanner;
import ch.varani.bricks.ble.api.BleScannerFactory;
import ch.varani.bricks.ble.device.buwizz.BuWizz2ProtocolConstants;
import ch.varani.bricks.ble.device.buwizz.BuWizz3ProtocolConstants;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hardware integration tests for BuWizz 2.0 and BuWizz 3.0 controllers.
 *
 * <p>These tests require real BuWizz hardware. BuWizz 2.0 and 3.0 tests are
 * separated in nested classes so that only the available device needs to be
 * configured.
 *
 * <p><b>Before running:</b>
 * <ul>
 *   <li>For BuWizz 2.0: set {@link HardwareTestConfig#BUWIZZ2_DEVICE_ID}</li>
 *   <li>For BuWizz 3.0: set {@link HardwareTestConfig#BUWIZZ3_DEVICE_ID}</li>
 * </ul>
 *
 * <p>Remove the {@link Disabled} annotation on the nested class (or on
 * individual test methods) that corresponds to the device you have available.
 */
@Disabled("Hardware tests are disabled by default — remove @Disabled when hardware is present")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BuWizzIT {

    // ─────────────────────────────────────────────────────────────────────────
    // BuWizz 2.0
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Tests for BuWizz 2.0 (API version 1.3).
     */
    @Nested
    @Disabled("BuWizz 2.0 tests — remove @Disabled when device is available")
    class BuWizz2Tests {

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
         * Verifies that at least one BuWizz 2.0 device is visible over BLE.
         *
         * <p>Scans for devices advertising the BuWizz 2.0 Application Service UUID
         * and waits up to {@link HardwareTestConfig#SCAN_TIMEOUT_SECONDS} seconds.
         * Prints the device ID so you can populate
         * {@link HardwareTestConfig#BUWIZZ2_DEVICE_ID}.
         */
        @Test
        void scan_buWizz2_isDiscovered() throws Exception {
            final var found = new CopyOnWriteArrayList<BleDevice>();
            final var latch = new CountDownLatch(1);

            scanner.startScan(BuWizz2ProtocolConstants.APPLICATION_SERVICE_UUID, device -> {
                if (BuWizz2ProtocolConstants.DEVICE_NAME.equals(device.name())
                        || device.name().contains("BuWizz")) {
                    found.add(device);
                    System.out.println("[BuWizzIT/2.0] Discovered: id=" + device.id()
                            + " name=" + device.name()
                            + " rssi=" + device.rssi());
                    latch.countDown();
                }
            }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            final boolean discovered = latch.await(
                    HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            scanner.stopScan().get(5, TimeUnit.SECONDS);

            assertTrue(discovered,
                    "No BuWizz 2.0 was discovered within "
                    + HardwareTestConfig.SCAN_TIMEOUT_SECONDS + " seconds.");
            assertFalse(found.isEmpty(), "Device list must not be empty after discovery");
        }

        /**
         * Verifies that a connection to the configured BuWizz 2.0 can be
         * established and service discovery completes.
         *
         * <p>Requires {@link HardwareTestConfig#BUWIZZ2_DEVICE_ID} to be set.
         */
        @Test
        void connect_buWizz2_serviceDiscoverySucceeds() throws Exception {
            Assumptions.assumeTrue(HardwareTestConfig.BUWIZZ2_DEVICE_ID != null,
                    "HardwareTestConfig.BUWIZZ2_DEVICE_ID is not set — skipping");

            final var targetId = HardwareTestConfig.BUWIZZ2_DEVICE_ID;
            final var latch = new CountDownLatch(1);
            final var devices = new CopyOnWriteArrayList<BleDevice>();

            scanner.startScan(BuWizz2ProtocolConstants.APPLICATION_SERVICE_UUID, device -> {
                if (targetId.equals(device.id())) {
                    devices.add(device);
                    latch.countDown();
                }
            }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            final boolean found = latch.await(
                    HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            scanner.stopScan().get(5, TimeUnit.SECONDS);

            Assumptions.assumeTrue(found,
                    "Target BuWizz 2.0 '" + targetId + "' was not found during scan");

            try (BleConnection connection = devices.get(0).connect()
                    .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

                assertAll(
                        () -> assertNotNull(connection, "Connection must not be null"),
                        () -> assertNotNull(connection.device(),
                                "Connected device must not be null"),
                        () -> assertTrue(targetId.equals(connection.device().id()),
                                "Connected device id must match the target")
                );
            }
        }

        /**
         * Verifies that the status report notification (command 0x00) is
         * received automatically after connecting to BuWizz 2.0 (~25 Hz).
         *
         * <p>Requires {@link HardwareTestConfig#BUWIZZ2_DEVICE_ID} to be set.
         */
        @Test
        void statusNotification_buWizz2_isReceived() throws Exception {
            Assumptions.assumeTrue(HardwareTestConfig.BUWIZZ2_DEVICE_ID != null,
                    "HardwareTestConfig.BUWIZZ2_DEVICE_ID is not set — skipping");

            final var targetId = HardwareTestConfig.BUWIZZ2_DEVICE_ID;
            final var latch = new CountDownLatch(1);
            final var devices = new CopyOnWriteArrayList<BleDevice>();

            scanner.startScan(BuWizz2ProtocolConstants.APPLICATION_SERVICE_UUID, device -> {
                if (targetId.equals(device.id())) {
                    devices.add(device);
                    latch.countDown();
                }
            }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            final boolean found = latch.await(
                    HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            scanner.stopScan().get(5, TimeUnit.SECONDS);
            Assumptions.assumeTrue(found, "Target BuWizz 2.0 not found during scan");

            try (BleConnection connection = devices.get(0).connect()
                    .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

                final var notifLatch = new CountDownLatch(1);
                final var statusReports = new CopyOnWriteArrayList<byte[]>();

                connection.notifications(
                        BuWizz2ProtocolConstants.APPLICATION_SERVICE_UUID,
                        BuWizz2ProtocolConstants.APPLICATION_DATA_UUID)
                        .subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                            private java.util.concurrent.Flow.Subscription sub;

                            @Override
                            public void onSubscribe(
                                    final java.util.concurrent.Flow.Subscription s) {
                                sub = s;
                                s.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(final byte[] item) {
                                if (item.length > 0
                                        && item[0] == (byte) BuWizz2ProtocolConstants.CMD_STATUS_REPORT) {
                                    statusReports.add(item);
                                    sub.cancel();
                                    notifLatch.countDown();
                                }
                            }

                            @Override
                            public void onError(final Throwable throwable) {
                                notifLatch.countDown();
                            }

                            @Override
                            public void onComplete() {
                                notifLatch.countDown();
                            }
                        });

                final boolean notified = notifLatch.await(5, TimeUnit.SECONDS);
                assertTrue(notified,
                        "No status notification (0x00) received from BuWizz 2.0 within 5 seconds");
                assertFalse(statusReports.isEmpty(),
                        "Status report list must not be empty");

                final byte[] report = statusReports.get(0);
                // Byte 2 = battery voltage: 3.00 V + value * 0.01 V
                final double batteryV = 3.00 + (report[2] & 0xFF) * 0.01;
                System.out.println("[BuWizzIT/2.0] Battery: "
                        + String.format("%.2f", batteryV) + " V");
                assertTrue(batteryV >= 3.0 && batteryV <= 4.3,
                        "Battery voltage must be in range 3.0–4.3 V, got: " + batteryV);
            }
        }

        /**
         * Verifies that setting the power level to Normal (0x02) is accepted
         * without error, then resets it to disabled (0x00) on teardown.
         *
         * <p>Requires {@link HardwareTestConfig#BUWIZZ2_DEVICE_ID} to be set.
         */
        @Test
        void setPowerLevel_buWizz2_normal_writesWithoutError() throws Exception {
            Assumptions.assumeTrue(HardwareTestConfig.BUWIZZ2_DEVICE_ID != null,
                    "HardwareTestConfig.BUWIZZ2_DEVICE_ID is not set — skipping");

            final var targetId = HardwareTestConfig.BUWIZZ2_DEVICE_ID;
            final var latch = new CountDownLatch(1);
            final var devices = new CopyOnWriteArrayList<BleDevice>();

            scanner.startScan(BuWizz2ProtocolConstants.APPLICATION_SERVICE_UUID, device -> {
                if (targetId.equals(device.id())) {
                    devices.add(device);
                    latch.countDown();
                }
            }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            final boolean found = latch.await(
                    HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            scanner.stopScan().get(5, TimeUnit.SECONDS);
            Assumptions.assumeTrue(found, "Target BuWizz 2.0 not found during scan");

            try (BleConnection connection = devices.get(0).connect()
                    .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

                final byte[] setPowerNormal = {
                        (byte) BuWizz2ProtocolConstants.CMD_SET_POWER_LEVEL,
                        (byte) BuWizz2ProtocolConstants.POWER_LEVEL_NORMAL
                };
                connection.writeWithoutResponse(
                        BuWizz2ProtocolConstants.APPLICATION_SERVICE_UUID,
                        BuWizz2ProtocolConstants.APPLICATION_DATA_UUID,
                        setPowerNormal).get(5, TimeUnit.SECONDS);

                // Reset to disabled before disconnecting
                final byte[] setPowerDisabled = {
                        (byte) BuWizz2ProtocolConstants.CMD_SET_POWER_LEVEL,
                        (byte) BuWizz2ProtocolConstants.POWER_LEVEL_DISABLED
                };
                connection.writeWithoutResponse(
                        BuWizz2ProtocolConstants.APPLICATION_SERVICE_UUID,
                        BuWizz2ProtocolConstants.APPLICATION_DATA_UUID,
                        setPowerDisabled).get(5, TimeUnit.SECONDS);

                assertTrue(true, "Power level commands sent successfully");
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // BuWizz 3.0
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Tests for BuWizz 3.0 (API version 3.22).
     */
    @Nested
    @Disabled("BuWizz 3.0 tests — remove @Disabled when device is available")
    class BuWizz3Tests {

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
         * Verifies that at least one BuWizz 3.0 device is visible over BLE.
         *
         * <p>Scans for devices advertising the BuWizz 3.0 Application Service UUID
         * and waits up to {@link HardwareTestConfig#SCAN_TIMEOUT_SECONDS} seconds.
         * Prints the device ID so you can populate
         * {@link HardwareTestConfig#BUWIZZ3_DEVICE_ID}.
         */
        @Test
        void scan_buWizz3_isDiscovered() throws Exception {
            final var found = new CopyOnWriteArrayList<BleDevice>();
            final var latch = new CountDownLatch(1);

            scanner.startScan(BuWizz3ProtocolConstants.APPLICATION_SERVICE_UUID, device -> {
                if (BuWizz3ProtocolConstants.DEVICE_NAME.equals(device.name())
                        || device.name().contains("BuWizz")) {
                    found.add(device);
                    System.out.println("[BuWizzIT/3.0] Discovered: id=" + device.id()
                            + " name=" + device.name()
                            + " rssi=" + device.rssi());
                    latch.countDown();
                }
            }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            final boolean discovered = latch.await(
                    HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            scanner.stopScan().get(5, TimeUnit.SECONDS);

            assertTrue(discovered,
                    "No BuWizz 3.0 was discovered within "
                    + HardwareTestConfig.SCAN_TIMEOUT_SECONDS + " seconds.");
            assertFalse(found.isEmpty(), "Device list must not be empty after discovery");
        }

        /**
         * Verifies that a connection to the configured BuWizz 3.0 can be
         * established and service discovery completes.
         *
         * <p>Requires {@link HardwareTestConfig#BUWIZZ3_DEVICE_ID} to be set.
         */
        @Test
        void connect_buWizz3_serviceDiscoverySucceeds() throws Exception {
            Assumptions.assumeTrue(HardwareTestConfig.BUWIZZ3_DEVICE_ID != null,
                    "HardwareTestConfig.BUWIZZ3_DEVICE_ID is not set — skipping");

            final var targetId = HardwareTestConfig.BUWIZZ3_DEVICE_ID;
            final var latch = new CountDownLatch(1);
            final var devices = new CopyOnWriteArrayList<BleDevice>();

            scanner.startScan(BuWizz3ProtocolConstants.APPLICATION_SERVICE_UUID, device -> {
                if (targetId.equals(device.id())) {
                    devices.add(device);
                    latch.countDown();
                }
            }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            final boolean found = latch.await(
                    HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            scanner.stopScan().get(5, TimeUnit.SECONDS);

            Assumptions.assumeTrue(found,
                    "Target BuWizz 3.0 '" + targetId + "' was not found during scan");

            try (BleConnection connection = devices.get(0).connect()
                    .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

                assertAll(
                        () -> assertNotNull(connection, "Connection must not be null"),
                        () -> assertNotNull(connection.device(),
                                "Connected device must not be null"),
                        () -> assertTrue(targetId.equals(connection.device().id()),
                                "Connected device id must match the target")
                );
            }
        }

        /**
         * Verifies that the status report notification (command 0x01) is
         * received automatically after connecting to BuWizz 3.0 (~20 Hz).
         *
         * <p>Requires {@link HardwareTestConfig#BUWIZZ3_DEVICE_ID} to be set.
         */
        @Test
        void statusNotification_buWizz3_isReceived() throws Exception {
            Assumptions.assumeTrue(HardwareTestConfig.BUWIZZ3_DEVICE_ID != null,
                    "HardwareTestConfig.BUWIZZ3_DEVICE_ID is not set — skipping");

            final var targetId = HardwareTestConfig.BUWIZZ3_DEVICE_ID;
            final var latch = new CountDownLatch(1);
            final var devices = new CopyOnWriteArrayList<BleDevice>();

            scanner.startScan(BuWizz3ProtocolConstants.APPLICATION_SERVICE_UUID, device -> {
                if (targetId.equals(device.id())) {
                    devices.add(device);
                    latch.countDown();
                }
            }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            final boolean found = latch.await(
                    HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            scanner.stopScan().get(5, TimeUnit.SECONDS);
            Assumptions.assumeTrue(found, "Target BuWizz 3.0 not found during scan");

            try (BleConnection connection = devices.get(0).connect()
                    .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

                final var notifLatch = new CountDownLatch(1);
                final var statusReports = new CopyOnWriteArrayList<byte[]>();

                connection.notifications(
                        BuWizz3ProtocolConstants.APPLICATION_SERVICE_UUID,
                        BuWizz3ProtocolConstants.APPLICATION_CHARACTERISTIC_UUID)
                        .subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                            private java.util.concurrent.Flow.Subscription sub;

                            @Override
                            public void onSubscribe(
                                    final java.util.concurrent.Flow.Subscription s) {
                                sub = s;
                                s.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(final byte[] item) {
                                if (item.length > 0
                                        && item[0] == (byte) BuWizz3ProtocolConstants.CMD_STATUS_REPORT) {
                                    statusReports.add(item);
                                    sub.cancel();
                                    notifLatch.countDown();
                                }
                            }

                            @Override
                            public void onError(final Throwable throwable) {
                                notifLatch.countDown();
                            }

                            @Override
                            public void onComplete() {
                                notifLatch.countDown();
                            }
                        });

                final boolean notified = notifLatch.await(5, TimeUnit.SECONDS);
                assertTrue(notified,
                        "No status notification (0x01) received from BuWizz 3.0 within 5 seconds");
                assertFalse(statusReports.isEmpty(),
                        "Status report list must not be empty");

                final byte[] report = statusReports.get(0);
                // Byte 2 = battery voltage: 9.00 V + value * 0.05 V
                final double batteryV = 9.00 + (report[2] & 0xFF) * 0.05;
                System.out.println("[BuWizzIT/3.0] Battery: "
                        + String.format("%.2f", batteryV) + " V");
                assertTrue(batteryV >= 9.0 && batteryV <= 16.0,
                        "Battery voltage must be in range 9.0–16.0 V, got: " + batteryV);
            }
        }

        /**
         * Verifies that a stop-all-motors command (0x30 with all zeros) is
         * accepted without error by BuWizz 3.0.
         *
         * <p>Requires {@link HardwareTestConfig#BUWIZZ3_DEVICE_ID} to be set.
         */
        @Test
        void stopAllMotors_buWizz3_writesWithoutError() throws Exception {
            Assumptions.assumeTrue(HardwareTestConfig.BUWIZZ3_DEVICE_ID != null,
                    "HardwareTestConfig.BUWIZZ3_DEVICE_ID is not set — skipping");

            final var targetId = HardwareTestConfig.BUWIZZ3_DEVICE_ID;
            final var latch = new CountDownLatch(1);
            final var devices = new CopyOnWriteArrayList<BleDevice>();

            scanner.startScan(BuWizz3ProtocolConstants.APPLICATION_SERVICE_UUID, device -> {
                if (targetId.equals(device.id())) {
                    devices.add(device);
                    latch.countDown();
                }
            }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            final boolean found = latch.await(
                    HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            scanner.stopScan().get(5, TimeUnit.SECONDS);
            Assumptions.assumeTrue(found, "Target BuWizz 3.0 not found during scan");

            try (BleConnection connection = devices.get(0).connect()
                    .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

                // Stop all 6 motors: [CMD=0x30, ch1=0, ch2=0, ch3=0, ch4=0, ch5=0, ch6=0,
                //                     brakeFlags=0, lutDisable=0]
                final byte[] stopAll = {
                        (byte) BuWizz3ProtocolConstants.CMD_SET_MOTOR_DATA,
                        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, // 6 channels, speed=0
                        0x00, // brake flags = coast
                        0x00  // LUT disable = use LUT
                };
                connection.writeWithoutResponse(
                        BuWizz3ProtocolConstants.APPLICATION_SERVICE_UUID,
                        BuWizz3ProtocolConstants.APPLICATION_CHARACTERISTIC_UUID,
                        stopAll).get(5, TimeUnit.SECONDS);

                assertTrue(true, "Stop-all-motors command sent successfully");
            }
        }
    }
}

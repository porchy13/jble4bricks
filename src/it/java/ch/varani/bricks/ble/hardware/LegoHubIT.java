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
import ch.varani.bricks.ble.api.dsl.BrickDsl;
import ch.varani.bricks.ble.api.dsl.DeviceDsl;
import ch.varani.bricks.ble.device.lego.LegoHubType;
import ch.varani.bricks.ble.device.lego.LegoProtocolConstants;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hardware integration tests for LEGO Powered Up hubs.
 *
 * <p>These tests require a real LEGO Powered Up hub (Hub 2, Technic Hub, Move Hub,
 * City Hub, or Mario Hub) to be powered on and within BLE range.
 *
 * <p><b>Before running:</b> set {@link HardwareTestConfig#LEGO_HUB_ID} to the
 * platform identifier of your hub. You can discover it by running
 * {@link #scan_legoHub_isDiscovered()} first — it will print the device ID to
 * the log.
 *
 * <p>Remove the {@link Disabled} annotation on each test you want to run.
 */
@Disabled("Hardware tests are disabled by default — remove @Disabled when hardware is present")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class LegoHubIT {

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
     * Verifies that at least one LEGO Powered Up hub is visible over BLE.
     *
     * <p>Scans using the LEGO Hub Service UUID filter and waits up to
     * {@link HardwareTestConfig#SCAN_TIMEOUT_SECONDS} seconds for a device
     * advertising the LEGO manufacturer ID ({@code 0x0397}) to appear. The
     * manufacturer data is checked as well because the service filter is not
     * applied by every platform (BlueZ reports every nearby device). Prints the
     * discovered hub IDs so you can populate {@link HardwareTestConfig#LEGO_HUB_ID}.
     */
    @Test
    void scan_legoHub_isDiscovered() throws Exception {
        final var found = new CopyOnWriteArrayList<BleDevice>();
        final var latch = new CountDownLatch(1);

        scanner.startScan(LegoProtocolConstants.HUB_SERVICE_UUID, device -> {
            if (!isLegoAdvertisement(device.manufacturerData())) {
                return;
            }
            found.add(device);
            System.out.println("[LegoHubIT] Discovered: id=" + device.id()
                    + " name=" + device.name()
                    + " rssi=" + device.rssi());
            latch.countDown();
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean discovered = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);

        assertTrue(discovered,
                "No LEGO Powered Up hub was discovered within "
                + HardwareTestConfig.SCAN_TIMEOUT_SECONDS + " seconds. "
                + "Ensure the hub is powered on and within BLE range.");
        assertFalse(found.isEmpty(), "Device list must not be empty after discovery");
    }

    /**
     * Tells whether manufacturer data starts with the LEGO System A/S company ID
     * ({@code 0x0397}, little-endian).
     *
     * @param data manufacturer data as reported by the scanner; may be {@code null}
     * @return {@code true} for a LEGO advertisement
     */
    private static boolean isLegoAdvertisement(final byte[] data) {
        return data != null
                && data.length >= LegoProtocolConstants.MANUFACTURER_DATA_MIN_LENGTH
                && (data[LegoProtocolConstants.MANUFACTURER_DATA_IDX_MFR_ID_LSB] & 0xFF)
                        == LegoProtocolConstants.MANUFACTURER_ID_LSB
                && (data[LegoProtocolConstants.MANUFACTURER_DATA_IDX_MFR_ID_MSB] & 0xFF)
                        == LegoProtocolConstants.MANUFACTURER_ID_MSB;
    }

    /**
     * Verifies that the {@code forLegoHubType(TECHNIC_HUB)} scan filter finds the
     * configured Technic Hub, i.e. that {@link LegoHubType#TECHNIC_HUB} matches the
     * System Type byte the hub really advertises.
     *
     * <p>Requires {@link HardwareTestConfig#TECHNIC_HUB_ID} to be set.
     */
    @Test
    void scan_technicHubTypeFilter_findsConfiguredHub() throws Exception {
        Assumptions.assumeTrue(HardwareTestConfig.TECHNIC_HUB_ID != null,
                "HardwareTestConfig.TECHNIC_HUB_ID is not set — skipping");

        scanner.close();
        scanner = null;
        try (BrickDsl dsl = BrickDsl.open()) {
            final DeviceDsl hub = dsl.scan()
                    .forLegoHubType(LegoHubType.TECHNIC_HUB)
                    .withDeviceId(HardwareTestConfig.TECHNIC_HUB_ID)
                    .timeoutSeconds(HardwareTestConfig.SCAN_TIMEOUT_SECONDS)
                    .first();
            System.out.println("[LegoHubIT] Technic Hub found: id=" + hub.id() + " name=" + hub.name());
            assertEquals(HardwareTestConfig.TECHNIC_HUB_ID, hub.id(),
                    "The Technic Hub type filter must find the configured hub");
        }
    }

    /**
     * Verifies that a connection to the configured hub can be established and
     * that service discovery completes successfully.
     *
     * <p>Requires {@link HardwareTestConfig#LEGO_HUB_ID} to be set.
     */
    @Test
    void connect_legoHub_serviceDiscoverySucceeds() throws Exception {
        Assumptions.assumeTrue(HardwareTestConfig.LEGO_HUB_ID != null,
                "HardwareTestConfig.LEGO_HUB_ID is not set — skipping connection test");

        final var targetId = HardwareTestConfig.LEGO_HUB_ID;
        final var latch = new CountDownLatch(1);
        final var devices = new CopyOnWriteArrayList<BleDevice>();

        scanner.startScan(LegoProtocolConstants.HUB_SERVICE_UUID, device -> {
            if (targetId.equals(device.id())) {
                devices.add(device);
                latch.countDown();
            }
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean found = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);

        Assumptions.assumeTrue(found,
                "Target hub '" + targetId + "' was not found during scan");

        final BleDevice hub = devices.get(0);
        try (BleConnection connection = hub.connect()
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
     * Verifies that the hub property request/response works over the Hub
     * Characteristic — specifically a Battery Voltage request (property 0x06).
     *
     * <p>Requires {@link HardwareTestConfig#LEGO_HUB_ID} to be set.
     */
    @Test
    void readBatteryVoltage_legoHub_returnsValidResponse() throws Exception {
        Assumptions.assumeTrue(HardwareTestConfig.LEGO_HUB_ID != null,
                "HardwareTestConfig.LEGO_HUB_ID is not set — skipping");

        final var targetId = HardwareTestConfig.LEGO_HUB_ID;
        final var latch = new CountDownLatch(1);
        final var devices = new CopyOnWriteArrayList<BleDevice>();

        scanner.startScan(LegoProtocolConstants.HUB_SERVICE_UUID, device -> {
            if (targetId.equals(device.id())) {
                devices.add(device);
                latch.countDown();
            }
        }).get(HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        final boolean found = latch.await(
                HardwareTestConfig.SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        scanner.stopScan().get(5, TimeUnit.SECONDS);
        Assumptions.assumeTrue(found, "Target hub not found during scan");

        try (BleConnection connection = devices.get(0).connect()
                .get(HardwareTestConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {

            // Hub Properties request: [length=0x05, hubId=0x00, msgType=0x01,
            //                          prop=0x06, op=0x05 (Request Update)]
            final byte[] request = {0x05, 0x00,
                    (byte) LegoProtocolConstants.MSG_HUB_PROPERTIES,
                    (byte) LegoProtocolConstants.HUB_PROP_BATTERY_VOLTAGE,
                    (byte) LegoProtocolConstants.HUB_PROP_OP_REQUEST_UPDATE};

            final var responseLatch = new CountDownLatch(1);
            final var responseHolder = new CopyOnWriteArrayList<byte[]>();

            connection.notifications(
                    LegoProtocolConstants.HUB_SERVICE_UUID,
                    LegoProtocolConstants.HUB_CHARACTERISTIC_UUID)
                    .subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                        private java.util.concurrent.Flow.Subscription sub;

                        @Override
                        public void onSubscribe(final java.util.concurrent.Flow.Subscription s) {
                            sub = s;
                            s.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(final byte[] item) {
                            // Filter for Hub Properties Update response (msgType=0x01, op=0x06)
                            if (item.length >= 5
                                    && item[2] == (byte) LegoProtocolConstants.MSG_HUB_PROPERTIES
                                    && item[3] == (byte) LegoProtocolConstants.HUB_PROP_BATTERY_VOLTAGE
                                    && item[4] == (byte) LegoProtocolConstants.HUB_PROP_OP_UPDATE) {
                                responseHolder.add(item);
                                sub.cancel();
                                responseLatch.countDown();
                            }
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

            connection.writeWithResponse(
                    LegoProtocolConstants.HUB_SERVICE_UUID,
                    LegoProtocolConstants.HUB_CHARACTERISTIC_UUID,
                    request).get(5, TimeUnit.SECONDS);

            final boolean responded = responseLatch.await(10, TimeUnit.SECONDS);
            assertTrue(responded, "Hub did not respond to battery voltage request");
            assertFalse(responseHolder.isEmpty(), "Response list must not be empty");

            final byte voltage = responseHolder.get(0)[5];
            final int voltagePercent = voltage & 0xFF;
            System.out.println("[LegoHubIT] Battery voltage: " + voltagePercent + "%");
            assertTrue(voltagePercent >= 0 && voltagePercent <= 100,
                    "Battery voltage must be between 0 and 100%");
        }
    }
}

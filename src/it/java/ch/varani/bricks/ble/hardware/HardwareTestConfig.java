package ch.varani.bricks.ble.hardware;

/**
 * Central configuration for all hardware integration tests.
 *
 * <p>Edit the constants in this class to match your physical test devices
 * before running any {@code *IT} test class. Every value that must be
 * configured is documented below.
 *
 * <p>Device identifiers are platform-specific:
 * <ul>
 *   <li><b>macOS</b> — CoreBluetooth UUID string (e.g.
 *       {@code "12345678-1234-1234-1234-123456789ABC"}). The UUID is
 *       assigned by the OS and is stable per adapter per device. Find it
 *       by running a quick scan and printing {@code device.id()}.</li>
 *   <li><b>Linux</b> — BlueZ D-Bus object path derived from the device MAC address (e.g.
 *       {@code "/org/bluez/hci0/dev_AA_BB_CC_DD_EE_FF"}). The MAC is stable for
 *       classic/random-static devices. Find it by running a quick scan and printing
 *       {@code device.id()}, or by converting the MAC from {@code bluetoothctl devices}
 *       (replace {@code :} with {@code _} and prepend {@code /org/bluez/hci0/dev_}).</li>
 * </ul>
 *
 * <p>The correct identifier for the current platform is selected automatically at
 * runtime via {@link #IS_LINUX}.
 */
public final class HardwareTestConfig {

    /** {@code true} when running on Linux (BlueZ/D-Bus); {@code false} on macOS (CoreBluetooth). */
    static final boolean IS_LINUX =
            System.getProperty("os.name", "").toLowerCase().contains("linux");

    // ─────────────────────────────────────────────────────────────────────────
    // Scan timeout
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Maximum time (seconds) to wait for a target device to appear during a
     * scan before failing the test.
     */
    public static final long SCAN_TIMEOUT_SECONDS = 15;

    /**
     * Maximum time (seconds) to wait for a connection + service discovery to
     * complete before failing the test.
     */
    public static final long CONNECT_TIMEOUT_SECONDS = 20;

    // ─────────────────────────────────────────────────────────────────────────
    // LEGO Powered Up
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Platform identifier of the LEGO Technic Hub (88012) under test.
     *
     * <p>Used by {@code LegoHubIT} and by the multi-hub dashboard
     * ({@code dashboard.MultiHubDashboardIT}), which lists it first, marked with a star.
     * May be {@code null}.
     *
     * <p>Known devices:
     * <ul>
     *   <li>Linux: {@code "/org/bluez/hci0/dev_90_84_2B_58_8A_59"} (name: 'Haunted Hous')</li>
     * </ul>
     */
    public static final String TECHNIC_HUB_ID = IS_LINUX
            ? "/org/bluez/hci0/dev_90_84_2B_58_8A_59"
            : null;

    /**
     * Platform identifier of the LEGO Powered Up hub under test.
     * Set this to the value printed by {@code device.id()} during a scan.
     * Leave as {@code null} to skip connection tests and only verify scanning.
     * Defaults to the Technic Hub ({@link #TECHNIC_HUB_ID}).
     */
    public static final String LEGO_HUB_ID = TECHNIC_HUB_ID;

    /**
     * Platform identifier of the LEGO City Hub used by the multi-hub dashboard
     * ({@code dashboard.MultiHubDashboardIT}). The dashboard lists it first, marked with a star;
     * any other LEGO hub found nearby can still be chosen. May be {@code null}.
     *
     * <p>Known devices:
     * <ul>
     *   <li>macOS: {@code "7E477B03-5409-A466-3216-847A29131CD1"} (name: 'Passenger 1')</li>
     *   <li>Linux: {@code "/org/bluez/hci0/dev_90_84_2B_06_39_AC"} (name: 'Passenger 1')</li>
     * </ul>
     */
    public static final String CITY_HUB_ID = IS_LINUX
            ? "/org/bluez/hci0/dev_90_84_2B_06_39_AC"
            : "7E477B03-5409-A466-3216-847A29131CD1";

    /**
     * Platform identifier of the Circuit Cubes cube used by the multi-hub dashboard
     * ({@code dashboard.MultiHubDashboardIT}). The dashboard lists it first, marked with a star.
     * Needed for a cube that was renamed (the dashboard otherwise recognises cubes by their
     * default name, which starts with {@code "Tenka"}, e.g. {@code "Tenkaf7be"}).
     * May be {@code null}.
     *
     * <p>Known devices:
     * <ul>
     *   <li>macOS: {@code "EB7FB8C8-1830-F909-3E04-91BC815A9AAF"} (name: 'Tenka')</li>
     *   <li>Linux: {@code "/org/bluez/hci0/dev_FC_58_FA_CF_68_74"} (name: 'steam engine')</li>
     *   <li>Linux: {@code "/org/bluez/hci0/dev_FC_58_FA_CE_F7_BE"} (name: 'Tenkaf7be',
     *       recognised by its name prefix)</li>
     * </ul>
     */
    public static final String CIRCUIT_CUBES_INTERACTIVE_ID = IS_LINUX
            ? "/org/bluez/hci0/dev_FC_58_FA_CF_68_74"
            : "EB7FB8C8-1830-F909-3E04-91BC815A9AAF";

    // ─────────────────────────────────────────────────────────────────────────
    // WeDo 2.0
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Platform identifier of the WeDo 2.0 hub under test.
     *
     * <p>Used by the multi-hub dashboard ({@code dashboard.MultiHubDashboardIT}), which lists it
     * first, marked with a star; the dashboard also recognises WeDo 2.0 hubs by their advertised
     * name. Background: the WeDo 2.0 advertises
     * without manufacturer data on macOS (CoreBluetooth caches the device and omits
     * mfrData in subsequent advertisements). The {@code forWeDo2()} filter, which relies
     * on {@code byte[3]} of the manufacturer data, therefore never matches the cached
     * device. Setting this ID switches the scan to {@code forService(null).withDeviceId()},
     * which scans without any OS-level service filter and matches by device ID only —
     * reliably working for WeDo 2.0 whose advertisement does not include the LWP3 service UUID.
     *
     * <p>On Linux (BlueZ), the same symptom is observed: the device is found but advertises
     * with 0 bytes of manufacturer data. Setting this ID is therefore equally required on Linux.
     *
     * <p>Known devices:
     * <ul>
     *   <li>macOS: {@code "61A2EAB5-C560-6953-0881-01BAABBC51B7"} (name: 'LPF2 Smart Hub 2 I/O')</li>
     *   <li>Linux: {@code "/org/bluez/hci0/dev_54_6C_0E_CD_B6_A8"} (name: 'LPF2 Smart Hub 2 I/O')</li>
     * </ul>
     *
     * <p>Leave as {@code null} to fall back to {@code forService(null).forWeDo2()} without ID filter
     * (will only work if the device is freshly advertising with full manufacturer data).
     */
    public static final String WEDO2_HUB_ID = IS_LINUX
            ? "/org/bluez/hci0/dev_54_6C_0E_CD_B6_A8"
            : "61A2EAB5-C560-6953-0881-01BAABBC51B7";

    // ─────────────────────────────────────────────────────────────────────────
    // SBrick
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Platform identifier of the SBrick device under test.
     * Leave as {@code null} to skip connection tests and only verify scanning.
     *
     * <p>Known devices:
     * <ul>
     *   <li>Linux: {@code "/org/bluez/hci0/dev_00_07_80_D0_49_A1"} (name: 'SBrick')</li>
     * </ul>
     */
    public static final String SBRICK_DEVICE_ID = IS_LINUX
            ? "/org/bluez/hci0/dev_00_07_80_D0_49_A1"
            : null;

    // ─────────────────────────────────────────────────────────────────────────
    // Circuit Cubes
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Platform identifier of the Circuit Cubes (Tenka) device under test.
     * Leave as {@code null} to skip connection tests and only verify scanning.
     */
    public static final String CIRCUIT_CUBES_DEVICE_ID = null;

    // ─────────────────────────────────────────────────────────────────────────
    // BuWizz 2.0
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Platform identifier of the BuWizz 2.0 device under test.
     * Leave as {@code null} to skip all BuWizz 2.0 tests.
     */
    public static final String BUWIZZ2_DEVICE_ID = null;

    // ─────────────────────────────────────────────────────────────────────────
    // BuWizz 3.0
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Platform identifier of the BuWizz 3.0 device under test.
     * Leave as {@code null} to skip all BuWizz 3.0 tests.
     */
    public static final String BUWIZZ3_DEVICE_ID = null;

    private HardwareTestConfig() {
        throw new AssertionError("HardwareTestConfig must not be instantiated");
    }
}

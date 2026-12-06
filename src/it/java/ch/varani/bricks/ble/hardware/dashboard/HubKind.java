package ch.varani.bricks.ble.hardware.dashboard;

import ch.varani.bricks.ble.api.BleDevice;
import ch.varani.bricks.ble.device.circuitcubes.CircuitCubesProtocolConstants;
import ch.varani.bricks.ble.device.lego.LegoProtocolConstants;
import ch.varani.bricks.ble.device.sbrick.SBrickProtocolConstants;
import ch.varani.bricks.ble.hardware.HardwareTestConfig;

/**
 * Hub types that can be added to the dashboard.
 *
 * <p>Each type knows how to recognise its devices in scan results and how to
 * create the matching {@link HubSession}. A device whose identifier is
 * configured in {@link HardwareTestConfig} is always recognised, even when its
 * advertisement lacks the usual markers (renamed Circuit Cubes, WeDo 2.0
 * advertising without manufacturer data…).
 */
enum HubKind {

    /** LEGO WeDo 2.0 Smart Hub. */
    WEDO2("WeDo 2.0", HardwareTestConfig.WEDO2_HUB_ID) {
        @Override
        boolean matches(final BleDevice device) {
            return legoSystemType(device) == LegoProtocolConstants.DEVICE_WEDO2_HUB
                    || device.name().startsWith(WEDO2_NAME_PREFIX);
        }

        @Override
        HubSession createSession(final String id, final String name, final DashboardContext context) {
            return new WeDo2Session(id, name, context);
        }
    },

    /** LEGO Technic Hub (88012), four external ports A–D. */
    TECHNIC_HUB("Hub LEGO Technic", HardwareTestConfig.TECHNIC_HUB_ID) {
        @Override
        boolean matches(final BleDevice device) {
            return legoSystemType(device) == LegoProtocolConstants.DEVICE_TECHNIC_HUB;
        }

        @Override
        HubSession createSession(final String id, final String name, final DashboardContext context) {
            return new LegoHubSession(this, id, name, context, TECHNIC_PORTS);
        }
    },

    /** Other LEGO Powered Up hubs speaking LWP3 (City, Boost…), two external ports expected. */
    LEGO_HUB("Hub LEGO Powered Up", HardwareTestConfig.CITY_HUB_ID) {
        @Override
        boolean matches(final BleDevice device) {
            final int systemType = legoSystemType(device);
            return systemType >= 0
                    && systemType != LegoProtocolConstants.DEVICE_WEDO2_HUB
                    && systemType != LegoProtocolConstants.DEVICE_TECHNIC_HUB;
        }

        @Override
        HubSession createSession(final String id, final String name, final DashboardContext context) {
            return new LegoHubSession(this, id, name, context, CITY_PORTS);
        }
    },

    /** Circuit Cubes Bluetooth cube. */
    CIRCUIT_CUBES("Circuit Cubes", HardwareTestConfig.CIRCUIT_CUBES_INTERACTIVE_ID) {
        @Override
        boolean matches(final BleDevice device) {
            return device.name().startsWith(CircuitCubesProtocolConstants.DEVICE_NAME);
        }

        @Override
        HubSession createSession(final String id, final String name, final DashboardContext context) {
            return new CircuitCubesSession(id, name, context);
        }
    },

    /** SBrick / SBrick Plus, recognised by the Vengit Limited manufacturer ID (0x0198). */
    SBRICK("SBrick", HardwareTestConfig.SBRICK_DEVICE_ID) {
        @Override
        boolean matches(final BleDevice device) {
            final byte[] data = device.manufacturerData();
            return data != null && data.length >= 2
                    && ((data[0] & 0xFF) | (data[1] & 0xFF) << Byte.SIZE)
                            == SBrickProtocolConstants.MANUFACTURER_ID;
        }

        @Override
        HubSession createSession(final String id, final String name, final DashboardContext context) {
            return new SBrickSession(id, name, context);
        }
    };

    /**
     * Prefix of the name advertised by WeDo 2.0 hubs ({@code "LPF2 Smart Hub 2 I/O"}),
     * used because the hub often advertises without manufacturer data.
     */
    private static final String WEDO2_NAME_PREFIX = "LPF2 Smart Hub";

    /** Ports shown before a City Hub reports them. */
    private static final int[] CITY_PORTS = {
        LegoProtocolConstants.CITY_HUB_PORT_A,
        LegoProtocolConstants.CITY_HUB_PORT_B,
    };

    /** Ports shown before a Technic Hub reports them. */
    private static final int[] TECHNIC_PORTS = {
        LegoProtocolConstants.TECHNIC_HUB_PORT_A,
        LegoProtocolConstants.TECHNIC_HUB_PORT_B,
        LegoProtocolConstants.TECHNIC_HUB_PORT_C,
        LegoProtocolConstants.TECHNIC_HUB_PORT_D,
    };

    private final String label;
    private final String configuredId;

    HubKind(final String label, final String configuredId) {
        this.label = label;
        this.configuredId = configuredId;
    }

    /** Display name of the type. */
    String label() {
        return label;
    }

    /**
     * Tells whether a device is the one configured for this type in {@link HardwareTestConfig}.
     *
     * @param deviceId platform identifier
     * @return {@code true} for the configured device
     */
    boolean isConfigured(final String deviceId) {
        return deviceId.equals(configuredId);
    }

    /**
     * Tells whether a scan result is a hub of this type.
     *
     * @param device scan result
     * @return {@code true} if it can be added as this type
     */
    boolean accepts(final BleDevice device) {
        return isConfigured(device.id()) || matches(device);
    }

    /** Type-specific advertisement check. */
    abstract boolean matches(BleDevice device);

    /** Creates a not-yet-connected session for a device of this type. */
    abstract HubSession createSession(String id, String name, DashboardContext context);

    /**
     * Returns the LWP3 system type byte of a LEGO advertisement.
     *
     * @param device scan result
     * @return the system type and device number byte, or −1 if this is not a LEGO advertisement
     */
    private static int legoSystemType(final BleDevice device) {
        final byte[] data = device.manufacturerData();
        if (data == null || data.length < LegoProtocolConstants.MANUFACTURER_DATA_MIN_LENGTH
                || (data[LegoProtocolConstants.MANUFACTURER_DATA_IDX_MFR_ID_LSB] & 0xFF)
                        != LegoProtocolConstants.MANUFACTURER_ID_LSB
                || (data[LegoProtocolConstants.MANUFACTURER_DATA_IDX_MFR_ID_MSB] & 0xFF)
                        != LegoProtocolConstants.MANUFACTURER_ID_MSB) {
            return -1;
        }
        return data[LegoProtocolConstants.MANUFACTURER_DATA_IDX_SYSTEM_TYPE] & 0xFF;
    }
}

package ch.varani.bricks.ble.device.lego;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link LegoHubType}.
 */
class LegoHubTypeTest {

    @Test
    void values_hasThirteenConstants() {
        assertEquals(13, LegoHubType.values().length);
    }

    @Test
    void valueOf_allConstants_roundTrips() {
        for (final LegoHubType type : LegoHubType.values()) {
            assertEquals(type, LegoHubType.valueOf(type.name()));
        }
    }

    @Test
    void systemTypeDeviceByte_wedo2Hub_isZero() {
        assertEquals(LegoProtocolConstants.DEVICE_WEDO2_HUB,
                LegoHubType.WEDO2_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_dupleTrain_is0x20() {
        assertEquals(LegoProtocolConstants.DEVICE_DUPLO_TRAIN,
                LegoHubType.DUPLO_TRAIN.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_boostMoveHub_is0x40() {
        assertEquals(LegoProtocolConstants.DEVICE_BOOST_HUB,
                LegoHubType.BOOST_MOVE_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_cityHub_is0x41() {
        assertEquals(LegoProtocolConstants.DEVICE_2PORT_HUB,
                LegoHubType.CITY_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_handset2Port_is0x42() {
        assertEquals(LegoProtocolConstants.DEVICE_2PORT_HANDSET,
                LegoHubType.HANDSET_2PORT.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_technicHub_is0x80() {
        assertEquals(LegoProtocolConstants.DEVICE_TECHNIC_HUB,
                LegoHubType.TECHNIC_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_marioHub_is0x43() {
        assertEquals(LegoProtocolConstants.DEVICE_MARIO_HUB,
                LegoHubType.MARIO_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_luigiHub_is0x44() {
        assertEquals(LegoProtocolConstants.DEVICE_LUIGI_HUB,
                LegoHubType.LUIGI_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_peachHub_is0x45() {
        assertEquals(LegoProtocolConstants.DEVICE_PEACH_HUB,
                LegoHubType.PEACH_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_spikePrimeHub_is0x81() {
        assertEquals(LegoProtocolConstants.DEVICE_SPIKE_PRIME_HUB,
                LegoHubType.SPIKE_PRIME_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_mindstormsHub_is0x82() {
        assertEquals(LegoProtocolConstants.DEVICE_MINDSTORMS_HUB,
                LegoHubType.MINDSTORMS_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_spikeEssentialHub_is0x83() {
        assertEquals(LegoProtocolConstants.DEVICE_SPIKE_ESSENTIAL_HUB,
                LegoHubType.SPIKE_ESSENTIAL_HUB.systemTypeDeviceByte());
    }

    @Test
    void systemTypeDeviceByte_technicMoveHub_is0x84() {
        assertEquals(LegoProtocolConstants.DEVICE_TECHNIC_MOVE_HUB,
                LegoHubType.TECHNIC_MOVE_HUB.systemTypeDeviceByte());
    }

    @Test
    void allConstants_systemTypeDeviceBytes_haveExpectedValues() {
        assertAll(
            () -> assertEquals(0x00, LegoHubType.WEDO2_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x20, LegoHubType.DUPLO_TRAIN.systemTypeDeviceByte()),
            () -> assertEquals(0x40, LegoHubType.BOOST_MOVE_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x41, LegoHubType.CITY_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x42, LegoHubType.HANDSET_2PORT.systemTypeDeviceByte()),
            () -> assertEquals(0x80, LegoHubType.TECHNIC_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x43, LegoHubType.MARIO_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x44, LegoHubType.LUIGI_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x45, LegoHubType.PEACH_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x81, LegoHubType.SPIKE_PRIME_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x82, LegoHubType.MINDSTORMS_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x83, LegoHubType.SPIKE_ESSENTIAL_HUB.systemTypeDeviceByte()),
            () -> assertEquals(0x84, LegoHubType.TECHNIC_MOVE_HUB.systemTypeDeviceByte())
        );
    }

    @Test
    void allConstants_areNotNull() {
        for (final LegoHubType type : LegoHubType.values()) {
            assertNotNull(type);
        }
    }
}

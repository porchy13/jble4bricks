package ch.varani.bricks.ble.impl.linux;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import ch.varani.bricks.ble.api.BleException;

/**
 * Unit tests for {@link LinuxBleConnection}.
 *
 * <p>All native calls are isolated via the {@link LinuxNativeBridge} mock injected
 * into the owning {@link LinuxBleScanner}.  No shared library is loaded.
 */
@ExtendWith(MockitoExtension.class)
class LinuxBleConnectionTest {

    private static final long CTX_PTR  = 0x1000L;
    private static final long CONN_PTR = 0x2000L;
    private static final String SVC  = "0000-svc";
    private static final String CHR  = "0000-chr";

    @Mock
    private LinuxNativeBridge bridge;

    private LinuxBleScanner scanner;
    private LinuxBleDevice  device;
    private LinuxBleConnection connection;

    @BeforeEach
    void setUp() {
        scanner    = new LinuxBleScanner(bridge, CTX_PTR);
        device     = new LinuxBleDevice(
                "/org/bluez/hci0/dev_AA_BB_CC_DD_EE_FF", "TestDev", -55, new byte[0], scanner);
        connection = new LinuxBleConnection(CONN_PTR, CTX_PTR, scanner, device);
        // Every characteristic exists unless a test says otherwise; not all tests reach the check.
        lenient().when(bridge.hasCharacteristic(CONN_PTR, SVC, CHR)).thenReturn(true);
    }

    /* ─────────────────────────────────────────────────────────────────────────
       Constructor / pointer accessors
       ───────────────────────────────────────────────────────────────────────── */

    @Test
    void connectionPtr_returnsInjectedPtr() {
        assertEquals(CONN_PTR, connection.connectionPtr());
    }

    @Test
    void contextPtr_returnsInjectedPtr() {
        assertEquals(CTX_PTR, connection.contextPtr());
    }

    /* ─────────────────────────────────────────────────────────────────────────
       device()
       ───────────────────────────────────────────────────────────────────────── */

    @Test
    void device_whenDeviceProvided_returnsDevice() {
        assertSame(device, connection.device());
    }

    @Test
    void device_whenDeviceNotProvided_throwsIllegalStateException() {
        final LinuxBleConnection noDevice =
                new LinuxBleConnection(CONN_PTR, CTX_PTR, scanner);
        assertThrows(IllegalStateException.class, noDevice::device);
    }

    /* ─────────────────────────────────────────────────────────────────────────
       writeWithoutResponse
       ───────────────────────────────────────────────────────────────────────── */

    @Test
    void writeWithoutResponse_delegatesToScanner() throws Exception {
        final byte[] data = {0x01, 0x02, 0x03};
        connection.writeWithoutResponse(SVC, CHR, data).get();

        verify(bridge).writeWithoutResponse(CONN_PTR, SVC, CHR, data);
    }

    @Test
    void writeWithoutResponse_unknownCharacteristic_failsWithBleExceptionWithoutWriting() {
        when(bridge.hasCharacteristic(CONN_PTR, SVC, CHR)).thenReturn(false);

        final CompletableFuture<Void> future = connection.writeWithoutResponse(SVC, CHR, new byte[]{0x01});

        final ExecutionException error = assertThrows(ExecutionException.class, future::get);
        assertAll(
            () -> assertInstanceOf(BleException.class, error.getCause()),
            () -> assertTrue(error.getCause().getMessage().contains(CHR)),
            () -> verify(bridge, never()).writeWithoutResponse(anyLong(), any(), any(), any())
        );
    }

    @Test
    void writeWithoutResponse_blueZRejectsWrite_failsWithBleException() throws BleException {
        final byte[] data = {0x01};
        final BleException rejected = new BleException("WriteValue (request) failed: Not permitted");
        doThrow(rejected).when(bridge).writeWithoutResponse(CONN_PTR, SVC, CHR, data);

        final CompletableFuture<Void> future = connection.writeWithoutResponse(SVC, CHR, data);

        final ExecutionException error = assertThrows(ExecutionException.class, future::get);
        assertSame(rejected, error.getCause());
    }

    @Test
    void writeWithoutResponse_afterDisconnect_throwsIllegalStateException() throws Exception {
        connection.disconnect().get();

        assertThrows(
            IllegalStateException.class,
            () -> connection.writeWithoutResponse(SVC, CHR, new byte[0])
        );
    }

    /* ─────────────────────────────────────────────────────────────────────────
       writeWithResponse
       ───────────────────────────────────────────────────────────────────────── */

    @Test
    void writeWithResponse_delegatesToScanner() throws Exception {
        final byte[] data = {0x05, 0x00, 0x01, 0x06, 0x05};
        connection.writeWithResponse(SVC, CHR, data).get();

        verify(bridge).writeWithResponse(CONN_PTR, SVC, CHR, data);
    }

    @Test
    void writeWithResponse_unknownCharacteristic_failsWithBleExceptionWithoutWriting() {
        when(bridge.hasCharacteristic(CONN_PTR, SVC, CHR)).thenReturn(false);

        final CompletableFuture<Void> future = connection.writeWithResponse(SVC, CHR, new byte[]{0x01});

        final ExecutionException error = assertThrows(ExecutionException.class, future::get);
        assertAll(
            () -> assertInstanceOf(BleException.class, error.getCause()),
            () -> verify(bridge, never()).writeWithResponse(anyLong(), any(), any(), any())
        );
    }

    @Test
    void writeWithResponse_peripheralRejectsWrite_failsWithBleException() throws BleException {
        final byte[] data = {0x01};
        final BleException rejected = new BleException("WriteValue (request) failed: Not connected");
        doThrow(rejected).when(bridge).writeWithResponse(CONN_PTR, SVC, CHR, data);

        final CompletableFuture<Void> future = connection.writeWithResponse(SVC, CHR, data);

        final ExecutionException error = assertThrows(ExecutionException.class, future::get);
        assertSame(rejected, error.getCause());
    }

    @Test
    void writeWithResponse_afterDisconnect_throwsIllegalStateException() throws Exception {
        connection.disconnect().get();

        assertThrows(
            IllegalStateException.class,
            () -> connection.writeWithResponse(SVC, CHR, new byte[0])
        );
    }

    /* ─────────────────────────────────────────────────────────────────────────
       read
       ───────────────────────────────────────────────────────────────────────── */

    @Test
    void read_delegatesToScanner() throws Exception {
        final byte[] expected = {0x0A, 0x0B};
        org.mockito.Mockito.when(bridge.readCharacteristic(CONN_PTR, SVC, CHR))
                .thenReturn(expected);

        final byte[] result = connection.read(SVC, CHR).get();
        assertArrayEquals(expected, result);
    }

    @Test
    void read_unknownCharacteristic_failsWithBleExceptionWithoutReading() {
        when(bridge.hasCharacteristic(CONN_PTR, SVC, CHR)).thenReturn(false);

        final CompletableFuture<byte[]> future = connection.read(SVC, CHR);

        final ExecutionException error = assertThrows(ExecutionException.class, future::get);
        assertAll(
            () -> assertInstanceOf(BleException.class, error.getCause()),
            () -> verify(bridge, never()).readCharacteristic(anyLong(), any(), any())
        );
    }

    @Test
    void read_blueZRejectsRead_failsWithBleException() throws BleException {
        final BleException rejected = new BleException("ReadValue failed: Not permitted");
        when(bridge.readCharacteristic(CONN_PTR, SVC, CHR)).thenThrow(rejected);

        final CompletableFuture<byte[]> future = connection.read(SVC, CHR);

        final ExecutionException error = assertThrows(ExecutionException.class, future::get);
        assertSame(rejected, error.getCause());
    }

    @Test
    void read_afterDisconnect_throwsIllegalStateException() throws Exception {
        connection.disconnect().get();

        assertThrows(IllegalStateException.class, () -> connection.read(SVC, CHR));
    }

    /* ─────────────────────────────────────────────────────────────────────────
       notifications
       ───────────────────────────────────────────────────────────────────────── */

    @Test
    void notifications_withoutSubscriber_doesNotEnableNotify() {
        connection.notifications(SVC, CHR);
        verify(bridge, never()).setNotify(anyLong(), any(), any(), anyBoolean());
    }

    @Test
    void notifications_firstSubscribe_enablesNotifyOnBridge() {
        subscribeIgnoringItems(connection.notifications(SVC, CHR));
        verify(bridge).setNotify(CONN_PTR, SVC, CHR, true);
    }

    @Test
    void notifications_notificationRightAfterEnable_isDeliveredToFirstSubscriber() {
        final byte[] burst = {0x01, 0x01, 0x00, 0x22};
        org.mockito.Mockito.doAnswer(invocation -> {
            connection.onNotification(SVC, CHR, burst);
            return null;
        }).when(bridge).setNotify(CONN_PTR, SVC, CHR, true);
        final List<byte[]> received = new java.util.concurrent.CopyOnWriteArrayList<>();

        connection.notifications(SVC, CHR).subscribe(new Subscriber<byte[]>() {
            @Override
            public void onSubscribe(final Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(final byte[] item) {
                received.add(item);
            }

            @Override
            public void onError(final Throwable t) { /* not expected */ }

            @Override
            public void onComplete() { /* not expected */ }
        });

        await().atMost(Duration.ofSeconds(2)).until(() -> !received.isEmpty());
        assertArrayEquals(burst, received.get(0));
    }

    @Test
    void notifications_samePairTwice_returnsSamePublisher() {
        final Publisher<byte[]> p1 = connection.notifications(SVC, CHR);
        final Publisher<byte[]> p2 = connection.notifications(SVC, CHR);
        assertSame(p1, p2);
    }

    @Test
    void notifications_unknownCharacteristic_signalsBleExceptionAndIsNotCached() {
        when(bridge.hasCharacteristic(CONN_PTR, SVC, CHR)).thenReturn(false);
        final AtomicReference<Throwable> error = new AtomicReference<>();

        final Publisher<byte[]> first = connection.notifications(SVC, CHR);
        first.subscribe(new Subscriber<byte[]>() {
            @Override
            public void onSubscribe(final Subscription s) {
                s.request(1);
            }

            @Override
            public void onNext(final byte[] item) { /* not expected */ }

            @Override
            public void onError(final Throwable t) {
                error.set(t);
            }

            @Override
            public void onComplete() { /* not expected */ }
        });
        await().atMost(Duration.ofSeconds(2)).until(() -> error.get() != null);
        final Publisher<byte[]> second = connection.notifications(SVC, CHR);

        assertAll(
            () -> assertInstanceOf(BleException.class, error.get()),
            () -> assertNotSame(first, second),
            () -> verify(bridge, never()).setNotify(anyLong(), any(), any(), anyBoolean())
        );
    }

    @Test
    void notifications_afterDisconnect_throwsIllegalStateException() throws Exception {
        connection.disconnect().get();

        assertThrows(IllegalStateException.class, () -> connection.notifications(SVC, CHR));
    }

    @Test
    void onNotification_withActiveSubscriber_deliversValue() throws Exception {
        final Publisher<byte[]> publisher = connection.notifications(SVC, CHR);

        final List<byte[]> received = new ArrayList<>();
        final AtomicReference<Subscription> subRef = new AtomicReference<>();

        publisher.subscribe(new Subscriber<byte[]>() {
            @Override
            public void onSubscribe(final Subscription s) {
                subRef.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(final byte[] item) {
                received.add(item);
            }

            @Override
            public void onError(final Throwable t) { /* not expected */ }

            @Override
            public void onComplete() { /* not expected */ }
        });

        final byte[] value = {0x01, 0x02};
        connection.onNotification(SVC, CHR, value);

        await().atMost(Duration.ofSeconds(2))
               .until(() -> !received.isEmpty());

        assertAll(
            () -> assertEquals(1, received.size()),
            () -> assertArrayEquals(value, received.get(0))
        );
    }

    @Test
    void onNotification_withNoSubscriber_doesNotThrow() {
        /* No call to notifications() — publisher map is empty. */
        connection.onNotification(SVC, CHR, new byte[]{0x01});
        /* Reaching here without exception is the assertion. */
        assertNotNull(connection);
    }

    /* ─────────────────────────────────────────────────────────────────────────
       disconnect
       ───────────────────────────────────────────────────────────────────────── */

    @Test
    void disconnect_callsBridgeDisconnect() throws Exception {
        connection.disconnect().get();
        verify(bridge).disconnect(CTX_PTR, CONN_PTR);
    }

    @Test
    void disconnect_whenNotifyNeverSubscribed_doesNotDisableNotify() throws Exception {
        connection.notifications(SVC, CHR);
        connection.disconnect().get();

        verify(bridge, never()).setNotify(anyLong(), any(), any(), anyBoolean());
    }

    @Test
    void disconnect_whenNotifyEnabled_disablesNotifyBeforeDisconnect() throws Exception {
        subscribeIgnoringItems(connection.notifications(SVC, CHR));
        connection.disconnect().get();

        verify(bridge).setNotify(CONN_PTR, SVC, CHR, false);
        verify(bridge).disconnect(CTX_PTR, CONN_PTR);
    }

    @Test
    void disconnect_calledTwice_isIdempotent() throws Exception {
        connection.disconnect().get();
        final CompletableFuture<Void> second = connection.disconnect();

        assertAll(
            () -> assertTrue(second.isDone()),
            () -> assertTrue(second.isDone() && !second.isCompletedExceptionally())
        );
        /* Bridge disconnect must be called only once. */
        verify(bridge).disconnect(CTX_PTR, CONN_PTR);
    }

    @Test
    void disconnect_whenNotifyDisableFails_logsAndContinues() throws Exception {
        subscribeIgnoringItems(connection.notifications(SVC, CHR));
        doThrow(new RuntimeException("hw error"))
                .when(bridge).setNotify(CONN_PTR, SVC, CHR, false);

        /* Should not throw — warning is logged internally. */
        connection.disconnect().get();

        verify(bridge).disconnect(CTX_PTR, CONN_PTR);
    }

    /* ─────────────────────────────────────────────────────────────────────────
       close (AutoCloseable)
       ───────────────────────────────────────────────────────────────────────── */

    @Test
    void close_delegatesToDisconnect() throws BleException {
        connection.close();
        verify(bridge).disconnect(CTX_PTR, CONN_PTR);
    }

    @Test
    void close_whenInterrupted_setsInterruptFlag() {
        /*
         * Interrupt the current thread before calling close().
         * The close() implementation calls disconnect().get(), which will
         * throw InterruptedException because the thread is already interrupted.
         */
        Thread.currentThread().interrupt();
        final BleException ex = assertThrows(BleException.class, connection::close);
        assertAll(
            () -> assertTrue(ex.getMessage().contains("interrupted")
                    || ex.getCause() instanceof InterruptedException),
            () -> assertTrue(Thread.interrupted()) /* clears flag; also asserts it was set */
        );
    }

    @Test
    void close_whenDisconnectFails_wrapsToBleException() {
        /*
         * Make bridge.disconnect() throw so that the runAsync future
         * completes exceptionally, causing disconnect().get() inside close()
         * to throw an ExecutionException whose cause is a RuntimeException.
         */
        doThrow(new RuntimeException("native disconnect error"))
                .when(bridge).disconnect(CTX_PTR, CONN_PTR);

        final BleException ex = assertThrows(BleException.class, connection::close);
        assertTrue(ex.getMessage().contains("Disconnect failed")
                || ex.getCause() != null);
    }

    /* ─────────────────────────────────────────────────────────────────────────
       NoOpSubscription inner class
       ───────────────────────────────────────────────────────────────────────── */

    @Test
    void noOpSubscription_request_doesNotThrow() {
        LinuxBleConnection.NoOpSubscription.INSTANCE.request(1L);
        /* No exception = pass */
        assertNotNull(LinuxBleConnection.NoOpSubscription.INSTANCE);
    }

    @Test
    void noOpSubscription_cancel_doesNotThrow() {
        LinuxBleConnection.NoOpSubscription.INSTANCE.cancel();
        assertNotNull(LinuxBleConnection.NoOpSubscription.INSTANCE);
    }

    @Test
    void noOpSubscription_isSingleton() {
        assertSame(
            LinuxBleConnection.NoOpSubscription.INSTANCE,
            LinuxBleConnection.NoOpSubscription.INSTANCE
        );
    }

    @Test
    void fineLevelLogs_writeNotificationsRead_lambdasExecuted() throws Exception {
        final Logger logger = Logger.getLogger(LinuxBleConnection.class.getName());
        final Level savedLevel = logger.getLevel();
        logger.setLevel(Level.FINE);
        try {
            org.mockito.Mockito.when(bridge.readCharacteristic(CONN_PTR, SVC, CHR))
                    .thenReturn(new byte[]{0x01});

            connection.writeWithoutResponse(SVC, CHR, new byte[]{0x42}).get();
            connection.writeWithResponse(SVC, CHR, new byte[]{0x43}).get();
            connection.notifications(SVC, CHR);
            connection.read(SVC, CHR).get();
        } finally {
            logger.setLevel(savedLevel);
        }
    }

    /**
     * Subscribes a subscriber that ignores every item, which enables the
     * notifications on the native side.
     */
    private static void subscribeIgnoringItems(final Publisher<byte[]> publisher) {
        publisher.subscribe(new Subscriber<byte[]>() {
            @Override
            public void onSubscribe(final Subscription s) { /* no demand */ }

            @Override
            public void onNext(final byte[] item) { /* ignored */ }

            @Override
            public void onError(final Throwable t) { /* ignored */ }

            @Override
            public void onComplete() { /* ignored */ }
        });
    }
}

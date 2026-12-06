package ch.varani.bricks.ble.impl.linux;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import org.jspecify.annotations.NonNull;

import ch.varani.bricks.ble.api.BleConnection;
import ch.varani.bricks.ble.api.BleDevice;
import ch.varani.bricks.ble.api.BleException;
import ch.varani.bricks.ble.util.NotificationPublisher;

/**
 * Linux implementation of {@link BleConnection} backed by the BlueZ D-Bus API
 * ({@code org.bluez}) via JNI.
 *
 * <p>Instances are created by
 * {@link LinuxBleScanner#connectDevice(String)} after the native layer has
 * called {@code org.bluez.Device1.Connect} and completed GATT service and
 * characteristic discovery.
 *
 * <p>Notification streams are implemented with {@link SubmissionPublisher} so
 * that the reactive back-pressure semantics of {@link Publisher} are
 * respected.  Each {@code (serviceUuid, characteristicUuid)} pair gets its
 * own publisher.
 *
 * <p>Thread safety: all public methods are thread-safe.  The native layer
 * calls {@link #onNotification(String, String, byte[])} from the GLib
 * main-loop thread (a JNI-attached background thread), so the publisher must
 * be safe for concurrent submission.
 *
 * @since 1.0
 */
final class LinuxBleConnection implements BleConnection {

    private static final Logger LOG = Logger.getLogger(LinuxBleConnection.class.getName());

    /** Key type for the notification publisher map. */
    private record CharacteristicKey(@NonNull String serviceUuid,
                                     @NonNull String characteristicUuid) {}

    /** Opaque pointer to the native {@code BleConnectionContext} struct. */
    private final long connectionPtr;

    /** Opaque pointer to the owning {@code BleContext} (needed for write/read calls). */
    private final long contextPtr;

    /** The scanner that owns this connection (used to delegate native calls). */
    private final LinuxBleScanner scanner;

    /** The device this connection belongs to. */
    private final LinuxBleDevice device;

    /** Whether this connection is still open. */
    private final AtomicBoolean open = new AtomicBoolean(true);

    /**
     * Per-characteristic notification publishers.  Created lazily on the first
     * call to {@link #notifications(String, String)}.
     */
    private final Map<CharacteristicKey, NotificationPublisher> notificationPublishers =
            new ConcurrentHashMap<>();

    /**
     * Constructs a new {@code LinuxBleConnection}.
     *
     * @param connectionPtr opaque pointer to the native {@code BleConnectionContext}
     * @param contextPtr    opaque pointer to the native {@code BleContext}
     * @param scanner       the owning {@link LinuxBleScanner}
     */
    LinuxBleConnection(
            final long connectionPtr,
            final long contextPtr,
            final @NonNull LinuxBleScanner scanner) {
        this.connectionPtr = connectionPtr;
        this.contextPtr    = contextPtr;
        this.scanner       = scanner;
        this.device        = null;    /* resolved lazily via scanner if needed */
        LOG.info(() -> "BLE connection established: connPtr=0x"
                + Long.toHexString(connectionPtr));
    }

    /**
     * Package-private constructor that also captures the
     * {@link LinuxBleDevice}.  Used by tests.
     *
     * @param connectionPtr opaque pointer to the native {@code BleConnectionContext}
     * @param contextPtr    opaque pointer to the native {@code BleContext}
     * @param scanner       the owning {@link LinuxBleScanner}
     * @param device        the device this connection belongs to
     */
    LinuxBleConnection(
            final long connectionPtr,
            final long contextPtr,
            final @NonNull LinuxBleScanner scanner,
            final @NonNull LinuxBleDevice device) {
        this.connectionPtr = connectionPtr;
        this.contextPtr    = contextPtr;
        this.scanner       = scanner;
        this.device        = device;
        LOG.info(() -> "BLE connection established: connPtr=0x"
                + Long.toHexString(connectionPtr));
    }

    /**
     * Returns the native connection pointer (package-private; used by tests).
     *
     * @return opaque pointer to the {@code BleConnectionContext}
     */
    long connectionPtr() {
        return connectionPtr;
    }

    /**
     * Returns the native context pointer (package-private; used by tests).
     *
     * @return opaque pointer to the {@code BleContext}
     */
    long contextPtr() {
        return contextPtr;
    }

    /* ─────────────────────────────────────────────────────────────────────────
       BleConnection — public API
       ───────────────────────────────────────────────────────────────────────── */

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if called after this connection was closed
     */
    @Override
    public @NonNull BleDevice device() {
        if (device != null) {
            return device;
        }
        throw new IllegalStateException(
                "Device reference not available on this connection instance");
    }

    /**
     * {@inheritDoc}
     *
     * <p>Delegates to
     * {@link LinuxBleScanner#writeWithoutResponseNative(long, String, String, byte[])}
     * which calls {@code org.bluez.GattCharacteristic1.WriteValue} with the
     * {@code write-without-response} option. The future completes exceptionally
     * with a {@link BleException} if the device has no such characteristic in
     * that service.
     */
    @Override
    public @NonNull CompletableFuture<Void> writeWithoutResponse(
            final @NonNull String serviceUuid,
            final @NonNull String characteristicUuid,
            final byte[] data) {

        checkOpen();
        final BleException missing = missingCharacteristic(serviceUuid, characteristicUuid);
        if (missing != null) {
            return CompletableFuture.failedFuture(missing);
        }
        LOG.fine(() -> "Write: chr=" + characteristicUuid + " svc=" + serviceUuid
                + " len=" + data.length + " bytes");
        return CompletableFuture.runAsync(() -> {
            try {
                scanner.writeWithoutResponseNative(connectionPtr, serviceUuid,
                        characteristicUuid, data);
            } catch (BleException e) {
                throw new CompletionException(e);
            }
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>Delegates to
     * {@link LinuxBleScanner#writeWithResponseNative(long, String, String, byte[])}
     * which calls {@code org.bluez.GattCharacteristic1.WriteValue} with the
     * {@code request} type (ATT Write Request), which returns
     * once the peripheral has acknowledged the write. The future completes exceptionally
     * with a {@link BleException} if the device has no such characteristic in
     * that service.
     */
    @Override
    public @NonNull CompletableFuture<Void> writeWithResponse(
            final @NonNull String serviceUuid,
            final @NonNull String characteristicUuid,
            final byte[] data) {

        checkOpen();
        final BleException missing = missingCharacteristic(serviceUuid, characteristicUuid);
        if (missing != null) {
            return CompletableFuture.failedFuture(missing);
        }
        LOG.fine(() -> "Write: chr=" + characteristicUuid + " svc=" + serviceUuid
                + " len=" + data.length + " bytes");
        return CompletableFuture.runAsync(() -> {
            try {
                scanner.writeWithResponseNative(connectionPtr, serviceUuid,
                        characteristicUuid, data);
            } catch (BleException e) {
                throw new CompletionException(e);
            }
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>Returns a {@link NotificationPublisher} for
     * the given characteristic.  The same publisher is returned on repeated
     * calls for the same {@code (serviceUuid, characteristicUuid)} pair.
     * Notifications are enabled on the native side, via
     * {@code org.bluez.GattCharacteristic1.StartNotify}, when the publisher
     * receives its first subscriber, so that no notification sent by the
     * peripheral right after enabling is lost (see {@link NotificationPublisher}).
     *
     * <p>If the device has no such characteristic in that service, the
     * returned publisher is not cached and signals a {@link BleException}
     * through {@link Subscriber#onError(Throwable)} to its subscribers.
     */
    @Override
    public @NonNull Publisher<byte[]> notifications(
            final @NonNull String serviceUuid,
            final @NonNull String characteristicUuid) {

        checkOpen();
        final BleException missing = missingCharacteristic(serviceUuid, characteristicUuid);
        if (missing != null) {
            final SubmissionPublisher<byte[]> failed = new SubmissionPublisher<>();
            failed.closeExceptionally(missing);
            return failed;
        }
        final CharacteristicKey key = new CharacteristicKey(serviceUuid, characteristicUuid);
        return notificationPublishers.computeIfAbsent(key, k -> {
            LOG.fine(() -> "Notification publisher created (enabled on first subscribe): chr=" + characteristicUuid
                    + " svc=" + serviceUuid);
            return new NotificationPublisher(() ->
                    scanner.setNotifyNative(connectionPtr, serviceUuid, characteristicUuid, true));
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>Calls
     * {@link LinuxBleScanner#readCharacteristicNative(long, String, String)}
     * which invokes {@code org.bluez.GattCharacteristic1.ReadValue} over D-Bus
     * and blocks until the peripheral delivers the value. The future completes
     * exceptionally with a {@link BleException} if the device has no such
     * characteristic in that service.
     */
    @Override
    public @NonNull CompletableFuture<byte[]> read(
            final @NonNull String serviceUuid,
            final @NonNull String characteristicUuid) {

        checkOpen();
        final BleException missing = missingCharacteristic(serviceUuid, characteristicUuid);
        if (missing != null) {
            return CompletableFuture.failedFuture(missing);
        }
        LOG.fine(() -> "Read: chr=" + characteristicUuid + " svc=" + serviceUuid);
        final long ptr = connectionPtr;
        return CompletableFuture.supplyAsync(() -> {
            try {
                return scanner.readCharacteristicNative(ptr, serviceUuid, characteristicUuid);
            } catch (BleException e) {
                throw new CompletionException(e);
            }
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>Closes all notification publishers, disables notifications on the
     * native side via {@code org.bluez.GattCharacteristic1.StopNotify}, and
     * calls {@link LinuxBleScanner#disconnectNative(long)}.
     */
    @Override
    public @NonNull CompletableFuture<Void> disconnect() {
        if (!open.compareAndSet(true, false)) {
            return CompletableFuture.completedFuture(null);
        }
        closeNotificationPublishers();
        final long ptr = connectionPtr;
        return CompletableFuture.runAsync(() -> {
            scanner.disconnectNative(ptr);
            LOG.info("BLE connection disconnected");
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>Calls {@link #disconnect()} and waits for it to complete.
     *
     * <p>If the calling thread is already interrupted before this method is
     * invoked, the interrupt flag is cleared, the disconnect is still performed,
     * the interrupt flag is restored, and an {@link InterruptedException}-wrapped
     * {@link BleException} is thrown.  This avoids silently swallowing a
     * pre-existing interrupt while still ensuring the native disconnect completes.
     */
    @Override
    public void close() throws BleException {
        final boolean wasInterrupted = Thread.interrupted();
        try {
            disconnect().get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BleException("Disconnect interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new BleException("Disconnect failed: " + e.getMessage(), e);
        }
        if (wasInterrupted) {
            Thread.currentThread().interrupt();
            throw new BleException("Disconnect interrupted",
                    new InterruptedException("Thread was interrupted before close()"));
        }
    }

    /* ─────────────────────────────────────────────────────────────────────────
       Package-private — called by the native layer via the scanner
       ───────────────────────────────────────────────────────────────────────── */

    /**
     * Called by {@link LinuxBleScanner#onNotification} when a GATT
     * notification arrives for any subscribed characteristic.
     *
     * <p>The corresponding native callback is the
     * {@code org.freedesktop.DBus.Properties.PropertiesChanged} signal handler
     * for {@code org.bluez.GattCharacteristic1} in {@code BleBridge.c}.
     *
     * @param serviceUuid        the service UUID string
     * @param characteristicUuid the characteristic UUID string
     * @param value              the notification payload bytes
     */
    void onNotification(
            final @NonNull String serviceUuid,
            final @NonNull String characteristicUuid,
            final byte[] value) {

        final CharacteristicKey key = new CharacteristicKey(serviceUuid, characteristicUuid);
        final NotificationPublisher pub = notificationPublishers.get(key);
        if (pub != null) {
            pub.submit(value);
        }
    }

    /* ─────────────────────────────────────────────────────────────────────────
       Private helpers
       ───────────────────────────────────────────────────────────────────────── */

    /**
     * Throws {@link IllegalStateException} if this connection is closed.
     */
    private void checkOpen() {
        if (!open.get()) {
            throw new IllegalStateException("BLE connection is already closed");
        }
    }

    /**
     * Checks that the device exposes a characteristic. BlueZ silently drops
     * operations on an unknown {@code (service, characteristic)} pair, so the
     * check is made before the operation.
     *
     * @param serviceUuid        GATT service UUID
     * @param characteristicUuid GATT characteristic UUID
     * @return the exception to report, or {@code null} if the characteristic exists
     */
    private BleException missingCharacteristic(
            final @NonNull String serviceUuid,
            final @NonNull String characteristicUuid) {
        if (scanner.hasCharacteristicNative(connectionPtr, serviceUuid, characteristicUuid)) {
            return null;
        }
        final String message = "Characteristic " + characteristicUuid
                + " not found in service " + serviceUuid;
        LOG.warning(() -> message);
        return new BleException(message);
    }

    /**
     * Closes every notification publisher and removes it from the map.
     */
    private void closeNotificationPublishers() {
        for (final Map.Entry<CharacteristicKey, NotificationPublisher> entry
                : notificationPublishers.entrySet()) {
            if (entry.getValue().isEnabled()) {
                try {
                    scanner.setNotifyNative(connectionPtr,
                            entry.getKey().serviceUuid(),
                            entry.getKey().characteristicUuid(),
                            false);
                } catch (RuntimeException e) {
                    LOG.warning("Failed to disable notifications: " + e.getMessage());
                }
            }
            entry.getValue().close();
        }
        notificationPublishers.clear();
    }

    /**
     * A no-op {@link Subscription} used internally to satisfy the
     * {@link Publisher}/{@link Subscriber} contract during testing.
     */
    static final class NoOpSubscription implements Subscription {

        /** The single shared instance. */
        static final NoOpSubscription INSTANCE = new NoOpSubscription();

        /** Private constructor — use {@link #INSTANCE}. */
        private NoOpSubscription() {}

        @Override
        public void request(final long n) {
            /* no-op */
        }

        @Override
        public void cancel() {
            /* no-op */
        }
    }
}

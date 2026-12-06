package ch.varani.bricks.ble.util;

import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import org.jspecify.annotations.NonNull;

/**
 * Publisher of the GATT notifications of one characteristic, which enables the
 * notifications on the peripheral only once its first subscriber is attached.
 *
 * <p>A {@link SubmissionPublisher} drops every item submitted while it has no
 * subscriber. Many peripherals send a burst of notifications as soon as their
 * Client Characteristic Configuration Descriptor is written (the LEGO WeDo 2.0
 * hub, for example, reports every attached device at once). Enabling the
 * notifications before the caller had a chance to subscribe would lose that
 * burst. This publisher therefore runs the enabling action right after the
 * first {@link #subscribe(Subscriber)} call has registered its subscriber:
 * from then on, every submitted item is buffered for that subscriber until it
 * requests it.
 *
 * <p>If the enabling action fails, the publisher is closed exceptionally and
 * every subscriber receives the failure through
 * {@link Subscriber#onError(Throwable)}.
 *
 * <p>Thread safety: thread-safe. The enabling action runs at most once, on the
 * thread of the first subscriber.
 *
 * @since 1.0
 */
public final class NotificationPublisher extends SubmissionPublisher<byte[]> {

    private static final Logger LOG = Logger.getLogger(NotificationPublisher.class.getName());

    private final Runnable enableNotifications;
    private final AtomicBoolean enabled = new AtomicBoolean();

    /**
     * Creates a publisher whose notifications are not enabled yet.
     *
     * @param enableNotifications action enabling the notifications on the
     *                            peripheral (e.g. a native {@code StartNotify}
     *                            call); run once, on the first subscription
     */
    public NotificationPublisher(final @NonNull Runnable enableNotifications) {
        this.enableNotifications = enableNotifications;
    }

    /**
     * Registers the subscriber, then enables the notifications if this is the
     * first subscription and the publisher is still open.
     *
     * @param subscriber the subscriber
     */
    @Override
    public void subscribe(final @NonNull Subscriber<? super byte[]> subscriber) {
        super.subscribe(subscriber);
        if (isClosed() || !enabled.compareAndSet(false, true)) {
            return;
        }
        try {
            enableNotifications.run();
        } catch (RuntimeException e) {
            enabled.set(false);
            LOG.warning(() -> "Failed to enable notifications: " + e.getMessage());
            closeExceptionally(e);
        }
    }

    /**
     * Tells whether the notifications were enabled on the peripheral, so that
     * the owner knows whether they must be disabled when the connection closes.
     *
     * @return {@code true} once the enabling action has completed successfully
     *         or is running
     */
    public boolean isEnabled() {
        return enabled.get();
    }
}

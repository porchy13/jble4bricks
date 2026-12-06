package ch.varani.bricks.ble.util;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit tests for {@link NotificationPublisher}.
 */
@Timeout(10)
class NotificationPublisherTest {

    /** Subscriber that records everything it receives. */
    private static final class Recorder implements Subscriber<byte[]> {
        private final List<byte[]> items = new CopyOnWriteArrayList<>();
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        @Override
        public void onSubscribe(final Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(final byte[] item) {
            items.add(item);
        }

        @Override
        public void onError(final Throwable throwable) {
            error.set(throwable);
        }

        @Override
        public void onComplete() {
            // Not used.
        }
    }

    @Test
    void constructor_noSubscriber_doesNotEnable() {
        final AtomicInteger calls = new AtomicInteger();
        try (NotificationPublisher publisher = new NotificationPublisher(calls::incrementAndGet)) {
            assertAll(
                () -> assertEquals(0, calls.get()),
                () -> assertFalse(publisher.isEnabled())
            );
        }
    }

    @Test
    void subscribe_firstSubscriber_enablesOnce() {
        final AtomicInteger calls = new AtomicInteger();
        try (NotificationPublisher publisher = new NotificationPublisher(calls::incrementAndGet)) {
            publisher.subscribe(new Recorder());
            publisher.subscribe(new Recorder());

            assertAll(
                () -> assertEquals(1, calls.get()),
                () -> assertTrue(publisher.isEnabled())
            );
        }
    }

    @Test
    void subscribe_itemSubmittedDuringEnable_isDeliveredToFirstSubscriber() {
        final AtomicReference<NotificationPublisher> ref = new AtomicReference<>();
        final byte[] burst = {0x01, 0x01, 0x00, 0x22};
        try (NotificationPublisher publisher = new NotificationPublisher(() -> ref.get().submit(burst))) {
            ref.set(publisher);
            final Recorder recorder = new Recorder();

            publisher.subscribe(recorder);

            await().atMost(Duration.ofSeconds(2)).until(() -> !recorder.items.isEmpty());
            assertArrayEquals(burst, recorder.items.get(0));
        }
    }

    @Test
    void subscribe_enableThrows_signalsErrorAndResetsEnabled() {
        final IllegalStateException failure = new IllegalStateException("StartNotify failed");
        try (NotificationPublisher publisher = new NotificationPublisher(() -> {
            throw failure;
        })) {
            final Recorder recorder = new Recorder();

            publisher.subscribe(recorder);

            await().atMost(Duration.ofSeconds(2)).until(() -> recorder.error.get() != null);
            assertAll(
                () -> assertSame(failure, recorder.error.get()),
                () -> assertFalse(publisher.isEnabled()),
                () -> assertTrue(publisher.isClosed())
            );
        }
    }

    @Test
    void subscribe_afterClose_doesNotEnable() {
        final AtomicInteger calls = new AtomicInteger();
        final NotificationPublisher publisher = new NotificationPublisher(calls::incrementAndGet);
        publisher.close();

        publisher.subscribe(new Recorder());

        assertAll(
            () -> assertEquals(0, calls.get()),
            () -> assertFalse(publisher.isEnabled())
        );
    }
}

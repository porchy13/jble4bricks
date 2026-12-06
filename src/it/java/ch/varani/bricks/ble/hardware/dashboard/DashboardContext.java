package ch.varani.bricks.ble.hardware.dashboard;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import ch.varani.bricks.ble.api.dsl.BrickDsl;

/**
 * Shared resources of one dashboard run: the DSL session, the scanner gate and
 * the background executors.
 *
 * <p>The platform scanners keep a single active scan callback, so two scans can
 * never run at the same time. Every component that starts a scan (the device
 * menu and each hub session while it looks its device up) must hold the
 * {@linkplain #acquireScanner() scanner gate} for the whole scan.
 *
 * <p>Thread safety: all methods may be called from any thread.
 */
final class DashboardContext implements AutoCloseable {

    private final BrickDsl dsl;
    private final Semaphore scannerGate = new Semaphore(1, true);
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(daemonFactory("dashboard-scheduler"));
    private final ExecutorService background =
            Executors.newCachedThreadPool(daemonFactory("dashboard-worker"));

    DashboardContext(final BrickDsl dsl) {
        this.dsl = dsl;
    }

    /** Returns the DSL session shared by every hub. */
    BrickDsl dsl() {
        return dsl;
    }

    /** Scheduler for periodic work (battery polling, delayed checks). */
    ScheduledExecutorService scheduler() {
        return scheduler;
    }

    /** Executor for one-off blocking work that must not run on the UI thread. */
    ExecutorService background() {
        return background;
    }

    /**
     * Blocks until this caller owns the scanner.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    void acquireScanner() throws InterruptedException {
        scannerGate.acquire();
    }

    /**
     * Tries to take the scanner within the given time.
     *
     * @param timeout maximum wait
     * @param unit    unit of {@code timeout}
     * @return {@code true} if the scanner is now owned by the caller
     * @throws InterruptedException if interrupted while waiting
     */
    boolean tryAcquireScanner(final long timeout, final TimeUnit unit) throws InterruptedException {
        return scannerGate.tryAcquire(timeout, unit);
    }

    /** Releases the scanner taken with {@link #acquireScanner()} or {@link #tryAcquireScanner}. */
    void releaseScanner() {
        scannerGate.release();
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        background.shutdownNow();
    }

    private static ThreadFactory daemonFactory(final String prefix) {
        final AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            final Thread thread = new Thread(runnable, prefix + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}

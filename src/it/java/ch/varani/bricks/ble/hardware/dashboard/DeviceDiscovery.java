package ch.varani.bricks.ble.hardware.dashboard;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

import ch.varani.bricks.ble.api.BleDevice;
import ch.varani.bricks.ble.api.BleScanner;

/**
 * Live scan behind the "choose a device" menu.
 *
 * <p>The scan runs without any OS-level service filter (some hubs, such as the
 * WeDo 2.0, do not advertise their service UUID) and keeps every device that
 * {@link HubKind#accepts accepts}, until {@link #stop()} is called. It holds the
 * scanner gate of the {@link DashboardContext} for its whole life.
 *
 * <p>Thread safety: thread-safe.
 */
final class DeviceDiscovery {

    /** A device listed in the menu. */
    record Found(String id, String name, int rssi, boolean configured) {
    }

    private static final Logger LOG = Logger.getLogger(DeviceDiscovery.class.getName());

    /** Poll interval while waiting for the scanner to become free. */
    private static final long GATE_POLL_MILLIS = 200;

    /** Timeout for the scan start and stop calls. */
    private static final long SCAN_CALL_TIMEOUT_SECONDS = 5;

    private final DashboardContext context;
    private final HubKind kind;
    private final Set<String> excludedIds;
    private final Map<String, Found> found = new LinkedHashMap<>();
    private final long startNanos = System.nanoTime();

    private volatile boolean active = true;
    private volatile String status = "en attente du scanner (un hub est en cours de connexion)…";
    private boolean holdingScanner;

    /**
     * Starts a discovery in the background.
     *
     * @param context     shared resources
     * @param kind        type of hub to list
     * @param excludedIds devices already on the dashboard
     */
    DeviceDiscovery(final DashboardContext context, final HubKind kind, final Set<String> excludedIds) {
        this.context = context;
        this.kind = kind;
        this.excludedIds = Set.copyOf(excludedIds);
        context.background().execute(this::run);
    }

    private void run() {
        try {
            while (active && !context.tryAcquireScanner(GATE_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                // Another scan (a hub looking its device up) is running; wait for it.
            }
            synchronized (this) {
                if (!active) {
                    context.releaseScanner();
                    return;
                }
                holdingScanner = true;
                context.dsl().scanner().startScan(null, this::onDevice)
                        .get(SCAN_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                status = "recherche en cours";
                LOG.fine(() -> "Recherche de " + kind.label() + " démarrée");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            status = "impossible de démarrer le scan : " + HubSession.rootMessage(e);
            LOG.warning(() -> "Recherche de " + kind.label() + " : " + status);
        }
    }

    private void onDevice(final BleDevice device) {
        if (excludedIds.contains(device.id()) || !kind.accepts(device)) {
            return;
        }
        final Found entry = new Found(device.id(), device.name(), device.rssi(), kind.isConfigured(device.id()));
        synchronized (found) {
            final boolean isNew = found.put(device.id(), entry) == null;
            if (isNew) {
                LOG.info(() -> kind.label() + " trouvé : '" + device.name() + "' (" + device.id() + ")");
            }
        }
    }

    /** Stops the scan and releases the scanner. Blocks until the scan is stopped. */
    synchronized void stop() {
        active = false;
        if (!holdingScanner) {
            return;
        }
        try {
            final BleScanner scanner = context.dsl().scanner();
            scanner.stopScan().get(SCAN_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOG.warning(() -> "Arrêt du scan : " + HubSession.rootMessage(e));
        } finally {
            holdingScanner = false;
            context.releaseScanner();
        }
    }

    /** Type of hub being searched. */
    HubKind kind() {
        return kind;
    }

    /** Human-readable scan status. */
    String status() {
        return status;
    }

    /** Seconds since the menu was opened. */
    long elapsedSeconds() {
        return TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startNanos);
    }

    /**
     * Returns the devices found so far: the configured device first, then in
     * discovery order.
     *
     * @return a snapshot list
     */
    List<Found> devices() {
        final List<Found> list;
        synchronized (found) {
            list = new ArrayList<>(found.values());
        }
        list.sort(Comparator.comparing((Found f) -> !f.configured()));
        return list;
    }
}

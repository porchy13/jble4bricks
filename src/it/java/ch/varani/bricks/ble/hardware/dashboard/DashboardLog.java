package ch.varani.bricks.ble.hardware.dashboard;

import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

/**
 * JUL handler that keeps the last messages worth showing on the dashboard.
 *
 * <p>Only two kinds of records are kept, so that the on-screen log stays
 * readable even when dozens of unrelated BLE devices are advertising nearby:
 * <ul>
 *   <li>{@code INFO} and above from the hardware tests themselves;</li>
 *   <li>{@code WARNING} and above from anywhere (library included).</li>
 * </ul>
 * Everything else (scan results, every BLE write, …) only goes to the log file.
 *
 * <p>A message identical to the previous one is not added again: the previous
 * line gets the new time and a repeat counter, so that a burst of identical
 * warnings does not push everything else off the screen.
 *
 * <p>Thread safety: thread-safe.
 */
final class DashboardLog extends Handler {

    /** One line of the on-screen log. */
    record Entry(String text, boolean warning) {
    }

    /** Logger-name prefix of the hardware tests. */
    private static final String TEST_LOGGER_PREFIX = "ch.varani.bricks.ble.hardware";

    /** Number of entries kept in memory. */
    private static final int CAPACITY = 200;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    /** A kept message, with the number of times it was received in a row. */
    private record Line(String time, String message, boolean warning, int repeats) {
        Entry toEntry() {
            return new Entry(time + "  " + message + (repeats > 1 ? "  (×" + repeats + ")" : ""), warning);
        }
    }

    private final SimpleFormatter messageFormatter = new SimpleFormatter();
    private final Deque<Line> entries = new ArrayDeque<>();

    @Override
    public void publish(final LogRecord logRecord) {
        if (!isShown(logRecord)) {
            return;
        }
        final String time = LocalTime.ofInstant(logRecord.getInstant(), ZoneId.systemDefault()).format(TIME);
        final StringBuilder text = new StringBuilder(messageFormatter.formatMessage(logRecord));
        if (logRecord.getThrown() != null && logRecord.getThrown().getMessage() != null) {
            text.append(" — ").append(logRecord.getThrown().getMessage());
        }
        final boolean warning = logRecord.getLevel().intValue() >= Level.WARNING.intValue();
        final String message = text.toString().replace('\n', ' ');
        synchronized (entries) {
            final Line previous = entries.peekLast();
            if (previous != null && previous.message().equals(message)) {
                entries.removeLast();
                entries.addLast(new Line(time, message, warning, previous.repeats() + 1));
                return;
            }
            entries.addLast(new Line(time, message, warning, 1));
            while (entries.size() > CAPACITY) {
                entries.removeFirst();
            }
        }
    }

    /**
     * Returns the most recent entries, oldest first.
     *
     * @param count maximum number of entries
     * @return a snapshot list
     */
    List<Entry> last(final int count) {
        synchronized (entries) {
            final List<Line> all = new ArrayList<>(entries);
            return all.subList(Math.max(0, all.size() - count), all.size()).stream().map(Line::toEntry).toList();
        }
    }

    @Override
    public void flush() {
        // Nothing buffered outside memory.
    }

    @Override
    public void close() {
        synchronized (entries) {
            entries.clear();
        }
    }

    private static boolean isShown(final LogRecord logRecord) {
        final int level = logRecord.getLevel().intValue();
        if (level >= Level.WARNING.intValue()) {
            return true;
        }
        final String name = logRecord.getLoggerName();
        return level >= Level.INFO.intValue() && name != null && name.startsWith(TEST_LOGGER_PREFIX);
    }
}

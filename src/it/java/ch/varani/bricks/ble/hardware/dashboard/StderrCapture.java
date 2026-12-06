package ch.varani.bricks.ble.hardware.dashboard;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * Sends everything written to the standard error of the process to a file
 * while the dashboard is on screen.
 *
 * <p>Failsafe forwards the standard error of the forked JVM to the Maven
 * console, which is the very terminal the dashboard draws in. The native BLE
 * library writes its diagnostics with {@code fprintf(stderr, …)} (one line per
 * failed BLE write, for example): every such line was printed in the middle
 * of the dashboard and made the terminal scroll, so the screen flickered, and
 * the lines printed while quitting pushed the top of the dashboard out of the
 * window.
 *
 * <p>Both file descriptor 2 (native code) and {@link System#err} (Java code)
 * are redirected. The descriptor is redirected with the POSIX {@code creat},
 * {@code dup} and {@code dup2} functions, called through the Foreign Function
 * &amp; Memory API; where they are not available (Windows), only
 * {@link System#err} is redirected. {@link #close()} restores both.
 *
 * <p>Thread safety: open and close from the same thread; output may be written
 * from any thread in between.
 */
final class StderrCapture implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(StderrCapture.class.getName());

    /** File descriptor of the standard error stream. */
    private static final int STDERR_FD = 2;

    /** Permissions of the created file: {@code rw-r--r--}. */
    private static final int FILE_MODE = 0b110_100_100;

    private final Path file;
    private final PrintStream previousErr;
    private final PrintStream capturedErr;
    private final int savedDescriptor;

    private StderrCapture(final Path file, final PrintStream previousErr, final PrintStream capturedErr,
                          final int savedDescriptor) {
        this.file = file;
        this.previousErr = previousErr;
        this.capturedErr = capturedErr;
        this.savedDescriptor = savedDescriptor;
    }

    /**
     * Starts sending the standard error to {@code file}, which is created or
     * truncated.
     *
     * @param file destination file
     * @return the capture; close it to restore the standard error
     * @throws IOException if the file cannot be created
     */
    static StderrCapture start(final Path file) throws IOException {
        final PrintStream previous = System.err;
        previous.flush();
        int saved = -1;
        try {
            saved = Posix.redirectStderr(file);
        } catch (Throwable e) {
            // Any failure of the native call (missing symbol, restricted access…) leaves fd 2 untouched.
            LOG.fine(() -> "Descripteur 2 non redirigé (" + e + "), seul System.err l'est");
        }
        final PrintStream captured = saved >= 0
                ? new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8)
                : new PrintStream(new FileOutputStream(file.toFile()), true, StandardCharsets.UTF_8);
        System.setErr(captured);
        return new StderrCapture(file, previous, captured, saved);
    }

    /**
     * File receiving the standard error.
     *
     * @return the path given to {@link #start(Path)}
     */
    Path file() {
        return file;
    }

    /** Restores the standard error of the process. */
    @Override
    public void close() {
        capturedErr.flush();
        System.setErr(previousErr);
        if (savedDescriptor < 0) {
            capturedErr.close();
            return;
        }
        try {
            Posix.restoreStderr(savedDescriptor);
        } catch (Throwable e) {
            // Nothing else can be done: the native output keeps going to the file.
            LOG.warning(() -> "Impossible de rétablir la sortie d'erreur : " + e);
        }
    }

    /** POSIX calls, resolved on first use. */
    private static final class Posix {

        private static final Linker LINKER = Linker.nativeLinker();

        /** {@code int creat(const char *path, mode_t mode)}. */
        private static final MethodHandle CREAT = function("creat",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));

        /** {@code int dup(int fd)}. */
        private static final MethodHandle DUP = function("dup",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

        /** {@code int dup2(int fd, int target)}. */
        private static final MethodHandle DUP2 = function("dup2",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

        /** {@code int close(int fd)}. */
        private static final MethodHandle CLOSE = function("close",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

        private Posix() {
        }

        // Restricted FFM call, needed to reach the C library; the JVM only warns without --enable-native-access.
        @SuppressWarnings("restricted")
        private static MethodHandle function(final String name, final FunctionDescriptor descriptor) {
            return LINKER.defaultLookup().find(name)
                    .map(address -> LINKER.downcallHandle(address, descriptor))
                    .orElseThrow(() -> new UnsupportedOperationException("fonction " + name + " introuvable"));
        }

        /**
         * Points file descriptor 2 at {@code file}.
         *
         * @return a duplicate of the previous descriptor 2, for {@link #restoreStderr(int)}
         */
        static int redirectStderr(final Path file) throws Throwable {
            final int target;
            try (Arena arena = Arena.ofConfined()) {
                target = (int) CREAT.invokeExact(arena.allocateFrom(file.toString()), FILE_MODE);
            }
            if (target < 0) {
                throw new IOException("creat " + file + " a échoué");
            }
            final int saved = (int) DUP.invokeExact(STDERR_FD);
            final int result = saved < 0 ? -1 : (int) DUP2.invokeExact(target, STDERR_FD);
            final int ignored = (int) CLOSE.invokeExact(target);
            if (result < 0) {
                if (saved >= 0) {
                    final int ignoredToo = (int) CLOSE.invokeExact(saved);
                }
                throw new IOException("dup/dup2 a échoué");
            }
            return saved;
        }

        /** Points file descriptor 2 back at {@code saved} and closes it. */
        static void restoreStderr(final int saved) throws Throwable {
            final int result = (int) DUP2.invokeExact(saved, STDERR_FD);
            final int ignored = (int) CLOSE.invokeExact(saved);
            if (result < 0) {
                throw new IOException("dup2 a échoué");
            }
        }
    }
}

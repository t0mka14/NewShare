package org.example.updater.ui;

import java.awt.GraphicsEnvironment;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Entry point of the updater's progress window: {@code java -jar updater-ui.jar --show-delay-ms=400}.
 *
 * <p>The native-image updater cannot show a window itself (no AWT in the image), so it starts this
 * program on the install's bundled JRE and writes {@link ProgressCommand} lines to its stdin. The
 * main thread does nothing but read stdin, and it makes no AWT call at all: the window is set up
 * on a separate daemon thread ({@code progress-window-init}) and then lives on the EDT
 * ({@link ProgressWindow}). Commands that arrive before it exists are condensed by
 * {@link DeferredSink} and replayed once it does.
 *
 * <p>Contract with the updater:
 * <ul>
 *   <li><b>stdin is always drained, from the start.</b> Reading begins before any AWT call, so a
 *       slow or hanging toolkit start-up (X server, Wayland, macOS window server) cannot delay it,
 *       and whatever happens to the window — headless JVM, no display, a look-and-feel crash, any
 *       {@link Throwable} — the main loop keeps reading until {@code CLOSE} or end of input. The
 *       updater's writes therefore never fill the pipe because of a broken window; a dead window
 *       just degrades to "no window".</li>
 *   <li><b>{@code CLOSE} or end of input exits</b> the process promptly ({@link System#exit}, since
 *       AWT keeps non-daemon threads alive). End of input covers an updater that crashed or was
 *       killed: the window never outlives its updater.</li>
 *   <li><b>No output.</b> The updater discards stdout and stderr; nothing here writes to them on
 *       purpose.</li>
 * </ul>
 */
public final class ProgressUiMain {

    /** Default for {@code --show-delay-ms}: a fast update finishes without the window ever flashing up. */
    static final long DEFAULT_SHOW_DELAY_MS = 400;

    private static final String SHOW_DELAY_PREFIX = "--show-delay-ms=";

    private ProgressUiMain() {}

    public static void main(String[] args) {
        long showDelayMs = showDelayMs(args);
        DeferredSink sink = new DeferredSink();
        AtomicReference<ProgressWindow> window = new AtomicReference<>();
        Thread init = new Thread(() -> {
            try {
                if (GraphicsEnvironment.isHeadless()) {
                    sink.fail();
                    return;
                }
                ProgressWindow created = ProgressWindow.start(showDelayMs, Messages.forSystem());
                window.set(created);
                sink.attach(created);
            } catch (Throwable t) {
                sink.fail(); // No window, but stdin is still drained (see the class comment).
            }
        }, "progress-window-init");
        init.setDaemon(true);
        init.start();

        drain(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), sink);
        sink.fail(); // Nothing more for the window, even if it is only now being created.
        ProgressWindow created = window.get();
        if (created != null) created.close();
        System.exit(0);
    }

    /**
     * Reads commands until {@code CLOSE} or end of input, handing each to {@code window} (if any).
     * A window that throws is dropped and reading continues. Package-private for tests.
     *
     * @return true if it stopped at {@code CLOSE}, false at end of input (or a read error, which is
     *         treated as end of input)
     */
    static boolean drain(BufferedReader in, CommandSink window) {
        CommandSink sink = window;
        try {
            String line;
            while ((line = in.readLine()) != null) {
                ProgressCommand command = ProgressCommand.parse(line);
                if (command == null) continue;
                if (command instanceof ProgressCommand.Close) return true;
                if (sink != null) {
                    try {
                        sink.accept(command);
                    } catch (Throwable t) {
                        sink = null;
                    }
                }
            }
        } catch (IOException e) {
            // The pipe broke: same as end of input.
        }
        return false;
    }

    /** {@code --show-delay-ms=N}, clamped to 0..10000; the default when absent or malformed. */
    static long showDelayMs(String[] args) {
        long delay = DEFAULT_SHOW_DELAY_MS;
        for (String arg : args) {
            if (!arg.startsWith(SHOW_DELAY_PREFIX)) continue;
            try {
                delay = Long.parseLong(arg.substring(SHOW_DELAY_PREFIX.length()));
            } catch (NumberFormatException e) {
                delay = DEFAULT_SHOW_DELAY_MS;
            }
        }
        return Math.max(0, Math.min(10_000, delay));
    }

    /** Where {@link #drain} delivers commands other than {@code CLOSE}. */
    interface CommandSink {
        void accept(ProgressCommand command);
    }

    /**
     * Stands in for the window until it exists. The protocol is state-based — the window shows the
     * latest release and the latest progress/phase, nothing cumulative — so instead of queueing it
     * keeps only the last {@code DOWNLOADING} and the last other command after it, and replays the
     * two in that order on {@link #attach}. After that it forwards directly. A target that throws,
     * or {@link #fail()}, turns it into a sink that ignores everything. Thread-safe.
     */
    static final class DeferredSink implements CommandSink {
        private CommandSink target;
        private ProgressCommand.Downloading lastDownloading;
        private ProgressCommand lastOther;
        private boolean failed;

        @Override
        public synchronized void accept(ProgressCommand command) {
            if (failed) return;
            if (target != null) {
                forward(command);
            } else if (command instanceof ProgressCommand.Downloading downloading) {
                lastDownloading = downloading;
                lastOther = null;
            } else {
                lastOther = command;
            }
        }

        /** The window exists: replay the condensed state, then forward everything. */
        synchronized void attach(CommandSink window) {
            if (failed) return;
            target = window;
            if (lastDownloading != null) forward(lastDownloading);
            if (lastOther != null) forward(lastOther);
            lastDownloading = null;
            lastOther = null;
        }

        /** No window, now or later. */
        synchronized void fail() {
            failed = true;
            target = null;
            lastDownloading = null;
            lastOther = null;
        }

        private void forward(ProgressCommand command) {
            if (target == null) return;
            try {
                target.accept(command);
            } catch (Throwable t) {
                fail();
            }
        }
    }
}

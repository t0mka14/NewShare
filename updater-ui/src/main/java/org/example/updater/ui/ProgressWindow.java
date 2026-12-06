package org.example.updater.ui;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.net.URL;
import java.util.Locale;
import javax.swing.BorderFactory;
import javax.swing.ImageIcon;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.WindowConstants;

/**
 * The window itself: a small, fixed-size, centred frame titled "Recita" with a status label and a
 * progress bar — determinate while downloading, indeterminate while verifying or installing.
 *
 * <p>It cannot be closed by the user ({@code DO_NOTHING_ON_CLOSE}): an update in progress cannot be
 * cancelled, and closing the window would only hide what is still happening.
 *
 * <p><b>No flicker.</b> The frame is built immediately (so toolkit start-up overlaps the delay) but
 * only made visible after the show delay, and only if {@link #close()} has not been called by then.
 * An update that finishes within the delay never shows a window at all.
 *
 * <p><b>Threading.</b> Every Swing call runs on the EDT; {@link #accept} and {@link #close} only
 * enqueue. Any {@link Throwable} on the EDT marks the window failed and disposes it — from then on
 * commands are ignored, while the main thread keeps draining stdin regardless.
 */
final class ProgressWindow implements ProgressUiMain.CommandSink {

    static final String TITLE = "Recita";
    static final int CONTENT_WIDTH = 380;
    static final int CONTENT_HEIGHT = 80;
    static final int BAR_MAX = 1000;

    private final Messages messages;
    private volatile boolean closed;
    // EDT-confined:
    private boolean failed;
    private JFrame frame;
    private JLabel label;
    private JProgressBar bar;
    private String release = "";

    private ProgressWindow(Messages messages) {
        this.messages = messages;
    }

    /** Builds the (still hidden) window on the EDT and schedules it to appear after {@code showDelayMs}. */
    static ProgressWindow start(long showDelayMs, Messages messages) {
        ProgressWindow window = new ProgressWindow(messages);
        SwingUtilities.invokeLater(() -> window.guarded(() -> {
            window.build();
            Timer timer = new Timer((int) showDelayMs, e -> window.guarded(window::showIfOpen));
            timer.setRepeats(false);
            timer.start();
        }));
        return window;
    }

    @Override
    public void accept(ProgressCommand command) {
        SwingUtilities.invokeLater(() -> guarded(() -> render(command)));
    }

    /** Hides the window for good; it will not appear even if the show delay has not yet elapsed. */
    void close() {
        closed = true;
        try {
            SwingUtilities.invokeLater(() -> {
                try {
                    if (frame != null) frame.dispose();
                } catch (Throwable ignored) {
                    // Exiting anyway.
                }
            });
        } catch (Throwable ignored) {
            // Exiting anyway.
        }
    }

    private void guarded(Runnable action) {
        if (failed) return;
        try {
            action.run();
        } catch (Throwable t) {
            failed = true;
            try {
                if (frame != null) frame.dispose();
            } catch (Throwable ignored) {
                // Nothing more to do: the main thread keeps draining stdin.
            }
        }
    }

    private void build() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win") || os.contains("mac") || os.contains("darwin")) {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {
                // The cross-platform look and feel is fine too.
            }
        }

        frame = new JFrame(TITLE);
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.setResizable(false);
        URL icon = ProgressWindow.class.getResource("icon.png");
        if (icon != null) frame.setIconImage(new ImageIcon(icon).getImage());

        label = new JLabel(messages.preparing());
        bar = new JProgressBar(0, BAR_MAX);
        bar.setIndeterminate(true); // Until DOWNLOADING arrives there is nothing to measure.

        JPanel content = new JPanel(new BorderLayout(0, 10));
        content.setBorder(BorderFactory.createEmptyBorder(18, 20, 20, 20));
        content.add(label, BorderLayout.NORTH);
        content.add(bar, BorderLayout.SOUTH);
        content.setPreferredSize(new Dimension(CONTENT_WIDTH, CONTENT_HEIGHT));
        frame.setContentPane(content);
        frame.pack();
        frame.setLocationRelativeTo(null);
    }

    private void showIfOpen() {
        if (!closed && frame != null) frame.setVisible(true);
    }

    private void render(ProgressCommand command) {
        if (frame == null) return;
        switch (command) {
            case ProgressCommand.Downloading d -> {
                release = d.release();
                label.setText(messages.downloading(release));
                bar.setIndeterminate(false);
                bar.setValue(0);
            }
            case ProgressCommand.Progress p -> {
                // Also the way back from VERIFYING: the bundle is verified before later components
                // download, so progress after it is downloading again.
                label.setText(messages.downloading(release));
                bar.setIndeterminate(false);
                bar.setValue(p.permille());
            }
            case ProgressCommand.Verifying v -> {
                label.setText(messages.verifying());
                bar.setIndeterminate(true);
            }
            case ProgressCommand.Installing i -> {
                label.setText(messages.installing());
                bar.setIndeterminate(true);
            }
            case ProgressCommand.Close c -> close();
        }
    }
}

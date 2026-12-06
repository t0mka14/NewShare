package org.example.updater.ui;

/**
 * One line of the updater → progress-window protocol on stdin. ASCII, one command per line:
 *
 * <pre>
 * DOWNLOADING &lt;release&gt;   an update to &lt;release&gt; starts downloading (determinate bar at 0)
 * PROGRESS &lt;permille&gt;      overall download progress, 0..1000 (clamped)
 * VERIFYING                 a downloaded payload is being verified (indeterminate bar)
 * INSTALLING                files are being swapped (indeterminate bar)
 * CLOSE                     close the window and exit
 * </pre>
 *
 * End of input means the same as {@code CLOSE}: the updater died or closed the pipe. Anything else —
 * an unknown verb, a malformed number, an empty line — parses to {@code null} and is ignored, so the
 * updater can add commands without breaking an older window, and the reverse.
 */
public sealed interface ProgressCommand {

    /** {@code DOWNLOADING <release>}. {@link #release} is never blank. */
    record Downloading(String release) implements ProgressCommand {}

    /** {@code PROGRESS <permille>}, already clamped to 0..1000. */
    record Progress(int permille) implements ProgressCommand {}

    /** {@code VERIFYING}. */
    record Verifying() implements ProgressCommand {}

    /** {@code INSTALLING}. */
    record Installing() implements ProgressCommand {}

    /** {@code CLOSE} (and, by the caller's convention, end of input). */
    record Close() implements ProgressCommand {}

    /** Longest release string accepted; a version is far shorter. Guards the label's layout. */
    int MAX_RELEASE_LENGTH = 64;

    /**
     * Parses one line (without its terminator). Returns {@code null} for anything that is not a
     * well-formed command. Verbs are case-sensitive; surrounding whitespace is ignored.
     */
    static ProgressCommand parse(String line) {
        if (line == null) return null;
        String trimmed = line.strip();
        if (trimmed.isEmpty()) return null;
        int space = trimmed.indexOf(' ');
        String verb = space < 0 ? trimmed : trimmed.substring(0, space);
        String arg = space < 0 ? "" : trimmed.substring(space + 1).strip();
        switch (verb) {
            case "DOWNLOADING": {
                if (arg.isEmpty()) return null;
                String release = arg.length() > MAX_RELEASE_LENGTH ? arg.substring(0, MAX_RELEASE_LENGTH) : arg;
                return new Downloading(release);
            }
            case "PROGRESS": {
                if (arg.isEmpty() || arg.length() > 10) return null;
                try {
                    int value = Integer.parseInt(arg);
                    return new Progress(Math.max(0, Math.min(1000, value)));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            case "VERIFYING":
                return arg.isEmpty() ? new Verifying() : null;
            case "INSTALLING":
                return arg.isEmpty() ? new Installing() : null;
            case "CLOSE":
                return arg.isEmpty() ? new Close() : null;
            default:
                return null;
        }
    }
}

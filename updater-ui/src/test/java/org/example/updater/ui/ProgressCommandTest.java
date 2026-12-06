package org.example.updater.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

class ProgressCommandTest {

    @Test
    void parsesEveryCommand() {
        assertEquals(new ProgressCommand.Downloading("2.0.0"), ProgressCommand.parse("DOWNLOADING 2.0.0"));
        assertEquals(new ProgressCommand.Progress(417), ProgressCommand.parse("PROGRESS 417"));
        assertEquals(new ProgressCommand.Verifying(), ProgressCommand.parse("VERIFYING"));
        assertEquals(new ProgressCommand.Installing(), ProgressCommand.parse("INSTALLING"));
        assertEquals(new ProgressCommand.Close(), ProgressCommand.parse("CLOSE"));
    }

    @Test
    void toleratesSurroundingWhitespaceAndCarriageReturns() {
        assertEquals(new ProgressCommand.Progress(5), ProgressCommand.parse("  PROGRESS   5 \r"));
        assertEquals(new ProgressCommand.Close(), ProgressCommand.parse("CLOSE\r"));
    }

    @Test
    void clampsProgressToPermille() {
        assertEquals(new ProgressCommand.Progress(0), ProgressCommand.parse("PROGRESS -3"));
        assertEquals(new ProgressCommand.Progress(1000), ProgressCommand.parse("PROGRESS 1001"));
    }

    @Test
    void ignoresMalformedAndUnknownLines() {
        for (String line : new String[] {
                null, "", "   ", "PROGRESS", "PROGRESS x", "PROGRESS 1.5", "PROGRESS 99999999999999",
                "DOWNLOADING", "DOWNLOADING   ", "VERIFYING now", "CLOSE please", "close", "Progress 1",
                "HELLO", "INSTALLING\u0000x",
        }) {
            assertNull(ProgressCommand.parse(line), "should be ignored: " + line);
        }
    }

    @Test
    void capsAnOverlongRelease() {
        ProgressCommand parsed = ProgressCommand.parse("DOWNLOADING " + "9".repeat(500));
        assertEquals(ProgressCommand.MAX_RELEASE_LENGTH, ((ProgressCommand.Downloading) parsed).release().length());
    }

    // -- the stdin loop ----------------------------------------------------------------------------

    private static final class Recorder implements ProgressUiMain.CommandSink {
        final List<ProgressCommand> received = new ArrayList<>();

        @Override
        public void accept(ProgressCommand command) {
            received.add(command);
        }
    }

    @Test
    void drainStopsAtCloseAndDeliversWhatCameBefore() {
        Recorder sink = new Recorder();
        boolean closed = ProgressUiMain.drain(
                new BufferedReader(new StringReader("DOWNLOADING 2.0.0\nnoise\nPROGRESS 10\nCLOSE\nPROGRESS 20\n")), sink);

        assertTrue(closed);
        assertEquals(List.of(new ProgressCommand.Downloading("2.0.0"), new ProgressCommand.Progress(10)), sink.received);
    }

    @Test
    void endOfInputEndsTheLoopLikeClose() {
        assertFalse(ProgressUiMain.drain(new BufferedReader(new StringReader("PROGRESS 10\n")), new Recorder()));
        assertFalse(ProgressUiMain.drain(new BufferedReader(new StringReader("")), null));
    }

    @Test
    void aThrowingWindowIsDroppedButInputIsStillDrainedToClose() {
        int[] calls = {0};
        boolean closed = ProgressUiMain.drain(
                new BufferedReader(new StringReader("PROGRESS 1\nPROGRESS 2\nPROGRESS 3\nCLOSE\n")),
                command -> {
                    calls[0]++;
                    throw new IllegalStateException("simulated HeadlessException");
                });

        assertTrue(closed, "the loop must keep reading after the window failed");
        assertEquals(1, calls[0], "a failed window gets no further commands");
    }

    @Test
    void deferredSinkReplaysTheLatestStateOnceTheWindowExists() {
        ProgressUiMain.DeferredSink sink = new ProgressUiMain.DeferredSink();
        sink.accept(new ProgressCommand.Progress(1));
        sink.accept(new ProgressCommand.Downloading("2.0.0"));
        sink.accept(new ProgressCommand.Progress(100));
        sink.accept(new ProgressCommand.Progress(200));
        Recorder window = new Recorder();

        sink.attach(window);
        sink.accept(new ProgressCommand.Installing());

        assertEquals(List.of(
                new ProgressCommand.Downloading("2.0.0"), new ProgressCommand.Progress(200), new ProgressCommand.Installing()),
                window.received);
    }

    @Test
    void deferredSinkIgnoresEverythingAfterFailure() {
        ProgressUiMain.DeferredSink sink = new ProgressUiMain.DeferredSink();
        sink.accept(new ProgressCommand.Downloading("2.0.0"));
        sink.fail();
        Recorder window = new Recorder();

        sink.attach(window);
        sink.accept(new ProgressCommand.Progress(5));

        assertTrue(window.received.isEmpty());
    }

    @Test
    void deferredSinkDropsAThrowingWindow() {
        ProgressUiMain.DeferredSink sink = new ProgressUiMain.DeferredSink();
        int[] calls = {0};
        sink.attach(command -> {
            calls[0]++;
            throw new IllegalStateException("simulated");
        });

        sink.accept(new ProgressCommand.Progress(1));
        sink.accept(new ProgressCommand.Progress(2));

        assertEquals(1, calls[0]);
    }

    @Test
    void showDelayIsParsedAndClamped() {
        assertEquals(ProgressUiMain.DEFAULT_SHOW_DELAY_MS, ProgressUiMain.showDelayMs(new String[0]));
        assertEquals(250, ProgressUiMain.showDelayMs(new String[] {"--show-delay-ms=250"}));
        assertEquals(0, ProgressUiMain.showDelayMs(new String[] {"--show-delay-ms=-5"}));
        assertEquals(10_000, ProgressUiMain.showDelayMs(new String[] {"--show-delay-ms=999999"}));
        assertEquals(ProgressUiMain.DEFAULT_SHOW_DELAY_MS, ProgressUiMain.showDelayMs(new String[] {"--show-delay-ms=soon"}));
    }

    @Test
    void czechLocaleGetsCzechText() {
        assertSame(Messages.CZECH, Messages.forLocale(Locale.forLanguageTag("cs-CZ")));
        assertSame(Messages.ENGLISH, Messages.forLocale(Locale.GERMANY));
        assertSame(Messages.ENGLISH, Messages.forLocale(null));
        assertEquals("Downloading update 2.0.0…", Messages.ENGLISH.downloading("2.0.0"));
        assertEquals(Messages.ENGLISH.downloadingGeneric(), Messages.ENGLISH.downloading(""));
    }
}

package app.nottheomi.ai;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Real bounded engine and value type; decoder and persistence are explicit doubles. */
public final class TimedRefinementEngineHostTest {
    private static int assertions, scenarios;
    private static void check(boolean v, String why) { assertions++; if (!v) throw new AssertionError(why); }
    private interface Checked { void run() throws Exception; }
    private static void reject(Checked work, Class<? extends Throwable> type) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + type); }
        catch (Exception error) { check(type.isInstance(error), "Wrong exception: " + error); }
    }
    private static TimedTranscript transcript(long end) {
        return new TimedTranscript(List.of(new TimedTranscript.Segment(0, end, " café 😀")));
    }
    private static byte[] pcm(int count) { byte[] out = new byte[count * 2]; Arrays.fill(out, (byte) 3); return out; }
    private static void wiped(short[] pcm) { for (short sample : pcm) if (sample != 0) throw new AssertionError("unwiped samples"); assertions++; }
    private static void wiped(byte[] pcm) { for (byte sample : pcm) if (sample != 0) throw new AssertionError("unwiped bytes"); assertions++; }
    private static final class Sink implements RefinementEngine.TimedSink {
        long offset; int complete; List<TimedTranscript> results = new ArrayList<>();
        Sink(long offset) { this.offset = offset; }
        public void commit(long before, long after, TimedTranscript result) {
            check(before == offset && after > before, "CAS offset ordering"); offset = after; results.add(result);
        }
        public void complete() { complete++; }
    }
    public static void main(String[] args) throws Exception {
        ArrayList<TimedTranscript.Segment> parts = new ArrayList<>();
        parts.add(new TimedTranscript.Segment(13, 127, " café"));
        parts.add(new TimedTranscript.Segment(127, 501, " 😀, \"yes\"\\\n"));
        TimedTranscript value = new TimedTranscript(parts); parts.clear();
        check(value.segments.size() == 2 && value.segments.get(0).startMs == 13, "Immutable exact timing copy");
        check(value.text().equals("café 😀, \"yes\"\\"), "Plain exact concatenation, Unicode and punctuation");
        reject(() -> value.segments.clear(), UnsupportedOperationException.class);
        reject(() -> new TimedTranscript.Segment(-1, 1, "bad"), IllegalArgumentException.class);
        reject(() -> new TimedTranscript.Segment(2, 1, "bad"), IllegalArgumentException.class);
        reject(() -> new TimedTranscript.Segment(0, 30001, "bad"), IllegalArgumentException.class);
        reject(() -> new TimedTranscript.Segment(0, 1, null), IllegalArgumentException.class);
        reject(() -> new TimedTranscript(List.of(new TimedTranscript.Segment(20, 21, "a"), new TimedTranscript.Segment(10, 11, "b"))), IllegalArgumentException.class);
        reject(() -> new TimedTranscript(Arrays.asList((TimedTranscript.Segment) null)), IllegalArgumentException.class);
        reject(() -> new TimedTranscript(null), IllegalArgumentException.class);
        reject(() -> new TimedTranscript(java.util.Collections.nCopies(4097, value.segments.get(0))), IllegalArgumentException.class);
        reject(() -> new TimedTranscript(List.of(new TimedTranscript.Segment(0, 1, "x".repeat(32769)))), IllegalArgumentException.class);
        check(new TimedTranscript(List.of()).text().isEmpty(), "Empty transcript"); scenarios++;

        int window = RefinementEngine.WINDOW_SAMPLES;
        byte[] all = pcm(window * 2 + 1601); Sink sink = new Sink(0); List<short[]> retained = new ArrayList<>();
        TimedTranscript full = transcript(29873), tail = transcript(101); int[] calls = {0};
        RefinementEngine.runTimed(all.length, 0, c -> c.accept(all), samples -> {
            check(samples.length <= window, "Strict 30-second decoder bound");
            check(samples[0] == 771 && samples[samples.length - 1] == 771, "PCM little endian");
            retained.add(samples); return ++calls[0] < 3 ? full : tail;
        }, sink, () -> false);
        check(sink.complete == 1 && sink.offset == all.length && calls[0] == 3, "All windows and short tail committed");
        check(sink.results.get(0) == full && sink.results.get(1) == full && sink.results.get(2) == tail, "Original local timing passed unchanged; no guessed offsets");
        for (short[] samples : retained) wiped(samples); wiped(all); scenarios++;

        byte[] resumeAudio = pcm(window + 1600); Sink resumed = new Sink(window * 2L);
        RefinementEngine.runTimed(resumeAudio.length, resumed.offset, c -> c.accept(resumeAudio), samples -> {
            check(samples.length == 1600, "Resume skips prefix exactly"); return transcript(100);
        }, resumed, () -> false);
        check(resumed.results.size() == 1 && resumed.results.get(0).segments.get(0).startMs == 0, "Resume does not shift window-local times");
        check(resumed.complete == 1 && resumed.offset == resumeAudio.length, "Resume completes"); wiped(resumeAudio); scenarios++;

        Sink done = new Sink(3200); byte[] finished = pcm(1600);
        RefinementEngine.runTimed(3200, 3200, c -> c.accept(finished), samples -> { throw new AssertionError("Replay"); }, done, () -> false);
        check(done.complete == 1 && done.results.isEmpty(), "Complete checkpoint does not decode"); wiped(finished); scenarios++;

        for (int mode = 0; mode < 4; mode++) {
            final int test = mode; Sink rejected = new Sink(0); byte[] bytes = pcm(1600); AtomicBoolean cancel = new AtomicBoolean();
            List<short[]> seen = new ArrayList<>();
            reject(() -> RefinementEngine.runTimed(3200, 0, c -> c.accept(bytes), samples -> {
                seen.add(samples);
                if (test == 0) { cancel.set(true); return transcript(100); }
                if (test == 1) return null;
                if (test == 2) throw new IOException("decoder failed");
                return transcript(101);
            }, rejected, cancel::get), test == 0 ? RefinementEngine.Paused.class : IOException.class);
            check(rejected.complete == 0 && rejected.offset == 0 && rejected.results.isEmpty(), "Failure/cancel/invalid timing cannot publish");
            wiped(bytes); for (short[] samples : seen) wiped(samples); scenarios++;
        }
        Sink silence = new Sink(0);
        RefinementEngine.runTimed(3200, 0, c -> c.accept(pcm(1600)), samples -> new TimedTranscript(List.of()), silence, () -> false);
        check(silence.offset == 3200 && silence.complete == 1 && silence.results.get(0).segments.isEmpty(), "Silence advances audio checkpoint without invented text/timing"); scenarios++;

        int[] commits = {0}; byte[] failedCommit = pcm(1600);
        reject(() -> RefinementEngine.runTimed(3200, 0, c -> c.accept(failedCommit), samples -> transcript(100), new RefinementEngine.TimedSink() {
            public void commit(long before, long after, TimedTranscript result) throws Exception { commits[0]++; throw new IOException("disk full"); }
            public void complete() { throw new AssertionError("Failed commit completed"); }
        }, () -> false), IOException.class);
        check(commits[0] == 1, "Ambiguous commit not retried"); wiped(failedCommit); scenarios++;
        Sink invalid = new Sink(0);
        reject(() -> RefinementEngine.runTimed(3200, 1, c -> { throw new AssertionError("Invalid checkpoint read"); }, samples -> transcript(1), invalid, () -> false), IOException.class);
        reject(() -> RefinementEngine.runTimed(3200, 0, c -> { throw new AssertionError("Cancelled source read"); }, samples -> transcript(1), invalid, () -> true), RefinementEngine.Paused.class);
        byte[] odd = {1, 2, 3};
        reject(() -> RefinementEngine.runTimed(4, 0, c -> c.accept(odd), samples -> transcript(1), invalid, () -> false), IOException.class); wiped(odd);
        byte[] truncated = pcm(1599);
        reject(() -> RefinementEngine.runTimed(3200, 0, c -> c.accept(truncated), samples -> transcript(1), invalid, () -> false), IOException.class); wiped(truncated);
        check(invalid.results.isEmpty() && invalid.complete == 0, "Invalid/truncated input never completes"); scenarios++;
        System.out.println("PASS_TIMED_REFINEMENT_ENGINE_HOST scenarios=" + scenarios + " assertions=" + assertions + "; real engine, fake decoder/store");
    }
}

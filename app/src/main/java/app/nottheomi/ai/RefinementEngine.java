package app.nottheomi.ai;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** Bounded, restartable PCM16 refinement. Neither plaintext files nor whole-session buffers. */
final class RefinementEngine {
    static final int WINDOW_SAMPLES = 30 * 16000;
    interface Consumer { void accept(byte[] pcm) throws Exception; }
    interface Source { void stream(Consumer consumer) throws Exception; }
    private interface OutputDecoder<T> { T transcribe(short[] samples) throws Exception; }
    private interface OutputSink<T> {
        void commit(long expectedOffset, long nextOffset, T result) throws Exception;
        void complete() throws Exception;
    }
    interface Decoder extends OutputDecoder<String> {
        @Override String transcribe(short[] samples) throws Exception;
    }
    interface Sink extends OutputSink<String> {
        @Override void commit(long expectedOffset, long nextOffset, String text) throws Exception;
        @Override void complete() throws Exception;
    }
    interface TimedDecoder extends OutputDecoder<TimedTranscript> {
        @Override TimedTranscript transcribe(short[] samples) throws Exception;
    }
    interface TimedSink extends OutputSink<TimedTranscript> {
        @Override void commit(long expectedOffset, long nextOffset, TimedTranscript result) throws Exception;
        @Override void complete() throws Exception;
    }
    private interface Normalize<T> { T apply(T result, int samples) throws IOException; }

    static final class Paused extends InterruptedIOException {
        Paused() { super("Saved transcript refinement paused"); }
    }

    private RefinementEngine() { }

    static void run(long totalBytes, long offsetBytes, Source source, Decoder decoder,
                    Sink sink, BooleanSupplier cancelled) throws Exception {
        validateCheckpoint(totalBytes, offsetBytes);
        new Pass<>(totalBytes, offsetBytes, decoder, sink, cancelled,
                (text, samples) -> text.trim()).run(source);
    }

    /** Timings remain local to each window; sink converts with expectedOffset / 32 ms.
     * Decoder must not retain PCM: all input copies are wiped before commit.
     * An empty transcript still commits the audio checkpoint. No timings are invented.
     */
    static void runTimed(long totalBytes, long offsetBytes, Source source, TimedDecoder decoder,
                         TimedSink sink, BooleanSupplier cancelled) throws Exception {
        validateCheckpoint(totalBytes, offsetBytes);
        new Pass<>(totalBytes, offsetBytes, decoder, sink, cancelled, (result, samples) -> {
            long durationMs = (samples + 15L) / 16; // ceil to the containing millisecond
            for (TimedTranscript.Segment segment : result.segments) {
                if (segment.endMs > durationMs)
                    throw new IOException("Timed transcript exceeds decode window");
            }
            return result;
        }).run(source);
    }

    private static void validateCheckpoint(long totalBytes, long offsetBytes) throws IOException {
        if (totalBytes <= 0 || offsetBytes < 0 || offsetBytes > totalBytes
                || ((totalBytes | offsetBytes) & 1) != 0) {
            throw new IOException("Invalid saved PCM checkpoint");
        }
    }

    private static final class Pass<T> {
        final long total, resume;
        final OutputDecoder<T> decoder;
        final OutputSink<T> sink;
        final Normalize<T> normalize;
        final BooleanSupplier cancelled;
        final short[] window = new short[WINDOW_SAMPLES];
        long seen, committed;
        int count;

        Pass(long total, long resume, OutputDecoder<T> decoder, OutputSink<T> sink,
             BooleanSupplier cancelled, Normalize<T> normalize) {
            this.total = total; this.resume = resume; this.committed = resume;
            this.decoder = decoder; this.sink = sink; this.cancelled = cancelled;
            this.normalize = normalize;
        }

        void check() throws Paused {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new Paused();
        }

        void run(Source source) throws Exception {
            try {
                check();
                source.stream(this::accept);
                check();
                if (seen != total) throw new IOException("Saved audio length differs from manifest");
                if (count > 0) flush();
                check();
                if (committed != total) throw new IOException("Refinement checkpoint incomplete");
                sink.complete();
            } finally { Arrays.fill(window, (short) 0); }
        }

        void accept(byte[] pcm) throws Exception {
            if (pcm == null) throw new IOException("Missing saved PCM chunk");
            try {
                check();
                if (pcm.length == 0 || (pcm.length & 1) != 0 || pcm.length > total - seen)
                    throw new IOException("Invalid saved PCM chunk");
                int start = (int) Math.min(pcm.length, Math.max(0L, resume - seen));
                seen += pcm.length;
                for (int i = start; i < pcm.length; i += 2) {
                    window[count++] = (short) ((pcm[i] & 255) | (pcm[i + 1] << 8));
                    if (count == window.length) flush();
                }
            } finally { Arrays.fill(pcm, (byte) 0); }
        }

        void flush() throws Exception {
            check();
            short[] samples = count == window.length ? window : Arrays.copyOf(window, count);
            int used = count;
            T result;
            try { result = decoder.transcribe(samples); }
            finally {
                Arrays.fill(samples, (short) 0);
                Arrays.fill(window, (short) 0);
                count = 0;
            }
            check(); // Never commit a result from preempted native work.
            if (result == null) throw new IOException("Refinement returned no result");
            result = normalize.apply(result, used);
            check();
            long next = committed + used * 2L;
            sink.commit(committed, next, result);
            committed = next;
        }
    }
}

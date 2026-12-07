package app.nottheomi.ai;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Real production JNI/model/engine; public audio, host in-memory checkpoint ONLY. */
public final class RealWhisperLifecycleProbe {
    private static final String JFK_SHA = "59dfb9a4acb36fe2a2affc14bacbee2920ff435cb13cc314a08c13f66ba7860e";
    private static final int WINDOW_BYTES = 2 * RefinementEngine.WINDOW_SAMPLES;
    private static final int WINDOWS = 3;
    private static final long TOTAL_BYTES = (long) WINDOWS * WINDOW_BYTES;
    private static final AtomicInteger assertions = new AtomicInteger();

    private static void require(boolean condition, String message) {
        assertions.incrementAndGet();
        if (!condition) throw new AssertionError(message);
    }

    private static void phrase(String text) {
        String normalized = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", " ").replaceAll(" +", " ");
        require(normalized.contains("ask not what your country"), "Missing public JFK phrase: " + text);
        require(normalized.contains("what you can do for your country"), "Incomplete public JFK phrase: " + text);
    }

    private static byte[] fixture(Path path) throws Exception {
        byte[] wave = Files.readAllBytes(path);
        try {
            require(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(wave)).equals(JFK_SHA), "Unpinned JFK fixture");
            ByteBuffer b = ByteBuffer.wrap(wave).order(ByteOrder.LITTLE_ENDIAN);
            require(b.getInt(0) == 0x46464952 && b.getInt(8) == 0x45564157, "RIFF WAV required");
            boolean format = false;
            int offset = -1, length = 0;
            for (int p = 12; p + 8 <= wave.length;) {
                int tag = b.getInt(p), size = b.getInt(p + 4);
                require(size >= 0 && p + 8L + size <= wave.length, "Malformed WAV chunk");
                if (tag == 0x20746d66) {
                    format = size >= 16 && b.getShort(p + 8) == 1 && b.getShort(p + 10) == 1
                            && b.getInt(p + 12) == 16000 && b.getShort(p + 22) == 16;
                }
                if (tag == 0x61746164) { offset = p + 8; length = size; }
                p += 8 + size + (size & 1);
            }
            require(format && offset >= 0 && length == 352000, "Expected pinned 11-second mono PCM16");
            return Arrays.copyOfRange(wave, offset, offset + length);
        } finally { Arrays.fill(wave, (byte) 0); }
    }

    /** Deliberately not an encrypted store or production Android persistence. */
    private static final class MemorySink implements RefinementEngine.Sink {
        long offset;
        int completed;
        final List<Map<String, Object>> commits = new ArrayList<>();

        public void commit(long expected, long next, String text) {
            require(expected == offset, "Duplicate, skipped or stale commit");
            require(next == offset + WINDOW_BYTES && next <= TOTAL_BYTES, "Non-window commit");
            phrase(text);
            commits.add(Map.of("expected_offset_bytes", expected, "next_offset_bytes", next, "public_fixture_text", text));
            offset = next;
        }

        public void complete() {
            require(offset == TOTAL_BYTES, "Premature completion");
            completed++;
        }
    }

    /** Stream three independent JFK-plus-silence windows, without a whole-session buffer. */
    private static final class PublicSource implements RefinementEngine.Source {
        final byte[] fixture;
        final int chunkSize;
        int wipedChunks;
        long streamedBytes;

        PublicSource(byte[] fixture, int chunkSize) { this.fixture = fixture; this.chunkSize = chunkSize; }

        public void stream(RefinementEngine.Consumer consumer) throws Exception {
            for (long p = 0; p < TOTAL_BYTES;) {
                int size = (int) Math.min(chunkSize, TOTAL_BYTES - p);
                byte[] chunk = new byte[size];
                for (int i = 0; i < size; i++) {
                    int inWindow = (int) ((p + i) % WINDOW_BYTES);
                    if (inWindow < fixture.length) chunk[i] = fixture[inWindow];
                }
                streamedBytes += size;
                try { consumer.accept(chunk); }
                finally {
                    boolean wiped = true;
                    for (byte sample : chunk) wiped &= sample == 0;
                    Arrays.fill(chunk, (byte) 0);
                    require(wiped, "Production engine did not wipe source chunk");
                    wipedChunks++;
                }
                p += size;
            }
        }
    }

    private static boolean inNativeTranscribe(Thread worker) {
        for (StackTraceElement frame : worker.getStackTrace()) {
            if (frame.isNativeMethod() && frame.getClassName().equals("app.nottheomi.ai.WhisperNative")
                    && frame.getMethodName().equals("transcribe")) return true;
        }
        return false;
    }

    private static void expectUnavailable(WhisperModel model) throws Exception {
        try { model.transcribe(new short[1600]); throw new AssertionError("Unavailable model transcribed"); }
        catch (IOException expected) { require(expected.getMessage().equals("Whisper model unavailable"), "Wrong closed/cancelled error"); }
    }

    private static void checkWiped(List<short[]> arrays) {
        for (short[] array : arrays) {
            boolean wiped = true;
            for (short sample : array) wiped &= sample == 0;
            require(wiped, "Production engine did not wipe decoder array");
        }
    }

    private static String json(Object value) {
        if (value == null) return "null";
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        if (value instanceof Map<?, ?>) {
            List<String> parts = new ArrayList<>();
            ((Map<?, ?>) value).forEach((k, v) -> parts.add(json(k.toString()) + ":" + json(v)));
            return "{" + String.join(",", parts) + "}";
        }
        if (value instanceof Iterable<?>) {
            List<String> parts = new ArrayList<>();
            for (Object item : (Iterable<?>) value) parts.add(json(item));
            return "[" + String.join(",", parts) + "]";
        }
        StringBuilder result = new StringBuilder("\"");
        for (char c : value.toString().toCharArray()) {
            if (c == '"' || c == '\\') result.append('\\').append(c);
            else if (c < 32) result.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else result.append(c);
        }
        return result.append('"').toString();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("model path and pinned public JFK WAV required");
        long began = System.nanoTime();
        byte[] pcm = fixture(Path.of(args[1]));
        MemorySink sink = new MemorySink();
        PublicSource initial = new PublicSource(pcm, 6406), resumed = new PublicSource(pcm, 10002);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch secondWindow = new CountDownLatch(1);
        List<short[]> borrowed = new ArrayList<>();
        List<Map<String, Object>> decodes = new ArrayList<>();
        Map<String, Object> proof = new LinkedHashMap<>();
        WhisperModel first = new WhisperModel(args[0]);
        Thread worker = new Thread(() -> {
            try {
                RefinementEngine.run(TOTAL_BYTES, 0, initial, samples -> {
                    borrowed.add(samples);
                    require(samples.length == RefinementEngine.WINDOW_SAMPLES, "Not a 30-second window");
                    if (borrowed.size() == 2) secondWindow.countDown();
                    long at = System.nanoTime();
                    String text = first.transcribe(samples);
                    decodes.add(Map.of("pass", "before_cancel", "samples", samples.length,
                            "seconds", (System.nanoTime() - at) / 1e9, "public_fixture_text", text));
                    return text;
                }, sink, cancelled::get);
            } catch (Throwable error) { failure.set(error); }
        }, "real-whisper-refinement");
        // A hung native call cannot hold the process alive beyond the runner's process-group timeout.
        worker.setDaemon(true);
        worker.start();
        try {
            require(secondWindow.await(240, TimeUnit.SECONDS), "Second window was never reached");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!inNativeTranscribe(worker) && worker.isAlive() && System.nanoTime() < deadline) Thread.sleep(5);
            require(inNativeTranscribe(worker), "No active native transcribe frame");
            Thread.sleep(100);
            require(inNativeTranscribe(worker), "Native call ended before cancellation observation");
            long cancelAt = System.nanoTime();
            cancelled.set(true);
            first.cancel();
            double cancelSeconds = (System.nanoTime() - cancelAt) / 1e9;
            require(cancelSeconds < 2, "Model cancellation blocked on inference");
            worker.join(20000);
            // Request latency and native drain latency are different contracts. The
            // pinned encoder checks cancellation after graph computation, so keep
            // the 20-second observation visible instead of claiming prompt drain.
            boolean drainedWithinTwentySeconds = !worker.isAlive();
            if (worker.isAlive()) worker.join(40000);
            require(!worker.isAlive(), "Cancelled native work exceeded 60-second watchdog");
            proof.put("cancel_call_seconds", cancelSeconds);
            proof.put("cancel_to_worker_exit_seconds", (System.nanoTime() - cancelAt) / 1e9);
            proof.put("cancel_drain_within_20_seconds", drainedWithinTwentySeconds);
            proof.put("cancel_drain_watchdog_seconds", 60);
            require(failure.get() instanceof IOException, "Expected cancelled model IOException, got " + failure.get());
            require(failure.get().getMessage().equals("Whisper inference cancelled"), "Wrong cancellation boundary");
            require(borrowed.size() == 2 && decodes.size() == 1, "Cancelled inference published a result");
            require(sink.offset == WINDOW_BYTES && sink.commits.size() == 1 && sink.completed == 0, "Cancelled result changed checkpoint");
            proof.put("cancel_exception", failure.get().toString());
            proof.put("checkpoint_after_cancel_bytes", sink.offset);
            proof.put("cancel_observation", "Native WhisperNative.transcribe frame observed twice 100ms apart; no internal whisper_full instrumentation");
            checkWiped(borrowed);
            expectUnavailable(first);
        } finally {
            first.cancel();
            worker.join(20000);
            // Do not wait forever in synchronized close if a defective native backend ignores cancellation.
            if (worker.isAlive()) throw new AssertionError("Native worker still alive; runner must terminate process");
            first.close(); first.close(); first.close();
        }
        expectUnavailable(first);
        WhisperModel second = new WhisperModel(args[0]);
        try {
            RefinementEngine.run(TOTAL_BYTES, sink.offset, resumed, samples -> {
                borrowed.add(samples);
                require(samples.length == RefinementEngine.WINDOW_SAMPLES, "Resume window size changed");
                long at = System.nanoTime();
                String text = second.transcribe(samples);
                decodes.add(Map.of("pass", "resume", "samples", samples.length,
                        "seconds", (System.nanoTime() - at) / 1e9, "public_fixture_text", text));
                return text;
            }, sink, () -> false);
        } finally { second.close(); second.close(); second.close(); }
        expectUnavailable(second);
        checkWiped(borrowed);
        require(borrowed.size() == 4 && decodes.size() == 3, "Resume decoded an already committed window or lost one");
        require(sink.offset == TOTAL_BYTES && sink.commits.size() == WINDOWS && sink.completed == 1, "Final checkpoint incomplete/duplicated");
        require(resumed.streamedBytes == TOTAL_BYTES, "Resume source was not replayed from its beginning");

        // A completed checkpoint must scan/wipe input but never invoke the real decoder again.
        PublicSource completed = new PublicSource(pcm, 32000);
        RefinementEngine.run(TOTAL_BYTES, sink.offset, completed,
                samples -> { throw new AssertionError("Completed checkpoint decoded again"); }, sink, () -> false);
        require(sink.commits.size() == WINDOWS && sink.completed == 2, "Completed replay duplicated commits");

        // Confirm the engine's explicit pre-cancel path separately from native IOException propagation.
        try {
            RefinementEngine.run(TOTAL_BYTES, sink.offset, consumer -> { throw new AssertionError("Pre-cancel read audio"); },
                    samples -> { throw new AssertionError("Pre-cancel decoded"); }, sink, () -> true);
            throw new AssertionError("Pre-cancel was accepted");
        } catch (RefinementEngine.Paused expected) { assertions.incrementAndGet(); }

        long handle = WhisperNative.openFile(args[0]);
        require(handle != 0, "Reopen after repeated model close failed");
        try {
            require(WhisperNative.transcribe(handle, new short[16000], 4).isEmpty(), "Silence produced text");
            WhisperNative.cancel(handle);
            short[] speech = new short[pcm.length / 2];
            ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(speech);
            try { require(WhisperNative.transcribe(handle, speech, 4).isEmpty(), "Raw native cancellation not sticky"); }
            finally { Arrays.fill(speech, (short) 0); }
        } finally { WhisperNative.close(handle); WhisperNative.close(handle); WhisperNative.close(handle); }
        WhisperNative.cancel(handle);
        try { WhisperNative.transcribe(handle, new short[1600], 4); throw new AssertionError("Closed native handle accepted"); }
        catch (IOException expected) { require(expected.getMessage().equals("Invalid Whisper input boundary"), "Wrong stale-handle error"); }
        WhisperNative.close(0); WhisperNative.cancel(0);
        Arrays.fill(pcm, (byte) 0);
        proof.put("result", "PASS_REAL_WHISPER_HOST_LIFECYCLE");
        proof.put("scope", "Actual production WhisperModel, WhisperNative, RefinementEngine and real pinned whisper.cpp; host in-memory checkpoints only");
        proof.put("not_verified", List.of("Android encrypted store", "Android JobService or service lifecycle", "device ABI/runtime", "microphone/BLE", "process-death durable resume", "private audio", "native heap erasure"));
        proof.put("public_fixture_sha256", JFK_SHA);
        proof.put("window_samples", RefinementEngine.WINDOW_SAMPLES);
        proof.put("window_seconds", 30);
        proof.put("fixture_construction", "Three windows, each 11 seconds of pinned JFK speech followed by 19 seconds of digital silence");
        proof.put("total_audio_seconds", 90);
        proof.put("decoder_attempts", borrowed.size());
        proof.put("successful_decodes", decodes);
        proof.put("commits", sink.commits);
        proof.put("final_checkpoint_bytes", sink.offset);
        proof.put("completed_replay_without_decode", true);
        proof.put("pre_cancel_paused", true);
        proof.put("java_input_wipe_checks", true);
        proof.put("wiped_source_chunks", initial.wipedChunks + resumed.wipedChunks + completed.wipedChunks);
        proof.put("model_instances", 2);
        proof.put("raw_native_handles", 1);
        proof.put("close_calls_per_handle", 3);
        proof.put("assertions", assertions.get());
        proof.put("total_seconds", (System.nanoTime() - began) / 1e9);
        System.out.println(json(proof));
    }
}

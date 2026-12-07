# Timed Whisper / refinement integration contract

Package `app.nottheomi.ai`; Java 17, no Android/JSON dependency in the value type or engine.

```java
public final class TimedTranscript {
    public final List<Segment> segments; // defensive unmodifiable copy
    public TimedTranscript(List<Segment> segments);
    public String text();
    public static final class Segment {
        public final long startMs, endMs;
        public final String text;
        public Segment(long startMs, long endMs, String text);
    }
}
public synchronized TimedTranscript WhisperModel.transcribeTimed(short[] pcm) throws IOException;
public static native TimedTranscript WhisperNative.transcribeTimed(long handle, short[] pcm, int threads) throws IOException;

RefinementEngine.runTimed(long totalBytes, long offsetBytes, Source source,
    TimedDecoder decoder, TimedSink sink, BooleanSupplier cancelled) throws Exception;
interface TimedDecoder { TimedTranscript transcribe(short[] samples) throws Exception; }
interface TimedSink {
    void commit(long expectedOffset, long nextOffset, TimedTranscript result) throws Exception;
    void complete() throws Exception;
}
```

- `Segment` times are **decode-window-local milliseconds**. At commit, add `expectedOffset / 32` for recording-absolute milliseconds (16kHz mono PCM16). Never infer timing from transcript text.
- JNI uses `no_timestamps=false`, `token_timestamps=true`, `max_len=1`, `split_on_word=true`, then `whisper_full_get_segment_t0/t1 * 10`. These are native alignment estimates, usually one word per segment; multi-token words remain intact. No Java equal-length interpolation.
- Exact native text fragments retain leading whitespace/punctuation. `text()` concatenates fragments and trims only the outside; it does **not** insert spaces or labels. Do not trim fragments before joining.
- Maximum 480000 input samples, 4096 returned segments, 32768 native UTF-8 bytes / Java UTF-16 characters. Ordered nonnegative starts; zero-length spans and native overlaps allowed, never fabricated or redistributed. All ends <= 30000ms and engine validates against ceil(actual samples / 16) milliseconds.
- Sub-second native padding is not recording time: wholly padded segments are excluded; crossing endpoints are clipped to real input duration.
- Empty/silent input yields an empty list. `runTimed` still advances its byte checkpoint for an empty transcript. Null result, malformed timing, decode errors and observed cancellation do not reach commit. Failed commits do not complete or retry; a sink may have persisted before throwing, so the parent must preserve CAS checkpoint semantics.
- Existing `WhisperNative.transcribe`, `WhisperModel.transcribe`, `RefinementEngine.run`, `Decoder` and `Sink` remain available. Ordinary decoding retains its previous parameters and string trimming.
- Same serial native owner, shared registry lifetime, sticky non-blocking cancel and joined close. Caller owns/wipes PCM; engine wipes native-input and source-chunk arrays on success/failure/cancel. Native copies are RAII-wiped.

## Parent-owned integration prerequisites

The new JNI export must also be added to the exact export allowlist in `scripts/build_whisper.py` (`audit_elf`), which is outside this lane's ownership. Source hash receipts should include `TimedTranscript.java` where Java/JNI signatures are recorded.

Standalone javac lists compiling `WhisperModel`, `WhisperNative` or `RefinementEngine` must include `TimedTranscript.java`. In particular parent-owned hybrid job/failure/device runners need that source dependency when integrated. No storage/job/UI/build.gradle changes are made by this lane.

## Host checks

- `python3 tests/hybrid/run_host_checks.py`: original bounded-string suite and timed suite, fake decoder/store.
- `python3 tests/whisper-java/run_host_checks.py`: original wrapper suite plus timed owner/cancellation tests, explicit JNI double.
- `python3 tests/whisper-native/run_safety_tests.py`: unchanged production JNI compiled against verified upstream headers and fake Whisper backend; ASan/UBSan helper tests and JVM `-Xcheck:jni`.

- `python3 tests/whisper-native/run_timing_probe.py`: independently builds the production JNI with actual pinned Whisper and runs both timed and ordinary transcription on public upstream `jfk.wav`; verifies the exact five exported JNI symbols. Observed 22 timed segments from 176000 samples, with native ranges beginning `[220,330]`, `[330,450]`, `[450,680]` and ending `[10060,11000]` ms. This is real host inference, not a backend double and not a diarization accuracy claim.

No phone access or install is part of these checks.

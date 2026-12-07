package app.nottheomi.ai;

import android.content.Context;
import com.k2fsa.sherpa.onnx.FastClusteringConfig;
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization;
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig;
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment;
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig;
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/**
 * Real offline pyannote3/CAM++ inference, bounded to 30 seconds of mono 16kHz PCM16.
 * Native IDs are window-local only. The caller must reconcile returned embeddings within
 * a recording, then wipe them; this class retains no cross-window speaker identity.
 * Construct, process and close on one background owner thread. Cancellation is cooperative
 * before/after bounded JNI calls, NOT immediate abort. Never close from the cancelling thread.
 */
public final class DiarizationModel implements AutoCloseable {
    public static final int SAMPLE_RATE = 16000;
    public static final int MAX_SAMPLES = 480000;
    public static final String MODEL_VERSION = "sherpa-2.0.1-pyannote3-int8-campplus-v1";
    private static final int MIN_EMBEDDING_SAMPLES = 8000;
    private final Thread owner = Thread.currentThread();
    private final BooleanSupplier cancelled;
    private OfflineSpeakerDiarization diarization;
    private SpeakerEmbeddingExtractor extractor;
    private boolean closed;

    /** Immutable times/flag; embedding is caller-owned and may be wiped after reconciliation. */
    public static final class Turn {
        public final long startMs;
        public final long endMs;
        public final float[] embedding;
        public final boolean overlap;

        public Turn(long startMs, long endMs, float[] embedding, boolean overlap) {
            if (startMs < 0 || endMs <= startMs) throw new IllegalArgumentException("Invalid turn");
            this.startMs = startMs;
            this.endMs = endMs;
            this.embedding = embedding;
            this.overlap = overlap;
        }
    }

    public DiarizationModel(Context context, BooleanSupplier cancelled) throws IOException {
        this.cancelled = Objects.requireNonNull(cancelled, "cancelled");
        File models = DiarizationInstaller.prepare(context, cancelled);
        DiarizationInstaller.checkCancelled(cancelled);
        SpeakerEmbeddingExtractorConfig embedding = new SpeakerEmbeddingExtractorConfig(
                new File(models, DiarizationInstaller.EMBEDDING_FILE).getAbsolutePath(), 1, false, "cpu");
        OfflineSpeakerSegmentationModelConfig segmentation = new OfflineSpeakerSegmentationModelConfig(
                new OfflineSpeakerSegmentationPyannoteModelConfig(
                        new File(models, DiarizationInstaller.SEGMENTATION_FILE).getAbsolutePath(), 0.1f),
                1, false, "cpu");
        // Do not merge across silence: exported speaker embeddings must use speech-only regions.
        // Unknown cluster count, never forced to 2. This threshold is a starting configuration,
        // not a calibrated global identity threshold.
        OfflineSpeakerDiarizationConfig config = new OfflineSpeakerDiarizationConfig(
                segmentation, embedding, new FastClusteringConfig(-1, 0.5f, false), 0.15f, 0.0f);
        try {
            diarization = new OfflineSpeakerDiarization(null, config);
            DiarizationInstaller.checkCancelled(cancelled);
            if (diarization.sampleRate() != SAMPLE_RATE)
                throw new IOException("Unexpected diarization sample rate");
            DiarizationInstaller.checkCancelled(cancelled);
            extractor = new SpeakerEmbeddingExtractor(null, embedding);
            DiarizationInstaller.checkCancelled(cancelled);
            if (extractor.dim() != 192) throw new IOException("Unexpected CAM++ embedding dimension");
            DiarizationInstaller.checkCancelled(cancelled);
        } catch (IOException | RuntimeException | LinkageError failure) {
            close();
            throw failure;
        }
    }

    public List<Turn> process(short[] samples) throws IOException {
        checkOwner();
        if (closed) throw new IllegalStateException("Diarization model closed");
        Objects.requireNonNull(samples, "samples");
        if (samples.length > MAX_SAMPLES) throw new IllegalArgumentException("Maximum window is 30 seconds");
        DiarizationInstaller.checkCancelled(cancelled);
        if (samples.length == 0) return Collections.emptyList();
        float[] audio = new float[samples.length];
        Map<Integer, float[]> embeddings = new HashMap<>();
        List<Turn> result = new ArrayList<>();
        boolean success = false;
        try {
            for (int i = 0; i < samples.length; i++) audio[i] = samples[i] / 32768.0f;
            DiarizationInstaller.checkCancelled(cancelled);
            OfflineSpeakerDiarizationSegment[] segments = diarization.process(audio);
            DiarizationInstaller.checkCancelled(cancelled);
            List<Span> spans = exclusiveSpans(segments, samples.length);
            Map<Integer, Integer> counts = new TreeMap<>();
            for (Span span : spans) if (span.speaker >= 0)
                counts.merge(span.speaker, span.end - span.start, Integer::sum);
            for (Map.Entry<Integer, Integer> entry : counts.entrySet()) {
                DiarizationInstaller.checkCancelled(cancelled);
                if (entry.getValue() < MIN_EMBEDDING_SAMPLES) continue;
                float[] speech = new float[entry.getValue()];
                try {
                    int offset = 0;
                    for (Span span : spans) if (span.speaker == entry.getKey()) {
                        System.arraycopy(audio, span.start, speech, offset, span.end - span.start);
                        offset += span.end - span.start;
                    }
                    embeddings.put(entry.getKey(), embedding(speech));
                } finally { Arrays.fill(speech, 0); }
            }
            for (Span span : spans) {
                long start = span.start * 1000L / SAMPLE_RATE;
                long end = span.end * 1000L / SAMPLE_RATE;
                if (end <= start) continue;
                float[] embedding = embeddings.get(span.speaker);
                result.add(new Turn(start, end, embedding == null ? null : embedding.clone(), span.speaker < 0));
            }
            DiarizationInstaller.checkCancelled(cancelled);
            success = true;
            return Collections.unmodifiableList(result);
        } finally {
            Arrays.fill(audio, 0);
            for (float[] embedding : embeddings.values()) if (embedding != null) Arrays.fill(embedding, 0);
            if (!success) for (Turn turn : result) if (turn.embedding != null) Arrays.fill(turn.embedding, 0);
        }
    }

    private float[] embedding(float[] speech) throws IOException {
        DiarizationInstaller.checkCancelled(cancelled);
        OnlineStream stream = extractor.createStream();
        float[] vector = null;
        boolean success = false;
        try {
            DiarizationInstaller.checkCancelled(cancelled);
            stream.acceptWaveform(speech, SAMPLE_RATE);
            DiarizationInstaller.checkCancelled(cancelled);
            stream.inputFinished();
            DiarizationInstaller.checkCancelled(cancelled);
            boolean ready = extractor.isReady(stream);
            DiarizationInstaller.checkCancelled(cancelled);
            if (!ready) return null;
            vector = extractor.compute(stream);
            DiarizationInstaller.checkCancelled(cancelled);
            if (vector == null || vector.length != 192) return null;
            double norm = 0;
            for (float f : vector) {
                if (!Float.isFinite(f)) return null;
                norm += (double) f * f;
            }
            if (norm < 1e-12) return null;
            double scale = 1 / Math.sqrt(norm);
            for (int i = 0; i < vector.length; i++) vector[i] *= scale;
            success = true;
            return vector;
        } finally {
            if (!success && vector != null) Arrays.fill(vector, 0);
            stream.release();
        }
    }

    /** Sweep native activity boundaries, excluding every overlapping sample from embeddings. */
    static List<Span> exclusiveSpans(OfflineSpeakerDiarizationSegment[] segments, int sampleCount)
            throws IOException {
        if (segments == null || segments.length > 8192) throw new IOException("Invalid diarization result");
        TreeMap<Integer, Map<Integer, Integer>> events = new TreeMap<>();
        for (OfflineSpeakerDiarizationSegment segment : segments) {
            if (segment == null || !Float.isFinite(segment.getStart()) || !Float.isFinite(segment.getEnd())
                    || segment.getSpeaker() < 0 || segment.getEnd() < segment.getStart())
                throw new IOException("Invalid diarization segment");
            int start = Math.max(0, Math.min(sampleCount, Math.round(segment.getStart() * SAMPLE_RATE)));
            int end = Math.max(0, Math.min(sampleCount, Math.round(segment.getEnd() * SAMPLE_RATE)));
            if (end <= start) continue;
            events.computeIfAbsent(start, ignored -> new HashMap<>()).merge(segment.getSpeaker(), 1, Integer::sum);
            events.computeIfAbsent(end, ignored -> new HashMap<>()).merge(segment.getSpeaker(), -1, Integer::sum);
        }
        Map<Integer, Integer> active = new HashMap<>();
        List<Span> result = new ArrayList<>();
        int previous = 0;
        for (Map.Entry<Integer, Map<Integer, Integer>> event : events.entrySet()) {
            int position = event.getKey();
            if (position > previous && !active.isEmpty()) {
                int speaker = active.size() == 1 ? active.keySet().iterator().next() : -1;
                Span last = result.isEmpty() ? null : result.get(result.size() - 1);
                if (last != null && last.end == previous && last.speaker == speaker) last.end = position;
                else result.add(new Span(previous, position, speaker));
            }
            for (Map.Entry<Integer, Integer> delta : event.getValue().entrySet()) {
                int value = active.getOrDefault(delta.getKey(), 0) + delta.getValue();
                if (value <= 0) active.remove(delta.getKey()); else active.put(delta.getKey(), value);
            }
            previous = position;
        }
        return result;
    }

    static final class Span {
        final int start;
        int end;
        final int speaker;
        Span(int start, int end, int speaker) { this.start = start; this.end = end; this.speaker = speaker; }
    }

    private void checkOwner() {
        if (Thread.currentThread() != owner)
            throw new IllegalStateException("Diarization native state belongs to its worker thread");
        DiarizationInstaller.requireBackgroundThread();
    }

    @Override public void close() {
        checkOwner();
        if (closed) return;
        closed = true;
        // No cancellation check during teardown: only the owner releases native state.
        try { if (extractor != null) extractor.release(); }
        finally { if (diarization != null) diarization.release(); }
        extractor = null;
        diarization = null;
    }
}

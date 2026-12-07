package app.nottheomi.ai;

import android.content.Context;
import com.k2fsa.sherpa.onnx.GenerationConfig;
import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Synchronous, single-owner, offline character synthesis. Call off the UI thread. */
public final class CharacterSpeech {
    private static final int SAMPLE_RATE = 24000;
    private static final int MAX_PCM_BYTES = 8 * 1024 * 1024;
    private static final long TIMEOUT_NANOS = 120_000_000_000L;
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private CharacterSpeech() { }

    public static final class Audio {
        public final byte[] pcm;
        public final int sampleRate;
        Audio(byte[] pcm, int sampleRate) { this.pcm = pcm; this.sampleRate = sampleRate; }
    }

    /**
     * Deadline/cancellation is cooperative: Pocket v2.0.1 checks callbacks during decoding,
     * not model loading, reference encoding, or a sentence's latent generation. Never release
     * JNI state from a watchdog thread; ownership stays busy until JNI unwinds and is released.
     * No submitted text or generated audio is persisted or logged.
     */
    public static Audio synthesize(Context context, String voiceId, String text,
                                   BooleanSupplier cancelled, Consumer<String> phase) throws Exception {
        VoiceModelInstaller.requireBackgroundThread();
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(cancelled, "cancelled");
        Objects.requireNonNull(phase, "phase");
        String referenceAsset = referenceAsset(voiceId);
        if (text == null || text.trim().isEmpty() || text.length() > 4096 || text.indexOf('\0') >= 0)
            throw new IllegalArgumentException("Voice text must contain 1–4096 characters without NUL");
        if (!BUSY.compareAndSet(false, true)) throw new IllegalStateException("Offline voice engine busy");
        long start = System.nanoTime();
        BooleanSupplier stop = () -> Thread.currentThread().isInterrupted() ||
                System.nanoTime() - start >= TIMEOUT_NANOS || cancelled.getAsBoolean();
        OfflineTts tts = null;
        float[] reference = null;
        float[] generated = null;
        byte[] pcm = null;
        try {
            VoiceModelInstaller.checkCancelled(stop);
            phase.accept("Preparing offline voice");
            File model = VoiceModelInstaller.prepare(context, stop);
            try (InputStream in = context.getAssets().open(referenceAsset)) {
                byte[] wave = VoiceModelInstaller.readBounded(in, 15 * SAMPLE_RATE * 2 + 65536, stop);
                try { reference = parseReference(wave); }
                finally { Arrays.fill(wave, (byte) 0); }
            }
            VoiceModelInstaller.checkCancelled(stop);
            OfflineTtsPocketModelConfig pocket = new OfflineTtsPocketModelConfig();
            pocket.setLmFlow(new File(model, "lm_flow.int8.onnx").getAbsolutePath());
            pocket.setLmMain(new File(model, "lm_main.int8.onnx").getAbsolutePath());
            pocket.setEncoder(new File(model, "encoder.onnx").getAbsolutePath());
            pocket.setDecoder(new File(model, "decoder.int8.onnx").getAbsolutePath());
            pocket.setTextConditioner(new File(model, "text_conditioner.onnx").getAbsolutePath());
            pocket.setVocabJson(new File(model, "vocab.json").getAbsolutePath());
            pocket.setTokenScoresJson(new File(model, "token_scores.json").getAbsolutePath());
            pocket.setVoiceEmbeddingCacheCapacity(0);
            OfflineTtsModelConfig modelConfig = new OfflineTtsModelConfig();
            modelConfig.setPocket(pocket);
            modelConfig.setNumThreads(2);
            modelConfig.setProvider("cpu");
            modelConfig.setDebug(false);
            OfflineTtsConfig config = new OfflineTtsConfig();
            config.setModel(modelConfig);
            config.setMaxNumSentences(1);
            config.setRuleFsts("");
            config.setRuleFars("");
            tts = new OfflineTts(null, config);
            VoiceModelInstaller.checkCancelled(stop);
            GenerationConfig generation = new GenerationConfig();
            generation.setReferenceAudio(reference);
            generation.setReferenceSampleRate(SAMPLE_RATE);
            generation.setReferenceText("");
            generation.setNumSteps(2);
            generation.setSilenceScale(1.0f);
            generation.setSpeed(1.0f);
            Map<String, String> extra = new HashMap<>();
            extra.put("temperature", "0.7");
            extra.put("chunk_size", "5");
            extra.put("max_frames", "250");
            extra.put("max_char_in_sentence", "120");
            extra.put("min_char_in_sentence", "20");
            extra.put("max_reference_audio_len", "15");
            generation.setExtra(extra);
            phase.accept("Generating offline voice");
            VoiceModelInstaller.checkCancelled(stop);
            long[] callbackSamples = {0};
            boolean[] tooLong = {false};
            boolean[] interrupted = {false};
            // sherpa JNI resolves invoke([F)Ljava/lang/Integer; directly. A Java
            // lambda only exposes invoke(Object), which aborts ART with NoSuchMethodError.
            GeneratedAudio audio = tts.generateWithConfigAndCallback(text, generation,
                    new kotlin.jvm.functions.Function1<float[], Integer>() {
                @Override public Integer invoke(float[] chunk) {
                try {
                    callbackSamples[0] += chunk.length;
                    tooLong[0] = callbackSamples[0] > MAX_PCM_BYTES / 2;
                    interrupted[0] = stop.getAsBoolean();
                    return tooLong[0] || interrupted[0] ? 0 : 1;
                } catch (RuntimeException ignored) {
                    interrupted[0] = true;
                    return 0;
                } finally { Arrays.fill(chunk, 0f); }
                }
            });
            generated = audio.getSamples();
            VoiceModelInstaller.checkCancelled(() -> interrupted[0] || stop.getAsBoolean());
            if (tooLong[0] || generated.length > MAX_PCM_BYTES / 2)
                throw new IOException("Generated voice exceeds audio limit");
            if (audio.getSampleRate() != SAMPLE_RATE || generated.length == 0)
                throw new IOException("Offline voice returned no supported audio");
            pcm = new byte[generated.length * 2];
            for (int i = 0; i < generated.length; i++) {
                if ((i & 8191) == 0) VoiceModelInstaller.checkCancelled(stop);
                float value = generated[i];
                if (!Float.isFinite(value)) throw new IOException("Invalid generated voice sample");
                int sample = Math.round(Math.max(-1f, Math.min(1f, value)) * 32767f);
                pcm[2 * i] = (byte) sample;
                pcm[2 * i + 1] = (byte) (sample >>> 8);
            }
            VoiceModelInstaller.checkCancelled(stop);
            Audio result = new Audio(pcm, SAMPLE_RATE);
            pcm = null; // ownership passes to caller, who should wipe after playback
            return result;
        } finally {
            if (reference != null) Arrays.fill(reference, 0f);
            if (generated != null) Arrays.fill(generated, 0f);
            if (pcm != null) Arrays.fill(pcm, (byte) 0);
            try { if (tts != null) tts.release(); }
            finally { BUSY.set(false); }
        }
    }

    private static String referenceAsset(String id) {
        if (id == null) throw new IllegalArgumentException("Unknown character voice");
        switch (id) {
            case "warm_male": return "voices/warm_male.wav";
            case "deep_male": return "voices/deep_male.wav";
            case "pizza_tony": return "voices/pizza_tony.wav";
            case "british_butler": return "voices/british_butler.wav";
            default: throw new IllegalArgumentException("Unknown character voice");
        }
    }

    /** Strict PCM16 RIFF parser; permits metadata/unknown chunks and odd-byte padding. */
    static float[] parseReference(byte[] wave) throws IOException {
        if (wave.length < 12 || !tag(wave, 0, "RIFF") || !tag(wave, 8, "WAVE") ||
                u32(wave, 4) != wave.length - 8L) throw new IOException("Invalid voice WAV container");
        boolean format = false;
        int audioStart = -1, audioBytes = 0;
        int p = 12;
        while (p < wave.length) {
            if (wave.length - p < 8) throw new IOException("Truncated voice WAV chunk");
            long size = u32(wave, p + 4);
            long next = p + 8L + size + (size & 1);
            if (next > wave.length) throw new IOException("Truncated voice WAV data");
            int payload = p + 8;
            if (tag(wave, p, "fmt ")) {
                if (format || size < 16 || u16(wave, payload) != 1 || u16(wave, payload + 2) != 1 ||
                        u32(wave, payload + 4) != SAMPLE_RATE || u32(wave, payload + 8) != SAMPLE_RATE * 2 ||
                        u16(wave, payload + 12) != 2 || u16(wave, payload + 14) != 16)
                    throw new IOException("Voice reference must be mono PCM16 at 24000 Hz");
                format = true;
            } else if (tag(wave, p, "data")) {
                if (audioStart >= 0 || size <= 0 || size > 15L * SAMPLE_RATE * 2 || (size & 1) != 0)
                    throw new IOException("Voice reference exceeds duration or format limits");
                audioStart = payload;
                audioBytes = (int) size;
            }
            p = (int) next;
        }
        if (!format || audioStart < 0) throw new IOException("Missing voice WAV format or samples");
        float[] samples = new float[audioBytes / 2];
        for (int i = 0; i < samples.length; i++)
            samples[i] = (short) u16(wave, audioStart + 2 * i) / 32768f;
        return samples;
    }

    private static int u16(byte[] a, int p) { return (a[p] & 255) | ((a[p + 1] & 255) << 8); }
    private static long u32(byte[] a, int p) { return u16(a, p) | ((long) u16(a, p + 2) << 16); }
    private static boolean tag(byte[] a, int p, String tag) {
        for (int i = 0; i < 4; i++) if (a[p + i] != tag.charAt(i)) return false;
        return true;
    }
}

package app.nottheomi.ai;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import java.io.File;
import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One bounded offline utterance. No recording, global routing, volume changes or queues. */
final class SpeechPlayback {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int MAX_AUDIO = 8 * 1024 * 1024;
    private static SpeechPlayback current;
    private static SpeechPlayback preparation;
    private static final ArrayDeque<Runnable> PREPARE = new ArrayDeque<>();
    private static final java.util.concurrent.ExecutorService CACHE = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "omi-speech-cache"); thread.setDaemon(true); return thread;
    });
    private static String status = "Speech idle";
    // One running native job, one replacement. Old pending jobs are dropped, never a speech queue.
    private static final ThreadPoolExecutor VOICES = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(1), runnable -> {
            Thread thread = new Thread(runnable, "omi-offline-voice"); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.DiscardOldestPolicy());
    static { VOICES.allowCoreThreadTimeOut(true); }
    private final Context context;
    private final long configuration, started = SystemClock.elapsedRealtime();
    private final AudioManager audio;
    private final Pcm pcm = new Pcm();
    private TextToSpeech tts;
    private AudioTrack track;
    private AudioFocusRequest focus;
    private PowerManager.WakeLock playbackWake;
    private volatile boolean closed;
    private boolean playing;
    private final String voiceId;
    private long routeDeadline;
    private String text;
    private String savedProfile, revision, recordedId;
    private int savedEvent;
    private boolean prepareOnly, cacheHit;

    /** Quiet preparation never takes audio focus and yields to any actual button/preview playback. */
    static void prepareMapping(Context context, String profile, int event) {
        Context app = context.getApplicationContext();
        MAIN.post(() -> {
            if (PREPARE.size() >= 15) PREPARE.removeFirst();
            PREPARE.addLast(() -> {
                try {
                    SpeechNotes.Note note = SpeechNotes.readNote(app, profile, event);
                    if (!SpeechNotes.valid(note.text)) { drainPreparation(); return; }
                    SpeechPlayback next = new SpeechPlayback(app, note.text, note.voice);
                    next.prepareOnly = true; next.savedProfile = profile; next.savedEvent = event; next.revision = note.revision;
                    preparation = next; next.loadSaved(); MAIN.postDelayed(next.watchdog, 100);
                } catch (Exception unavailable) { drainPreparation(); }
            });
            drainPreparation();
        });
    }
    static void prepareSaved(Context context) {
        String profile = ButtonActions.profile(context);
        for (int event : ButtonActions.GESTURES)
            if ("speak_text".equals(ButtonActions.action(context, event))) prepareMapping(context, profile, event);
    }
    private static void drainPreparation() {
        if (current == null && preparation == null && !PREPARE.isEmpty()) PREPARE.removeFirst().run();
    }
    private void phase(String value) { if (!prepareOnly && live()) status = value; }
    private void synthesize() {
        if (!live()) return;
        try {
            if (SpeechVoices.character(voiceId)) { phase("Preparing character voice on phone…"); VOICES.execute(this::generateCharacter); }
            else tts = new TextToSpeech(context, result -> MAIN.post(() -> initialized(result)));
        } catch (RuntimeException unavailable) { finish("Text-to-speech engine unavailable"); }
    }
    private void loadSaved() {
        CACHE.execute(() -> {
            SpeechCache.Clip clip = SpeechCache.read(context, savedProfile, savedEvent, revision);
            if (clip != null) {
                try { if (!closed) { pcm.begin(clip.rate, AudioFormat.ENCODING_PCM_16BIT, clip.channels); pcm.append(clip.bytes); cacheHit = true; } }
                finally { clip.clear(); }
            }
            MAIN.post(() -> { if (live()) { if (cacheHit) prepared(); else synthesize(); } });
        });
    }
    private void generated() {
        if (!live()) return;
        if (savedProfile == null || !pcm.ready()) { prepared(); return; }
        SpeechCache.Clip clip = pcm.snapshot();
        CACHE.execute(() -> {
            try { if (!closed) SpeechCache.write(context, savedProfile, savedEvent, revision, clip); }
            finally { clip.clear(); MAIN.post(this::prepared); }
        });
    }

    static String status() { return status; }
    static boolean busy() { return current != null; }
    static SpeechPlayback play(Context context, String text) {
        return play(context, text, SpeechVoices.DEFAULT);
    }
    static SpeechPlayback play(Context context, String text, String voiceId) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Speech requires main thread");
        stop();
        if (preparation != null) preparation.finish("Speech preparation interrupted");
        if (!SpeechNotes.valid(text)) { status = "Enter text before playing speech"; return null; }
        if (!SpeechVoices.valid(voiceId)) { status = "Saved voice unavailable — choose a voice again"; return null; }
        SpeechPlayback next = new SpeechPlayback(context.getApplicationContext(), text, voiceId);
        current = next;
        status = "Preparing offline speech…";
        if (!next.keepAwake(SpeechVoices.character(voiceId) ? 125000L : 25000L)) return next;
        next.synthesize(); MAIN.postDelayed(next.watchdog, 100);
        return next;
    }
    /** Recorded audio uses the same focus, call, speaker-route and replacement guards as speech. */
    static SpeechPlayback playClip(Context context, String id) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Clip requires main thread");
        stop();
        if (SoundCatalog.find(id) == null) { status = "Choose a recorded clip first"; return null; }
        SpeechPlayback next = new SpeechPlayback(context.getApplicationContext(), null, SpeechVoices.DEFAULT);
        next.recordedId = id;
        current = next; status = "Loading recorded clip…";
        if (!next.keepAwake(25000L)) return next;
        CACHE.execute(() -> {
            if (next.closed) return;
            try {
                RecordedClip clip = Soundboard.load(next.context, id);
                try {
                    if (next.closed) return;
                    next.pcm.begin(RecordedClip.RATE, AudioFormat.ENCODING_PCM_16BIT, 1);
                    if (!next.pcm.append(clip.pcm)) throw new IllegalStateException("Clip exceeds limits");
                } finally { clip.clear(); }
                MAIN.post(next::prepared);
            } catch (Exception unavailable) {
                MAIN.post(() -> next.finish("Recorded clip unavailable — choose another clip"));
            }
        });
        MAIN.postDelayed(next.watchdog, 100);
        return next;
    }
    static String playMapping(Context context, int event) {
        try {
            if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Speech requires main thread");
            String profile = ButtonActions.profile(context);
            SpeechNotes.Note note = SpeechNotes.readNote(context, profile, event);
            stop();
            if (preparation != null) preparation.finish("Speech preparation interrupted");
            if (!SpeechNotes.valid(note.text)) { status = "Enter text before playing speech"; return status; }
            SpeechPlayback next = new SpeechPlayback(context.getApplicationContext(), note.text, note.voice);
            next.savedProfile = profile; next.savedEvent = event; next.revision = note.revision;
            current = next; status = "Preparing offline speech…";
            if (!next.keepAwake(SpeechVoices.character(note.voice) ? 125000L : 25000L)) return status;
            next.loadSaved(); MAIN.postDelayed(next.watchdog, 100);
        }
        catch (Exception unavailable) { stop(); status = "Saved speech unavailable — edit and save it again"; }
        return status;
    }
    static void stop() {
        PREPARE.clear();
        if (preparation != null) preparation.finish("Speech preparation stopped");
        if (current != null) current.finish("Speech stopped");
    }
    void stopOwned() { if (current == this) finish("Speech stopped"); }
    private SpeechPlayback(Context context, String text, String voiceId) {
        this.context = context; this.text = text; this.voiceId = voiceId;
        configuration = ButtonActions.configurationGeneration();
        audio = context.getSystemService(AudioManager.class);
    }
    private boolean live() { return !closed && (current == this || preparation == this); }
    /** Explicit playback only: quiet cache preparation must not acquire a wake lock. */
    private boolean keepAwake(long timeout) {
        if (!live() || prepareOnly) return false;
        try {
            if (playbackWake == null) {
                PowerManager power = context.getSystemService(PowerManager.class);
                if (power == null) throw new IllegalStateException("Power service unavailable");
                playbackWake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nottheomi:playback");
                playbackWake.setReferenceCounted(false);
            }
            playbackWake.acquire(timeout);
            return true;
        } catch (RuntimeException unavailable) { finish("Speech could not stay awake — retry playback"); return false; }
    }
    private void generateCharacter() {
        if (closed) return;
        try {
            CharacterSpeech.Audio generated = CharacterSpeech.synthesize(context, voiceId, text,
                () -> closed, value -> MAIN.post(() -> phase(value)));
            text = null;
            try {
                if (closed) return;
                pcm.begin(generated.sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1);
                if (!pcm.append(generated.pcm)) {
                    MAIN.post(() -> finish("Speech audio exceeds supported limits")); return;
                }
            } finally { Arrays.fill(generated.pcm, (byte)0); }
            MAIN.post(this::generated);
        } catch (Exception | LinkageError unavailable) {
            MAIN.post(() -> finish("Character voice unavailable — retry or choose Phone default"));
        } catch (OutOfMemoryError unavailable) {
            MAIN.post(() -> finish("Not enough memory for character voice — choose Phone default"));
        } finally { text = null; }
    }
    private void initialized(int result) {
        if (!live()) return;
        if (result != TextToSpeech.SUCCESS) { finish("Text-to-speech engine unavailable"); return; }
        try {
            Voice voice = offlineVoice(tts.getVoices(), Locale.getDefault());
            if (voice == null || tts.setVoice(voice) != TextToSpeech.SUCCESS) {
                finish("No offline voice installed for this phone's language — check Android text-to-speech settings"); return;
            }
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) {}
                @Override public void onBeginSynthesis(String id, int rate, int format, int channels) {
                    pcm.begin(rate, format, channels);
                }
                @Override public void onAudioAvailable(String id, byte[] bytes) {
                    if (!pcm.append(bytes)) MAIN.post(() -> finish("Speech audio exceeds supported limits"));
                }
                @Override public void onDone(String id) { MAIN.post(() -> generated()); }
                @Override public void onError(String id) { MAIN.post(() -> finish("Offline speech synthesis failed — check installed voice data")); }
                @Override public void onError(String id, int error) { onError(id); }
            });
            // The API opens the descriptor synchronously. Unlink immediately: PCM stays only in
            // bounded memory and the engine's open descriptor, never a retained voice-note file.
            File output = File.createTempFile("omi-speech-", ".wav", context.getCacheDir());
            int queued;
            try { queued = tts.synthesizeToFile(text, new Bundle(), output, "control-speech"); }
            finally {
                text = null;
                if (!output.delete()) throw new IllegalStateException("Speech scratch cleanup failed");
            }
            if (queued != TextToSpeech.SUCCESS) finish("Offline speech could not start");
        } catch (Exception unavailable) { finish("Offline speech unavailable — check installed voice data"); }
    }
    static Voice offlineVoice(Set<Voice> voices, Locale locale) {
        if (voices == null) return null;
        return voices.stream().filter(v -> !v.isNetworkConnectionRequired()
                && v.getLocale().getLanguage().equals(locale.getLanguage())
                && (v.getFeatures() == null || !v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)))
            .sorted(Comparator.comparing((Voice v) -> !v.getLocale().equals(locale))
                .thenComparing(Comparator.comparingInt(Voice::getQuality).reversed()).thenComparing(Voice::getName))
            .findFirst().orElse(null);
    }
    private void prepared() {
        if (!live()) return;
        try {
            if (configuration != ButtonActions.configurationGeneration()) { finish("Speech cancelled — controls changed"); return; }
            if (savedProfile != null && !revision.equals(SpeechNotes.revision(context, savedProfile, savedEvent))) {
                finish("Speech cancelled — saved text changed"); return;
            }
            if (prepareOnly) { finish("Speech ready"); return; }
            if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL) { finish("Speech unavailable during a call"); return; }
            AudioDeviceInfo speaker = null;
            for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
                if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) { speaker = device; break; }
            if (speaker == null || !pcm.ready()) { finish("Phone speaker or audio unavailable"); return; }
            AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(recordedId == null ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_UNKNOWN).build();
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes).setOnAudioFocusChangeListener(change -> {
                    if (change != AudioManager.AUDIOFOCUS_GAIN) finish("Speech stopped — audio focus changed");
                }, MAIN).build();
            if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                finish("Speech unavailable — another app has audio focus"); return;
            }
            track = new AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(pcm.rate).setChannelMask(pcm.channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.length).build();
            if (!track.setPreferredDevice(speaker) || track.write(pcm.bytes, 0, pcm.length) != pcm.length)
                throw new IllegalStateException("Speaker setup failed");
            track.addOnRoutingChangedListener(router -> {
                if (live() && playing && !speakerRouted()) finish("Speech stopped — phone speaker route changed");
            }, MAIN);
            track.setPlaybackPositionUpdateListener(new AudioTrack.OnPlaybackPositionUpdateListener() {
                public void onMarkerReached(AudioTrack source) { if (live() && playing) finish("Speech finished"); }
                public void onPeriodicNotification(AudioTrack source) {}
            }, MAIN);
            track.setNotificationMarkerPosition(pcm.length / (2 * pcm.channels));
            // A preference is not a route guarantee. Probe silently, rewind, then play only
            // after Android reports the built-in speaker. Never call setSpeakerphoneOn/setMode.
            track.setVolume(0f); track.play();
            routeDeadline = SystemClock.elapsedRealtime() + 2000;
            status = "Checking phone speaker…";
            MAIN.post(routeCheck);
        } catch (RuntimeException unavailable) { finish("Phone-speaker playback unavailable"); }
    }
    private boolean speakerRouted() {
        AudioDeviceInfo route = track == null ? null : track.getRoutedDevice();
        return route != null && route.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
    }
    private final Runnable routeCheck = new Runnable() {
        public void run() {
            if (!live()) return;
            try {
                if (speakerRouted()) {
                    synchronized (ButtonActions.class) {
                        // The silent probe yields to the main queue: reauthorize at the audible
                        // boundary, not at a later watchdog tick after stale audio has escaped.
                        if (configuration != ButtonActions.configurationGeneration()) {
                            finish("Speech cancelled — controls changed"); return;
                        }
                        if (savedProfile != null && !revision.equals(SpeechNotes.revision(context, savedProfile, savedEvent))) {
                            finish("Speech cancelled — saved text changed"); return;
                        }
                        if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL) {
                            finish("Speech unavailable during a call"); return;
                        }
                        // Renew for actual PCM duration, bounded by the existing playback watchdog.
                        if (!keepAwake(Math.min(305000L, 5000L + pcm.length * 1000L / (pcm.rate * 2L * pcm.channels)))) return;
                        track.stop();
                        if (track.reloadStaticData() != AudioTrack.SUCCESS) throw new IllegalStateException("Cannot rewind speech");
                        playing = true; track.setVolume(1f); track.play();
                        status = "Playing through phone speaker";
                    }
                } else if (SystemClock.elapsedRealtime() >= routeDeadline) finish("Phone speaker route unavailable — speech not played");
                else MAIN.postDelayed(this, 20);
            } catch (RuntimeException unavailable) { finish("Phone-speaker playback unavailable"); }
        }
    };
    private final Runnable watchdog = new Runnable() {
        public void run() {
            if (!live()) return;
            long elapsed = SystemClock.elapsedRealtime() - started;
            if (configuration != ButtonActions.configurationGeneration()) finish("Speech cancelled — controls changed");
            else if (elapsed > (playing ? 300000 : SpeechVoices.character(voiceId) ? 120000 : 20000)) finish("Speech timed out");
            else if (playing && (audio.getMode() != AudioManager.MODE_NORMAL || !speakerRouted())) finish("Speech stopped — audio route changed");
            else MAIN.postDelayed(this, 100);
        }
    };
    private void finish(String message) {
        if (!live()) return;
        closed = true;
        // Release first: native audio cleanup errors must never leak CPU ownership.
        if (playbackWake != null) {
            try { if (playbackWake.isHeld()) playbackWake.release(); } catch (RuntimeException ignored) {}
            playbackWake = null;
        }
        if (prepareOnly) preparation = null;
        else { current = null; status = recordedId == null ? message : message.replace("Speech", "Clip").replace("speech", "clip"); }
        text = null;
        MAIN.removeCallbacks(watchdog); MAIN.removeCallbacks(routeCheck);
        if (track != null) { try { track.pause(); } catch (RuntimeException ignored) {} track.release(); track = null; }
        if (focus != null && audio != null) { audio.abandonAudioFocusRequest(focus); focus = null; }
        if (tts != null) { tts.stop(); tts.shutdown(); tts = null; }
        pcm.clear();
        MAIN.post(SpeechPlayback::drainPreparation);
    }
    private static final class Pcm {
        byte[] bytes = new byte[MAX_AUDIO];
        int rate, channels, length;
        boolean failed, closed;
        synchronized void begin(int rate, int format, int channels) {
            this.rate = rate; this.channels = channels;
            failed |= format != AudioFormat.ENCODING_PCM_16BIT || rate < 8000 || rate > 48000 || channels < 1 || channels > 2;
        }
        synchronized boolean append(byte[] chunk) {
            if (closed) return true;
            if (failed || chunk == null || chunk.length > bytes.length - length) { failed = true; return false; }
            System.arraycopy(chunk, 0, bytes, length, chunk.length); length += chunk.length; return true;
        }
        synchronized boolean ready() { return !closed && !failed && rate > 0 && channels > 0 && length > 0 && length % (2 * channels) == 0; }
        synchronized SpeechCache.Clip snapshot() { return new SpeechCache.Clip(Arrays.copyOf(bytes, length), rate, channels); }
        synchronized void clear() { closed = true; Arrays.fill(bytes, (byte)0); length = 0; }
    }
}

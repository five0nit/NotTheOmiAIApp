package app.nottheomi.ai;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioTrack;
import android.os.Build;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.test.ActivityInstrumentationTestCase2;
import android.view.View;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Public-fixture checks, dedicated acceptance emulator only. Never run on a populated normal app. */
@SuppressWarnings("deprecation")
public final class SpeechControlsTest extends ActivityInstrumentationTestCase2<OmiSettingsActivity> {
    private Context context;
    private SharedPreferences prefs;
    private OmiSettingsActivity activity;
    public SpeechControlsTest() { super(OmiSettingsActivity.class); }
    @Override protected void setUp() throws Exception {
        super.setUp();
        assertTrue("Isolated emulator only", "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        context = getInstrumentation().getTargetContext();
        assertEquals("app.nottheomi.ai.ttsacceptance", context.getPackageName());
        assertFalse(CaptureService.active); assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive);
        prefs = OmiSettingsActivity.preferences(context); assertTrue(prefs.edit().clear().commit());
        activity = getActivity(); getInstrumentation().waitForIdleSync();
    }
    @Override protected void tearDown() throws Exception {
        try { main(() -> { SpeechPlayback.stop(); activity.finish(); }); prefs.edit().clear().commit(); }
        finally { super.tearDown(); }
    }
    public void testEncryptedRoundTripScopesAndBounds() throws Exception {
        long generation = ButtonActions.configurationGeneration();
        String fixture = "Public speech fixture: Hello, Mike. café — 日本語.";
        for (String profile : ButtonActions.PROFILE_IDS) for (int event : ButtonActions.GESTURES) {
            String text = profile + " " + event + " " + fixture;
            SpeechNotes.save(context, profile, event, text);
            assertEquals(text, SpeechNotes.read(context, profile, event));
        }
        assertTrue(ButtonActions.configurationGeneration() > generation);
        for (Object stored : prefs.getAll().values()) assertFalse(String.valueOf(stored).contains("Public speech fixture"));
        assertEquals("bookmark", ButtonActions.action(context, ButtonEvent.SINGLE));
        SpeechNotes.save(context, "everyday", ButtonEvent.SINGLE, " ");
        assertEquals("", SpeechNotes.read(context, "everyday", ButtonEvent.SINGLE));
        assertTrue(SpeechNotes.read(context, "meeting", ButtonEvent.SINGLE).contains(fixture));
        String max = new String(new char[SpeechNotes.MAX_TEXT]).replace('\0', 'x');
        SpeechNotes.save(context, "everyday", ButtonEvent.SINGLE, max);
        assertEquals(max, SpeechNotes.read(context, "everyday", ButtonEvent.SINGLE));
        try { SpeechNotes.save(context, "everyday", ButtonEvent.SINGLE, max + "x"); fail("Oversize accepted"); }
        catch (IllegalArgumentException expected) {}
        assertEquals(max, SpeechNotes.read(context, "everyday", ButtonEvent.SINGLE));
        try { SpeechNotes.save(context, "wrong", ButtonEvent.SINGLE, fixture); fail("Invalid profile accepted"); }
        catch (IllegalArgumentException expected) {}
        try { SpeechNotes.save(context, "everyday", ButtonEvent.SHAKE, fixture); fail("Reserved event accepted"); }
        catch (IllegalArgumentException expected) {}
    }
    public void testCiphertextCannotMoveBetweenMappingsOrBeTampered() throws Exception {
        SpeechNotes.save(context, "everyday", ButtonEvent.SINGLE, "Public encrypted note");
        String key = "speech_v1_everyday_" + ButtonEvent.key(ButtonEvent.SINGLE);
        String encoded = prefs.getString(key, "");
        assertFalse(encoded.isEmpty());
        prefs.edit().putString("speech_v1_meeting_" + ButtonEvent.key(ButtonEvent.SINGLE), encoded).commit();
        try { SpeechNotes.read(context, "meeting", ButtonEvent.SINGLE); fail("AAD substitution accepted"); }
        catch (java.security.GeneralSecurityException expected) {}
        prefs.edit().putString(key, "broken").commit();
        try { SpeechNotes.read(context, "everyday", ButtonEvent.SINGLE); fail("Corrupt text accepted"); }
        catch (Exception expected) {}
        main(() -> SpeechPlayback.playMapping(context, ButtonEvent.SINGLE));
        assertFalse(SpeechPlayback.busy()); assertTrue(SpeechPlayback.status().contains("unavailable"));
    }
    public void testVoiceSelectionRejectsNetworkMissingAndWrongLanguage() {
        Set<Voice> voices = new HashSet<>();
        Voice offline = new Voice("offline", Locale.US, 300, 300, false, new HashSet<>());
        Voice network = new Voice("network", Locale.US, 500, 100, true, new HashSet<>());
        Voice missing = new Voice("missing", Locale.US, 500, 100, false,
            new HashSet<>(java.util.Arrays.asList(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)));
        voices.add(network); voices.add(missing);
        assertNull(SpeechPlayback.offlineVoice(voices, Locale.US));
        voices.add(offline); assertSame(offline, SpeechPlayback.offlineVoice(voices, Locale.US));
        assertNull(SpeechPlayback.offlineVoice(voices, Locale.JAPAN));
        assertNull(SpeechPlayback.offlineVoice(null, Locale.US));
    }
    public void testVoiceNotesEncryptedScopedAndLegacyMigration() throws Exception {
        assertEquals(5, SpeechVoices.IDS.length);
        for (int i = 0; i < SpeechVoices.IDS.length; i++) {
            int event = ButtonActions.GESTURES[i];
            SpeechNotes.save(context, "everyday", event, "Public voice fixture " + i, SpeechVoices.IDS[i]);
            SpeechNotes.Note note = SpeechNotes.readNote(context, "everyday", event);
            assertEquals(SpeechVoices.IDS[i], note.voice); assertEquals("Public voice fixture " + i, note.text);
            assertEquals(SpeechVoices.DEFAULT, SpeechNotes.readNote(context, "meeting", event).voice);
        }
        for (Object stored : prefs.getAll().values()) {
            assertFalse(String.valueOf(stored).contains("Public voice fixture"));
            assertFalse(String.valueOf(stored).contains("pizza_tony"));
        }
        try { SpeechNotes.save(context, "everyday", ButtonEvent.SINGLE, "bad", "../unknown"); fail("Invalid voice accepted"); }
        catch (IllegalArgumentException expected) {}
        // Real legacy AES-GCM envelope, using original AAD and key; no migration guesses.
        String key = "speech_v1_everyday_" + ButtonEvent.key(ButtonEvent.SINGLE);
        java.security.KeyStore store = java.security.KeyStore.getInstance("AndroidKeyStore"); store.load(null);
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, store.getKey("omi.control.speech.v1", null));
        cipher.updateAAD(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] encrypted = cipher.doFinal("Legacy saved words".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] envelope = new byte[12 + encrypted.length]; System.arraycopy(cipher.getIV(), 0, envelope, 0, 12);
        System.arraycopy(encrypted, 0, envelope, 12, encrypted.length);
        assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(envelope, android.util.Base64.NO_WRAP)).commit());
        SpeechNotes.Note legacy = SpeechNotes.readNote(context, "everyday", ButtonEvent.SINGLE);
        assertEquals("Legacy saved words", legacy.text); assertEquals(SpeechVoices.DEFAULT, legacy.voice);
        SpeechNotes.save(context, "everyday", ButtonEvent.SINGLE, legacy.text, "british_butler");
        assertEquals("british_butler", SpeechNotes.readNote(context, "everyday", ButtonEvent.SINGLE).voice);
        String v2 = prefs.getString(key, ""); assertTrue(v2.startsWith("v2:"));
        prefs.edit().putString(key, v2.substring(3)).commit();
        try { SpeechNotes.readNote(context, "everyday", ButtonEvent.SINGLE); fail("Version downgrade accepted"); }
        catch (java.security.GeneralSecurityException expected) {}
    }
    public void testVoicePickerSavesReopensAndCancelPreserves() throws Exception {
        main(() -> ((Spinner)tag("omi.action.single")).setSelection(ButtonActions.index("speak_text")));
        await(() -> "speak_text".equals(ButtonActions.action(context, ButtonEvent.SINGLE)), 4000);
        main(() -> { invoke("refresh"); tag("omi.target.single").performClick();
            Spinner voice = editor().findViewById(android.R.id.custom).findViewWithTag("omi.speech.voice");
            assertEquals(5, voice.getCount()); assertFalse(voice.isSaveEnabled()); voice.setSelection(3);
            ((EditText)editor().findViewById(android.R.id.custom).findViewWithTag("omi.speech.text")).setText("Public pizza fixture.");
        });
        getInstrumentation().waitForIdleSync();
        main(() -> editor().getButton(AlertDialog.BUTTON_POSITIVE).performClick());
        assertEquals("pizza_tony", SpeechNotes.readNote(context, "everyday", ButtonEvent.SINGLE).voice);
        main(() -> { tag("omi.target.single").performClick();
            Spinner voice = editor().findViewById(android.R.id.custom).findViewWithTag("omi.speech.voice");
            assertEquals(3, voice.getSelectedItemPosition()); voice.setSelection(4);
            editor().getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        });
        assertEquals("pizza_tony", SpeechNotes.readNote(context, "everyday", ButtonEvent.SINGLE).voice);
        assertFalse(CaptureService.active); assertFalse(OmiCaptureService.active);
    }
    public void testAllFourCharacterVoicesGenerateAndReachSpeaker() throws Exception {
        for (String voice : new String[]{"warm_male", "deep_male", "pizza_tony", "british_butler"}) {
            SpeechNotes.save(context, "everyday", ButtonEvent.DOUBLE,
                "Hello Mike. Your new voice is ready. The pizza is hot, and everything works offline.", voice);
            long started = SystemClock.elapsedRealtime();
            main(() -> SpeechPlayback.playMapping(context, ButtonEvent.DOUBLE));
            await(() -> SpeechPlayback.status().equals("Playing through phone speaker") || !SpeechPlayback.busy(), 125000);
            assertEquals(voice + " native synthesis", "Playing through phone speaker", SpeechPlayback.status());
            final long latency = SystemClock.elapsedRealtime() - started;
            main(() -> {
                try {
                    SpeechPlayback playing = (SpeechPlayback)field(SpeechPlayback.class, "current").get(null);
                    AudioTrack track = (AudioTrack)field(SpeechPlayback.class, "track").get(playing);
                    assertEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, track.getRoutedDevice().getType());
                    assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.getPlayState());
                    assertNull("No Android engine fallback", field(SpeechPlayback.class, "tts").get(playing));
                    Object pcm = field(SpeechPlayback.class, "pcm").get(playing);
                    byte[] bytes = (byte[])field(pcm.getClass(), "bytes").get(pcm);
                    int length = field(pcm.getClass(), "length").getInt(pcm);
                    assertTrue(length > 24000); long energy = 0;
                    for(int i=0;i<length;i++) energy += Math.abs((int)bytes[i]);
                    assertTrue("Generated audio is not silent", energy > length);
                    File fixtures = new File(context.getFilesDir(), "public-voice-acceptance"); assertTrue(fixtures.isDirectory() || fixtures.mkdir());
                    try (java.io.FileOutputStream output = new java.io.FileOutputStream(new File(fixtures, voice + ".pcm"))) { output.write(bytes, 0, length); }
                    android.util.Log.i("OmiVoiceAcceptance", voice + " generation_ms=" + latency + " pcm_bytes=" + length + " sample_rate=" + field(pcm.getClass(), "rate").getInt(pcm));
                } catch(Exception e) { throw new AssertionError(e); }
            });
            await(() -> !SpeechPlayback.busy(), 30000); assertEquals("Speech finished", SpeechPlayback.status());
        }
        assertFalse(CaptureService.active); assertFalse(OmiCaptureService.active);
    }
    public void testCharacterCancellationAndLatestPreviewOwnership() throws Exception {
        main(() -> {
            SpeechPlayback first = SpeechPlayback.play(context, "This public utterance must be cancelled.", "pizza_tony");
            SpeechPlayback second = SpeechPlayback.play(context, "This public replacement must also be cancelled.", "warm_male");
            first.stopOwned(); assertTrue(SpeechPlayback.busy());
            second.stopOwned(); assertFalse(SpeechPlayback.busy());
        });
        main(() -> { SpeechPlayback.play(context, "This public generation is cancelled by a configuration change.", "deep_male"); ButtonActions.speechChanged(); });
        await(() -> !SpeechPlayback.busy(), 4000); assertTrue(SpeechPlayback.status().contains("cancelled"));
        main(() -> { assertNull(SpeechPlayback.play(context, "Public fixture", "invalid")); assertFalse(SpeechPlayback.busy()); });
    }
    public void testActualControlsEditorSavesWithoutRecordingAndReloads() throws Exception {
        main(() -> ((Spinner)tag("omi.action.single")).setSelection(ButtonActions.index("speak_text")));
        await(() -> "speak_text".equals(ButtonActions.action(context, ButtonEvent.SINGLE)), 4000);
        final AlertDialog[] dialog = new AlertDialog[1];
        main(() -> { invoke("refresh"); tag("omi.target.single").performClick(); dialog[0] = editor(); });
        main(() -> {
            EditText input = dialog[0].findViewById(android.R.id.custom).findViewWithTag("omi.speech.text");
            assertNotNull(input); assertFalse(input.isSaveEnabled()); input.setText("Public UI speech fixture.");
            dialog[0].getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        });
        assertEquals("Public UI speech fixture.", SpeechNotes.read(context, "everyday", ButtonEvent.SINGLE));
        main(() -> { tag("omi.target.single").performClick(); dialog[0] = editor();
            EditText input = dialog[0].findViewById(android.R.id.custom).findViewWithTag("omi.speech.text");
            assertEquals("Public UI speech fixture.", input.getText().toString());
            input.setText("Unsaved replacement"); dialog[0].getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); });
        assertEquals("Public UI speech fixture.", SpeechNotes.read(context, "everyday", ButtonEvent.SINGLE));
        assertEquals("stop", ButtonActions.action(context, ButtonEvent.DOUBLE));
        assertFalse(SpeechPlayback.busy()); assertFalse(CaptureService.active); assertFalse(OmiCaptureService.active);
    }
    public void testEmptyStopReplaceAndConfigurationCancel() throws Exception {
        main(() -> { SpeechPlayback.play(context, " "); assertFalse(SpeechPlayback.busy()); });
        main(() -> {
            SpeechPlayback first = SpeechPlayback.play(context, "First public fixture.");
            SpeechPlayback next = SpeechPlayback.play(context, "Replacement public fixture.");
            assertNotSame(first, next); first.stopOwned(); assertTrue(SpeechPlayback.busy());
            SpeechPlayback.stop(); assertFalse(SpeechPlayback.busy());
            SpeechPlayback.play(context, "Public fixture cancelled by configuration change."); ButtonActions.speechChanged();
        });
        await(() -> !SpeechPlayback.busy(), 4000);
        assertTrue(SpeechPlayback.status(), SpeechPlayback.status().contains("cancelled"));
        for (File f : context.getCacheDir().listFiles()) assertFalse(f.getName().startsWith("omi-speech-"));
    }
    public void testNativeOfflineSynthesisAndActualSpeakerRoute() throws Exception {
        SpeechNotes.save(context, "everyday", ButtonEvent.DOUBLE, "Public Omi test. This saved text is playing through the phone speaker.");
        main(() -> SpeechPlayback.playMapping(context, ButtonEvent.DOUBLE));
        await(() -> SpeechPlayback.status().equals("Playing through phone speaker") || !SpeechPlayback.busy(), 25000);
        assertEquals("Native synthesis must actually reach playback", "Playing through phone speaker", SpeechPlayback.status());
        main(() -> {
            try {
                SpeechPlayback playing = (SpeechPlayback)field(SpeechPlayback.class, "current").get(null);
                AudioTrack track = (AudioTrack)field(SpeechPlayback.class, "track").get(playing);
                assertEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, track.getRoutedDevice().getType());
                assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.getPlayState());
            } catch (Exception e) { throw new AssertionError(e); }
        });
        await(() -> !SpeechPlayback.busy(), 25000);
        assertEquals("Speech finished", SpeechPlayback.status());
        assertFalse(CaptureService.active); assertFalse(OmiCaptureService.active);
        for (File f : context.getCacheDir().listFiles()) assertFalse(f.getName().startsWith("omi-speech-"));
    }
    public void testPcmLimitsRejectUnsupportedAudioAndEraseOnClose() throws Exception {
        Class<?> type = Class.forName(SpeechPlayback.class.getName() + "$Pcm");
        java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructor(); constructor.setAccessible(true);
        Method begin = type.getDeclaredMethod("begin", int.class, int.class, int.class);
        Method append = type.getDeclaredMethod("append", byte[].class);
        Method ready = type.getDeclaredMethod("ready"), clear = type.getDeclaredMethod("clear");
        for (Method method : new Method[]{begin, append, ready, clear}) method.setAccessible(true);
        Object pcm = constructor.newInstance();
        begin.invoke(pcm, 16000, android.media.AudioFormat.ENCODING_PCM_16BIT, 1);
        assertFalse((Boolean)ready.invoke(pcm));
        assertTrue((Boolean)append.invoke(pcm, (Object)new byte[]{1, 2}));
        assertTrue((Boolean)ready.invoke(pcm));
        clear.invoke(pcm); assertFalse((Boolean)ready.invoke(pcm));
        assertTrue((Boolean)append.invoke(pcm, (Object)new byte[]{3, 4}));
        assertEquals(0, field(type, "length").getInt(pcm));
        byte[] erased = (byte[])field(type, "bytes").get(pcm);
        assertTrue(java.util.Arrays.equals(new byte[erased.length], erased));
        for (int[] format : new int[][]{{7999, 2, 1}, {48001, 2, 1}, {16000, 3, 1}, {16000, 2, 0}, {16000, 2, 3}}) {
            Object invalid = constructor.newInstance(); begin.invoke(invalid, format[0], format[1], format[2]);
            assertFalse((Boolean)append.invoke(invalid, (Object)new byte[]{1, 2}));
            assertFalse((Boolean)ready.invoke(invalid)); clear.invoke(invalid);
        }
        pcm = constructor.newInstance(); begin.invoke(pcm, 16000, 2, 2);
        assertTrue((Boolean)append.invoke(pcm, (Object)new byte[]{1, 2}));
        assertFalse("Reject incomplete stereo frame", (Boolean)ready.invoke(pcm)); clear.invoke(pcm);
        pcm = constructor.newInstance(); begin.invoke(pcm, 16000, 2, 1);
        byte[] capacity = new byte[((byte[])field(type, "bytes").get(pcm)).length];
        assertTrue((Boolean)append.invoke(pcm, (Object)capacity)); assertTrue((Boolean)ready.invoke(pcm));
        assertFalse((Boolean)append.invoke(pcm, (Object)new byte[]{1, 2}));
        assertFalse((Boolean)ready.invoke(pcm)); clear.invoke(pcm);
    }
    public void testAudioFocusLossStopsAndReleasesPlayback() throws Exception {
        main(() -> SpeechPlayback.play(context, "Public focus test. Playback must stop when audio focus is lost."));
        await(() -> SpeechPlayback.status().equals("Playing through phone speaker") || !SpeechPlayback.busy(), 25000);
        assertEquals("Playing through phone speaker", SpeechPlayback.status());
        SpeechPlayback playing = (SpeechPlayback)field(SpeechPlayback.class, "current").get(null);
        android.media.AudioManager audio = context.getSystemService(android.media.AudioManager.class);
        android.media.AudioFocusRequest competing = new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setOnAudioFocusChangeListener(change -> {}).build();
        try {
            main(() -> assertEquals(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(competing)));
            await(() -> !SpeechPlayback.busy(), 4000);
            main(() -> {
                try {
                    assertNull(field(SpeechPlayback.class, "track").get(playing));
                    assertNull(field(SpeechPlayback.class, "tts").get(playing));
                    assertNull(field(SpeechPlayback.class, "focus").get(playing));
                    assertEquals("Speech stopped — audio focus changed", SpeechPlayback.status());
                } catch (Exception e) { throw new AssertionError(e); }
            });
        } finally { main(() -> audio.abandonAudioFocusRequest(competing)); }
    }
    public void testPreviewDismissAndPauseCancelOnlyOwnedSpeech() throws Exception {
        main(() -> ((Spinner)tag("omi.action.single")).setSelection(ButtonActions.index("speak_text")));
        await(() -> "speak_text".equals(ButtonActions.action(context, ButtonEvent.SINGLE)), 4000);
        for (int stage = 0; stage < 3; stage++) {
            main(() -> { invoke("refresh"); tag("omi.target.single").performClick(); });
            final int step = stage;
            main(() -> {
                EditText input = editor().findViewById(android.R.id.custom).findViewWithTag("omi.speech.text");
                input.setText("Unsaved public preview"); editor().getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
                assertTrue(SpeechPlayback.busy());
                if (step == 1) SpeechPlayback.play(context, "Replacement public control speech");
                if (step == 2) getInstrumentation().callActivityOnPause(activity);
                else editor().dismiss();
            });
            main(() -> {
                assertEquals("Old preview must not cancel newer speech", step == 1, SpeechPlayback.busy());
                SpeechPlayback.stop();
                if (step == 2) getInstrumentation().callActivityOnResume(activity);
            });
        }
        assertEquals("", SpeechNotes.read(context, "everyday", ButtonEvent.SINGLE));
    }
    private AlertDialog editor() {
        try { return (AlertDialog)field(OmiSettingsActivity.class, "speechDialog").get(activity); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    private static Field field(Class<?> type, String name) throws Exception { Field f = type.getDeclaredField(name); f.setAccessible(true); return f; }
    private void invoke(String name) {
        try { Method m = OmiSettingsActivity.class.getDeclaredMethod(name); m.setAccessible(true); m.invoke(activity); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    private View tag(String name) { return activity.getWindow().getDecorView().findViewWithTag(name); }
    private void main(Runnable action) {
        final Throwable[] error = {null};
        getInstrumentation().runOnMainSync(() -> { try { action.run(); } catch (Throwable failed) { error[0] = failed; } });
        getInstrumentation().waitForIdleSync();
        if (error[0] != null) throw new AssertionError(error[0]);
    }
    private void await(BooleanSupplier condition, long timeout) throws Exception {
        long until = SystemClock.elapsedRealtime() + timeout;
        while (SystemClock.elapsedRealtime() < until) {
            final boolean[] done = {false}; main(() -> done[0] = condition.getAsBoolean()); if (done[0]) return;
            Thread.sleep(30);
        }
        fail("Timed out; speech status: " + SpeechPlayback.status());
    }
}

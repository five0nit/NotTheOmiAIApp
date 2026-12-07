package app.nottheomi.ai;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** Real keystore and synthesis tests; isolated emulator/public fixtures only. */
@SuppressWarnings("deprecation")
public final class SpeechCacheTest extends ActivityInstrumentationTestCase2<OmiSettingsActivity> {
    private Context context;
    public SpeechCacheTest() { super(OmiSettingsActivity.class); }
    @Override protected void setUp() throws Exception {
        super.setUp();
        assertTrue("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        context = getInstrumentation().getTargetContext();
        assertEquals("app.nottheomi.ai.ttsacceptance", context.getPackageName());
        assertFalse(CaptureService.active); assertFalse(OmiCaptureService.active);
        main(SpeechPlayback::stop);
        assertTrue(OmiSettingsActivity.preferences(context).edit().clear().commit());
        getActivity(); getInstrumentation().waitForIdleSync();
    }
    @Override protected void tearDown() throws Exception {
        try { main(() -> { SpeechPlayback.stop(); getActivity().finish(); }); }
        finally { super.tearDown(); }
    }
    private void main(Runnable r) { getInstrumentation().runOnMainSync(r); }
    private void await(BooleanSupplier check, long timeout) {
        long end = SystemClock.elapsedRealtime() + timeout;
        while (!check.getAsBoolean() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(20);
        assertTrue("Timed out: " + SpeechPlayback.status(), check.getAsBoolean());
    }
    private String revision(int event) { return SpeechNotes.revision(context, "everyday", event); }
    private SpeechCache.Clip read(int event) { return SpeechCache.read(context, "everyday", event, revision(event)); }
    private boolean ready(int event) { SpeechCache.Clip clip = read(event); if (clip == null) return false; clip.clear(); return true; }
    public void testEncryptedScopedTamperInvalidationAndStaleWriter() throws Exception {
        int event = ButtonEvent.DOUBLE;
        SpeechNotes.save(context, "everyday", event, "Public test words.", "pizza_tony");
        String old = revision(event);
        byte[] bytes = new byte[3200]; Arrays.fill(bytes, (byte)73);
        SpeechCache.Clip clip = new SpeechCache.Clip(bytes, 16000, 1);
        assertTrue(SpeechCache.write(context, "everyday", event, old, clip));
        SpeechCache.Clip cached = read(event); assertNotNull(cached); assertTrue(Arrays.equals(bytes, cached.bytes)); cached.clear();
        byte[] encrypted = Files.readAllBytes(SpeechCache.file(context, "everyday", event).toPath());
        assertFalse(new String(encrypted, java.nio.charset.StandardCharsets.ISO_8859_1).contains("IIIIIIIIIIIIIIII"));
        SpeechNotes.save(context, "meeting", event, "Public test words.", "pizza_tony");
        Files.write(SpeechCache.file(context, "meeting", event).toPath(), encrypted);
        assertNull(SpeechCache.read(context, "meeting", event, SpeechNotes.revision(context, "meeting", event)));
        encrypted[encrypted.length - 1] ^= 1;
        Files.write(SpeechCache.file(context, "everyday", event).toPath(), encrypted); assertNull(read(event));
        SpeechNotes.save(context, "everyday", event, "New public words.", "pizza_tony");
        assertFalse(SpeechCache.file(context, "everyday", event).exists());
        assertFalse(SpeechCache.write(context, "everyday", event, old, clip));
        assertTrue(SpeechCache.write(context, "everyday", event, revision(event), clip));
        SpeechNotes.save(context, "everyday", event, "New public words.", "warm_male"); assertNull(read(event));
        assertTrue(SpeechCache.write(context, "everyday", event, revision(event), clip));
        old = revision(event); SpeechNotes.save(context, "everyday", event, "");
        assertFalse(SpeechCache.write(context, "everyday", event, old, clip)); assertNull(read(event)); clip.clear();
    }
    public void testActualDefaultAndCharacterColdVersusPreparedPlayback() throws Exception {
        for (String voice : new String[]{SpeechVoices.DEFAULT, "pizza_tony"}) {
            int event = ButtonEvent.DOUBLE;
            SpeechNotes.save(context, "everyday", event, "Hello Mike. Your saved voice is ready to play through the phone speaker.", voice);
            long start = SystemClock.elapsedRealtime(); main(() -> SpeechPlayback.playMapping(context, event));
            await(() -> "Playing through phone speaker".equals(SpeechPlayback.status()) || !SpeechPlayback.busy(), 125000);
            assertEquals("Playing through phone speaker", SpeechPlayback.status());
            long cold = SystemClock.elapsedRealtime() - start;
            assertTrue(ready(event)); main(SpeechPlayback::stop);
            start = SystemClock.elapsedRealtime(); main(() -> SpeechPlayback.playMapping(context, event));
            await(() -> "Playing through phone speaker".equals(SpeechPlayback.status()) || !SpeechPlayback.busy(), 5000);
            assertEquals("Playing through phone speaker", SpeechPlayback.status());
            long warm = SystemClock.elapsedRealtime() - start;
            assertTrue("Prepared playback must beat actual synthesis: " + cold + "/" + warm, warm < cold);
            main(() -> {
                try {
                    java.lang.reflect.Field f = SpeechPlayback.class.getDeclaredField("current"); f.setAccessible(true); Object current = f.get(null);
                    f = SpeechPlayback.class.getDeclaredField("cacheHit"); f.setAccessible(true); assertTrue(f.getBoolean(current));
                    f = SpeechPlayback.class.getDeclaredField("tts"); f.setAccessible(true); assertNull(f.get(current));
                    f = SpeechPlayback.class.getDeclaredField("track"); f.setAccessible(true);
                    android.media.AudioTrack track = (android.media.AudioTrack)f.get(current);
                    assertEquals(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, track.getRoutedDevice().getType());
                    ButtonActions.speechChanged();
                } catch (Exception e) { throw new AssertionError(e); }
            });
            await(() -> !SpeechPlayback.busy(), 4000); assertTrue(SpeechPlayback.status().contains("cancelled"));
            android.util.Log.i("OmiCacheAcceptance", voice + " cold_ms=" + cold + " cached_ms=" + warm);
        }
    }
    public void testSilentPreparationMultipleMappingsAndCancellation() throws Exception {
        for (int event : new int[]{ButtonEvent.SINGLE, ButtonEvent.DOUBLE})
            SpeechNotes.save(context, "everyday", event, "Public silently prepared speech.");
        main(() -> {
            SpeechPlayback.prepareMapping(context, "everyday", ButtonEvent.SINGLE);
            SpeechPlayback.prepareMapping(context, "everyday", ButtonEvent.DOUBLE);
        });
        await(() -> ready(ButtonEvent.SINGLE) && ready(ButtonEvent.DOUBLE), 50000);
        assertFalse(SpeechPlayback.busy()); assertFalse("Playing through phone speaker".equals(SpeechPlayback.status()));
        main(() -> { SpeechPlayback.playMapping(context, ButtonEvent.SINGLE); SpeechPlayback.stop(); });
        SystemClock.sleep(400); assertFalse(SpeechPlayback.busy());
        assertEquals("Speech stopped", SpeechPlayback.status());
        assertFalse(CaptureService.active); assertFalse(OmiCaptureService.active);
    }
}

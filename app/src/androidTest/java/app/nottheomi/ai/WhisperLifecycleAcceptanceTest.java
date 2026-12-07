package app.nottheomi.ai;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Public audio -> actual encrypted store -> actual saved-refinement method -> real JNI.
 * Each method owns a fresh database/key alias, NEVER Recordings.get() or the singleton.
 * Physical devices require app.nottheomi.ai.acceptance; the normal package is permitted
 * only on a recognized emulator. No capture service, microphone, BLE, scheduler, data
 * clear, or existing-row deletion is invoked. Reopen simulates restart, not power loss.
 */
@SuppressWarnings("deprecation")
public final class WhisperLifecycleAcceptanceTest extends InstrumentationTestCase {
    private static final String JFK_SHA256 = "59dfb9a4acb36fe2a2affc14bacbee2920ff435cb13cc314a08c13f66ba7860e";
    private static final int WINDOW_BYTES = 30 * 16000 * 2;
    private static final String SYNTHETIC_DRAFT = "Public JFK lifecycle draft only — café 東京";
    private Context target;
    private GuardedContext isolated;
    private Recordings store;
    private String database, alias;
    private byte[] audio;
    private Thread worker;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicReference<WhisperModel> nativeOwner = new AtomicReference<>();

    @Override protected void setUp() throws Exception {
        super.setUp();
        target = getInstrumentation().getTargetContext();
        boolean emulator = Build.FINGERPRINT.startsWith("generic")
                || Build.FINGERPRINT.startsWith("google/sdk_gphone")
                || Build.MODEL.startsWith("sdk_gphone")
                || Build.MODEL.contains("Android SDK built for");
        assertTrue("Only isolated .acceptance package or emulator permitted",
                "app.nottheomi.ai.acceptance".equals(target.getPackageName())
                        || ("app.nottheomi.ai".equals(target.getPackageName()) && emulator));
        assertFalse("Cannot run alongside microphone capture", CaptureService.active);
        assertFalse("Cannot run alongside wearable capture", OmiCaptureService.active);
        assertTrue("Cannot compete with saved refinement", RefinementJobService.canRetryPending());
        String token = UUID.randomUUID().toString();
        database = "public-whisper-lifecycle-" + token + ".db";
        alias = "app.nottheomi.ai.instrumentation.public-whisper." + token;
        isolated = new GuardedContext(target, database);
        assertFalse("Never reuse a populated database", isolated.getDatabasePath(database).exists());
        store = new Recordings(isolated, database, alias);
        assertTrue("New isolated database must be empty", store.recent(1).isEmpty());
        audio = publicPcm();
        assertTrue("Two refinement batches required", audio.length > WINDOW_BYTES);
        assertTrue(audio.length < WINDOW_BYTES * 2);
    }

    @Override protected void tearDown() throws Exception {
        try {
            cancelled.set(true);
            WhisperModel owner = nativeOwner.get();
            if (owner != null) owner.cancel(); // Never close a worker-owned model here.
            if (worker != null && worker.isAlive()) worker.join(120000);
            assertTrue("Native owner did not drain; isolated store retained, no unsafe close",
                    worker == null || !worker.isAlive());
            if (store != null) { store.closeForTest(); store = null; }
            if (audio != null) Arrays.fill(audio, (byte) 0);
            if (isolated != null) {
                assertEquals("Production database access attempted", 0, isolated.rejectedPaths);
                assertTrue("Only owned test database can be removed", isolated.deleteDatabase(database));
                KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
                keys.load(null);
                keys.deleteEntry(alias);
            }
        } finally { super.tearDown(); }
    }

    public void testSavedPublicAudioNativeCancelCheckpointReopenResume() throws Exception {
        String id = store.create().id;
        String draft = appendPublicCaptureWithPreview(id);
        assertTrue("Actual live decoder recognizes public speech", hasCountry(draft));
        store.finish(id, "saved");
        assertPending(id, 0);
        List<String> originals = originalRows();
        assertOriginals(id, draft, originals);

        // Cancel actual inference, not a fake decoder. The inference owner alone closes.
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        String modelPath = ModelInstaller.prepare(target).getAbsolutePath();
        worker = new Thread(() -> {
            WhisperModel model = null;
            try {
                model = new WhisperModel(modelPath);
                nativeOwner.set(model);
                RefinementJobService.refine(store, store.refinement(id), model, cancelled::get);
                outcome.set(new AssertionError("Cancellation unexpectedly published a complete pass"));
            } catch (Throwable expected) { outcome.set(expected); }
            finally {
                if (model != null) {
                    try { model.close(); model.close(); model.cancel(); }
                    catch (Throwable error) { closeFailure.set(error); }
                }
                nativeOwner.set(null);
            }
        }, "public-whisper-cancel-owner");
        worker.start();
        awaitNativeFrame(worker);
        assertPending(id, 0);
        long cancelAt = SystemClock.elapsedRealtime();
        cancelled.set(true);
        WhisperModel owner = nativeOwner.get();
        assertNotNull("Model still belongs to inference worker", owner);
        owner.cancel();
        long cancelCallMs = SystemClock.elapsedRealtime() - cancelAt;
        worker.join(120000);
        assertFalse("Cancelled native inference must drain within test watchdog", worker.isAlive());
        long drainMs = SystemClock.elapsedRealtime() - cancelAt;
        assertTrue("Cancellation must surface as IOException/Paused, not linkage/assertion failure: "
                + outcome.get(), outcome.get() instanceof java.io.IOException);
        assertNull("Repeated owner close must not fail", closeFailure.get());
        assertPending(id, 0);
        assertEquals(0, refinedRows(id).size());
        assertOriginals(id, draft, originals);
        reopen();
        assertPending(id, 0);

        pauseAfterFirstCheckpoint(id);
        assertPending(id, WINDOW_BYTES);
        List<String> checkpoint = refinedRows(id);
        assertEquals("First real-model batch committed once", 1, checkpoint.size());
        assertOriginals(id, draft, originals);
        assertEquals("Partial refined text must not replace live draft", draft, store.find(id).text);
        reopen();
        assertPending(id, WINDOW_BYTES);
        assertEquals(checkpoint, refinedRows(id));
        resumeToComplete(id, draft, originals, checkpoint, "saved");
        System.out.println("WHISPER_PUBLIC_LIFECYCLE saved_cancel_resume=PASS native_cancel_call_ms="
                + cancelCallMs + " native_cancel_drain_ms=" + drainMs
                + " checkpoint_bytes=" + WINDOW_BYTES + " total_bytes=" + audio.length
                + " isolated_database=true production_store_access=false process_death_test=false");
    }

    public void testInterruptedPublicCaptureRecoveryFailureRetryPreservesCheckpoint() throws Exception {
        String id = store.create().id;
        appendAudio(id);
        store.appendText(id, SYNTHETIC_DRAFT);
        assertEquals("recording", store.find(id).status);
        assertNull(store.refinement(id));
        List<String> originals = originalRows();
        reopen(); // Deliberately do not finish: recovery must retain every committed chunk.
        store.recoverInterrupted();
        assertEquals("interrupted", store.find(id).status);
        assertPending(id, 0);
        List<String> recoveredJob = jobRows();
        store.recoverInterrupted();
        assertEquals("Recovery must not recreate a queue row", recoveredJob, jobRows());
        assertEquals(1, store.pendingRefinements().size());
        assertOriginals(id, SYNTHETIC_DRAFT, originals);

        pauseAfterFirstCheckpoint(id);
        List<String> checkpoint = refinedRows(id);
        assertEquals(1, checkpoint.size());
        assertPending(id, WINDOW_BYTES);
        // Controlled durable item-failure boundary, not a claim of native failure.
        store.failRefinement(id);
        assertEquals("failed", store.refinement(id).state);
        assertTrue(store.pendingRefinements().isEmpty());
        assertEquals(SYNTHETIC_DRAFT, store.find(id).text);
        reopen();
        store.retryRefinement(id);
        assertPending(id, WINDOW_BYTES);
        assertEquals(checkpoint, refinedRows(id));
        assertOriginals(id, SYNTHETIC_DRAFT, originals);
        reopen();
        assertPending(id, WINDOW_BYTES);
        resumeToComplete(id, SYNTHETIC_DRAFT, originals, checkpoint, "interrupted");
        System.out.println("WHISPER_PUBLIC_LIFECYCLE interrupted_recovery_retry=PASS"
                + " checkpoint_bytes=" + WINDOW_BYTES + " total_bytes=" + audio.length
                + " isolated_database=true production_store_access=false process_death_test=false"
                + " item_failure=explicit_test_injection");
    }

    private void pauseAfterFirstCheckpoint(String id) throws Exception {
        try (WhisperModel model = new WhisperModel(ModelInstaller.prepare(target).getAbsolutePath())) {
            try {
                RefinementJobService.refine(store, store.refinement(id), model, () -> {
                    try { return store.refinement(id).offsetBytes >= WINDOW_BYTES; }
                    catch (Exception failure) { throw new IllegalStateException(failure); }
                });
                fail("First checkpoint must pause before second batch");
            } catch (RefinementEngine.Paused expected) {
                assertPending(id, WINDOW_BYTES);
            }
            model.close(); // Repeated close must remain harmless on an exited owner.
        }
    }

    private void resumeToComplete(String id, String draft, List<String> originals,
                                  List<String> checkpoint, String savedStatus) throws Exception {
        try (WhisperModel model = new WhisperModel(ModelInstaller.prepare(target).getAbsolutePath())) {
            RefinementJobService.refine(store, store.refinement(id), model, () -> false);
        }
        reopen();
        Recordings.Session result = store.find(id);
        assertEquals("complete", result.transcriptState);
        assertEquals(savedStatus, result.status);
        assertEquals(audio.length, store.refinement(id).offsetBytes);
        assertTrue(store.pendingRefinements().isEmpty());
        assertTrue("Real Whisper must recognize public speech", hasCountry(result.text));
        List<String> finalRows = refinedRows(id);
        assertEquals("Resume must append only the remaining batch", 2, finalRows.size());
        assertEquals("First ciphertext must survive resume unchanged", checkpoint.get(0), finalRows.get(0));
        assertOriginals(id, draft, originals);
        ByteArrayOutputStream export = new ByteArrayOutputStream();
        store.exportText(id, export);
        assertEquals(result.text, export.toString("UTF-8"));
        List<String> finishedJob = jobRows();
        store.retryRefinement(id);
        store.completeRefinement(id);
        assertEquals("Completed retry is idempotent", finishedJob, jobRows());
        assertEquals(finalRows, refinedRows(id));
    }

    private void assertPending(String id, long offset) throws Exception {
        Recordings.Refinement job = store.refinement(id);
        assertNotNull(job);
        assertEquals("pending", job.state);
        assertEquals(offset, job.offsetBytes);
        assertEquals(audio.length, job.totalBytes);
    }

    private void assertOriginals(String id, String draft, List<String> originals) throws Exception {
        Recordings.Session snapshot = store.find(id);
        assertEquals(draft, snapshot.liveText);
        assertEquals(audio.length, snapshot.bytes);
        assertEquals(audio.length * 1000L / 32000, snapshot.durationMs);
        assertEquals("Original audio/text ciphertext unchanged", originals, originalRows());
        ByteArrayOutputStream wav = new ByteArrayOutputStream();
        store.exportWav(id, wav);
        byte[] exported = wav.toByteArray();
        assertTrue("Exported PCM exactly equals public fixture", Arrays.equals(audio,
                Arrays.copyOfRange(exported, 44, exported.length)));
        Arrays.fill(exported, (byte) 0);
        try (SQLiteDatabase db = raw(); Cursor cursor = db.rawQuery(
                "SELECT envelope FROM chunks UNION ALL SELECT envelope FROM refinements "
                        + "UNION ALL SELECT envelope FROM refinement_chunks", null)) {
            byte[] marker = draft.getBytes(StandardCharsets.UTF_8);
            while (cursor.moveToNext()) {
                byte[] envelope = cursor.getBlob(0);
                assertTrue("GCM nonce/tag required", envelope.length >= 28);
                assertFalse("Draft must not be plaintext in envelopes", contains(envelope, marker));
            }
        }
    }

    private void reopen() throws Exception {
        store.closeForTest();
        store = new Recordings(isolated, database, alias);
    }

    private SQLiteDatabase raw() {
        return SQLiteDatabase.openDatabase(isolated.getDatabasePath(database).getPath(), null,
                SQLiteDatabase.OPEN_READONLY);
    }

    private List<String> originalRows() {
        return rows("SELECT session_id, kind, sequence, hex(envelope) FROM chunks "
                + "ORDER BY session_id, kind, sequence", null);
    }

    private List<String> refinedRows(String id) {
        return rows("SELECT sequence, hex(envelope) FROM refinement_chunks "
                + "WHERE session_id=? ORDER BY sequence", new String[]{id});
    }

    private List<String> jobRows() {
        return rows("SELECT session_id, hex(envelope) FROM refinements ORDER BY session_id", null);
    }

    private List<String> rows(String query, String[] args) {
        List<String> result = new ArrayList<>();
        try (SQLiteDatabase db = raw(); Cursor cursor = db.rawQuery(query, args)) {
            while (cursor.moveToNext()) {
                StringBuilder row = new StringBuilder();
                for (int i = 0; i < cursor.getColumnCount(); i++) row.append(cursor.getString(i)).append('|');
                result.add(row.toString());
            }
        }
        return result;
    }

    private void appendAudio(String id) throws Exception {
        for (int at = 0; at < audio.length; at += 3200) {
            byte[] block = Arrays.copyOfRange(audio, at, Math.min(audio.length, at + 3200));
            try { store.appendAudio(id, block, block.length); }
            finally { Arrays.fill(block, (byte) 0); }
        }
    }

    private String appendPublicCaptureWithPreview(String id) throws Exception {
        try (PreviewModel model = new PreviewModel(PreviewModelInstaller.prepare(target).getAbsolutePath());
             PreviewRecognizer recognizer = new PreviewRecognizer(model, 16000)) {
            for (int at = 0; at < audio.length; at += 3200) {
                byte[] block = Arrays.copyOfRange(audio, at, Math.min(audio.length, at + 3200));
                try {
                    store.appendAudio(id, block, block.length); // Durable audio BEFORE live ASR.
                    if (recognizer.acceptWaveForm(block, block.length)) {
                        String text = new JSONObject(recognizer.getResult()).optString("text");
                        if (!text.isEmpty()) store.appendText(id, text);
                    }
                } finally { Arrays.fill(block, (byte) 0); }
            }
            String text = new JSONObject(recognizer.getFinalResult()).optString("text");
            if (!text.isEmpty()) store.appendText(id, text);
        }
        return store.find(id).liveText;
    }

    private byte[] publicPcm() throws Exception {
        byte[] wav;
        try (InputStream input = getInstrumentation().getContext().getAssets().open("jfk.wav");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] block = new byte[8192]; int read;
            while ((read = input.read(block)) != -1) output.write(block, 0, read);
            wav = output.toByteArray();
        }
        assertEquals("Only pinned public JFK fixture permitted", JFK_SHA256, hex(
                MessageDigest.getInstance("SHA-256").digest(wav)));
        ByteBuffer buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals("RIFF", new String(wav, 0, 4, StandardCharsets.US_ASCII));
        assertEquals("WAVE", new String(wav, 8, 4, StandardCharsets.US_ASCII));
        byte[] pcm = null; boolean format = false;
        for (int at = 12; at + 8 <= wav.length;) {
            int length = buffer.getInt(at + 4);
            assertTrue(length >= 0 && length <= wav.length - at - 8);
            String kind = new String(wav, at, 4, StandardCharsets.US_ASCII);
            if ("fmt ".equals(kind)) {
                assertTrue(length >= 16);
                assertEquals(1, buffer.getShort(at + 8));
                assertEquals(1, buffer.getShort(at + 10));
                assertEquals(16000, buffer.getInt(at + 12));
                assertEquals(16, buffer.getShort(at + 22));
                format = true;
            }
            if ("data".equals(kind)) pcm = Arrays.copyOfRange(wav, at + 8, at + 8 + length);
            at += 8 + length + (length & 1);
        }
        Arrays.fill(wav, (byte) 0);
        assertTrue(format); assertNotNull(pcm);
        assertTrue(pcm.length > 0 && pcm.length < WINDOW_BYTES && (pcm.length & 1) == 0);
        // Explicit synthetic silence separates repeated public speech; never reconstruct gaps.
        byte[] result = new byte[WINDOW_BYTES + pcm.length];
        System.arraycopy(pcm, 0, result, 0, pcm.length);
        System.arraycopy(pcm, 0, result, WINDOW_BYTES, pcm.length);
        Arrays.fill(pcm, (byte) 0);
        return result;
    }

    private void awaitNativeFrame(Thread thread) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 120000;
        int observed = 0;
        while (thread.isAlive() && SystemClock.elapsedRealtime() < deadline) {
            boolean nativeFrame = false;
            for (StackTraceElement frame : thread.getStackTrace()) {
                if (frame.getClassName().equals(WhisperNative.class.getName())
                        && frame.getMethodName().equals("transcribeTimed")) nativeFrame = true;
            }
            observed = nativeFrame ? observed + 1 : 0;
            if (observed >= 2) return;
            Thread.sleep(100);
        }
        fail("Did not observe actual Whisper JNI transcribe frame twice; cancellation evidence missing");
    }

    private static boolean hasCountry(String text) { return text.toLowerCase(Locale.ROOT).contains("country"); }
    private static String hex(byte[] data) {
        StringBuilder value = new StringBuilder();
        for (byte b : data) value.append(String.format(Locale.ROOT, "%02x", b & 255));
        return value.toString();
    }
    private static boolean contains(byte[] bytes, byte[] target) {
        outer: for (int i = 0; i <= bytes.length - target.length; i++) {
            for (int j = 0; j < target.length; j++) if (bytes[i + j] != target[j]) continue outer;
            return true;
        }
        return false;
    }

    /** Fail closed if production storage is accidentally introduced into this harness. */
    private static final class GuardedContext extends ContextWrapper {
        final String allowed;
        int rejectedPaths;
        GuardedContext(Context base, String allowed) { super(base); this.allowed = allowed; }
        private void check(String name) {
            if (!allowed.equals(name)) { rejectedPaths++; throw new AssertionError("Non-test database rejected"); }
        }
        @Override public Context getApplicationContext() { return this; }
        @Override public File getDatabasePath(String name) { check(name); return super.getDatabasePath(name); }
        @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode,
                                                             SQLiteDatabase.CursorFactory factory) {
            check(name); return super.openOrCreateDatabase(name, mode, factory);
        }
        @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode,
                SQLiteDatabase.CursorFactory factory, DatabaseErrorHandler handler) {
            check(name); return super.openOrCreateDatabase(name, mode, factory, handler);
        }
        @Override public boolean deleteDatabase(String name) { check(name); return super.deleteDatabase(name); }
    }
}

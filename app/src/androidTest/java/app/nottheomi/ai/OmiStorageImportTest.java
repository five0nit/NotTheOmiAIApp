package app.nottheomi.ai;

import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.test.AndroidTestCase;

import org.concentus.OpusApplication;
import org.concentus.OpusDecoder;
import org.concentus.OpusEncoder;
import org.concentus.OpusException;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;

/**
 * Actual Android SQLite/AndroidKeyStore plus Concentus encode/decode, synthetic audio only.
 * Every test owns an exact UUID database/key alias. Never calls Recordings.get(), replaces
 * its singleton, accesses capture/BLE, schedules jobs, or reads an existing recording.
 * Independent decoder expectations come from the generated packets, not importer parsing.
 * Reopening an isolated database tests durable recovery, not process death or power loss.
 */
@SuppressWarnings("deprecation")
public final class OmiStorageImportTest extends AndroidTestCase {
    private static final long EPOCH = 1_700_000_000L;
    private static final String DEVICE = "synthetic-omi-device-A";
    private static final Long RING = 0x1122334455667788L;
    private static final long START = 41;
    private static final int FRAME_SAMPLES = 320;
    private static final BooleanSupplier NOT_CANCELLED = () -> false;
    private static final Pattern GAP = Pattern.compile(
            "\\[Omi imported gap[^\\]\\r\\n]*missing audio not reconstructed\\]");

    private GuardedContext isolated;
    private Recordings store;
    private String databaseName, alias;

    @Override protected void setUp() throws Exception {
        super.setUp();
        assertTrue("Owned emulator only", "ranchu".equals(android.os.Build.HARDWARE)
                || "goldfish".equals(android.os.Build.HARDWARE));
        assertEquals("app.nottheomi.ai.speechtest", getContext().getPackageName());
        String token = UUID.randomUUID().toString();
        databaseName = "omi-storage-import-test-" + token + ".db";
        alias = "app.nottheomi.ai.instrumentation.omi-import." + token;
        isolated = new GuardedContext(getContext(), databaseName);
        assertFalse("Never reuse an existing database", isolated.getDatabasePath(databaseName).exists());
        store = new Recordings(isolated, databaseName, alias);
        assertNoSessionRows();
    }

    @Override protected void tearDown() throws Exception {
        try {
            try {
                if (store != null) { store.closeForTest(); store = null; }
            } finally {
                try {
                    if (isolated != null) isolated.deleteDatabase(databaseName);
                } finally {
                    if (alias != null) {
                        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
                        keys.load(null);
                        keys.deleteEntry(alias);
                    }
                }
            }
            if (isolated != null) assertEquals("Unexpected database access", 0, isolated.rejectedPaths);
        } finally { super.tearDown(); }
    }

    public void testRealOpusImportEncryptedPcmAndWavSurviveReopen() throws Exception {
        Fixture fixture = fixture(1, EPOCH, EPOCH + 1);
        byte[] expected = decode(fixture.packets, new boolean[]{false, false});
        byte[] source = fixture.records.clone();
        AtomicBoolean sawUnpublishedAudio = new AtomicBoolean();
        OmiStorageImporter.Result result = importBatch(fixture.records, () -> {
            try (SQLiteDatabase db = raw()) {
                if (scalar(db, "SELECT COUNT(*) FROM chunks WHERE kind='audio'") > 0
                        && sawUnpublishedAudio.compareAndSet(false, true)) {
                    assertEquals("No refinement before durable verification", 0L,
                            scalar(db, "SELECT COUNT(*) FROM refinements"));
                }
            }
            return false;
        });
        assertFalse(result.duplicate);
        assertNotNull(result.sessionId);
        assertNotNull(result.message);
        assertFalse(result.message.trim().isEmpty());
        assertEquals(START + fixture.packets.length, result.nextSequence);
        assertTrue("Importer must not mutate caller-owned wire bytes", Arrays.equals(source, fixture.records));
        assertTrue("Observed real committed PCM before publication", sawUnpublishedAudio.get());
        assertImported(result.sessionId, expected, EPOCH * 1000L);
        assertPending(result.sessionId, expected.length);
        try (SQLiteDatabase db = raw(); Cursor rows = db.rawQuery(
                "SELECT plain_length,envelope FROM chunks WHERE session_id=? AND kind='audio' ORDER BY sequence",
                new String[]{result.sessionId})) {
            int offset = 0;
            while (rows.moveToNext()) {
                int length = rows.getInt(0);
                byte[] ciphertext = rows.getBlob(1);
                assertEquals("AES-GCM IV and tag overhead", length + 28, ciphertext.length);
                assertFalse(Arrays.equals(Arrays.copyOfRange(expected, offset, offset + length), ciphertext));
                offset += length;
            }
            assertEquals(expected.length, offset);
        }
        List<String> sealed = ciphertextSnapshot();
        reopen();
        assertImported(result.sessionId, expected, EPOCH * 1000L);
        assertPending(result.sessionId, expected.length);
        assertEquals(sealed, ciphertextSnapshot());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        store.exportWav(result.sessionId, output);
        byte[] wav = output.toByteArray();
        assertEquals(44 + expected.length, wav.length);
        assertEquals(expected.length, ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(40));
        assertTrue(Arrays.equals(expected, Arrays.copyOfRange(wav, 44, wav.length)));
    }

    public void testDuplicatePreservesCiphertextRenameAndCompletedRefinement() throws Exception {
        Fixture fixture = fixture(2, EPOCH, EPOCH + 1);
        byte[] expected = decode(fixture.packets, new boolean[]{false, false});
        OmiStorageImporter.Result first = importBatch(fixture.records, NOT_CANCELLED);
        store.rename(first.sessionId, "Synthetic user-owned imported title");
        store.commitRefinementBatch(first.sessionId, 0, expected.length, "Synthetic refined transcript.");
        store.completeRefinement(first.sessionId);
        List<String> original = ciphertextSnapshot();
        reopen();
        OmiStorageImporter.Result duplicate = importBatch(fixture.records, NOT_CANCELLED);
        assertTrue(duplicate.duplicate);
        assertEquals(first.sessionId, duplicate.sessionId);
        assertEquals(first.nextSequence, duplicate.nextSequence);
        assertEquals(original, ciphertextSnapshot());
        assertEquals(1, store.list("").size());
        assertEquals("Synthetic user-owned imported title", store.find(first.sessionId).title);
        assertEquals("complete", store.refinement(first.sessionId).state);
        assertTrue(store.find(first.sessionId).text.contains("Synthetic refined transcript."));
        assertTrue(Arrays.equals(expected, readAudio(first.sessionId)));
    }

    public void testIdentityBindsPayloadDeviceRingAndStartSequence() throws Exception {
        Fixture fixture = fixture(3, EPOCH);
        Fixture changed = fixture(4, EPOCH);
        assertFalse(Arrays.equals(fixture.records, changed.records));
        Set<String> ids = new HashSet<>();
        List<OmiStorageImporter.Result> results = new ArrayList<>();
        results.add(importBatch(fixture.records, NOT_CANCELLED));
        results.add(OmiStorageImporter.importBatch(store, DEVICE, RING, START, changed.records, NOT_CANCELLED));
        results.add(OmiStorageImporter.importBatch(store, "synthetic-omi-device-B", RING,
                START, fixture.records, NOT_CANCELLED));
        results.add(OmiStorageImporter.importBatch(store, DEVICE, RING + 1,
                START, fixture.records, NOT_CANCELLED));
        results.add(OmiStorageImporter.importBatch(store, DEVICE, RING,
                START + 1, fixture.records, NOT_CANCELLED));
        results.add(OmiStorageImporter.importBatch(store, DEVICE, null,
                START, fixture.records, NOT_CANCELLED));
        results.add(OmiStorageImporter.importBatch(store, DEVICE, 0L,
                START, fixture.records, NOT_CANCELLED));
        results.add(OmiStorageImporter.importBatch(store, DEVICE, Long.MIN_VALUE,
                START, fixture.records, NOT_CANCELLED)); // Ring IDs are opaque u64 bits.
        for (OmiStorageImporter.Result result : results) {
            assertFalse(result.duplicate);
            assertTrue("Every identity dimension must be bound", ids.add(result.sessionId));
            assertEquals("imported", store.find(result.sessionId).status);
        }
        assertEquals(results.size(), store.list("").size());
        assertEquals(START + 2, results.get(4).nextSequence);
        assertTrue(OmiStorageImporter.importBatch(store, DEVICE, null, START,
                fixture.records, NOT_CANCELLED).duplicate);
        assertTrue(OmiStorageImporter.importBatch(store, DEVICE, 0L, START,
                fixture.records, NOT_CANCELLED).duplicate);
    }

    public void testCancellationBeforeImportLeavesNoRows() throws Exception {
        Fixture fixture = fixture(5, EPOCH);
        expect(CancellationException.class, () -> importBatch(fixture.records, () -> true));
        assertNoSessionRows();
        assertFalse(importBatch(fixture.records, NOT_CANCELLED).duplicate);
    }

    public void testCancellationAfterCommittedPcmRemovesOnlyNewPartial() throws Exception {
        Fixture kept = fixture(6, EPOCH);
        OmiStorageImporter.Result original = importBatch(kept.records, NOT_CANCELLED);
        List<String> originalRows = ciphertextSnapshot();
        Fixture incoming = fixture(7, EPOCH, EPOCH + 1, EPOCH + 2);
        AtomicBoolean sawCommittedAudio = new AtomicBoolean();
        expect(CancellationException.class, () -> importBatch(incoming.records, () -> {
            try (SQLiteDatabase db = raw(); Cursor rows = db.rawQuery(
                    "SELECT COUNT(*) FROM chunks WHERE kind='audio' AND session_id<>?",
                    new String[]{original.sessionId})) {
                assertTrue(rows.moveToFirst());
                if (rows.getLong(0) > 0) sawCommittedAudio.set(true);
            }
            return sawCommittedAudio.get();
        }));
        assertTrue("Cancel must occur after real PCM commits, not just at entry", sawCommittedAudio.get());
        assertEquals(originalRows, ciphertextSnapshot());
        assertEquals(1, store.list("").size());
        assertEquals(1, store.pendingRefinements().size());
        reopen();
        OmiStorageImporter.Result retry = importBatch(incoming.records, NOT_CANCELLED);
        assertFalse("Cancelled partial is not a duplicate", retry.duplicate);
        assertTrue(Arrays.equals(decode(incoming.packets, new boolean[3]), readAudio(retry.sessionId)));
    }

    public void testCancelledDuplicateDoesNotRewriteOrDeleteOriginal() throws Exception {
        Fixture fixture = fixture(8, EPOCH);
        String id = importBatch(fixture.records, NOT_CANCELLED).sessionId;
        List<String> before = ciphertextSnapshot();
        expect(CancellationException.class, () -> importBatch(fixture.records, () -> true));
        assertEquals(before, ciphertextSnapshot());
        assertNotNull(store.find(id));
        assertTrue(importBatch(fixture.records, NOT_CANCELLED).duplicate);
    }

    public void testMalformedOversizedAndOverflowInputsLeaveNoRows() throws Exception {
        Fixture fixture = fixture(9, EPOCH, EPOCH + 1);
        assertEquals(444, OmiStorageImporter.RECORD_SIZE);
        assertEquals(1024, OmiStorageImporter.MAX_RECORDS);
        assertEquals(32L * 1024 * 1024, OmiStorageImporter.MAX_PCM_BYTES);
        for (byte[] invalid : new byte[][]{null, new byte[0], new byte[443], new byte[445],
                new byte[(OmiStorageImporter.MAX_RECORDS + 1) * OmiStorageImporter.RECORD_SIZE]}) {
            expect(IllegalArgumentException.class, () -> importBatch(invalid, NOT_CANCELLED));
            assertNoSessionRows();
        }
        for (long start : new long[]{-1, Long.MIN_VALUE, Long.MAX_VALUE, Long.MAX_VALUE - 1}) {
            expect(IllegalArgumentException.class, () -> OmiStorageImporter.importBatch(store,
                    DEVICE, RING, start, fixture.records, NOT_CANCELLED));
            assertNoSessionRows();
        }
        OmiStorageImporter.Result edge = OmiStorageImporter.importBatch(store, DEVICE, RING,
                Long.MAX_VALUE - fixture.packets.length, fixture.records, NOT_CANCELLED);
        assertEquals(Long.MAX_VALUE, edge.nextSequence);
        assertFalse(edge.duplicate);
    }

    public void testDecodedPcmBudgetRejectsCompressedAudioAndCleansPartial() throws Exception {
        // Genuine encoder DTX output expands far beyond its wire size. This intentionally
        // exercises the real 32 MiB limit, not a reduced test constant or fake decoder.
        OpusEncoder encoder = new OpusEncoder(16000, 1, OpusApplication.OPUS_APPLICATION_VOIP);
        encoder.setBitrate(6000);
        encoder.setUseVBR(true);
        encoder.setUseDTX(true);
        short[] silence = new short[960];
        byte[] encoded = new byte[255];
        int size = 0;
        for (int i = 0; i < 80; i++) {
            size = encoder.encode(silence, 0, silence.length, encoded, 0, encoded.length);
        }
        assertTrue(size > 0);
        byte[] packet = Arrays.copyOf(encoded, size);
        int samples = new OpusDecoder(16000, 1).decode(packet, 0, packet.length,
                new short[1920], 0, 1920, false);
        assertEquals(silence.length, samples);
        int packetsPerRecord = (OmiStorageImporter.RECORD_SIZE - 5) / (packet.length + 1);
        assertTrue(packetsPerRecord > 0);
        long pcmPerRecord = packetsPerRecord * samples * 2L;
        int recordCount = (int) (OmiStorageImporter.MAX_PCM_BYTES / pcmPerRecord) + 1;
        assertTrue("Fixture must overflow PCM, not the wire-record bound",
                recordCount <= OmiStorageImporter.MAX_RECORDS);
        assertTrue(recordCount * pcmPerRecord > OmiStorageImporter.MAX_PCM_BYTES);
        byte[][] packets = new byte[packetsPerRecord][];
        Arrays.fill(packets, packet);
        byte[] wireRecord = record(EPOCH, packets);
        byte[] incoming = new byte[recordCount * wireRecord.length];
        for (int i = 0; i < recordCount; i++) {
            System.arraycopy(wireRecord, 0, incoming, i * wireRecord.length, wireRecord.length);
        }
        expect(IOException.class, () -> importBatch(incoming, NOT_CANCELLED));
        assertNoSessionRows();
        assertFalse(importBatch(fixture(28, EPOCH).records, NOT_CANCELLED).duplicate);
    }

    public void testEmptyPacketAreaIsNotImportedAsSilence() throws Exception {
        byte[] record = record(EPOCH, new byte[0][]);
        expect(IOException.class, () -> importBatch(record, NOT_CANCELLED));
        assertNoSessionRows();
    }

    public void testBadOpusAfterValidPrefixRejectedBeforeWriting() throws Exception {
        Fixture good = fixture(10, EPOCH);
        byte[] invalidPacket = new byte[]{3, 0}; // Code-3 packet with illegal zero frame count.
        expect(OpusException.class, () -> new OpusDecoder(16000, 1).decode(
                invalidPacket, 0, invalidPacket.length, new short[1920], 0, 1920, false));
        byte[] incoming = concat(good.records, record(EPOCH + 1, new byte[][]{invalidPacket}));
        AtomicBoolean sawPrefix = new AtomicBoolean();
        expect(IOException.class, () -> importBatch(incoming, () -> {
            try (SQLiteDatabase db = raw()) {
                if (scalar(db, "SELECT COUNT(*) FROM chunks WHERE kind='audio'") > 0) sawPrefix.set(true);
            }
            return false;
        }));
        assertFalse("Whole-batch packet validation rejects malformed tails before any durable write", sawPrefix.get());
        assertNoSessionRows();
        assertFalse(importBatch(good.records, NOT_CANCELLED).duplicate);
    }

    public void testZeroLengthsAndStaleBoundaryTailAreSkipped() throws Exception {
        Fixture fixture = fixture(11, EPOCH);
        for (boolean greater : new boolean[]{false, true}) {
            byte[] wire = new byte[OmiStorageImporter.RECORD_SIZE];
            ByteBuffer.wrap(wire).order(ByteOrder.BIG_ENDIAN).putInt((int) EPOCH);
            int offset = 4;
            for (byte[] packet : fixture.packets[0]) {
                wire[offset++] = 0; // Zero size is padding, not end-of-record or packet loss.
                wire[offset++] = (byte) packet.length;
                System.arraycopy(packet, 0, wire, offset, packet.length);
                offset += packet.length;
            }
            int boundary = wire.length - 20;
            assertTrue(offset < boundary);
            wire[boundary] = (byte) (wire.length - boundary - 1 + (greater ? 1 : 0));
            Arrays.fill(wire, boundary + 1, wire.length, (byte) 0xff);
            OmiStorageImporter.Result imported = importBatch(wire, NOT_CANCELLED);
            assertTrue(Arrays.equals(decode(fixture.packets, new boolean[1]), readAudio(imported.sessionId)));
            assertFalse("Tail/padding must not create a time gap", store.find(imported.sessionId).text.contains("Omi imported gap"));
        }
        assertEquals(2, store.list("").size());
    }

    public void testUnknownUptimeAndOutOfRangeClocksUseImportTime() throws Exception {
        long future = System.currentTimeMillis() / 1000L + 3600;
        long[] unknown = {0, 1, 1_577_836_799L, 0x80000001L, 0xffffffffL, future};
        for (int i = 0; i < unknown.length; i++) {
            Fixture fixture = fixture(12 + i, unknown[i]);
            long before = System.currentTimeMillis();
            String id = importBatch(fixture.records, NOT_CANCELLED).sessionId;
            long after = System.currentTimeMillis();
            Recordings.Session session = store.find(id);
            assertTrue("Unknown original time must use import time", session.createdAt >= before && session.createdAt <= after);
            assertTrue(session.text.contains("original time unknown"));
            assertTrue(Arrays.equals(decode(fixture.packets, new boolean[1]), readAudio(id)));
        }
    }

    public void testValidEpochBoundaryAndClockSkewKeepOriginalTime() throws Exception {
        long nearFuture = System.currentTimeMillis() / 1000L + 240;
        for (long epoch : new long[]{1_577_836_800L, EPOCH, nearFuture}) {
            Fixture fixture = fixture(18, epoch);
            String id = importBatch(fixture.records, NOT_CANCELLED).sessionId;
            assertEquals(epoch * 1000L, store.find(id).createdAt);
            assertFalse(store.find(id).text.contains("original time unknown"));
        }
    }

    public void testAnyUnknownRecordMakesOriginalStartTimeUnknown() throws Exception {
        Fixture fixture = fixture(19, EPOCH, 0x80000001L);
        long before = System.currentTimeMillis();
        String id = importBatch(fixture.records, NOT_CANCELLED).sessionId;
        long after = System.currentTimeMillis();
        Recordings.Session session = store.find(id);
        assertTrue(session.createdAt >= before && session.createdAt <= after);
        assertTrue(session.text.contains("original time unknown"));
        assertTrue(Arrays.equals(decode(fixture.packets, new boolean[]{false, true}), readAudio(id)));
        assertGapLocations(session.text, new int[]{1}, new long[]{3L * FRAME_SAMPLES * 2});
    }

    public void testGapsResetDecoderDoNotInventPcmAndSurviveRefinement() throws Exception {
        // 60ms per record: +2s is allowed; +3s, reversal, and clock-domain switch are gaps.
        Fixture fixture = fixture(20, EPOCH, EPOCH + 2, EPOCH + 5, EPOCH + 4, 0x80000010L);
        boolean[] resets = {false, false, true, true, true};
        byte[] expected = decode(fixture.packets, resets);
        assertFalse("Signal must distinguish reset from carried decoder state",
                Arrays.equals(expected, decode(fixture.packets, new boolean[resets.length])));
        String id = importBatch(fixture.records, NOT_CANCELLED).sessionId;
        Recordings.Session initial = store.find(id);
        assertTrue(Arrays.equals(expected, readAudio(id)));
        long bytesPerRecord = 3L * FRAME_SAMPLES * 2;
        assertGapLocations(initial.text, new int[]{2, 3, 4},
                new long[]{2 * bytesPerRecord, 3 * bytesPerRecord, 4 * bytesPerRecord});
        assertPending(id, expected.length);
        List<String> gaps = gaps(initial.text);
        store.commitRefinementBatch(id, 0, expected.length, "Synthetic offline transcription.");
        store.completeRefinement(id);
        reopen();
        Recordings.Session refined = store.find(id);
        assertEquals("complete", refined.transcriptState);
        assertTrue(refined.text.startsWith("Synthetic offline transcription."));
        assertEquals(initial.liveText, refined.liveText);
        assertEquals(gaps, gaps(refined.text));
        assertTrue(refined.text.contains("original time unknown"));
        ByteArrayOutputStream exported = new ByteArrayOutputStream();
        store.exportText(id, exported);
        assertEquals(refined.text, exported.toString("UTF-8"));
        assertTrue(Arrays.equals(expected, readAudio(id)));
        List<String> beforeDuplicate = ciphertextSnapshot();
        assertTrue(importBatch(fixture.records, NOT_CANCELLED).duplicate);
        assertEquals(beforeDuplicate, ciphertextSnapshot());
    }

    public void testCiphertextTamperedDuplicateIsRejectedWithoutDeletion() throws Exception {
        Fixture fixture = fixture(21, EPOCH);
        String id = importBatch(fixture.records, NOT_CANCELLED).sessionId;
        byte[] envelope = audioEnvelope(id);
        envelope[envelope.length - 1] ^= 1;
        replaceAudioEnvelope(id, envelope);
        List<String> damaged = ciphertextSnapshot();
        expect(Recordings.CorruptRecordingException.class, () -> readAudio(id));
        expect(IOException.class, () -> importBatch(fixture.records, NOT_CANCELLED));
        assertEquals("Failed verification must not delete or rewrite an existing duplicate", damaged, ciphertextSnapshot());
        assertEquals(1L, count("sessions"));
        reopen();
        expect(IOException.class, () -> importBatch(fixture.records, NOT_CANCELLED));
        assertEquals(damaged, ciphertextSnapshot());
    }

    public void testAuthenticatedWrongPcmDuplicateFailsReadbackWithoutDeletion() throws Exception {
        Fixture fixture = fixture(22, EPOCH);
        String id = importBatch(fixture.records, NOT_CANCELLED).sessionId;
        byte[] realAudio = readAudio(id);
        int firstLength;
        try (SQLiteDatabase db = raw(); Cursor cursor = db.rawQuery(
                "SELECT plain_length FROM chunks WHERE session_id=? AND kind='audio' AND sequence=0",
                new String[]{id})) {
            assertTrue(cursor.moveToFirst());
            firstLength = cursor.getInt(0);
        }
        byte[] changed = Arrays.copyOf(realAudio, firstLength);
        changed[0] ^= 1;
        replaceAudioEnvelope(id, encryptSyntheticAudio(id, changed));
        assertFalse("Valid AEAD is insufficient: decoded source must match", Arrays.equals(realAudio, readAudio(id)));
        List<String> changedRows = ciphertextSnapshot();
        expect(IOException.class, () -> importBatch(fixture.records, NOT_CANCELLED));
        assertEquals(changedRows, ciphertextSnapshot());
        assertEquals(1L, count("sessions"));
    }

    public void testManifestTamperedDuplicateIsNotSilentlyReimportedOrDeleted() throws Exception {
        Fixture fixture = fixture(23, EPOCH);
        String id = importBatch(fixture.records, NOT_CANCELLED).sessionId;
        try (SQLiteDatabase db = raw(); Cursor cursor = db.rawQuery(
                "SELECT envelope FROM sessions WHERE id=?", new String[]{id})) {
            assertTrue(cursor.moveToFirst());
            byte[] envelope = cursor.getBlob(0);
            envelope[envelope.length - 1] ^= 1;
            ContentValues values = new ContentValues();
            values.put("envelope", envelope);
            assertEquals(1, db.update("sessions", values, "id=?", new String[]{id}));
        }
        List<String> damaged = ciphertextSnapshot();
        expect(IOException.class, () -> importBatch(fixture.records, NOT_CANCELLED));
        assertEquals(damaged, ciphertextSnapshot());
        assertEquals(1L, count("sessions"));
    }

    public void testNewImportTamperedBeforeReadbackIsRemovedAndNotQueued() throws Exception {
        Fixture fixture = fixture(24, EPOCH, EPOCH + 1);
        try (SQLiteDatabase db = raw()) {
            db.execSQL("CREATE TABLE synthetic_import_tamper(count INTEGER NOT NULL)");
            db.execSQL("INSERT INTO synthetic_import_tamper VALUES(0)");
            db.execSQL("CREATE TRIGGER synthetic_import_tamper_audio AFTER INSERT ON chunks "
                    + "WHEN NEW.kind='audio' BEGIN "
                    + "UPDATE chunks SET envelope=zeroblob(length(NEW.envelope)) "
                    + "WHERE session_id=NEW.session_id AND kind=NEW.kind AND sequence=NEW.sequence; "
                    + "UPDATE synthetic_import_tamper SET count=count+1; END");
        }
        try {
            expect(Recordings.CorruptRecordingException.class, () -> importBatch(fixture.records, NOT_CANCELLED));
            try (SQLiteDatabase db = raw()) {
                assertTrue("Real committed ciphertext was altered before verification",
                        scalar(db, "SELECT count FROM synthetic_import_tamper") > 0);
            }
            assertNoSessionRows();
        } finally {
            try (SQLiteDatabase db = raw()) {
                db.execSQL("DROP TRIGGER synthetic_import_tamper_audio");
                db.execSQL("DROP TABLE synthetic_import_tamper");
            }
        }
        assertFalse(importBatch(fixture.records, NOT_CANCELLED).duplicate);
    }

    public void testActiveLiveRecordingIsProtectedUntilStopped() throws Exception {
        String live = store.create().id;
        byte[] pcm = new byte[]{1, 2, 3, 4, 5, 6};
        store.appendAudio(live, pcm, pcm.length);
        store.appendText(live, "Synthetic live capture must remain untouched.");
        List<String> before = ciphertextSnapshot();
        Fixture fixture = fixture(25, EPOCH);
        expect(IllegalStateException.class, () -> importBatch(fixture.records, NOT_CANCELLED));
        assertEquals(before, ciphertextSnapshot());
        assertEquals("recording", store.find(live).status);
        assertTrue(Arrays.equals(pcm, readAudio(live)));
        assertNull(store.refinement(live));
        store.appendAudio(live, pcm, pcm.length); // Still usable after rejected import.
        store.finish(live, "saved");
        assertFalse(importBatch(fixture.records, NOT_CANCELLED).duplicate);
        assertEquals(2, store.list("").size());
        assertEquals(pcm.length * 2L, store.find(live).bytes);
    }

    public void testImportHoldsWriterLockUntilVerifiedPublication() throws Exception {
        Fixture fixture = fixture(27, EPOCH, EPOCH + 1);
        CountDownLatch pendingReached = new CountDownLatch(1);
        CountDownLatch releaseImport = new CountDownLatch(1);
        CountDownLatch createAttempted = new CountDownLatch(1);
        AtomicBoolean pauseOnce = new AtomicBoolean();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        Future<OmiStorageImporter.Result> importing = workers.submit(() -> importBatch(fixture.records, () -> {
            long audioChunks;
            try (SQLiteDatabase db = raw()) {
                audioChunks = scalar(db, "SELECT COUNT(*) FROM chunks WHERE kind='audio'");
            }
            if (!pauseOnce.get() && audioChunks > 0 && pauseOnce.compareAndSet(false, true)) {
                pendingReached.countDown();
                try {
                    assertTrue("Import test barrier timed out", releaseImport.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException();
                }
            }
            return false;
        }));
        Future<String> live = null;
        try {
            assertTrue("Import never reached committed pending PCM", pendingReached.await(10, TimeUnit.SECONDS));
            live = workers.submit(() -> {
                createAttempted.countDown();
                return store.create().id;
            });
            assertTrue(createAttempted.await(5, TimeUnit.SECONDS));
            try {
                live.get(200, TimeUnit.MILLISECONDS);
                fail("Live creation must wait for the import writer lock");
            } catch (TimeoutException expected) {
                // A rejection/ExecutionException is not enough: the complete decode owns the lock.
            }
            releaseImport.countDown();
            OmiStorageImporter.Result result = importing.get(10, TimeUnit.SECONDS);
            String liveId = live.get(10, TimeUnit.SECONDS);
            assertEquals("imported", store.find(result.sessionId).status);
            assertPending(result.sessionId, decode(fixture.packets, new boolean[2]).length);
            assertEquals("recording", store.find(liveId).status);
            store.finish(liveId, "saved");
        } finally {
            releaseImport.countDown();
            if (!importing.isDone()) importing.cancel(true);
            if (live != null && !live.isDone()) live.cancel(true);
            workers.shutdownNow();
            assertTrue("Test workers must drain before closing the owned store", workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    public void testInterruptedPendingImportRecoversWithoutRefinementAndRetries() throws Exception {
        interruptedImport(false);
    }

    public void testImportedStatusAloneDoesNotMakePendingImportADuplicate() throws Exception {
        interruptedImport(true);
    }

    private void interruptedImport(boolean misleadingCompletedStatus) throws Exception {
        Fixture fixture = fixture(26, EPOCH, EPOCH + 1);
        byte[] expected = decode(fixture.packets, new boolean[2]);
        String id = importBatch(fixture.records, NOT_CANCELLED).sessionId;
        store.delete(id); // Obtain the real content/scoping ID without duplicating its algorithm.
        AtomicBoolean writerEntered = new AtomicBoolean();
        expect(IOException.class, () -> store.withOmiImport(id, System.currentTimeMillis(), existing -> {
            assertFalse(existing);
            writerEntered.set(true);
            store.appendAudio(id, new byte[]{7, 8, 9, 10}, 4);
            store.appendText(id, "Synthetic incomplete import prefix.");
            assertNull(store.refinement(id));
            if (misleadingCompletedStatus) store.finish(id, "imported");
            store.closeForTest(); // Initial pending manifest is durable; cleanup now cannot commit.
            throw new IOException("synthetic close interruption");
        }, NOT_CANCELLED));
        assertTrue(writerEntered.get());
        store = null;
        store = new Recordings(isolated, databaseName, alias);
        assertNotNull("Interrupted pending row must really survive close", store.find(id));
        assertEquals(4L, store.find(id).bytes);
        assertNull(store.refinement(id));
        store.recoverInterrupted();
        assertNull("Unverified import must never become a refinement job", store.refinement(id));
        assertTrue(store.pendingRefinements().isEmpty());
        store.recoverInterrupted();
        reopen();
        OmiStorageImporter.Result recovered = importBatch(fixture.records, NOT_CANCELLED);
        assertFalse("Pending manifest is retried, not trusted by status alone", recovered.duplicate);
        assertEquals(id, recovered.sessionId);
        assertImported(id, expected, EPOCH * 1000L);
        assertFalse(store.find(id).text.contains("Synthetic incomplete import prefix."));
        assertPending(id, expected.length);
        assertEquals(1, store.list("").size());
        assertTrue(importBatch(fixture.records, NOT_CANCELLED).duplicate);
    }

    private OmiStorageImporter.Result importBatch(byte[] records, BooleanSupplier cancelled) throws Exception {
        return OmiStorageImporter.importBatch(store, DEVICE, RING, START, records, cancelled);
    }

    private void assertImported(String id, byte[] expected, long createdAt) throws Exception {
        Recordings.Session session = store.find(id);
        assertNotNull(session);
        assertEquals("Imported Omi audio", session.title);
        assertEquals("imported", session.status);
        assertEquals(createdAt, session.createdAt);
        assertEquals(expected.length, session.bytes);
        assertEquals(expected.length * 1000L / (16000L * 2), session.durationMs);
        assertTrue("PCM must equal independent OpusDecoder output", Arrays.equals(expected, readAudio(id)));
    }

    private void assertPending(String id, long bytes) throws Exception {
        Recordings.Refinement job = store.refinement(id);
        assertNotNull(job);
        assertEquals("pending", job.state);
        assertEquals(0L, job.offsetBytes);
        assertEquals(bytes, job.totalBytes);
    }

    private void assertNoSessionRows() throws Exception {
        for (String table : new String[]{"sessions", "chunks", "refinements", "refinement_chunks"}) {
            assertEquals("No partial rows in " + table, 0L, count(table));
        }
        assertEquals(0L, store.totalBytes());
        assertTrue(store.pendingRefinements().isEmpty());
        // Nonce tombstones are intentionally never reclaimed, including failed imports.
    }

    private void reopen() throws Exception {
        store.closeForTest();
        store = new Recordings(isolated, databaseName, alias);
    }

    private byte[] readAudio(String id) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        store.forEachPcm(id, output::write);
        return output.toByteArray();
    }

    private SQLiteDatabase raw() {
        return SQLiteDatabase.openDatabase(isolated.getDatabasePath(databaseName).getPath(),
                null, SQLiteDatabase.OPEN_READWRITE);
    }

    private long count(String table) {
        try (SQLiteDatabase db = raw()) { return scalar(db, "SELECT COUNT(*) FROM " + table); }
    }

    private static long scalar(SQLiteDatabase db, String query) {
        try (Cursor cursor = db.rawQuery(query, null)) {
            assertTrue(cursor.moveToFirst());
            return cursor.getLong(0);
        }
    }

    /** Exact encrypted originals/derivatives. Nonce tombstones excluded: cleanup must keep them. */
    private List<String> ciphertextSnapshot() {
        String[] queries = {
                "SELECT id,hex(envelope) FROM sessions ORDER BY id",
                "SELECT session_id,kind,sequence,plain_length,hex(envelope) FROM chunks ORDER BY session_id,kind,sequence",
                "SELECT session_id,hex(envelope) FROM refinements ORDER BY session_id",
                "SELECT session_id,sequence,plain_length,hex(envelope) FROM refinement_chunks ORDER BY session_id,sequence"
        };
        List<String> result = new ArrayList<>();
        try (SQLiteDatabase db = raw()) {
            for (int table = 0; table < queries.length; table++) {
                try (Cursor cursor = db.rawQuery(queries[table], null)) {
                    while (cursor.moveToNext()) {
                        StringBuilder row = new StringBuilder(Integer.toString(table));
                        for (int column = 0; column < cursor.getColumnCount(); column++) {
                            row.append('|').append(cursor.getString(column));
                        }
                        result.add(row.toString());
                    }
                }
            }
        }
        return result;
    }

    private byte[] audioEnvelope(String id) {
        try (SQLiteDatabase db = raw(); Cursor cursor = db.rawQuery(
                "SELECT envelope FROM chunks WHERE session_id=? AND kind='audio' AND sequence=0",
                new String[]{id})) {
            assertTrue(cursor.moveToFirst());
            return cursor.getBlob(0);
        }
    }

    private void replaceAudioEnvelope(String id, byte[] envelope) {
        try (SQLiteDatabase db = raw()) {
            ContentValues values = new ContentValues();
            values.put("envelope", envelope);
            assertEquals(1, db.update("chunks", values,
                    "session_id=? AND kind='audio' AND sequence=0", new String[]{id}));
        }
    }

    /** Authenticate a deliberately wrong same-length synthetic PCM chunk with this test's key.
     * This checks content readback, independently of the separate AEAD bit-flip tests. */
    private byte[] encryptSyntheticAudio(String id, byte[] plaintext) throws Exception {
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        SecretKey key = (SecretKey) keys.getKey(alias, null);
        assertNotNull(key);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        ByteArrayOutputStream aad = new ByteArrayOutputStream();
        try (DataOutputStream fields = new DataOutputStream(aad)) {
            fields.writeUTF("NotTheOmiAIApp/recordings/v1/PCM16LE/16000/mono");
            fields.writeUTF(id);
            fields.writeUTF("audio");
            fields.writeLong(0);
        }
        cipher.updateAAD(aad.toByteArray());
        byte[] encrypted = cipher.doFinal(plaintext);
        byte[] nonce = cipher.getIV();
        assertEquals(12, nonce.length);
        try (SQLiteDatabase db = raw()) {
            ContentValues reserved = new ContentValues();
            reserved.put("nonce", nonce);
            db.insertOrThrow("nonces", null, reserved);
        }
        return concat(nonce, encrypted);
    }

    private static List<String> gaps(String text) {
        List<String> result = new ArrayList<>();
        Matcher matcher = GAP.matcher(text);
        while (matcher.find()) result.add(matcher.group());
        return result;
    }

    private static void assertGapLocations(String text, int[] records, long[] offsets) {
        List<String> annotations = gaps(text);
        assertEquals(records.length, annotations.size());
        for (int i = 0; i < records.length; i++) {
            String annotation = annotations.get(i);
            assertTrue("Gap must identify wire record index: " + annotation,
                    Pattern.compile("(?i)record[^0-9\\]]*" + records[i] + "\\b").matcher(annotation).find());
            long millis = offsets[i] * 1000 / (Recordings.SAMPLE_RATE * 2L);
            assertTrue("Gap must identify the decoded PCM time in milliseconds: " + annotation,
                    Pattern.compile("(?i)pcm[^0-9\\]]*" + millis + "\\s+ms\\b").matcher(annotation).find());
        }
    }

    private interface Throwing { void run() throws Exception; }

    private static void expect(Class<? extends Exception> type, Throwing operation) throws Exception {
        try { operation.run(); }
        catch (Exception failure) {
            if (!type.isInstance(failure)) throw failure;
            return;
        }
        fail("Expected " + type.getSimpleName());
    }

    private static final class Fixture {
        final byte[] records;
        final byte[][][] packets;
        Fixture(byte[] records, byte[][][] packets) { this.records = records; this.packets = packets; }
    }

    private static Fixture fixture(int seed, long... timestamps) throws Exception {
        OpusEncoder encoder = new OpusEncoder(16000, 1, OpusApplication.OPUS_APPLICATION_AUDIO);
        encoder.setBitrate(16000);
        encoder.setUseVBR(false);
        encoder.setUseDTX(false);
        byte[][][] groups = new byte[timestamps.length][3][];
        ByteArrayOutputStream records = new ByteArrayOutputStream();
        int frame = 0;
        for (int record = 0; record < timestamps.length; record++) {
            for (int packet = 0; packet < groups[record].length; packet++, frame++) {
                short[] samples = new short[FRAME_SAMPLES];
                for (int i = 0; i < samples.length; i++) {
                    long sample = (long) frame * FRAME_SAMPLES + i;
                    samples[i] = (short) (11000 * Math.sin(2 * Math.PI * (180 + seed * 13) * sample / 16000.0)
                            + 2500 * Math.sin(2 * Math.PI * 67 * sample / 16000.0));
                }
                byte[] packetBytes = new byte[255];
                int length = encoder.encode(samples, 0, samples.length, packetBytes, 0, packetBytes.length);
                assertTrue(length > 0 && length <= 255);
                groups[record][packet] = Arrays.copyOf(packetBytes, length);
            }
            records.write(record(timestamps[record], groups[record]));
        }
        return new Fixture(records.toByteArray(), groups);
    }

    private static byte[] record(long timestamp, byte[][] packets) {
        byte[] wire = new byte[OmiStorageImporter.RECORD_SIZE];
        ByteBuffer.wrap(wire).order(ByteOrder.BIG_ENDIAN).putInt((int) timestamp);
        int offset = 4;
        for (byte[] packet : packets) {
            assertTrue(packet.length > 0 && packet.length <= 255);
            assertTrue("Leave a valid firmware size boundary", offset + 1 + packet.length < wire.length);
            wire[offset++] = (byte) packet.length;
            System.arraycopy(packet, 0, wire, offset, packet.length);
            offset += packet.length;
        }
        return wire;
    }

    /** Never reads timestamp/length bytes from the importer wire buffer. Reset decisions are
     * supplied explicitly by each scenario, rather than copied from production gap logic. */
    private static byte[] decode(byte[][][] groups, boolean[] reset) throws Exception {
        assertEquals(groups.length, reset.length);
        OpusDecoder decoder = new OpusDecoder(16000, 1);
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        for (int record = 0; record < groups.length; record++) {
            if (reset[record]) decoder = new OpusDecoder(16000, 1);
            for (byte[] packet : groups[record]) {
                short[] samples = new short[1920];
                int length = decoder.decode(packet, 0, packet.length, samples, 0, samples.length, false);
                assertEquals(FRAME_SAMPLES, length);
                for (int i = 0; i < length; i++) {
                    pcm.write(samples[i] & 0xff);
                    pcm.write((samples[i] >>> 8) & 0xff);
                }
            }
        }
        return pcm.toByteArray();
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static final class GuardedContext extends ContextWrapper {
        private final String allowed;
        int rejectedPaths;
        GuardedContext(Context base, String allowed) { super(base); this.allowed = allowed; }
        private void check(String name) {
            if (!allowed.equals(name)) {
                rejectedPaths++;
                throw new AssertionError("Non-test database rejected");
            }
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

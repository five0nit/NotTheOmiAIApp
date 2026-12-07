package app.nottheomi.ai;

import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.test.AndroidTestCase;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Real provider pipes and isolated encrypted synthetic recordings; never opens the user store. */
@SuppressWarnings("deprecation")
public final class TranscriptEmailTest extends AndroidTestCase {
    private Recordings store;
    private TranscriptShareProvider provider;
    private String databaseName, alias;
    private final List<Uri> issued = new ArrayList<>();

    @Override protected void setUp() throws Exception {
        super.setUp();
        String suffix = UUID.randomUUID().toString();
        databaseName = "transcript-email-test-" + suffix + ".db";
        alias = "app.nottheomi.ai.email-test." + suffix;
        store = new Recordings(getContext(), databaseName, alias);
        provider = new TranscriptShareProvider();
        ProviderInfo info = new ProviderInfo();
        info.authority = getContext().getPackageName() + ".transcript-share";
        info.exported = false;
        info.grantUriPermissions = true;
        provider.attachInfo(getContext(), info);
    }

    @Override protected void tearDown() throws Exception {
        try {
            for (Uri uri : issued) TranscriptShareProvider.revoke(uri);
            if (store != null) store.closeForTest();
            getContext().deleteDatabase(databaseName);
            KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
            keys.load(null);
            keys.deleteEntry(alias);
        } finally { super.tearDown(); }
    }

    public void testMimeNameKnownSizeAndUnguesseableTokens() throws Exception {
        String id = recording("Synthetic private transcript");
        Uri first = issue(id, false, TranscriptShareProvider.LIFETIME_MILLIS);
        Uri second = issue(id, false, TranscriptShareProvider.LIFETIME_MILLIS);
        assertFalse(first.equals(second));
        assertFalse(first.toString().contains(id));
        assertFalse(first.toString().contains("Synthetic"));
        assertTrue(first.getPathSegments().get(1).matches("[A-Za-z0-9_-]{43}"));
        assertEquals("text/plain", provider.getType(first));
        try (Cursor cursor = provider.query(first, null, null, null, null)) {
            assertTrue(cursor.moveToFirst());
            assertEquals("transcript.txt", cursor.getString(cursor.getColumnIndexOrThrow(
                    OpenableColumns.DISPLAY_NAME)));
            assertEquals("Synthetic private transcript".getBytes(StandardCharsets.UTF_8).length,
                    cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)));
            assertEquals(1, cursor.getCount());
        }
    }

    public void testPipeStreamsLongUnicodeTranscriptWithoutIntentBody() throws Exception {
        String id = store.create().id;
        char[] chars = new char[256 * 1024];
        Arrays.fill(chars, 'x');
        String chunk = new String(chars) + " café 東京 🧪";
        StringBuilder expected = new StringBuilder();
        for (int i = 0; i < 9; i++) {
            store.appendText(id, chunk);
            if (i != 0) expected.append('\n');
            expected.append(chunk);
        }
        store.finish(id, "saved");
        Uri uri = issue(id, false, TranscriptShareProvider.LIFETIME_MILLIS);
        assertEquals(expected.toString(), read(uri));
        // Repeated opens are needed by email clients that probe before copying an attachment.
        assertEquals(expected.toString(), read(uri));
        Intent send = TranscriptEmail.attachmentIntent(
                new ComponentName("synthetic.email", "synthetic.email.Compose"), uri, "Synthetic title");
        assertEquals(Intent.ACTION_SEND, send.getAction());
        assertEquals("text/plain", send.getType());
        assertEquals(uri, send.getParcelableExtra(Intent.EXTRA_STREAM));
        assertEquals(uri, send.getClipData().getItemAt(0).getUri());
        assertEquals(1, send.getClipData().getDescription().getMimeTypeCount());
        assertEquals("text/plain", send.getClipData().getDescription().getMimeType(0));
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.getFlags());
        assertEquals("Transcript attached.", send.getStringExtra(Intent.EXTRA_TEXT));
        assertEquals("synthetic.email", send.getComponent().getPackageName());
        assertNull(send.getStringArrayExtra(Intent.EXTRA_EMAIL));
    }

    public void testDefaultCurrentTranscriptAndExplicitLabeledCopy() throws Exception {
        String id = store.create().id;
        store.appendAudio(id, new byte[320], 320);
        store.appendText(id, "Synthetic original");
        store.finish(id, "saved");
        store.commitRefinementBatch(id, 0, 320, "Synthetic refined text");
        store.completeRefinement(id);
        store.saveSpeakerText(id, "Speaker 1: Synthetic labeled text");
        assertEquals("Synthetic refined text", read(issue(id, false,
                TranscriptShareProvider.LIFETIME_MILLIS)));
        Uri labeled = issue(id, true, TranscriptShareProvider.LIFETIME_MILLIS);
        assertEquals("Speaker 1: Synthetic labeled text", read(labeled));
        try (Cursor cursor = provider.query(labeled, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            assertTrue(cursor.moveToFirst());
            assertEquals("transcript-speakers.txt", cursor.getString(0));
        }
    }

    public void testReadOnlyAndExactTokenPaths() throws Exception {
        Uri uri = issue(recording("Synthetic only"), false, TranscriptShareProvider.LIFETIME_MILLIS);
        for (String mode : new String[]{"w", "wt", "wa", "rw", "rwt", "", "R"}) {
            try { provider.openFile(uri, mode); fail("Accepted write/invalid mode"); }
            catch (FileNotFoundException expected) { }
        }
        for (Uri invalid : new Uri[]{uri.buildUpon().appendQueryParameter("extra", "1").build(),
                uri.buildUpon().fragment("x").build(), uri.buildUpon().appendPath("other").build(),
                uri.buildUpon().authority("invalid.example").build(),
                uri.buildUpon().path("/t/not-a-valid-token/transcript.txt").build()}) {
            try { provider.openFile(invalid, "r"); fail("Accepted altered token URI"); }
            catch (FileNotFoundException expected) { }
        }
        try { provider.insert(uri, new ContentValues()); fail("Insert allowed"); }
        catch (UnsupportedOperationException expected) { }
        try { provider.update(uri, new ContentValues(), null, null); fail("Update allowed"); }
        catch (UnsupportedOperationException expected) { }
        try { provider.delete(uri, null, null); fail("Delete allowed"); }
        catch (UnsupportedOperationException expected) { }
    }

    public void testExpiryRevocationAndDeletedRecordingFailClosed() throws Exception {
        String id = recording("Synthetic expiry");
        Uri expiring = issue(id, false, 50);
        SystemClock.sleep(100);
        assertUnavailable(expiring);
        Uri revoked = issue(id, false, TranscriptShareProvider.LIFETIME_MILLIS);
        TranscriptShareProvider.revoke(revoked);
        assertUnavailable(revoked);
        Uri deleted = issue(id, false, TranscriptShareProvider.LIFETIME_MILLIS);
        store.delete(id);
        assertUnavailable(deleted);
    }

    public void testMissingLabeledCopyFailsBeforeIssuanceWithoutFallback() throws Exception {
        try {
            issue(recording("Synthetic original must not replace a missing labeled copy"),
                    true, TranscriptShareProvider.LIFETIME_MILLIS);
            fail("Missing labeled copy silently succeeded");
        } catch (java.io.IOException expected) { }
    }

    public void testProviderRecreationKeepsGrantButCancelledGrantCannotReappear() throws Exception {
        Uri uri = issue(recording("Synthetic rotation"), false, TranscriptShareProvider.LIFETIME_MILLIS);
        TranscriptShareProvider recreated = new TranscriptShareProvider();
        ProviderInfo info = new ProviderInfo();
        info.authority = getContext().getPackageName() + ".transcript-share";
        recreated.attachInfo(getContext(), info);
        provider = recreated;
        assertEquals("Synthetic rotation", read(uri));
        TranscriptShareProvider.revoke(uri);
        assertUnavailable(uri);
        assertNull(provider.getType(uri));
    }

    public void testLiveGrantCountIsBoundedWithoutEvictingExistingDrafts() throws Exception {
        String id = recording("Synthetic bounded grants");
        Uri first = issue(id, false, TranscriptShareProvider.LIFETIME_MILLIS);
        for (int i = 1; i < 16; i++) issue(id, false, TranscriptShareProvider.LIFETIME_MILLIS);
        try { issue(id, false, TranscriptShareProvider.LIFETIME_MILLIS); fail("Unbounded grants"); }
        catch (IllegalStateException expected) { }
        assertEquals("Synthetic bounded grants", read(first));
    }

    public void testPreCancelledOpenAndManifestProtection() throws Exception {
        Uri uri = issue(recording("Synthetic cancellation"), false,
                TranscriptShareProvider.LIFETIME_MILLIS);
        CancellationSignal signal = new CancellationSignal();
        signal.cancel();
        try { provider.openFile(uri, "r", signal); fail("Ignored cancellation"); }
        catch (OperationCanceledException expected) { }
        ProviderInfo declared = getContext().getPackageManager().resolveContentProvider(
                getContext().getPackageName() + ".transcript-share", 0);
        assertNotNull(declared);
        assertFalse(declared.exported);
        assertTrue(declared.grantUriPermissions);
        assertTrue(TranscriptShareProvider.isExpired(100, 100));
        assertTrue(TranscriptShareProvider.isExpired(100, 101));
        assertFalse(TranscriptShareProvider.isExpired(100, 99));
    }

    public void testImmutableOriginalAfterRefinementAndDuplicateSizeProjection() throws Exception {
        String original = "Synthetic immutable café 東京 🧪";
        String id = store.create().id;
        store.appendAudio(id, new byte[320], 320);
        store.appendText(id, original);
        store.finish(id, "saved");
        Uri uri = issue(id, false, TranscriptShareProvider.LIFETIME_MILLIS);
        long size = original.getBytes(StandardCharsets.UTF_8).length;
        try (Cursor cursor = provider.query(uri, new String[]{OpenableColumns.SIZE,
                "unknown-column", OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            assertTrue(cursor.moveToFirst());
            assertEquals(size, cursor.getLong(0));
            assertTrue(cursor.isNull(1));
            assertEquals("transcript.txt", cursor.getString(2));
            assertEquals(size, cursor.getLong(3));
        }
        store.commitRefinementBatch(id, 0, 320, "Synthetic changed selected transcript");
        store.completeRefinement(id);
        ByteArrayOutputStream selected = new ByteArrayOutputStream();
        store.exportText(id, selected);
        assertEquals("Synthetic changed selected transcript", selected.toString("UTF-8"));
        assertEquals(original, read(uri));
        assertEquals(original, read(uri));
        try (Cursor cursor = provider.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            assertTrue(cursor.moveToFirst());
            assertEquals(size, cursor.getLong(0));
        }
    }

    public void testImmutableLabeledCopyAfterLabelMutation() throws Exception {
        String id = recording("Synthetic original");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 12000; i++) text.append("Speaker 1: Synthetic café 東京 🧪\n");
        String original = text.toString();
        store.saveSpeakerText(id, original);
        Uri uri = issue(id, true, TranscriptShareProvider.LIFETIME_MILLIS);
        try (Cursor cursor = provider.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            assertTrue(cursor.moveToFirst());
            assertEquals(original.getBytes(StandardCharsets.UTF_8).length, cursor.getLong(0));
        }
        store.saveSpeakerText(id, "Speaker 2: Synthetic replacement");
        assertEquals(original, read(uri));
        assertEquals(original, read(uri));
    }

    public void testSavedReaderExcludesDeletionOutsideLockAndReleasesWhenActionThrows() throws Exception {
        String id = recording("Synthetic direct reader lease");
        java.util.concurrent.ExecutorService other = java.util.concurrent.Executors.newSingleThreadExecutor();
        java.io.IOException marker = new java.io.IOException("synthetic action failure");
        try {
            try {
                store.withSavedReader(id, () -> {
                    // A concurrent operation must finish while action is running: no store lock
                    // is held by the callback. Its delete must still be denied by the reader lease.
                    assertTrue(other.submit(() -> {
                        try { store.delete(id); return false; }
                        catch (IllegalStateException excluded) { return true; }
                    }).get(5, java.util.concurrent.TimeUnit.SECONDS));
                    throw marker;
                });
                fail("Action failure ignored");
            } catch (java.io.IOException expected) { assertSame(marker, expected); }
            store.delete(id); // The exceptional callback must have released the reader lease.
            assertNull(store.libraryPreview(id));
        } finally {
            other.shutdownNow();
            assertTrue(other.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    public void testSavedReaderRejectsActiveAndReleasesLease() throws Exception {
        String id = store.create().id;
        try {
            store.withSavedReader(id, () -> fail("Active recording reached saved-reader action"));
            fail("Active recording accepted");
        } catch (IllegalStateException expected) { }
        store.finish(id, "saved");
        store.withSavedReader(id, () -> {
            try { store.delete(id); fail("Deletion accepted during callback"); }
            catch (IllegalStateException excluded) { }
        });
        store.delete(id); // Both rejection and successful callback release their lease.
        assertNull(store.libraryPreview(id));
    }

    private String recording(String text) throws Exception {
        String id = store.create().id;
        store.appendText(id, text);
        store.finish(id, "saved");
        return id;
    }

    private Uri issue(String id, boolean labeled, long lifetime) throws Exception {
        Uri uri = TranscriptShareProvider.issue(getContext(), store, id, labeled, lifetime);
        issued.add(uri);
        return uri;
    }

    private String read(Uri uri) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(provider.openFile(uri, "r"))) {
            byte[] buffer = new byte[16384];
            for (int n; (n = input.read(buffer)) != -1;) bytes.write(buffer, 0, n);
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private void assertUnavailable(Uri uri) throws Exception {
        try { provider.openFile(uri, "r"); fail("Unavailable attachment was readable"); }
        catch (FileNotFoundException expected) { }
    }
}

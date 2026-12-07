package app.nottheomi.ai;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;

import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** One fresh JVM per scenario: provider static state is never reset or replaced. */
public final class ProviderHostTest {
    private static final long WAIT_MS = 5000;
    private static final String ID = "synthetic-recording";
    private static final String ERROR = TranscriptAttachmentSnapshot.UNAVAILABLE;
    private static int assertions;
    private static Context context;
    private static TranscriptShareProvider provider;
    private static Recordings store;
    private static final List<Uri> issued = new ArrayList<>();
    private static final List<ParcelFileDescriptor> opened = new ArrayList<>();

    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) throw new AssertionError(message);
    }
    private static void equal(Object expected, Object actual, String message) {
        check(Objects.equals(expected, actual), message + ": expected=" + expected + ", actual=" + actual);
    }
    private static <T extends Throwable> T expect(Class<T> type, Checked action) throws Exception {
        assertions++;
        try { action.run(); }
        catch (Throwable failure) {
            if (type.isInstance(failure)) return type.cast(failure);
            throw new AssertionError("Expected " + type.getSimpleName() + ", got " + failure, failure);
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }
    private static void await(BooleanSupplier condition, String message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(2);
        check(condition.getAsBoolean(), message);
    }
    private static ThreadPoolExecutor writers() throws Exception {
        Field field = TranscriptShareProvider.class.getDeclaredField("WRITERS");
        field.setAccessible(true);
        return (ThreadPoolExecutor) field.get(null);
    }
    private static void idle() throws Exception {
        ThreadPoolExecutor executor = writers();
        await(() -> executor.getActiveCount() == 0 && store.leases.get() == 0, "writers and leases drain");
        equal(0, ParcelFileDescriptor.liveWriters.get(), "all write descriptors closed");
    }
    private static Uri issue(boolean labeled) throws Exception { return issue(labeled, TranscriptShareProvider.LIFETIME_MILLIS); }
    private static Uri issue(boolean labeled, long lifetime) throws Exception {
        Uri uri = TranscriptShareProvider.issue(context, store, ID, labeled, lifetime);
        issued.add(uri);
        return uri;
    }
    private static ParcelFileDescriptor open(Uri uri, CancellationSignal cancellation) throws Exception {
        ParcelFileDescriptor pipe = provider.openFile(uri, "r", cancellation);
        opened.add(pipe);
        return pipe;
    }
    private static byte[] read(Uri uri) throws Exception {
        ParcelFileDescriptor pipe = open(uri, null);
        try { return pipe.hostReadAll(WAIT_MS); }
        catch (IOException failure) {
            throw new AssertionError("Expected complete snapshot read; audioPayloadReads=" + store.audioPayloadReads.get(), failure);
        } finally { pipe.close(); idle(); }
    }
    private static void pipeFailure(ParcelFileDescriptor pipe) throws Exception {
        IOException failure = expect(IOException.class, () -> pipe.hostReadAll(WAIT_MS));
        equal(ERROR, failure.getMessage(), "reliable pipe carries fixed failure, not EOF/private details");
        pipe.close();
        idle();
    }
    private static long size(Uri uri) {
        try (Cursor cursor = provider.query(uri, null, null, null, null)) {
            check(cursor.moveToFirst(), "metadata row exists");
            equal(1, cursor.getCount(), "single metadata row");
            check(!cursor.isNull(1), "SIZE must be known, not null");
            return cursor.getLong(1);
        }
    }
    private static List<Path> cacheFiles() throws IOException {
        try (var paths = Files.list(context.getCacheDir().toPath().resolve("transcript-attachments"))) {
            return paths.sorted().toList();
        }
    }
    private static void leasesBalanced() {
        equal(0, store.leases.get(), "no remaining source lease");
        equal(store.acquired.get(), store.released.get(), "every acquired source lease released");
        equal(0, store.audioPayloadReads.get(), "no audio payload read");
    }

    private static void immutableMetadata() throws Exception {
        store.text = "immutable UTF-8 café 🦊 漢字\n".repeat(5000);
        byte[] original = store.text.getBytes(StandardCharsets.UTF_8);
        Uri uri = issue(false);
        equal(1, store.textExports.get(), "exactly one selected export during preparation");
        equal(0, store.labeledExports.get(), "no labeled fallback/export");
        equal("text/plain", provider.getType(uri), "provider MIME");
        equal((long) original.length, size(uri), "SIZE is sealed UTF-8 bytes");
        String[] projection = {OpenableColumns.SIZE, "unknown", OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE, OpenableColumns.DISPLAY_NAME, "_data"};
        try (Cursor cursor = provider.query(uri, projection, null, null, null)) {
            check(cursor.moveToFirst(), "projected row");
            check(Arrays.equals(projection, cursor.getColumnNames()), "projection order and duplicates retained");
            equal(6, cursor.getColumnCount(), "unknown columns retained");
            equal((long) original.length, cursor.getLong(0), "first SIZE");
            equal((long) original.length, cursor.getLong(3), "duplicate SIZE");
            equal("transcript.txt", cursor.getString(2), "filename");
            equal("transcript.txt", cursor.getString(4), "duplicate filename");
            check(cursor.isNull(1) && cursor.isNull(5), "unknown and _data columns null");
        }
        try (Cursor empty = provider.query(uri, new String[0], null, null, null)) {
            equal(0, empty.getColumnCount(), "empty projection preserved");
            equal(1, empty.getCount(), "empty projection has one row");
        }
        List<Path> files = cacheFiles();
        equal(1, files.size(), "one cache artifact");
        check(files.get(0).getFileName().toString().matches("share-.*\\.enc"), "ciphertext-only cache name");
        byte[] encrypted = Files.readAllBytes(files.get(0));
        check(!new String(encrypted, StandardCharsets.ISO_8859_1).contains("immutable UTF-8"), "known plaintext absent from cache bytes");
        check(encrypted.length > original.length, "authenticated tags retained on disk");
        store.text = "changed source after SIZE query";
        store.labeled = "changed labeled derivative";
        equal((long) original.length, size(uri), "SIZE unchanged after source mutation");
        check(Arrays.equals(original, read(uri)), "read after source mutation returns original snapshot");
        check(Arrays.equals(original, read(uri)), "repeat read returns identical snapshot");
        equal(1, store.textExports.get(), "query and reads do not re-export mutable text");
        equal(2, store.savedReaders.get(), "each read enters direct saved reader lease");
        equal(0, store.wavExports.get(), "lease never exports audio");
        leasesBalanced();
    }

    private static void labeledSelection() throws Exception {
        store.text = "current selected text";
        store.labeled = "Alice: distinct labeled 🦊\n";
        Uri uri = issue(true);
        equal(0, store.textExports.get(), "labeled never exports current text");
        equal(1, store.labeledExports.get(), "one explicit labeled export");
        equal((long) store.labeled.getBytes(StandardCharsets.UTF_8).length, size(uri), "labeled UTF-8 SIZE");
        try (Cursor cursor = provider.query(uri, null, null, null, null)) {
            cursor.moveToFirst();
            equal("transcript-speakers.txt", cursor.getString(0), "labeled name");
        }
        String original = store.labeled;
        store.labeled = "mutated";
        equal(original, new String(read(uri), StandardCharsets.UTF_8), "labeled snapshot immutable");
        store.labeled = null;
        equal(ERROR, expect(IOException.class, () -> issue(true)).getMessage(), "missing labeled copy fails closed");
        equal(0, store.textExports.get(), "missing label never falls back");
        equal(1, cacheFiles().size(), "failed labeled preparation leaves no artifact");
        leasesBalanced();
    }

    private static void deletedQuery() throws Exception {
        Uri uri = issue(false);
        check(store.tryDelete(), "source can delete after preparation");
        equal(ERROR, expect(IllegalArgumentException.class, () -> size(uri)).getMessage(), "deleted query failure");
        check(!TranscriptShareProvider.available(uri), "deleted query revokes token");
        check(context.revoked.contains(uri), "platform grant revocation requested");
        equal(0, cacheFiles().size(), "deleted query discards encrypted snapshot");
        expect(FileNotFoundException.class, () -> provider.openFile(uri, "r"));
        leasesBalanced();
    }
    private static void deletedOpen() throws Exception {
        Uri uri = issue(false);
        size(uri);
        check(store.tryDelete(), "delete after successful query");
        equal(ERROR, expect(FileNotFoundException.class, () -> provider.openFile(uri, "r")).getMessage(), "deleted open failure");
        equal(0, store.wavExports.get(), "deleted open fails before writer submission");
        check(!TranscriptShareProvider.available(uri), "deleted open revokes token");
        equal(0, cacheFiles().size(), "deleted open removes encrypted snapshot");
        leasesBalanced();
    }

    private static void permissionsAndTampering() throws Exception {
        Uri uri = issue(false);
        for (String mode : new String[]{"w", "rw", "rwt", "wa", "wt", "", "R"}) {
            expect(FileNotFoundException.class, () -> provider.openFile(uri, mode));
        }
        expect(FileNotFoundException.class, () -> provider.openFile(uri, null));
        expect(UnsupportedOperationException.class, () -> provider.insert(uri, null));
        expect(UnsupportedOperationException.class, () -> provider.update(uri, null, null, null));
        expect(UnsupportedOperationException.class, () -> provider.delete(uri, null, null));
        Binder.callingUid = 20002;
        expect(SecurityException.class, () -> provider.getType(uri));
        expect(SecurityException.class, () -> size(uri));
        expect(SecurityException.class, () -> provider.openFile(uri, "r"));
        context.reads.add(uri);
        equal("text/plain", provider.getType(uri), "explicit external read grant permits MIME");
        equal(store.text, new String(read(uri), StandardCharsets.UTF_8), "explicit external read grant permits stream");
        String value = uri.toString();
        List<String> tampered = List.of(value + "?x=1", value + "#fragment", value + "/extra",
                value.replace("transcript.txt", "transcript-speakers.txt"),
                value.replace(".transcript-share", ".transcript-share.evil"),
                value.replace("content:", "file:"), value.replace("/t/", "/t%2F"),
                value.substring(0, value.lastIndexOf('/')), value.replace("/t/", "/t/not-the-token"));
        for (String changed : tampered) {
            Uri other = Uri.parse(changed);
            context.reads.add(other); // Prove map identity rejects even a separately granted URI.
            check(!TranscriptShareProvider.available(other), "tampered token unavailable");
            equal(null, provider.getType(other), "tampered MIME denied");
            expect(IllegalArgumentException.class, () -> size(other));
            expect(FileNotFoundException.class, () -> provider.openFile(other, "r"));
        }
        check(TranscriptShareProvider.available(uri), "tampering does not revoke the real token");
        equal(1, store.textExports.get(), "tampering causes no source export");
        leasesBalanced();
    }

    private static void expiryBoundary() throws Exception {
        Uri uri = issue(false, 60_000);
        SystemClock.advance(59_999);
        check(TranscriptShareProvider.available(uri), "available just before monotonic deadline");
        equal("text/plain", provider.getType(uri), "MIME before deadline");
        SystemClock.advance(1);
        check(!TranscriptShareProvider.available(uri), "expired exactly at deadline");
        equal(null, provider.getType(uri), "expired MIME null");
        expect(IllegalArgumentException.class, () -> size(uri));
        expect(FileNotFoundException.class, () -> provider.openFile(uri, "r"));
        check(context.revoked.contains(uri), "expiry requests platform revocation");
        equal(0, cacheFiles().size(), "expiry removes encrypted cache");
    }
    private static void scheduledExpiry() throws Exception {
        Uri uri = issue(false, 150);
        await(() -> context.revoked.contains(uri), "real expiry executor runs without further provider access");
        check(!TranscriptShareProvider.available(uri), "scheduled expiration removes token");
        equal(0, cacheFiles().size(), "scheduled expiration removes snapshot");
    }

    private static ParcelFileDescriptor blocked(Uri uri, CancellationSignal cancellation) throws Exception {
        Os.backpressure = true;
        ParcelFileDescriptor pipe = open(uri, cancellation);
        await(() -> Os.eagain.get() > 0 && Os.polls.get() > 0, "production Os.write reaches injected EAGAIN and bounded poll");
        equal(1, store.leases.get(), "lease held throughout blocked snapshot delivery");
        check(!store.tryDelete(), "source deletion excluded during stream");
        equal(0, store.audioPayloadReads.get(), "no audio reads while snapshot delivery is blocked");
        return pipe;
    }
    private static void revokeBackpressure() throws Exception {
        Uri uri = issue(false);
        ParcelFileDescriptor pipe = blocked(uri, null);
        TranscriptShareProvider.revoke(uri);
        pipeFailure(pipe);
        equal(0, pipe.hostBytesWritten(), "EAGAIN never emits plaintext");
        equal(0, cacheFiles().size(), "revocation deletes ciphertext");
        check(context.revoked.contains(uri), "read permission revoked");
        check(!TranscriptShareProvider.available(uri), "revoked token unavailable");
        check(store.tryDelete(), "revocation releases source deletion exclusion");
        leasesBalanced();
    }
    private static void cancelBackpressure() throws Exception {
        Uri uri = issue(false);
        CancellationSignal cancellation = new CancellationSignal();
        ParcelFileDescriptor pipe = blocked(uri, cancellation);
        check(cancellation.hostHasListener(), "cancel listener installed");
        cancellation.cancel();
        pipeFailure(pipe);
        check(!cancellation.hostHasListener(), "cancel listener detached after termination");
        check(TranscriptShareProvider.available(uri), "per-open cancellation preserves attachment for another open");
        Os.backpressure = false;
        equal(store.text, new String(read(uri), StandardCharsets.UTF_8), "fresh open succeeds after canceled writer");
        leasesBalanced();
    }
    private static void expiryBackpressure() throws Exception {
        Uri uri = issue(false);
        ParcelFileDescriptor pipe = blocked(uri, null);
        SystemClock.advance(TranscriptShareProvider.LIFETIME_MILLIS);
        pipeFailure(pipe);
        check(!TranscriptShareProvider.available(uri), "blocked writer notices monotonic expiry");
        check(context.revoked.contains(uri), "blocked expiry requests revocation");
        leasesBalanced();
    }
    private static void cancelBeforeOpen() throws Exception {
        Uri uri = issue(false);
        CancellationSignal cancellation = new CancellationSignal();
        cancellation.cancel();
        expect(OperationCanceledException.class, () -> provider.openFile(uri, "r", cancellation));
        equal(0, store.wavExports.get(), "already canceled open never acquires a stream lease");
        equal(0, ParcelFileDescriptor.liveReaders.get(), "already canceled open creates no descriptors");
        check(!cancellation.hostHasListener(), "no listener on already canceled open");
    }

    private static void pipeFlags() throws Exception {
        Uri uri = issue(false);
        for (int flags : new int[]{OsConstants.O_WRONLY, OsConstants.O_WRONLY | OsConstants.O_APPEND,
                OsConstants.O_WRONLY | OsConstants.O_APPEND | OsConstants.O_NONBLOCK}) {
            ParcelFileDescriptor.hostInitialFlags = flags;
            Function.calls.clear();
            equal(store.text, new String(read(uri), StandardCharsets.UTF_8), "flag setup retains exact snapshot bytes");
            equal(2, Function.calls.size(), "F_GETFL then F_SETFL execute through libc bridge");
            int[] get = Function.calls.get(0), set = Function.calls.get(1);
            equal(OsConstants.F_GETFL, get[1], "read existing flags first");
            equal(0, get[2], "unused GET argument is zero");
            equal(get[0], set[0], "both calls use the same owned writer fd");
            equal(OsConstants.F_SETFL, set[1], "set flags second");
            equal(flags | OsConstants.O_NONBLOCK, set[2], "existing flags retained, only nonblocking added");
            equal(set[2], ParcelFileDescriptor.hostLastPipe[1].hostFlags, "writer flags reflect successful setup");
        }
    }

    private static void pipeSetupFailures() throws Exception {
        Uri uri = issue(false);
        String original = store.text;
        store.text = "changed after sealing";
        for (String failure : List.of("get", "set", "load", "symbol", "invoke")) {
            Function.calls.clear();
            Function.failCommand = failure.equals("get") ? OsConstants.F_GETFL
                    : failure.equals("set") ? OsConstants.F_SETFL : -1;
            NativeLibrary.failLoad = failure.equals("load");
            NativeLibrary.failSymbol = failure.equals("symbol");
            Function.failInvoke = failure.equals("invoke");
            int beforeReaders = store.savedReaders.get(), beforeWrites = Os.writes.get();
            long beforeTasks = writers().getTaskCount();
            CancellationSignal cancellation = new CancellationSignal();
            try {
                equal(ERROR, expect(FileNotFoundException.class,
                        () -> provider.openFile(uri, "r", cancellation)).getMessage(), "sanitized setup failure: " + failure);
                equal(0, ParcelFileDescriptor.liveReaders.get(), "setup failure closes reader: " + failure);
                equal(0, ParcelFileDescriptor.liveWriters.get(), "setup failure closes writer: " + failure);
                equal(ERROR, ParcelFileDescriptor.hostLastPipe[0].hostError(), "reliable error on setup failure");
                equal(0, ParcelFileDescriptor.hostLastPipe[0].hostBytesWritten(), "no plaintext on setup failure");
                check(!cancellation.hostHasListener(), "setup failure leaves no cancellation listener");
                equal(beforeReaders, store.savedReaders.get(), "setup failure never enters reader lease");
                equal(beforeTasks, writers().getTaskCount(), "setup failure never submits writer task");
                equal(beforeWrites, Os.writes.get(), "setup failure never attempts a write");
                equal(failure.equals("set") ? 2 : failure.equals("get") || failure.equals("invoke") ? 1 : 0,
                        Function.calls.size(), "failure stops native setup immediately");
                check(TranscriptShareProvider.available(uri), "failed open preserves repeat-read grant");
                equal(1, cacheFiles().size(), "failed open preserves encrypted snapshot");
                leasesBalanced();
            } finally {
                Function.failCommand = -1;
                Function.failInvoke = false;
                NativeLibrary.failLoad = NativeLibrary.failSymbol = false;
            }
            equal(original, new String(read(uri), StandardCharsets.UTF_8), "fresh open recovers original bytes after " + failure);
        }
    }

    private static void writerCapacity() throws Exception {
        Uri uri = issue(false);
        Os.backpressure = true;
        List<ParcelFileDescriptor> pipes = new ArrayList<>();
        for (int i = 0; i < 4; i++) pipes.add(open(uri, null));
        await(() -> store.leases.get() == 4 && Os.eagain.get() >= 4, "four actual writer tasks are active and backpressured");
        equal(4, writers().getMaximumPoolSize(), "writer pool maximum");
        equal(0, writers().getQueue().size(), "no queued writer work");
        CancellationSignal fifth = new CancellationSignal();
        equal(ERROR, expect(FileNotFoundException.class, () -> provider.openFile(uri, "r", fifth)).getMessage(), "fifth writer rejected");
        equal(4, ParcelFileDescriptor.liveWriters.get(), "rejected fifth closes its write descriptor");
        equal(4, ParcelFileDescriptor.liveReaders.get(), "rejected fifth closes its read descriptor");
        check(!fifth.hostHasListener(), "rejected fifth clears cancellation listener");
        TranscriptShareProvider.revoke(uri);
        for (ParcelFileDescriptor pipe : pipes) pipeFailure(pipe);
        equal(0, ParcelFileDescriptor.liveReaders.get(), "all blocked reads closed");
        leasesBalanced();
        Os.backpressure = false;
        Uri next = issue(false);
        equal(store.text, new String(read(next), StandardCharsets.UTF_8), "writer capacity reusable after revocation");
    }

    private static void leaseSuccessPartialWrites() throws Exception {
        store.text = "Unicode 🦊 payload without WAV header\n".repeat(3000);
        Uri uri = issue(false);
        Os.maxWrite = 101;
        Os.nextErrno.set(OsConstants.EINTR);
        AtomicBoolean held = new AtomicBoolean(true);
        Os.onWrite = () -> { if (store.leases.get() <= 0 || store.tryDelete()) held.set(false); };
        equal(store.text, new String(read(uri), StandardCharsets.UTF_8), "partial writes and EINTR reproduce exact snapshot only");
        check(held.get(), "lease present and deletion excluded at every write");
        check(Os.writes.get() > 1, "actual partial-write loop exercised");
        equal(1, store.savedReaders.get(), "one direct saved-reader action");
        equal(2, store.metadataLoads.get(), "preparation plus delivery authenticate full metadata in store double");
        leasesBalanced();
        check(store.tryDelete(), "successful completion releases deletion exclusion");
    }
    private static void leaseWriteFailure() throws Exception {
        Uri uri = issue(false);
        Os.nextErrno.set(OsConstants.EIO);
        AtomicBoolean held = new AtomicBoolean();
        Os.onWrite = () -> held.set(store.leases.get() > 0);
        ParcelFileDescriptor pipe = open(uri, null);
        pipeFailure(pipe);
        check(held.get(), "lease held when write fails");
        equal(1, store.savedReaders.get(), "failure occurs in direct saved-reader action");
        equal(0, pipe.hostBytesWritten(), "failed first write emits no bytes");
        leasesBalanced();
        check(store.tryDelete(), "write failure releases deletion exclusion");
    }
    private static void leaseMetadataFailure() throws Exception {
        Uri uri = issue(false);
        store.failMetadata = true;
        ParcelFileDescriptor pipe = open(uri, null);
        pipeFailure(pipe);
        equal(1, store.savedReaders.get(), "delivery attempts source lease");
        equal(0, store.wavExports.get(), "metadata validation never exports audio");
        equal(0, pipe.hostBytesWritten(), "metadata failure cannot disclose cached snapshot");
        leasesBalanced();
    }
    private static void savedReaderAction() throws Exception {
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            IOException marker = new IOException("synthetic action failure");
            IOException seen = expect(IOException.class, () -> store.withSavedReader(ID, () -> {
                equal(1, store.leases.get(), "lease acquired before action");
                check(!other.submit(() -> store.tryDelete()).get(WAIT_MS, TimeUnit.MILLISECONDS),
                        "action outside store monitor and concurrent deletion excluded");
                throw marker;
            }));
            check(seen == marker, "action failure propagates unchanged inside store API");
            leasesBalanced();
            store.active = true;
            AtomicBoolean called = new AtomicBoolean();
            expect(IllegalStateException.class, () -> store.withSavedReader(ID, () -> called.set(true)));
            check(!called.get(), "active source rejected before action");
            leasesBalanced();
            store.active = false;
            store.withSavedReader(ID, () -> check(store.leases.get() == 1, "normal action lease"));
            leasesBalanced();
            check(store.tryDelete(), "success and failure both release deletion exclusion");
            expect(IOException.class, () -> store.withSavedReader(ID, () -> called.set(true)));
            check(!called.get(), "deleted source cannot invoke action");
        } finally {
            other.shutdownNow();
            check(other.awaitTermination(WAIT_MS, TimeUnit.MILLISECONDS), "lease probe terminates");
        }
    }

    private static void closedRecipient() throws Exception {
        Uri uri = issue(false);
        ParcelFileDescriptor pipe = blocked(uri, null);
        pipe.close();
        idle();
        leasesBalanced();
        check(TranscriptShareProvider.available(uri), "recipient closure does not discard repeat-read token");
    }

    private static void singlePreparation() throws Exception {
        store.exportEntered = new CountDownLatch(1);
        store.exportContinue = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<Uri> first = worker.submit(() -> TranscriptShareProvider.issue(context, store, ID, false,
                TranscriptShareProvider.LIFETIME_MILLIS));
        try {
            check(store.exportEntered.await(WAIT_MS, TimeUnit.MILLISECONDS), "first preparation enters source export");
            expect(IllegalStateException.class, () -> issue(false));
            equal(1, store.textExports.get(), "second preparation rejected before export");
            store.exportContinue.countDown();
            Uri uri = first.get(WAIT_MS, TimeUnit.MILLISECONDS);
            issued.add(uri);
            equal(store.text, new String(read(uri), StandardCharsets.UTF_8), "reserved preparation publishes normally");
        } finally {
            store.exportContinue.countDown(); worker.shutdownNow();
            check(worker.awaitTermination(WAIT_MS, TimeUnit.MILLISECONDS), "preparation worker terminates");
        }
        leasesBalanced();
    }
    private static void grantCapacity() throws Exception {
        List<Uri> uris = new ArrayList<>();
        for (int i = 0; i < 16; i++) uris.add(issue(false));
        equal(16, new java.util.HashSet<>(uris).size(), "all sixteen tokens unique");
        equal(16, cacheFiles().size(), "sixteen encrypted snapshots");
        expect(IllegalStateException.class, () -> issue(false));
        equal(16, store.textExports.get(), "seventeenth grant rejected before export");
        TranscriptShareProvider.revoke(uris.get(0));
        Uri replacement = issue(false);
        check(TranscriptShareProvider.available(replacement), "revocation frees grant capacity");
        equal(16, cacheFiles().size(), "replacement stays within cap");
        for (Uri uri : uris) TranscriptShareProvider.revoke(uri);
        TranscriptShareProvider.revoke(replacement);
        equal(0, cacheFiles().size(), "all grants cleaned");
    }
    private static void preparationFailures() throws Exception {
        store.failText = true;
        equal(ERROR, expect(IOException.class, () -> issue(false)).getMessage(), "partial export error is sanitized");
        equal(0, cacheFiles().size(), "failed partial export leaves no snapshot");
        leasesBalanced();
        store.failText = false;
        store.text = "x".repeat((int) TranscriptAttachmentSnapshot.MAX_BYTES + 1);
        equal(ERROR, expect(IOException.class, () -> issue(false)).getMessage(), "oversize preparation fails");
        equal(0, cacheFiles().size(), "oversize failure leaves no snapshot");
        store.text = "recovered";
        Thread.currentThread().interrupt();
        try { expect(IOException.class, () -> issue(false)); }
        finally { Thread.interrupted(); }
        equal(0, cacheFiles().size(), "interrupted preparation leaves no snapshot");
        Uri uri = issue(false);
        equal("recovered", new String(read(uri), StandardCharsets.UTF_8), "all preparation failures release reservation");
        leasesBalanced();
    }
    private static void emptyAndRecreate() throws Exception {
        store.text = "";
        Uri uri = issue(false);
        equal(0L, size(uri), "empty UTF-8 snapshot SIZE");
        equal(0, read(uri).length, "empty snapshot successful EOF");
        equal(1, store.savedReaders.get(), "empty stream still validates source lease");
        TranscriptShareProvider recreated = new TranscriptShareProvider();
        recreated.attachHostContext(context);
        check(recreated.onCreate(), "provider recreation succeeds");
        check(TranscriptShareProvider.available(uri), "provider recreation preserves active grant");
        equal(1, cacheFiles().size(), "provider recreation does not orphan-clean active snapshot");
        leasesBalanced();
    }
    private static void invalidRequests() throws Exception {
        expect(IllegalArgumentException.class, () -> TranscriptShareProvider.issue(context, null, ID, false, 1));
        expect(IllegalArgumentException.class, () -> TranscriptShareProvider.issue(context, store, null, false, 1));
        expect(IllegalArgumentException.class, () -> TranscriptShareProvider.issue(context, store, "", false, 1));
        expect(IllegalArgumentException.class, () -> issue(false, 0));
        expect(IllegalArgumentException.class, () -> issue(false, -1));
        expect(IllegalArgumentException.class, () -> issue(false, TranscriptShareProvider.LIFETIME_MILLIS + 1));
        Looper.hostMainThread(true);
        try { expect(IllegalStateException.class, () -> issue(false)); }
        finally { Looper.hostMainThread(false); }
        equal(0, store.textExports.get(), "invalid and UI-thread calls never export");
    }
    private static void attachmentIntent() throws Exception {
        Uri uri = issue(false);
        ComponentName target = new ComponentName("test.mail", "test.mail.ComposeActivity");
        String subject = "Chosen subject 🦊";
        Intent intent = TranscriptEmail.attachmentIntent(target, uri, subject);
        equal(Intent.ACTION_SEND, intent.getAction(), "ACTION_SEND");
        equal(target, intent.getComponent(), "only explicitly chosen component");
        equal("text/plain", intent.getType(), "intent MIME");
        equal(1, intent.getFlags(), "exact flags: read grant only, no write/persistable/prefix/task flags");
        equal(subject, intent.getExtra(Intent.EXTRA_SUBJECT), "exact subject");
        equal("Transcript attached.", intent.getExtra(Intent.EXTRA_TEXT), "constant body, no transcript text");
        equal(uri, intent.getExtra(Intent.EXTRA_STREAM), "exact stream URI");
        equal(3, intent.hostExtras().size(), "only intended extras");
        equal(null, intent.getData(), "no data URI");
        equal(1, intent.getClipData().getItemCount(), "one ClipData item");
        equal(uri, intent.getClipData().getItemAt(0).getUri(), "ClipData exact URI");
        equal(null, intent.getClipData().getItemAt(0).getText(), "no plaintext in ClipData");
        equal(1, intent.getClipData().getDescription().getMimeTypeCount(), "one ClipData MIME");
        equal("text/plain", intent.getClipData().getDescription().getMimeType(0), "ClipData MIME matches send");
        equal("Transcript attachment", intent.getClipData().getDescription().getLabel(), "non-sensitive ClipData label");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("scenario cache-root");
        Path cache = Path.of(args[1]);
        Files.createDirectories(cache);
        context = new Context(cache.toFile());
        provider = new TranscriptShareProvider();
        provider.attachHostContext(context);
        store = new Recordings();
        check(provider.onCreate(), "provider initializes");
        try {
            switch (args[0]) {
                case "immutable_metadata" -> immutableMetadata();
                case "labeled_selection" -> labeledSelection();
                case "deleted_query" -> deletedQuery();
                case "deleted_open" -> deletedOpen();
                case "permissions_tampering" -> permissionsAndTampering();
                case "expiry_boundary" -> expiryBoundary();
                case "scheduled_expiry" -> scheduledExpiry();
                case "revoke_backpressure" -> revokeBackpressure();
                case "cancel_backpressure" -> cancelBackpressure();
                case "expiry_backpressure" -> expiryBackpressure();
                case "cancel_before_open" -> cancelBeforeOpen();
                case "pipe_flags" -> pipeFlags();
                case "pipe_setup_failures" -> pipeSetupFailures();
                case "writer_capacity" -> writerCapacity();
                case "lease_success_partial" -> leaseSuccessPartialWrites();
                case "lease_write_failure" -> leaseWriteFailure();
                case "lease_metadata_failure" -> leaseMetadataFailure();
                case "saved_reader_action" -> savedReaderAction();
                case "closed_recipient" -> closedRecipient();
                case "single_preparation" -> singlePreparation();
                case "grant_capacity" -> grantCapacity();
                case "preparation_failures" -> preparationFailures();
                case "empty_recreate" -> emptyAndRecreate();
                case "invalid_requests" -> invalidRequests();
                case "attachment_intent" -> attachmentIntent();
                default -> throw new IllegalArgumentException("Unknown scenario: " + args[0]);
            }
        } finally {
            for (Uri uri : issued) TranscriptShareProvider.revoke(uri);
            for (ParcelFileDescriptor pipe : opened) pipe.close();
            idle();
        }
        equal(0, ParcelFileDescriptor.liveReaders.get(), "no leaked read descriptors");
        equal(0, cacheFiles().size(), "no remaining cache artifacts after cleanup");
        leasesBalanced();
        System.out.println("ProviderHostTest PASS " + args[0] + ": " + assertions + " assertions");
    }
}

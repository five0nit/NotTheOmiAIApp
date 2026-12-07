package app.nottheomi.ai;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Base64;

import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Read-only, grant-protected, expiring immutable attachments. Only ciphertext reaches disk.
 * Tokens/keys survive Activity recreation, not process death. Do not revoke on Activity pause:
 * email clients may read repeatedly while the user composes. Exported client copies cannot be recalled.
 */
public final class TranscriptShareProvider extends ContentProvider {
    static final long LIFETIME_MILLIS = TimeUnit.MINUTES.toMillis(15);
    private static final int MAX_GRANTS = 16;
    private static final long PREPARE_MILLIS = TimeUnit.MINUTES.toMillis(2);
    private static final long SPACE_RESERVE = 128L * 1024 * 1024;
    private static final String UNAVAILABLE = TranscriptAttachmentSnapshot.UNAVAILABLE;
    private static final Object LOCK = new Object();
    private static final Map<Uri, Grant> GRANTS = new HashMap<>();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static boolean preparing;
    private static File directory;
    private static final ScheduledThreadPoolExecutor EXPIRY = expiryExecutor();

    private static ScheduledThreadPoolExecutor expiryExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, "transcript-share-expiry");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
    // No queue: an unconsumed pipe cannot create unbounded workers or descriptors.
    private static final ThreadPoolExecutor WRITERS = new ThreadPoolExecutor(0, 4, 30,
            TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
        Thread thread = new Thread(r, "transcript-share-pipe");
        thread.setDaemon(true);
        return thread;
    });

    private static final class Grant {
        final Context context;
        final Uri uri;
        final Recordings store;
        final String id, name;
        final TranscriptAttachmentSnapshot snapshot;
        final long expiresAt;
        final Set<ParcelFileDescriptor> writers = new HashSet<>();
        ScheduledFuture<?> expiry;
        Grant(Context context, Uri uri, Recordings store, String id, boolean labeled,
              TranscriptAttachmentSnapshot snapshot, long expiresAt) {
            this.context = context; this.uri = uri; this.store = store; this.id = id;
            this.snapshot = snapshot; this.expiresAt = expiresAt;
            this.name = labeled ? "transcript-speakers.txt" : "transcript.txt";
        }
    }

    /** Worker-only: reserve capacity, export once into encrypted chunks, then publish the token.
     * At most 16 snapshots (including preparation), 16 MiB each; one preparation and four readers.
     */
    static Uri issue(Context context, Recordings store, String id, boolean labeled, long lifetime)
            throws IOException {
        if (store == null || id == null || id.isEmpty() || lifetime <= 0 || lifetime > LIFETIME_MILLIS) {
            throw new IllegalArgumentException("Invalid transcript attachment request.");
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("Prepare transcript attachments on a worker thread.");
        }
        Context app = context.getApplicationContext();
        ArrayList<Uri> stale = new ArrayList<>();
        synchronized (LOCK) {
            long now = SystemClock.elapsedRealtime();
            for (Grant grant : GRANTS.values()) if (isExpired(grant.expiresAt, now)) stale.add(grant.uri);
        }
        for (Uri uri : stale) revoke(uri);
        final File cache;
        synchronized (LOCK) {
            if (preparing || GRANTS.size() >= MAX_GRANTS) {
                throw new IllegalStateException("Email attachments are busy. Please retry in a moment.");
            }
            cache = directory(app);
            preparing = true;
        }
        TranscriptAttachmentSnapshot snapshot = null;
        long deadline = SystemClock.elapsedRealtime() + PREPARE_MILLIS;
        try {
            checkSource(store, id);
            snapshot = TranscriptAttachmentSnapshot.create(cache, out -> {
                if (labeled) store.exportLabeledText(id, out);
                else store.exportText(id, out);
            }, () -> {
                if (Thread.currentThread().isInterrupted()
                        || isExpired(deadline, SystemClock.elapsedRealtime())
                        || cache.getUsableSpace() < SPACE_RESERVE) throw new IOException(UNAVAILABLE);
            });
            checkSource(store, id);
            synchronized (LOCK) {
                Uri uri;
                do {
                    byte[] secret = new byte[32];
                    RANDOM.nextBytes(secret);
                    String token = Base64.encodeToString(secret,
                            Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                    uri = new Uri.Builder().scheme("content")
                            .authority(context.getPackageName() + ".transcript-share")
                            .appendPath("t").appendPath(token)
                            .appendPath(labeled ? "transcript-speakers.txt" : "transcript.txt").build();
                } while (GRANTS.containsKey(uri));
                Grant grant = new Grant(app, uri, store, id, labeled, snapshot,
                        SystemClock.elapsedRealtime() + lifetime);
                GRANTS.put(uri, grant);
                try { grant.expiry = EXPIRY.schedule(() -> revoke(grant.uri), lifetime, TimeUnit.MILLISECONDS); }
                catch (RuntimeException failure) { GRANTS.remove(uri); throw failure; }
                snapshot = null; // Ownership transfers only after successful publication.
                return uri;
            }
        } catch (Exception failure) {
            throw new IOException(UNAVAILABLE);
        } finally {
            if (snapshot != null) snapshot.close();
            synchronized (LOCK) { preparing = false; }
        }
    }

    private static File directory(Context context) throws IOException {
        // LOCK guards process-once cleanup, including provider recreation and concurrent issuance.
        if (directory == null) {
            File candidate = new File(context.getCacheDir(), "transcript-attachments");
            TranscriptAttachmentSnapshot.cleanOrphans(candidate);
            directory = candidate;
        }
        return directory;
    }

    static boolean isExpired(long expiresAt, long now) { return now >= expiresAt; }

    static boolean available(Uri uri) {
        try { requireGrant(uri); return true; }
        catch (FileNotFoundException unavailable) { return false; }
    }

    static void revoke(Uri uri) {
        Grant grant;
        ArrayList<ParcelFileDescriptor> writers;
        synchronized (LOCK) {
            grant = GRANTS.remove(uri);
            if (grant == null) return;
            if (grant.expiry != null) grant.expiry.cancel(false);
            writers = new ArrayList<>(grant.writers);
        }
        for (ParcelFileDescriptor writer : writers) failPipe(writer);
        grant.snapshot.close();
        try { grant.context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (RuntimeException ignored) { /* Exact token removal denies every future open. */ }
    }

    private static Grant requireGrant(Uri uri) throws FileNotFoundException {
        synchronized (LOCK) {
            Grant grant = GRANTS.get(uri);
            if (grant != null && !isExpired(grant.expiresAt, SystemClock.elapsedRealtime())) return grant;
        }
        revoke(uri);
        throw new FileNotFoundException(UNAVAILABLE);
    }

    private static void checkSource(Recordings store, String id) throws FileNotFoundException {
        try {
            if (store.libraryPreview(id) != null) return;
        } catch (Exception unavailable) { /* Fixed error only. */ }
        throw new FileNotFoundException(UNAVAILABLE);
    }

    private Grant requireRead(Uri uri) throws FileNotFoundException {
        if (Binder.getCallingUid() != Process.myUid()
                && getContext().checkUriPermission(uri, Binder.getCallingPid(), Binder.getCallingUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("Transcript attachment requires a read grant.");
        }
        return requireGrant(uri);
    }

    @Override public boolean onCreate() {
        synchronized (LOCK) {
            try { directory(getContext()); return true; }
            catch (IOException unavailable) { return false; }
        }
    }

    @Override public String getType(Uri uri) {
        try { requireRead(uri); return "text/plain"; }
        catch (FileNotFoundException unavailable) { return null; }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        final Grant grant;
        try {
            grant = requireRead(uri);
            checkSource(grant.store, grant.id);
            requireGrant(uri);
        } catch (FileNotFoundException unavailable) {
            revoke(uri);
            throw new IllegalArgumentException(UNAVAILABLE);
        }
        String[] columns = projection == null
                ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        MatrixCursor cursor = new MatrixCursor(columns, 1);
        Object[] values = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) values[i] = grant.name;
            else if (OpenableColumns.SIZE.equals(columns[i])) values[i] = grant.snapshot.size;
        }
        cursor.addRow(values);
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return openFile(uri, mode, null);
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal cancellation)
            throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Transcript attachments are read-only.");
        if (cancellation != null) cancellation.throwIfCanceled();
        Grant grant = requireRead(uri);
        try { checkSource(grant.store, grant.id); }
        catch (FileNotFoundException unavailable) { revoke(uri); throw unavailable; }
        final ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createReliablePipe(); }
        catch (IOException unavailable) { throw new FileNotFoundException(UNAVAILABLE); }
        try {
            // Never leave a worker blocked forever in write(2) when its recipient stops reading.
            makeNonblocking(pipe[1]);
            synchronized (LOCK) {
                if (GRANTS.get(uri) != grant || isExpired(grant.expiresAt, SystemClock.elapsedRealtime())) {
                    throw new FileNotFoundException(UNAVAILABLE);
                }
                grant.writers.add(pipe[1]);
            }
            if (cancellation != null) cancellation.setOnCancelListener(() -> failPipe(pipe[1]));
            WRITERS.execute(() -> write(grant, pipe[1], cancellation));
            return pipe[0];
        } catch (RuntimeException | IOException unavailable) {
            synchronized (LOCK) { grant.writers.remove(pipe[1]); }
            failPipe(pipe[1]);
            try { pipe[0].close(); } catch (IOException ignored) { }
            if (cancellation != null) cancellation.setOnCancelListener(null);
            throw new FileNotFoundException(UNAVAILABLE);
        }
    }

    private static void makeNonblocking(ParcelFileDescriptor writer) throws IOException {
        // Os.fcntlInt is public only since API 30. Use libc via the already-packaged JNA,
        // with the public getFd() API, while this unshared writer is still owned here.
        // F_GETFL/F_SETFL take int arguments on both supported Android ABIs; preserve flags.
        try {
            Function fcntl = NativeLibrary.getInstance("c").getFunction("fcntl");
            int fd = writer.getFd();
            int flags = fcntl.invokeInt(new Object[]{fd, OsConstants.F_GETFL, 0});
            if (flags < 0 || fcntl.invokeInt(new Object[]{fd, OsConstants.F_SETFL,
                    flags | OsConstants.O_NONBLOCK}) < 0) throw new IOException(UNAVAILABLE);
        } catch (LinkageError | RuntimeException unavailable) {
            // Loading/resolution/invocation failures must close the pipe, never fall back to
            // a blocking writer or escape openFile's descriptor cleanup with private details.
            throw new IOException(UNAVAILABLE);
        }
    }

    private static void write(Grant grant, ParcelFileDescriptor pipe, CancellationSignal cancellation) {
        TranscriptAttachmentSnapshot.Check check = () -> {
            requireGrant(grant.uri);
            if (cancellation != null) cancellation.throwIfCanceled();
        };
        OutputStream output = new OutputStream() {
            @Override public void write(int value) throws IOException { write(new byte[]{(byte) value}); }
            @Override public void write(byte[] bytes, int start, int length) throws IOException {
                while (length > 0) {
                    check.run();
                    try {
                        int count = Os.write(pipe.getFileDescriptor(), bytes, start, length);
                        if (count <= 0) throw new IOException(UNAVAILABLE);
                        start += count; length -= count;
                    } catch (ErrnoException failure) {
                        if (failure.errno == OsConstants.EINTR) continue;
                        if (failure.errno != OsConstants.EAGAIN) throw new IOException(UNAVAILABLE);
                        StructPollfd poll = new StructPollfd();
                        poll.fd = pipe.getFileDescriptor();
                        poll.events = (short) OsConstants.POLLOUT;
                        try { Os.poll(new StructPollfd[]{poll}, 100); }
                        catch (ErrnoException interrupted) {
                            if (interrupted.errno != OsConstants.EINTR) throw new IOException(UNAVAILABLE);
                        }
                    }
                }
            }
        };
        try {
            grant.store.withSavedReader(grant.id, () -> grant.snapshot.writeTo(output, check));
            check.run();
            // Serialize successful EOF against revocation, so revocation cannot lose the race
            // between the last authority check and close. Already-copied client bytes are not recalled.
            synchronized (LOCK) {
                requireGrant(grant.uri);
                if (cancellation != null) cancellation.throwIfCanceled();
                pipe.close();
                grant.writers.remove(pipe);
            }
        } catch (Exception unavailable) {
            failPipe(pipe);
        } finally {
            try { pipe.close(); } catch (IOException ignored) { }
            synchronized (LOCK) { grant.writers.remove(pipe); }
            if (cancellation != null) cancellation.setOnCancelListener(null);
        }
    }

    private static void failPipe(ParcelFileDescriptor pipe) {
        try { pipe.closeWithError(UNAVAILABLE); }
        catch (IOException ignored) { }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw readOnly(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw readOnly(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw readOnly(); }
    private static UnsupportedOperationException readOnly() {
        return new UnsupportedOperationException("Transcript attachments are read-only.");
    }
}

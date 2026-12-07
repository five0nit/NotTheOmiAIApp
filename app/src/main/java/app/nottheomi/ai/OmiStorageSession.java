package app.nottheomi.ai;

import android.content.Context;
import android.os.PowerManager;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** One explicit historical-copy owner, separate from the live recording pipeline.
 * No address, payload or private archive metadata is exposed in the public view.
 * Continuation is connection-scoped. Reconnection restarts at the wearable cursor;
 * the importer's authenticated archive identity makes retries idempotent.
 */
public final class OmiStorageSession {
    private static final Object LOCK = new Object();
    private static OmiBle source;
    private static OmiBle.StorageState snapshot;
    private static long connection = -1, nextSequence = -1, requestedSequence = -1;
    private static Long cursorRing;
    private static boolean saving;
    private static byte[] savingRecords;
    private static AtomicBoolean cancellation = new AtomicBoolean();
    private static String message = "Connect your Omi, then check its storage. Nothing is downloaded automatically.";
    private static volatile boolean busy;
    private static Context application;
    private OmiStorageSession() {}

    public static final class View {
        public final OmiBle.StorageState storage;
        public final String message;
        public final boolean busy, canRefresh, canImport;
        public final long nextSequence;
        View(OmiBle.StorageState storage, String message, boolean busy,
             boolean canRefresh, boolean canImport, long nextSequence) {
            this.storage = storage; this.message = message; this.busy = busy;
            this.canRefresh = canRefresh; this.canImport = canImport;
            this.nextSequence = nextSequence;
        }
    }

    public static boolean busy() { return busy; }

    public static void attach(Context context, OmiBle transport) {
        synchronized (LOCK) {
            if (source == transport) return;
            cancelLocked();
            source = transport;
            application = context.getApplicationContext();
            connection = -1; snapshot = null; nextSequence = -1; cursorRing = null;
            if (!busy) message = "Connected storage has not been checked. No automatic download.";
        }
    }

    public static void detach(OmiBle transport) {
        synchronized (LOCK) {
            if (source != transport) return;
            cancelLocked();
            source = null; snapshot = null; connection = -1;
            nextSequence = -1; cursorRing = null;
            if (!busy) message = "Disconnected. Saved phone recordings are unchanged.";
        }
    }

    /** BLE callback; caller already fences the service's transport epoch. */
    public static void update(OmiBle transport, OmiBle.StorageState value) {
        synchronized (LOCK) {
            if (source != transport || transport == null) return;
            long generation = transport.connectionGeneration();
            if (generation != connection) {
                cancelLocked();
                connection = generation; nextSequence = -1; cursorRing = null;
            }
            snapshot = value;
        }
    }

    public static View view() {
        synchronized (LOCK) {
            boolean connected = source != null && source.storageConnected();
            boolean fresh = connected && connection == source.connectionGeneration();
            boolean ready = fresh && snapshot != null && snapshot.canImport && !snapshot.busy;
            long next = startSequenceLocked();
            return new View(fresh ? snapshot : null, message, busy,
                    connected && !busy && (!fresh || snapshot == null || !snapshot.busy),
                    ready && !busy && source.controlsConnected()
                            && !OmiCaptureService.active && !CaptureService.active
                            && next >= 0 && next < snapshot.writeSequence, next);
        }
    }

    private static long startSequenceLocked() {
        if (snapshot == null) return -1;
        long local = Objects.equals(cursorRing, snapshot.ringId) ? nextSequence : -1;
        return Math.max(snapshot.readSequence, local);
    }

    public static void refresh() {
        synchronized (LOCK) {
            // Initial attachment precedes service discovery; use live connectivity
            // for the first explicit query instead of requiring a prior snapshot.
            if (source == null || busy || !source.storageConnected()) return;
            long generation = source.connectionGeneration();
            if (connection != generation) {
                snapshot = null; nextSequence = -1; cursorRing = null;
                connection = generation;
            }
            message = "Checking firmware and wearable storage…";
            source.refreshStorage();
        }
    }

    public static void begin() {
        synchronized (LOCK) {
            View current = view();
            if (!current.canImport) {
                message = busy ? "An import is already in progress."
                        : "Stop and save live recording, connect in standby, then check compatible storage.";
                return;
            }
            cancellation = new AtomicBoolean(false);
            busy = true; saving = false;
            requestedSequence = current.nextSequence;
            message = "Copying a bounded stored-audio block. No clear or reclaim command is sent.";
            int count = (int) Math.min(1024L, snapshot.writeSequence - requestedSequence);
            source.readStoredAudio(requestedSequence, count);
        }
    }

    public static void cancel() {
        synchronized (LOCK) {
            if (!busy) return;
            cancelLocked();
            message = saving ? "Cancelling import — waiting for the encrypted writer to stop…"
                    : "Import cancelled. No device delete or cursor-advance command sent.";
        }
    }

    private static void cancelLocked() {
        cancellation.set(true);
        if (source != null && busy && !saving) source.cancelStorage();
        if (!saving) busy = false;
    }

    public static void failed(OmiBle transport, String reason) {
        synchronized (LOCK) {
            if (source != transport || !busy || saving) return;
            cancellation.set(true); busy = false;
            // Transport messages are fixed diagnostic strings, never device payloads.
            message = reason == null ? "Stored-audio transfer failed; no local import accepted." : reason;
        }
    }

    public static void received(OmiBle transport, OmiBle.StorageBatch batch) {
        synchronized (LOCK) {
            if (source != transport || transport == null || !busy || saving || cancellation.get()) {
                discardLocked(batch);
                return;
            }
            if (batch == null || batch.records == null
                    || connection != transport.connectionGeneration()
                    || batch.startSequence != requestedSequence
                    || snapshot == null || !Objects.equals(batch.ringId, snapshot.ringId)) {
                discardLocked(batch);
                cancellation.set(true); busy = false;
                message = "Stored-audio response no longer matches this connection. Check storage and retry.";
                return;
            }
            saving = true;
            savingRecords = batch.records;
            message = "Encrypting and verifying copied audio…";
            final AtomicBoolean stopped = cancellation;
            final Context context = application;
            final long generation = connection;
            try {
                RefinementJobService.pauseForCapture();
                new Thread(() -> save(context, transport, generation, batch, stopped),
                        "omi-storage-import").start();
            } catch (RuntimeException | LinkageError failure) {
                saving = busy = false; stopped.set(true);
                Arrays.fill(batch.records, (byte) 0);
                savingRecords = null;
                message = "Import worker could not start. No device delete or advance command sent.";
                RefinementJobService.schedule(context);
            }
        }
    }

    private static void discardLocked(OmiBle.StorageBatch batch) {
        // A duplicate reference must not erase bytes still owned by the writer.
        if (batch != null && batch.records != null && batch.records != savingRecords)
            Arrays.fill(batch.records, (byte) 0);
    }

    private static void save(Context context, OmiBle transport, long generation,
                             OmiBle.StorageBatch batch, AtomicBoolean stopped) {
        PowerManager.WakeLock wake = null;
        OmiStorageImporter.Result result = null;
        boolean failed = false;
        try {
            PowerManager power = context.getSystemService(PowerManager.class);
            wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NotTheOmiAIApp:storage-import");
            wake.setReferenceCounted(false);
            wake.acquire(120_000L);
            result = OmiStorageImporter.importBatch(context, batch.deviceKey, batch.ringId,
                    batch.startSequence, batch.records, stopped::get);
        } catch (Exception | LinkageError failure) {
            failed = true;
        } finally {
            Arrays.fill(batch.records, (byte) 0);
            if (wake != null && wake.isHeld()) wake.release();
            synchronized (LOCK) {
                // A single writer owns busy until its actual exit, including cancel.
                if (cancellation == stopped) {
                    saving = busy = false;
                    savingRecords = null;
                    if (!failed && result != null) {
                        if (source == transport && connection == generation
                                && transport.connectionGeneration() == generation) {
                            nextSequence = result.nextSequence; cursorRing = batch.ringId;
                        }
                        message = result.message;
                    } else message = stopped.get()
                            ? "Import cancelled. No device delete or advance command sent."
                            : "Import failed verification or could not save. No device delete or advance was sent; retry after checking phone storage.";
                }
            }
            if (!OmiCaptureService.active && !CaptureService.active) RefinementJobService.schedule(context);
        }
    }
}

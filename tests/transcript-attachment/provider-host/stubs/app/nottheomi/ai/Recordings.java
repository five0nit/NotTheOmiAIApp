package app.nottheomi.ai;

import android.content.Context;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Explicit store double. No Keystore, metadata authentication, or PCM decryption.
 * The runner inserts the exact production withSavedReader interface/method body.
 * Snapshot encryption is NOT mocked. All other storage is synthetic.
 */
public final class Recordings {
    public volatile String text = "original café 🦊\n", labeled = "Speaker One: original café 🦊\n";
    public volatile boolean deleted, active, failText, failMetadata;
    public volatile CountDownLatch exportEntered, exportContinue;
    public volatile Runnable previewHook;
    public final AtomicInteger textExports = new AtomicInteger(), labeledExports = new AtomicInteger();
    public final AtomicInteger wavExports = new AtomicInteger(), metadataLoads = new AtomicInteger();
    public final AtomicInteger audioPayloadReads = new AtomicInteger();
    public final AtomicInteger leases = new AtomicInteger(), acquired = new AtomicInteger(), released = new AtomicInteger();
    public static Recordings get(Context context) { throw new AssertionError("UI preparation is outside this host suite"); }
    public Object libraryPreview(String id) throws IOException {
        Runnable hook = previewHook;
        if (hook != null) { previewHook = null; hook.run(); }
        return deleted ? null : new Object();
    }
    private synchronized void acquireReader() throws IOException {
        if (deleted) throw new IOException("synthetic deleted source detail");
        metadataLoads.incrementAndGet();
        if (failMetadata) throw new IOException("synthetic private metadata detail");
        leases.incrementAndGet(); acquired.incrementAndGet();
    }
    private synchronized void releaseReader() { leases.decrementAndGet(); released.incrementAndGet(); }
    private static final String ACTIVE = "active";
    private static final class Metadata { String status; }
    private Metadata acquireReader(String id) throws IOException {
        savedReaders.incrementAndGet();
        acquireReader();
        Metadata metadata = new Metadata();
        metadata.status = active ? ACTIVE : "saved";
        return metadata;
    }
    private void releaseReader(String id) { releaseReader(); }
    public final AtomicInteger savedReaders = new AtomicInteger();
    /* PRODUCTION_SAVED_READER */
    public synchronized boolean tryDelete() {
        if (leases.get() != 0) return false;
        deleted = true; return true;
    }
    private void export(String value, OutputStream out) throws Exception {
        acquireReader();
        try {
            if (exportEntered != null) exportEntered.countDown();
            if (exportContinue != null && !exportContinue.await(5, TimeUnit.SECONDS)) throw new IOException("Host export gate timed out");
            if (value == null) throw new IOException("synthetic missing labeled copy detail");
            out.write(value.getBytes(StandardCharsets.UTF_8));
            if (failText) throw new IOException("synthetic plaintext-bearing export failure");
        } finally { releaseReader(); }
    }
    public void exportText(String id, OutputStream out) throws Exception { textExports.incrementAndGet(); export(text, out); }
    public void exportLabeledText(String id, OutputStream out) throws Exception { labeledExports.incrementAndGet(); export(labeled, out); }
    public void exportWav(String id, OutputStream out) throws Exception {
        wavExports.incrementAndGet();
        audioPayloadReads.incrementAndGet();
        throw new IOException("Transcript attachment must never export audio");
    }
}

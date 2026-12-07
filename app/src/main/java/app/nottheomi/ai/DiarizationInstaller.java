package app.nottheomi.ai;

import android.content.Context;
import android.os.Looper;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Installs only bundled, pinned public model weights. Never opens a network connection. */
public final class DiarizationInstaller {
    public static final String SEGMENTATION_FILE = "segmentation.int8.onnx";
    public static final String EMBEDDING_FILE = "campplus.onnx";
    public static final String SEGMENTATION_SHA256 =
            "d582f4b4c6b48205de7e0643c57df0df5615a3c176189be3fc461e9d18827b5d";
    public static final String EMBEDDING_SHA256 =
            "aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2";
    private static final long SEGMENTATION_BYTES = 1540506;
    private static final long EMBEDDING_BYTES = 28281164;

    private DiarizationInstaller() { }

    /** Returns a private no-backup directory containing both verified models. */
    public static synchronized File prepare(Context context, BooleanSupplier cancelled)
            throws IOException {
        requireBackgroundThread();
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(cancelled, "cancelled");
        checkCancelled(cancelled);
        File base = new File(context.getNoBackupFilesDir(), "diarization-model-v1");
        if (Files.isSymbolicLink(base.toPath())) throw new IOException("Unsafe diarization directory");
        if (!base.isDirectory() && !base.mkdirs())
            throw new IOException("Diarization directory unavailable");
        install(context, base, SEGMENTATION_FILE, SEGMENTATION_BYTES, SEGMENTATION_SHA256, cancelled);
        install(context, base, EMBEDDING_FILE, EMBEDDING_BYTES, EMBEDDING_SHA256, cancelled);
        checkCancelled(cancelled);
        return base;
    }

    private static void install(Context context, File base, String name, long size, String hash,
                                BooleanSupplier cancelled) throws IOException {
        File target = new File(base, name);
        // No existence marker: verify the full content on every open, including a resumed install.
        if (verify(target, size, hash, cancelled)) return;
        if (base.getUsableSpace() < size + 8L * 1024 * 1024)
            throw new IOException("Insufficient space for diarization model");
        File staging = File.createTempFile(name, ".installing", base);
        try {
            MessageDigest digest = digest();
            byte[] buffer = new byte[64 * 1024];
            long length = 0;
            try (InputStream in = new BufferedInputStream(context.getAssets().open("diarization/" + name));
                 FileOutputStream out = new FileOutputStream(staging)) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    checkCancelled(cancelled);
                    length += n;
                    if (length > size) throw new IOException("Oversized diarization model");
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                }
                if (length != size || !hash.equals(hex(digest.digest())))
                    throw new IOException("Diarization model checksum mismatch");
                out.getFD().sync();
            }
            checkCancelled(cancelled);
            Files.move(staging.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            checkCancelled(cancelled);
        } finally {
            Files.deleteIfExists(staging.toPath());
        }
    }

    private static boolean verify(File file, long size, String hash, BooleanSupplier cancelled)
            throws IOException {
        checkCancelled(cancelled);
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() != size)
            return false;
        MessageDigest digest = digest();
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) != -1) {
                checkCancelled(cancelled);
                digest.update(buffer, 0, n);
            }
        }
        checkCancelled(cancelled);
        return hash.equals(hex(digest.digest()));
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(Character.forDigit((value >>> 4) & 15, 16))
                .append(Character.forDigit(value & 15, 16));
        return result.toString();
    }

    static void requireBackgroundThread() {
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("Diarization must run off the UI thread");
    }

    static void checkCancelled(BooleanSupplier cancelled) throws InterruptedIOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Diarization cancelled");
    }
}

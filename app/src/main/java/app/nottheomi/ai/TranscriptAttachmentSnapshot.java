package app.nottheomi.ai;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Ephemeral encrypted copy of one completed authenticated export; never persists its key.
 * Fixed-size independently authenticated chunks bound memory even on providers that buffer GCM.
 * The sealed length is trusted in-memory metadata, not an attacker-controlled file header.
 */
final class TranscriptAttachmentSnapshot implements AutoCloseable {
    static final int CHUNK_BYTES = 64 * 1024;
    static final long MAX_BYTES = 16L * 1024 * 1024;
    static final String UNAVAILABLE = "Transcript attachment unavailable. Reopen Email transcript.";
    private static final int TAG_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final File file;
    private final byte[] key;
    final long size;
    private volatile boolean closed;

    interface Export { void write(OutputStream out) throws Exception; }
    interface Check { void run() throws IOException; }

    private TranscriptAttachmentSnapshot(File file, byte[] key, long size) {
        this.file = file;
        this.key = key;
        this.size = size;
    }

    /** Call once per app process, before any snapshots are created. No recursion/symlink following.
     * A process crash loses all keys and tokens; leftovers cannot be reused and are unlinked here.
     */
    static void cleanOrphans(File directory) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw unavailable();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory.toPath(), "share-*.enc")) {
            for (Path entry : entries) Files.delete(entry);
        } catch (IOException failure) { throw unavailable(); }
    }

    static TranscriptAttachmentSnapshot create(File directory, Export export, Check check) throws IOException {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        File file = null;
        boolean published = false;
        try {
            check.run();
            file = File.createTempFile("share-", ".enc", directory);
            long size;
            try (FileOutputStream raw = new FileOutputStream(file);
                 Encoder encoder = new Encoder(raw, key, check)) {
                export.write(encoder);
                check.run();
                encoder.finish();
                raw.getFD().sync();
                size = encoder.size;
            }
            check.run();
            TranscriptAttachmentSnapshot snapshot = new TranscriptAttachmentSnapshot(file, key, size);
            // Seal only after both the entire source export and every snapshot tag are validated.
            snapshot.read(null, check);
            published = true;
            return snapshot;
        } catch (Exception failure) {
            // Do not propagate plaintext-bearing source exceptions or filesystem paths.
            throw unavailable();
        } finally {
            if (!published) {
                Arrays.fill(key, (byte) 0);
                if (file != null) file.delete();
            }
        }
    }

    /** Verify the whole snapshot before initial output, then authenticate each emitted chunk again.
     * The same descriptor is used for both passes. Concurrent damage during delivery still yields
     * an error, never successful truncation; the provider must use a reliable pipe.
     */
    void writeTo(OutputStream out, Check check) throws IOException {
        if (out == null) throw unavailable();
        read(out, check);
    }

    private void read(OutputStream out, Check check) throws IOException {
        byte[] localKey;
        synchronized (this) {
            if (closed) throw unavailable();
            localKey = key.clone();
        }
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            pass(input, localKey, null, check);
            if (out != null) {
                input.seek(0);
                pass(input, localKey, out, check);
            }
        } catch (Exception failure) {
            throw unavailable();
        } finally { Arrays.fill(localKey, (byte) 0); }
    }

    private void pass(RandomAccessFile input, byte[] localKey, OutputStream out, Check check)
            throws IOException, GeneralSecurityException {
        long chunks = Math.max(1, (size + CHUNK_BYTES - 1) / CHUNK_BYTES);
        if (input.length() != size + chunks * TAG_BYTES) throw unavailable();
        long remaining = size;
        byte[] encrypted = new byte[CHUNK_BYTES + TAG_BYTES];
        try {
            for (long index = 0; index < chunks; index++) {
                ensureOpen(check);
                int length = (int) Math.min(remaining, CHUNK_BYTES);
                input.readFully(encrypted, 0, length + TAG_BYTES);
                byte[] plain = cipher(Cipher.DECRYPT_MODE, localKey, index, length)
                        .doFinal(encrypted, 0, length + TAG_BYTES);
                try {
                    ensureOpen(check);
                    if (out != null && length != 0) out.write(plain);
                } finally { Arrays.fill(plain, (byte) 0); }
                remaining -= length;
            }
            if (input.read() != -1) throw unavailable();
            ensureOpen(check);
        } finally { Arrays.fill(encrypted, (byte) 0); }
    }

    private void ensureOpen(Check check) throws IOException {
        if (closed) throw unavailable();
        check.run();
    }

    @Override public synchronized void close() {
        closed = true;
        Arrays.fill(key, (byte) 0);
        // Ciphertext only; an unlink failure remains unreadable without this ephemeral key and
        // is retried by startup orphan cleanup. No file path or source identifier is logged.
        file.delete();
    }

    private static Cipher cipher(int mode, byte[] key, long index, int length)
            throws GeneralSecurityException {
        // Each file has an independent random key and each ordinal is encrypted exactly once.
        byte[] nonce = ByteBuffer.allocate(12).putInt(0).putLong(index).array();
        byte[] aad = ByteBuffer.allocate(20).putLong(0x4e4f544f4d493031L).putLong(index).putInt(length).array();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        return cipher;
    }

    private static IOException unavailable() { return new IOException(UNAVAILABLE); }

    private static final class Encoder extends OutputStream {
        private final OutputStream out;
        private final byte[] key;
        private final Check check;
        private final byte[] buffer = new byte[CHUNK_BYTES];
        private int used;
        private long index, size;
        private boolean finished;

        Encoder(OutputStream out, byte[] key, Check check) {
            this.out = out; this.key = key; this.check = check;
        }

        @Override public void write(int value) throws IOException {
            ensureWritable(1);
            buffer[used++] = (byte) value;
            size++;
            if (used == buffer.length) emit();
        }

        @Override public void write(byte[] bytes, int start, int length) throws IOException {
            if (bytes == null || start < 0 || length < 0 || start > bytes.length - length) {
                throw unavailable();
            }
            ensureWritable(length);
            while (length > 0) {
                check.run();
                int copied = Math.min(length, buffer.length - used);
                System.arraycopy(bytes, start, buffer, used, copied);
                start += copied; length -= copied; used += copied; size += copied;
                if (used == buffer.length) emit();
            }
        }

        private void ensureWritable(int length) throws IOException {
            if (finished || size > MAX_BYTES - length) throw unavailable();
            check.run();
        }

        private void emit() throws IOException {
            check.run();
            try {
                byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, key, index, used).doFinal(buffer, 0, used);
                out.write(encrypted);
                index++;
                used = 0;
            } catch (GeneralSecurityException failure) { throw unavailable(); }
            finally { Arrays.fill(buffer, (byte) 0); }
        }

        void finish() throws IOException {
            if (finished) throw unavailable();
            if (used != 0 || index == 0) emit();
            out.flush();
            finished = true;
        }

        @Override public void close() {
            finished = true;
            Arrays.fill(buffer, (byte) 0);
        }
    }
}

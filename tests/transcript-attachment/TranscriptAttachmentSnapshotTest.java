package app.nottheomi.ai;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Real production crypto/filesystem, synthetic exports only. No Android doubles in this test. */
public final class TranscriptAttachmentSnapshotTest {
    private static int assertions, scenarios;
    private static final TranscriptAttachmentSnapshot.Check OK = () -> { };
    private static File root;

    interface Action { void run() throws Exception; }
    static void check(boolean value, String message) {
        assertions++;
        if (!value) throw new AssertionError(message);
    }
    static void unavailable(Action action) throws Exception {
        try { action.run(); throw new AssertionError("Accepted unavailable snapshot"); }
        catch (IOException expected) {
            check(TranscriptAttachmentSnapshot.UNAVAILABLE.equals(expected.getMessage()), "fixed error");
            check(expected.getCause() == null, "no private exception cause");
        }
    }
    static void scenario(String name, Action action) throws Exception {
        File[] before = root.listFiles();
        check(before != null && before.length == 0, "previous scenario cleanup");
        action.run();
        File[] after = root.listFiles();
        check(after != null && after.length == 0, "scenario cleanup: " + name);
        scenarios++;
        System.out.println("PASS " + name);
    }
    static TranscriptAttachmentSnapshot snapshot(byte[] bytes) throws Exception {
        return TranscriptAttachmentSnapshot.create(root, out -> out.write(bytes), OK);
    }
    static byte[] read(TranscriptAttachmentSnapshot snapshot) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        snapshot.writeTo(out, OK);
        return out.toByteArray();
    }
    static File file() {
        File[] files = root.listFiles();
        check(files != null && files.length == 1, "one encrypted file");
        check(files[0].getName().matches("share-.*\\.enc"), "opaque filename");
        return files[0];
    }
    static void xor(File file, long offset) throws Exception {
        try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
            out.seek(offset); int value = out.read(); out.seek(offset); out.write(value ^ 1);
        }
    }
    static void zeroOutputFailure(TranscriptAttachmentSnapshot s) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        unavailable(() -> s.writeTo(out, OK));
        check(out.size() == 0, "whole snapshot authenticated before output");
    }

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory(new File(args[0]).toPath(), "snapshot-tests-").toFile();
        try {
            scenario("empty_and_chunk_boundaries", () -> {
                for (int size : new int[]{0, 1, 65535, 65536, 65537, 131072}) {
                    byte[] bytes = new byte[size]; Arrays.fill(bytes, (byte) 'Q');
                    try (TranscriptAttachmentSnapshot s = snapshot(bytes)) {
                        check(s.size == size, "trusted byte count");
                        check(file().length() == size + Math.max(1L, (size + 65535L) / 65536) * 16,
                                "ciphertext framing length");
                        check(Arrays.equals(bytes, read(s)), "round trip");
                        check(Arrays.equals(bytes, read(s)), "repeated opens");
                    }
                }
            });
            scenario("mixed_writes_unicode_and_immutable_source", () -> {
                byte[] unicode = "Speaker 1: café 東京 🧪\n".repeat(50000).getBytes(StandardCharsets.UTF_8);
                byte[] expected = unicode.clone();
                try (TranscriptAttachmentSnapshot s = TranscriptAttachmentSnapshot.create(root, out -> {
                    out.write(unicode[0]);
                    out.write(unicode, 1, 97);
                    out.write(Arrays.copyOfRange(unicode, 98, unicode.length));
                }, OK)) {
                    Arrays.fill(unicode, (byte) 'x');
                    check(s.size == expected.length, "UTF-8 bytes, not chars");
                    check(Arrays.equals(expected, read(s)), "immutable source");
                    byte[] disk = Files.readAllBytes(file().toPath());
                    check(!new String(disk, StandardCharsets.ISO_8859_1).contains("Speaker 1:"),
                            "no plaintext cache marker");
                    check(root.listFiles().length == 1, "no plaintext companion");
                }
            });
            scenario("failed_source_not_published", () -> {
                unavailable(() -> TranscriptAttachmentSnapshot.create(root, out -> {
                    out.write(new byte[2 * TranscriptAttachmentSnapshot.CHUNK_BYTES]);
                    throw new IOException("SYNTHETIC_SECRET_ID_AND_TEXT");
                }, OK));
                check(root.listFiles().length == 0, "partial encrypted file removed");
            });
            scenario("cancel_during_prepare_and_final_authentication", () -> {
                AtomicBoolean canceled = new AtomicBoolean();
                unavailable(() -> TranscriptAttachmentSnapshot.create(root, out -> {
                    out.write(new byte[65537]); canceled.set(true);
                }, () -> { if (canceled.get()) throw new IOException("cancel"); }));
                check(root.listFiles().length == 0, "cancel removes ciphertext");
                AtomicInteger checks = new AtomicInteger();
                unavailable(() -> TranscriptAttachmentSnapshot.create(root, out -> out.write(new byte[5]),
                        () -> { if (checks.incrementAndGet() >= 8) throw new IOException("cancel"); }));
            });
            scenario("bounded_large_export_without_transcript_allocation", () -> {
                byte[] chunk = new byte[65536]; Arrays.fill(chunk, (byte) 0x53);
                try (TranscriptAttachmentSnapshot s = TranscriptAttachmentSnapshot.create(root, out -> {
                    for (long count = 0; count < TranscriptAttachmentSnapshot.MAX_BYTES; count += chunk.length)
                        out.write(chunk);
                }, OK)) {
                    check(s.size == TranscriptAttachmentSnapshot.MAX_BYTES, "exact bound accepted");
                    long[] emitted = {0};
                    s.writeTo(new OutputStream() {
                        @Override public void write(int b) { throw new AssertionError("single byte output"); }
                        @Override public void write(byte[] bytes, int offset, int length) {
                            check(length <= TranscriptAttachmentSnapshot.CHUNK_BYTES, "bounded output buffer");
                            emitted[0] += length;
                        }
                    }, OK);
                    check(emitted[0] == TranscriptAttachmentSnapshot.MAX_BYTES, "large exact delivery");
                }
                unavailable(() -> TranscriptAttachmentSnapshot.create(root, out -> {
                    for (long count = 0; count < TranscriptAttachmentSnapshot.MAX_BYTES; count += chunk.length)
                        out.write(chunk);
                    out.write(1);
                }, OK));
                check(root.listFiles().length == 0, "oversize removes ciphertext");
            });
            scenario("tampered_first_last_tag_and_ciphertext", () -> {
                for (long offset : new long[]{0, 65536, 131100}) {
                    try (TranscriptAttachmentSnapshot s = snapshot(new byte[131100])) {
                        xor(file(), offset); zeroOutputFailure(s);
                    }
                }
            });
            scenario("truncation_append_and_chunk_reorder", () -> {
                for (int kind = 0; kind < 3; kind++) {
                    try (TranscriptAttachmentSnapshot s = snapshot(new byte[131072])) {
                        try (RandomAccessFile out = new RandomAccessFile(file(), "rw")) {
                            if (kind == 0) out.setLength(out.length() - 1);
                            if (kind == 1) { out.seek(out.length()); out.write(0); }
                            if (kind == 2) {
                                byte[] first = new byte[65552], last = new byte[65552];
                                out.readFully(first); out.readFully(last);
                                out.seek(0); out.write(last); out.write(first);
                            }
                        }
                        zeroOutputFailure(s);
                    }
                }
            });
            scenario("different_snapshot_keys_reject_substitution", () -> {
                File sub = new File(root, "other"); check(sub.mkdir(), "create sibling");
                try (TranscriptAttachmentSnapshot first = snapshot(new byte[100]);
                     TranscriptAttachmentSnapshot second = TranscriptAttachmentSnapshot.create(sub,
                             out -> out.write(new byte[100]), OK)) {
                    File target = Arrays.stream(root.listFiles()).filter(File::isFile).findFirst().orElseThrow();
                    byte[] other = Files.readAllBytes(sub.listFiles()[0].toPath());
                    check(!Arrays.equals(other, Files.readAllBytes(target.toPath())), "random independent keys");
                    Files.write(target.toPath(), other);
                    zeroOutputFailure(first);
                    check(read(second).length == 100, "other snapshot unaffected");
                } finally { check(sub.delete(), "remove sibling directory"); }
            });
            scenario("revocation_and_concurrent_reader_cleanup", () -> {
                TranscriptAttachmentSnapshot s = snapshot(new byte[131072]);
                CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
                FutureTask<Boolean> reader = new FutureTask<>(() -> {
                    try {
                        s.writeTo(new OutputStream() {
                            @Override public void write(int b) { }
                            @Override public void write(byte[] bytes, int start, int length) throws IOException {
                                entered.countDown();
                                try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("timeout"); }
                                catch (InterruptedException failure) { throw new IOException("interrupted"); }
                            }
                        }, OK);
                        return false;
                    } catch (IOException failure) { return true; }
                });
                Thread thread = new Thread(reader); thread.start();
                try {
                    check(entered.await(5, TimeUnit.SECONDS), "reader reached first authenticated chunk");
                    s.close(); check(root.listFiles().length == 0, "revocation unlinks even with open descriptor");
                    release.countDown();
                    check(reader.get(5, TimeUnit.SECONDS), "ongoing reader fails after revoke");
                    unavailable(() -> read(s));
                    s.close();
                } finally { release.countDown(); thread.join(5000); s.close(); }
            });
            scenario("cancel_read_and_output_failure_keep_repeatable_snapshot", () -> {
                try (TranscriptAttachmentSnapshot s = snapshot(new byte[131072])) {
                    AtomicInteger checks = new AtomicInteger();
                    unavailable(() -> s.writeTo(new ByteArrayOutputStream(), () -> {
                        if (checks.incrementAndGet() >= 3) throw new IOException("canceled");
                    }));
                    unavailable(() -> s.writeTo(new OutputStream() {
                        @Override public void write(int b) throws IOException { throw new IOException("recipient"); }
                    }, OK));
                    check(read(s).length == 131072, "canceled consumer does not destroy other reader grant");
                }
            });
            scenario("damage_during_delivery_never_succeeds", () -> {
                try (TranscriptAttachmentSnapshot s = snapshot(new byte[131072])) {
                    File target = file(); AtomicBoolean first = new AtomicBoolean(true);
                    unavailable(() -> s.writeTo(new OutputStream() {
                        @Override public void write(int b) { }
                        @Override public void write(byte[] bytes, int start, int length) throws IOException {
                            if (first.getAndSet(false)) {
                                try { xor(target, target.length() - 1); }
                                catch (Exception failure) { throw new IOException(failure); }
                            }
                        }
                    }, OK));
                    check(!first.get(), "tampered after first verified output chunk");
                }
            });
            scenario("crash_orphans_scoped_cleanup", () -> {
                TranscriptAttachmentSnapshot orphan = snapshot("orphan-synthetic".getBytes(StandardCharsets.UTF_8));
                File unrelated = new File(root, "do-not-remove.txt");
                Files.write(unrelated.toPath(), new byte[]{1});
                TranscriptAttachmentSnapshot.cleanOrphans(root);
                check(root.listFiles().length == 1 && unrelated.isFile(), "only snapshot files removed");
                unavailable(() -> read(orphan)); orphan.close();
                check(unrelated.delete(), "fixture cleanup");
            });
            System.out.println("SNAPSHOT PASS scenarios=" + scenarios + " assertions=" + assertions);
        } finally {
            for (File file : root.listFiles()) file.delete();
            root.delete();
        }
    }
}

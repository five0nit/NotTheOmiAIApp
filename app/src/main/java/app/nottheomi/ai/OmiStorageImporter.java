package app.nottheomi.ai;

import android.content.Context;

import org.concentus.OpusDecoder;
import org.concentus.OpusPacketInfo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Bounded, offline historical-ring import. No BLE commands, preferences, plaintext files,
 * or live-session appends. Call on a dedicated worker after the entire transfer validates.
 * Wire interpretation follows Omi ring_protocol.dart at
 * 3f98d03e8b95b6cba1b4458b2d467afad444a332: BE timestamp + size-prefixed Opus;
 * zero padding skips and the >= overflow tail is NOT a packet.
 */
public final class OmiStorageImporter {
    public static final int RECORD_SIZE = 444;
    public static final int MAX_RECORDS = 1024;
    public static final long MAX_PCM_BYTES = 32L * 1024 * 1024;
    private static final int MAX_PACKET_SAMPLES = 1920; // Opus maximum 120 ms at 16 kHz.
    private static final long EARLIEST_UTC_SECONDS = 1577836800L; // 2020-01-01.
    private static final long UPTIME_FLAG = 0x80000000L;

    private OmiStorageImporter() { }

    public static final class Result {
        public final String sessionId, message;
        public final long nextSequence;
        public final boolean duplicate;
        private Result(String sessionId, long nextSequence, boolean duplicate) {
            this.sessionId = sessionId;
            this.nextSequence = nextSequence;
            this.duplicate = duplicate;
            this.message = duplicate ? "Previously imported Omi audio verified; no device deletion requested."
                    : "Omi history imported and encrypted audio verified; no device deletion requested.";
        }
    }

    public static Result importBatch(Context context, String deviceKey, Long ringId,
                                     long startSequence, byte[] records,
                                     BooleanSupplier cancelled) throws Exception {
        if (context == null) throw new IllegalArgumentException("Context is required.");
        validate(deviceKey, startSequence, records, cancelled);
        checkCancelled(cancelled);
        return importBatch(Recordings.get(context), deviceKey, ringId, startSequence, records, cancelled);
    }

    /** Same production path with an isolated real SQLite/Keystore store for tests. */
    static Result importBatch(Recordings store, String deviceKey, Long ringId,
                              long startSequence, byte[] records,
                              BooleanSupplier cancelled) throws Exception {
        validate(deviceKey, startSequence, records, cancelled);
        if (store == null) throw new IllegalArgumentException("Recording store is required.");
        checkCancelled(cancelled);
        // Bind hashing, decoding and verification to one immutable bounded input snapshot.
        byte[] raw = records.clone();
        try {
            String id = batchId(deviceKey, ringId, startSequence, raw);
            long next = Math.addExact(startSequence, raw.length / RECORD_SIZE);
            Layout layout = inspect(raw, System.currentTimeMillis(), cancelled);
            boolean duplicate = store.withOmiImport(id, layout.createdAt, existing -> {
                MessageDigest decoded = MessageDigest.getInstance("SHA-256");
                long[] decodedBytes = {0};
                if (!existing) store.appendText(id, layout.annotation);
                decode(raw, layout, cancelled, (pcm, length) -> {
                    checkCancelled(cancelled);
                    decoded.update(pcm, 0, length);
                    decodedBytes[0] += length;
                    if (!existing) store.appendAudio(id, pcm, length);
                });
                if (decodedBytes[0] == 0 || decodedBytes[0] != layout.pcmBytes)
                    throw new IOException("Omi decoded audio length did not match its packets.");
                byte[] expectedHash = decoded.digest();
                MessageDigest saved = MessageDigest.getInstance("SHA-256");
                long[] savedBytes = {0};
                store.forEachPcm(id, pcm -> {
                    try {
                        checkCancelled(cancelled);
                        savedBytes[0] += pcm.length;
                        if (savedBytes[0] > decodedBytes[0])
                            throw new IOException("Imported Omi archive length mismatch.");
                        saved.update(pcm);
                    } finally { Arrays.fill(pcm, (byte) 0); }
                });
                checkCancelled(cancelled);
                if (savedBytes[0] != decodedBytes[0]
                        || !MessageDigest.isEqual(expectedHash, saved.digest()))
                    throw new IOException("Imported Omi decrypted audio verification failed.");
            }, () -> Thread.currentThread().isInterrupted() || cancelled.getAsBoolean());
            return new Result(id, next, duplicate);
        } finally { Arrays.fill(raw, (byte) 0); }
    }

    private static void validate(String deviceKey, long start, byte[] records,
                                 BooleanSupplier cancelled) {
        if (deviceKey == null || deviceKey.trim().isEmpty() || deviceKey.length() > 256
                || cancelled == null || records == null || records.length == 0
                || records.length % RECORD_SIZE != 0 || records.length / RECORD_SIZE > MAX_RECORDS
                || start < 0 || start > Long.MAX_VALUE - records.length / RECORD_SIZE)
            throw new IllegalArgumentException("A bounded complete Omi batch and nonnegative sequence are required.");
    }

    private static String batchId(String deviceKey, Long ringId, long start, byte[] raw)
            throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update("NotTheOmiAIApp/omi-import/v1".getBytes(StandardCharsets.US_ASCII));
        byte[] device = deviceKey.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(device.length).array());
        digest.update(device);
        digest.update((byte) (ringId == null ? 0 : 1));
        if (ringId != null) digest.update(ByteBuffer.allocate(8).putLong(ringId).array());
        digest.update(ByteBuffer.allocate(8).putLong(start).array());
        digest.update(MessageDigest.getInstance("SHA-256").digest(raw));
        StringBuilder id = new StringBuilder("omi-import-v1-");
        for (byte value : digest.digest()) {
            id.append(Character.forDigit((value >>> 4) & 15, 16));
            id.append(Character.forDigit(value & 15, 16));
        }
        return id.toString();
    }

    private static final class Layout {
        final boolean[] reset;
        final long createdAt, pcmBytes;
        final String annotation;
        Layout(boolean[] reset, long createdAt, long pcmBytes, String annotation) {
            this.reset = reset; this.createdAt = createdAt;
            this.pcmBytes = pcmBytes; this.annotation = annotation;
        }
    }

    private interface FrameConsumer { void accept(int offset, int length) throws Exception; }
    private interface PcmWriter { void accept(byte[] pcm, int length) throws Exception; }

    /** No packet spanning a firmware overflow boundary may reach the decoder. */
    private static void frames(byte[] raw, int record, BooleanSupplier cancelled,
                               FrameConsumer consumer) throws Exception {
        int end = (record + 1) * RECORD_SIZE;
        int offset = record * RECORD_SIZE + 4;
        while (offset < end - 1) {
            checkCancelled(cancelled);
            int length = raw[offset] & 255;
            if (length == 0) { offset++; continue; }
            if (offset + 1 + length >= end) break;
            consumer.accept(offset + 1, length);
            offset += 1 + length;
        }
    }

    private static Layout inspect(byte[] raw, long importedAt, BooleanSupplier cancelled)
            throws Exception {
        int count = raw.length / RECORD_SIZE;
        boolean[] reset = new boolean[count];
        long[] samples = new long[count];
        long[] timestamps = new long[count];
        long totalSamples = 0;
        boolean trustworthy = true;
        for (int i = 0; i < count; i++) {
            checkCancelled(cancelled);
            int at = i * RECORD_SIZE;
            long timestamp = ((raw[at] & 255L) << 24) | ((raw[at + 1] & 255L) << 16)
                    | ((raw[at + 2] & 255L) << 8) | (raw[at + 3] & 255L);
            timestamps[i] = timestamp;
            if ((timestamp & UPTIME_FLAG) != 0 || timestamp < EARLIEST_UTC_SECONDS
                    || timestamp > importedAt / 1000 + 300) trustworthy = false;
            final int record = i;
            frames(raw, i, cancelled, (offset, length) -> {
                int n = OpusPacketInfo.getNumSamples(raw, offset, length, Recordings.SAMPLE_RATE);
                if (n <= 0 || n > MAX_PACKET_SAMPLES
                        || OpusPacketInfo.getNumEncodedChannels(raw, offset) != 1)
                    throw new IOException("Invalid mono Opus packet in Omi history.");
                // Validates variable frame lengths and TOC, without PLC or guessed repairs.
                OpusPacketInfo.parseOpusPacket(raw, offset, length);
                samples[record] += n;
            });
            totalSamples += samples[i];
            if (totalSamples * 2 > MAX_PCM_BYTES)
                throw new IOException("Omi decoded batch exceeds the 32 MiB import limit.");
        }
        if (totalSamples == 0) throw new IOException("Omi batch contains no audio.");
        StringBuilder gaps = new StringBuilder();
        long before = 0;
        for (int i = 1; i < count; i++) {
            before += samples[i - 1];
            long previous = timestamps[i - 1], current = timestamps[i];
            boolean domainChanged = ((previous ^ current) & UPTIME_FLAG) != 0;
            long delta = (current & ~UPTIME_FLAG) - (previous & ~UPTIME_FLAG);
            long durationCeiling = (samples[i - 1] + Recordings.SAMPLE_RATE - 1) / Recordings.SAMPLE_RATE;
            if (domainChanged || delta < 0 || (previous != 0 && current != 0 && delta > durationCeiling + 1)
                    || samples[i - 1] == 0 || samples[i] == 0) {
                reset[i] = true;
                if (domainChanged || delta < 0) trustworthy = false;
                gaps.append("\n[Omi imported gap before record ").append(i)
                        .append(" at PCM ").append(before * 1000 / Recordings.SAMPLE_RATE)
                        .append(" ms; timestamp delta ").append(delta)
                        .append(" seconds; missing audio not reconstructed]");
            }
        }
        long createdAt = trustworthy ? timestamps[0] * 1000 : importedAt;
        String original = trustworthy ? "original UTC " + Instant.ofEpochMilli(createdAt)
                + " (device timestamp range/ordering validated; device clock accuracy not independently verified)"
                : "original time unknown; using import time " + Instant.ofEpochMilli(importedAt);
        String annotation = "[Omi imported historical audio; " + original
                + "; " + count + " records; only received audio retained; timeline continuity is not guaranteed]"
                + gaps;
        return new Layout(reset, createdAt, totalSamples * 2, annotation);
    }

    private static void decode(byte[] raw, Layout layout, BooleanSupplier cancelled, PcmWriter writer)
            throws Exception {
        OpusDecoder decoder = new OpusDecoder(Recordings.SAMPLE_RATE, 1);
        short[] samples = new short[MAX_PACKET_SAMPLES];
        byte[] pcm = new byte[Recordings.MAX_CHUNK_BYTES];
        int[] used = {0};
        try {
            for (int i = 0; i < layout.reset.length; i++) {
                checkCancelled(cancelled);
                if (layout.reset[i]) decoder.resetState();
                frames(raw, i, cancelled, (offset, length) -> {
                    int expected = OpusPacketInfo.getNumSamples(raw, offset, length, Recordings.SAMPLE_RATE);
                    int n = decoder.decode(raw, offset, length, samples, 0, MAX_PACKET_SAMPLES, false);
                    if (n <= 0 || n != expected) throw new IOException("Omi Opus decode failed.");
                    for (int sample = 0; sample < n; sample++) {
                        pcm[used[0]++] = (byte) samples[sample];
                        pcm[used[0]++] = (byte) (samples[sample] >>> 8);
                        if (used[0] == pcm.length) {
                            writer.accept(pcm, used[0]);
                            Arrays.fill(pcm, (byte) 0);
                            used[0] = 0;
                        }
                    }
                    Arrays.fill(samples, (short) 0);
                });
            }
            checkCancelled(cancelled);
            if (used[0] > 0) writer.accept(pcm, used[0]);
        } finally {
            Arrays.fill(samples, (short) 0);
            Arrays.fill(pcm, (byte) 0);
            decoder.resetState();
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new CancellationException("Omi history import cancelled; no device deletion requested.");
    }
}

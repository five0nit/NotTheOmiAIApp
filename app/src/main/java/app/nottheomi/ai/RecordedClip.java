package app.nottheomi.ai;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** Strict bounded PCM-WAV reader for the packaged recordings; never a speech synthesizer. */
final class RecordedClip {
    static final int RATE = 24000, MAX_BYTES = RATE * 2 * 15;
    final byte[] pcm;
    private RecordedClip(byte[] pcm) { this.pcm = pcm; }
    void clear() { Arrays.fill(pcm, (byte) 0); }

    static RecordedClip read(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] block = new byte[8192];
        try {
            int count;
            while ((count = input.read(block)) != -1) {
                if (out.size() + count > MAX_BYTES + 4096) throw new IOException("Clip exceeds limit");
                out.write(block, 0, count);
            }
            return parse(out.toByteArray());
        } finally { Arrays.fill(block, (byte) 0); }
    }
    static RecordedClip parse(byte[] wav) throws IOException {
        if (wav.length < 44 || wav.length > MAX_BYTES + 4096 || !tag(wav, 0, "RIFF")
                || !tag(wav, 8, "WAVE") || u32(wav, 4) != wav.length - 8L)
            throw new IOException("Invalid WAV envelope");
        boolean format = false;
        int start = -1, length = 0, cursor = 12;
        while (cursor + 8 <= wav.length) {
            long size = u32(wav, cursor + 4);
            int data = cursor + 8;
            if (size > wav.length - data) throw new IOException("Truncated WAV chunk");
            if (tag(wav, cursor, "fmt ")) {
                if (format || size < 16 || u16(wav, data) != 1 || u16(wav, data + 2) != 1
                        || u32(wav, data + 4) != RATE || u32(wav, data + 8) != RATE * 2L
                        || u16(wav, data + 12) != 2 || u16(wav, data + 14) != 16)
                    throw new IOException("Only PCM16 mono 24kHz clips supported");
                format = true;
            } else if (tag(wav, cursor, "data")) {
                if (start != -1 || size == 0 || size > MAX_BYTES || size % 2 != 0)
                    throw new IOException("Invalid PCM payload");
                start = data; length = (int) size;
            }
            cursor = data + (int) size + ((int) size & 1);
        }
        if (!format || start == -1 || cursor != wav.length) throw new IOException("Incomplete WAV");
        return new RecordedClip(Arrays.copyOfRange(wav, start, start + length));
    }
    private static boolean tag(byte[] b, int at, String tag) {
        for (int i = 0; i < 4; i++) if (b[at + i] != (byte) tag.charAt(i)) return false;
        return true;
    }
    private static int u16(byte[] b, int at) { return (b[at] & 255) | ((b[at + 1] & 255) << 8); }
    private static long u32(byte[] b, int at) {
        return (b[at] & 255L) | ((b[at + 1] & 255L) << 8) | ((b[at + 2] & 255L) << 16) | ((b[at + 3] & 255L) << 24);
    }
}

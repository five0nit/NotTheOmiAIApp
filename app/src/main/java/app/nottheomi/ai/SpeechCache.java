package app.nottheomi.ai;

import android.content.Context;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;

/** Disposable, authenticated PCM; one bounded encrypted file per saved mapping, never plaintext. */
final class SpeechCache {
    static final int MAX_AUDIO = 8 * 1024 * 1024;
    private static final int MAGIC = 0x53435031;
    private SpeechCache() {}
    static final class Clip {
        final byte[] bytes;
        final int rate, channels;
        Clip(byte[] bytes, int rate, int channels) { this.bytes = bytes; this.rate = rate; this.channels = channels; }
        void clear() { Arrays.fill(bytes, (byte)0); }
    }
    static File file(Context context, String profile, int event) {
        return new File(new File(context.getCacheDir(), "prepared-speech-v1"), SpeechNotes.key(profile, event) + ".gcm");
    }
    private static byte[] aad(String profile, int event, String revision) {
        return ("prepared-pcm-v1:pocket-2.0.1:" + Locale.getDefault().toLanguageTag() + ":"
            + SpeechNotes.key(profile, event) + ":" + revision).getBytes(StandardCharsets.UTF_8);
    }
    static void remove(Context context, String profile, int event) {
        synchronized (SpeechNotes.class) { new AtomicFile(file(context, profile, event)).delete(); }
    }
    static Clip read(Context context, String profile, int event, String revision) {
        byte[] envelope = null, plain = null;
        synchronized (SpeechNotes.class) {
            try {
                if (revision.isEmpty() || !revision.equals(SpeechNotes.revision(context, profile, event))) return null;
                AtomicFile source = new AtomicFile(file(context, profile, event));
                try (FileInputStream input = source.openRead()) {
                    long length = input.getChannel().size();
                    if (length < 46 || length > MAX_AUDIO + 44) return null;
                    envelope = new byte[(int)length];
                    int offset = 0, count;
                    while (offset < envelope.length && (count = input.read(envelope, offset, envelope.length - offset)) > 0) offset += count;
                    if (offset != envelope.length || input.read() != -1) return null;
                }
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, SpeechNotes.secret(false), new GCMParameterSpec(128, envelope, 0, 12));
                cipher.updateAAD(aad(profile, event, revision));
                plain = cipher.doFinal(envelope, 12, envelope.length - 12);
                ByteBuffer data = ByteBuffer.wrap(plain);
                if (data.getInt() != MAGIC) return null;
                int rate = data.getInt(), channels = data.getInt(), size = data.getInt();
                if (!valid(rate, channels, size) || size != data.remaining()) return null;
                byte[] pcm = new byte[size]; data.get(pcm);
                return new Clip(pcm, rate, channels);
            } catch (Exception invalidOrMissing) { return null; }
            finally {
                if (plain != null) Arrays.fill(plain, (byte)0);
                if (envelope != null) Arrays.fill(envelope, (byte)0);
            }
        }
    }
    static boolean write(Context context, String profile, int event, String revision, Clip clip) {
        if (revision.isEmpty() || !valid(clip.rate, clip.channels, clip.bytes.length)) return false;
        byte[] plain = new byte[16 + clip.bytes.length];
        byte[] encrypted = null;
        try {
            ByteBuffer.wrap(plain).putInt(MAGIC).putInt(clip.rate).putInt(clip.channels).putInt(clip.bytes.length).put(clip.bytes);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, SpeechNotes.secret(false));
            cipher.updateAAD(aad(profile, event, revision));
            encrypted = cipher.doFinal(plain);
            synchronized (SpeechNotes.class) {
                // A save/clear during synthesis must never resurrect obsolete audio.
                if (!revision.equals(SpeechNotes.revision(context, profile, event))) return false;
                File target = file(context, profile, event);
                if (!target.getParentFile().isDirectory() && !target.getParentFile().mkdirs()) return false;
                AtomicFile destination = new AtomicFile(target);
                FileOutputStream output = null;
                try {
                    output = destination.startWrite(); output.write(cipher.getIV()); output.write(encrypted);
                    destination.finishWrite(output); return true;
                } catch (Exception failed) { if (output != null) destination.failWrite(output); return false; }
            }
        } catch (Exception unavailable) { return false; }
        finally {
            Arrays.fill(plain, (byte)0);
            if (encrypted != null) Arrays.fill(encrypted, (byte)0);
        }
    }
    private static boolean valid(int rate, int channels, int size) {
        return rate >= 8000 && rate <= 48000 && channels >= 1 && channels <= 2
            && size > 0 && size <= MAX_AUDIO && size % (2 * channels) == 0;
    }
}

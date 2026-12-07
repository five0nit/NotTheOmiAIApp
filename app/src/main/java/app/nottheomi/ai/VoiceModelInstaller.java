package app.nottheomi.ai;

import android.content.Context;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.BooleanSupplier;

/** Bundled-only PocketTTS weights; verified before each native load. No network. */
public final class VoiceModelInstaller {
    private static final String MANIFEST_SHA256 =
            "6de32702e7c7457bf2e0155315b03642b47978528e394bfa0863664dd38a4be5";
    private static final String[] NAMES = {"lm_flow.int8.onnx", "lm_main.int8.onnx",
            "encoder.onnx", "decoder.int8.onnx", "text_conditioner.onnx",
            "vocab.json", "token_scores.json"};
    private VoiceModelInstaller() { }

    public static synchronized File prepare(Context context, BooleanSupplier cancelled)
            throws IOException {
        requireBackgroundThread();
        checkCancelled(cancelled);
        final JSONArray files;
        try (InputStream in = context.getAssets().open("voices/model-manifest.json")) {
            byte[] data = readBounded(in, 32768, cancelled);
            if (!MANIFEST_SHA256.equals(hex(digest().digest(data))))
                throw new IOException("Voice model manifest checksum mismatch");
            JSONObject manifest = new JSONObject(new String(data, StandardCharsets.UTF_8));
            if (manifest.getInt("schema") != 1 ||
                    !"pocket-int8-2026-01-26".equals(manifest.getString("model_id")))
                throw new IOException("Unsupported voice model manifest");
            files = manifest.getJSONArray("files");
            if (files.length() != NAMES.length) throw new IOException("Invalid voice model manifest");
        } catch (org.json.JSONException e) {
            throw new IOException("Invalid voice model manifest", e);
        }
        File base = new File(context.getNoBackupFilesDir(), "voice-model-pocket-int8-2026-01-26");
        if (Files.isSymbolicLink(base.toPath())) throw new IOException("Unsafe voice model directory");
        if (!base.isDirectory() && !base.mkdirs()) throw new IOException("Voice model directory unavailable");
        try {
            for (int i = 0; i < NAMES.length; i++) {
                JSONObject item = files.getJSONObject(i);
                if (!NAMES[i].equals(item.getString("name"))) throw new IOException("Invalid model filename");
                long size = item.getLong("bytes");
                String hash = item.getString("sha256");
                if (size <= 0 || size > 100L * 1024 * 1024 || !hash.matches("[0-9a-f]{64}"))
                    throw new IOException("Invalid model metadata");
                install(context, base, NAMES[i], size, hash, cancelled);
            }
        } catch (org.json.JSONException e) {
            throw new IOException("Invalid voice model metadata", e);
        }
        checkCancelled(cancelled);
        return base;
    }

    private static void install(Context context, File base, String name, long size, String hash,
                                BooleanSupplier cancelled) throws IOException {
        File target = new File(base, name);
        if (verify(target, size, hash, cancelled)) return;
        if (base.getUsableSpace() < size + 8L * 1024 * 1024)
            throw new IOException("Insufficient space for offline voices");
        File staging = File.createTempFile(name, ".installing", base);
        try {
            MessageDigest digest = digest();
            long count = 0;
            byte[] buffer = new byte[65536];
            try (InputStream in = new BufferedInputStream(context.getAssets().open("voices/model/" + name));
                 FileOutputStream out = new FileOutputStream(staging)) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    checkCancelled(cancelled);
                    count += n;
                    if (count > size) throw new IOException("Oversized voice model");
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                }
                if (count != size || !hash.equals(hex(digest.digest())))
                    throw new IOException("Voice model checksum mismatch");
                out.getFD().sync();
            }
            checkCancelled(cancelled);
            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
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
            byte[] buffer = new byte[65536];
            int n;
            while ((n = in.read(buffer)) != -1) {
                checkCancelled(cancelled);
                digest.update(buffer, 0, n);
            }
        }
        checkCancelled(cancelled);
        return hash.equals(hex(digest.digest()));
    }

    static byte[] readBounded(InputStream in, int max, BooleanSupplier cancelled) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            checkCancelled(cancelled);
            if (out.size() > max - n) throw new IOException("Oversized voice asset");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) result.append(Character.forDigit((b >>> 4) & 15, 16))
                .append(Character.forDigit(b & 15, 16));
        return result.toString();
    }

    static void requireBackgroundThread() {
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("Offline voices must run off the UI thread");
    }

    static void checkCancelled(BooleanSupplier cancelled) throws InterruptedIOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Offline voice synthesis cancelled or timed out");
    }
}

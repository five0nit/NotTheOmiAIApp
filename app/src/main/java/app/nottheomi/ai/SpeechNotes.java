package app.nottheomi.ai;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/** Small, independently encrypted control notes; never opens the recording database. */
final class SpeechNotes {
    static final int MAX_TEXT = 1000;
    private static final String ALIAS = "omi.control.speech.v1";
    private SpeechNotes() {}
    static final class Note {
        final String text, voice, revision;
        Note(String text, String voice, String revision) { this.text = text; this.voice = voice; this.revision = revision; }
    }

    static String key(String profile, int event) {
        if (!Arrays.asList(ButtonActions.PROFILE_IDS).contains(profile) || !ButtonActions.gesture(event))
            throw new IllegalArgumentException("Invalid speech mapping");
        return "speech_v1_" + profile + "_" + ButtonEvent.key(event);
    }
    static boolean valid(String text) {
        return text != null && !text.trim().isEmpty() && text.length() <= MAX_TEXT;
    }
    static synchronized String read(Context context, String profile, int event) throws Exception {
        return readNote(context, profile, event).text;
    }
    static synchronized Note readNote(Context context, String profile, int event) throws Exception {
        String key = key(profile, event);
        SharedPreferences prefs = OmiSettingsActivity.preferences(context);
        String stored = prefs.getString(key, "");
        if (stored.isEmpty()) return new Note("", SpeechVoices.DEFAULT, "");
        if (stored.length() > 16384) throw new IllegalStateException("Invalid speech note");
        boolean version2 = stored.startsWith("v2:");
        byte[] envelope = Base64.decode(version2 ? stored.substring(3) : stored, Base64.NO_WRAP);
        if (envelope.length < 29) throw new IllegalStateException("Invalid speech note");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, secret(false), new GCMParameterSpec(128, envelope, 0, 12));
        cipher.updateAAD((version2 ? key + ":v2" : key).getBytes(StandardCharsets.UTF_8));
        byte[] plain = cipher.doFinal(envelope, 12, envelope.length - 12);
        try {
            String text = new String(plain, StandardCharsets.UTF_8);
            String voice = SpeechVoices.DEFAULT;
            if (version2) {
                JSONObject note = new JSONObject(text);
                text = note.getString("text"); voice = note.getString("voice");
                if (!SpeechVoices.valid(voice)) throw new IllegalStateException("Saved voice unavailable");
            }
            if (!valid(text)) throw new IllegalStateException("Invalid speech note");
            return new Note(text, voice, stored);
        } finally { Arrays.fill(plain, (byte)0); }
    }
    static synchronized void save(Context context, String profile, int event, String text) throws Exception {
        save(context, profile, event, text, SpeechVoices.DEFAULT);
    }
    static synchronized void save(Context context, String profile, int event, String text, String voice) throws Exception {
        String key = key(profile, event);
        if (text == null || text.length() > MAX_TEXT) throw new IllegalArgumentException("Speech note too long");
        if (!SpeechVoices.valid(voice)) throw new IllegalArgumentException("Invalid speech voice");
        SharedPreferences.Editor edit = OmiSettingsActivity.preferences(context).edit();
        if (text.trim().isEmpty()) edit.remove(key);
        else {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secret(true));
            cipher.updateAAD((key + ":v2").getBytes(StandardCharsets.UTF_8));
            byte[] plain = new JSONObject().put("text", text).put("voice", voice).toString().getBytes(StandardCharsets.UTF_8);
            try {
                byte[] encrypted = cipher.doFinal(plain);
                byte[] envelope = new byte[12 + encrypted.length];
                System.arraycopy(cipher.getIV(), 0, envelope, 0, 12);
                System.arraycopy(encrypted, 0, envelope, 12, encrypted.length);
                edit.putString(key, "v2:" + Base64.encodeToString(envelope, Base64.NO_WRAP));
            } finally { Arrays.fill(plain, (byte)0); }
        }
        if (!edit.commit()) throw new IllegalStateException("Speech note could not be saved");
        SpeechCache.remove(context, profile, event);
        ButtonActions.speechChanged();
    }
    static synchronized String revision(Context context, String profile, int event) {
        return OmiSettingsActivity.preferences(context).getString(key(profile, event), "");
    }
    static synchronized SecretKey secret(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            if (!create) throw new IllegalStateException("Speech encryption key unavailable");
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
            generator.generateKey();
        }
        SecretKey key = (SecretKey)store.getKey(ALIAS, null);
        if (key == null) throw new IllegalStateException("Speech encryption key unavailable");
        return key;
    }
}

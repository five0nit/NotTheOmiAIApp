package app.nottheomi.ai;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

/** Separate recorded-clip mappings. Never overwrites encrypted speech notes or voice caches. */
final class Soundboard {
    // A saved mode, not an asset ID. Resolve only when explicitly asked to play.
    static final String RANDOM_ID = "random";
    private Soundboard() {}
    private static boolean available(String id) {
        return RANDOM_ID.equals(id) || SoundCatalog.find(id) != null;
    }
    private static String key(String profile, int event) {
        if (!Arrays.asList(ButtonActions.PROFILE_IDS).contains(profile) || !ButtonActions.gesture(event))
            throw new IllegalArgumentException("Invalid soundboard mapping");
        return "soundboard_v1_" + profile + "_" + ButtonEvent.key(event);
    }
    static String selected(Context context, int event) {
        return selected(context, ButtonActions.profile(context), event);
    }
    static String selected(Context context, String profile, int event) {
        try {
            String id = OmiSettingsActivity.preferences(context).getString(key(profile, event), "");
            return available(id) ? id : "";
        } catch (ClassCastException invalid) { return ""; }
    }
    static String label(Context context, int event) {
        String id = selected(context, ButtonActions.profile(context), event);
        if (RANDOM_ID.equals(id)) return "Random";
        SoundCatalog.Item item = SoundCatalog.find(id);
        return item == null ? "Choose a recorded clip" : item.title;
    }
    static void assign(Context context, String profile, int event, String id) throws Exception {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Assign on main thread");
        String slot = key(profile, event);
        if (!available(id)) throw new IllegalArgumentException("Clip unavailable");
        synchronized (ButtonActions.class) {
            if (!profile.equals(ButtonActions.profile(context))) throw new IllegalStateException("Profile changed — reopen library");
            SharedPreferences prefs = OmiSettingsActivity.preferences(context);
            String actionKey = "everyday".equals(profile) ? ButtonActions.key(event) : "profile_" + profile + "_" + ButtonActions.key(event);
            // commit() publishes to memory BEFORE its disk result is known. Snapshot only
            // these two keys; null restores absence without touching notes or voice settings.
            SharedPreferences.Editor rollback = prefs.edit()
                .putString(slot, prefs.getString(slot, null))
                .putString(actionKey, prefs.getString(actionKey, null));
            // Invalidate queued presses/playback before tentative publication, even on
            // failure. Hold the same monitor used by configuration-ticket readers.
            ButtonActions.speechChanged();
            boolean saved = false;
            try {
                saved = prefs.edit().putString(slot, id).putString(actionKey, "soundboard").commit();
                if (!saved) throw new IllegalStateException("Could not save clip assignment");
            } finally {
                // apply() restores memory synchronously, then queues the previous disk state.
                // Do not mistake a failed commit for a no-op or report the assignment saved.
                if (!saved) rollback.apply();
            }
            ButtonActions.setAction(context, event, "soundboard");
        }
    }
    static SpeechPlayback preview(Context context, String id) {
        return SpeechPlayback.playClip(context, playbackId(id, ThreadLocalRandom.current()));
    }
    static String playMapping(Context context, int event) {
        preview(context, selected(context, ButtonActions.profile(context), event));
        return SpeechPlayback.status();
    }
    /** Independent uniform draws across the full library; consecutive repeats are allowed. */
    static String playbackId(String id, Random random) {
        if (!RANDOM_ID.equals(id)) return SoundCatalog.find(id) == null ? "" : id;
        int count = SoundCatalog.ITEMS.size();
        return count == 0 ? "" : SoundCatalog.ITEMS.get(random.nextInt(count)).id;
    }
    static RecordedClip load(Context context, String id) throws Exception {
        if (SoundCatalog.find(id) == null) throw new IllegalArgumentException("Unknown clip");
        try (InputStream input = context.getAssets().open("soundboard/" + id + ".wav")) {
            return RecordedClip.read(input);
        }
    }
}

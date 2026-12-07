package app.nottheomi.ai;

/** Stable, deliberately small offline voice catalogue. Never names a real speaker. */
final class SpeechVoices {
    static final String DEFAULT = "phone_default";
    static final String[] IDS = {DEFAULT, "warm_male", "deep_male", "pizza_tony", "british_butler"};
    static final String[] LABELS = {"Phone default · offline", "Warm male", "Deep male", "Pizza Tony", "British butler"};
    static final String[] DETAILS = {
        "Installed Android voice. Fast, offline; uses this phone's language.",
        "Relaxed, friendly male. Synthetic voice; English, generated on this phone.",
        "Lower-register male narrator. Synthetic voice; English, generated on this phone.",
        "Animated New York pizza-shop character. Synthetic voice; English, generated on this phone.",
        "Formal British male with dry delivery. Synthetic voice; English, generated on this phone."
    };
    private SpeechVoices() {}
    static int index(String id) {
        for (int i = 0; i < IDS.length; i++) if (IDS[i].equals(id)) return i;
        return -1;
    }
    static boolean valid(String id) { return index(id) >= 0; }
    static boolean character(String id) { return valid(id) && !DEFAULT.equals(id); }
}

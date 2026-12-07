package app.nottheomi.ai;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;

/** Storage is an explicit copy workflow, never a background reconnect side effect. */
final class OmiStorageControls {
    private static final int INK = 0xff191c18, MUTED = 0xff646a61;
    private final Activity activity;
    private final LinearLayout card;
    private final TextView details, progress;
    private final Button check, copy, cancel;

    static OmiStorageControls attach(Activity activity, LinearLayout parent) {
        return new OmiStorageControls(activity, parent);
    }

    private OmiStorageControls(Activity activity, LinearLayout parent) {
        this.activity = activity;
        card = new LinearLayout(activity); card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(16), dp(16), dp(12));
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xffe8ecdf); background.setCornerRadius(dp(14));
        card.setBackground(background);
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1, -2);
        space.setMargins(0, dp(14), 0, dp(16)); parent.addView(card, space);
        TextView title = label("Wearable memory", 22, INK);
        title.setTypeface(null, Typeface.BOLD);
        label("Saved audio on your Omi — separate from this phone's recordings.", 14, MUTED);
        details = label("Not checked", 14, INK); details.setTag("omi.storage.details");
        progress = label("", 14, INK); progress.setTag("omi.storage.progress");
        progress.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        check = button("Check wearable storage", OmiStorageSession::refresh, "omi.storage.check");
        copy = button("Import next audio block", this::confirmCopy, "omi.storage.import");
        cancel = button("Cancel import", OmiStorageSession::cancel, "omi.storage.cancel");
        label("Check does not download audio. Import needs standby, with live recording stopped. "
                + "Copies one bounded block per tap into encrypted Saved recordings for playback and offline transcription. "
                + "No delete, clear or read-cursor advance command is sent. Firmware can still flush pending audio, overwrite old audio when full or repair its stored cursor.", 13, MUTED);
        refresh();
    }

    void refresh() {
        render(OmiStorageSession.view());
    }

    void render(OmiStorageSession.View view) {
        OmiBle.StorageState storage = view.storage;
        String text;
        if (storage == null) text = "Connect for battery above, then check storage. No device-memory report yet.";
        else {
            StringBuilder b = new StringBuilder();
            b.append("Model: ").append(value(storage.model)).append("\nFirmware: ")
                    .append(value(storage.firmware)).append(" · Hardware: ").append(value(storage.hardware));
            b.append("\n").append(storage.message);
            if (storage.usedBytes >= 0) b.append("\nStored: ").append(bytes(storage.usedBytes));
            if (storage.freeBytes >= 0) b.append(" · Free: ").append(bytes(storage.freeBytes));
            if (storage.unreadPackets >= 0) b.append("\nDevice backlog: ").append(storage.unreadPackets).append(" records");
            if (storage.droppedPackets >= 0) b.append(" · Dropped: ").append(storage.droppedPackets);
            if (storage.canImport && view.nextSequence >= storage.writeSequence)
                b.append("\nThis snapshot is copied or empty. Refresh to check for newer audio.");
            if (storage.usedBytes >= 0) b.append("\nSnapshot only — refresh for current memory usage.");
            text = b.toString();
        }
        details.setText(text);
        // Avoid repeating accessibility announcements on the activity's ticker.
        if (!view.message.contentEquals(progress.getText())) progress.setText(view.message);
        check.setEnabled(view.canRefresh); copy.setEnabled(view.canImport);
        cancel.setEnabled(view.busy);
        copy.setText(view.busy ? "Import in progress…" : "Import next audio block");
    }

    private void confirmCopy() {
        OmiStorageSession.View view = OmiStorageSession.view();
        if (!view.canImport) { refresh(); return; }
        new AlertDialog.Builder(activity).setTitle("Copy stored audio to this phone?")
                .setMessage("Copy up to 1024 stored records into the encrypted local library. "
                        + "No cloud or live microphone recording. This app does not clear or reclaim the wearable copy. "
                        + "Firmware may flush pending audio or repair overwritten storage during inspection and copying. "
                        + "Repeat Import next audio block for more. Identical blocks are verified as duplicates rather than saved twice.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Import", (dialog, which) -> { OmiStorageSession.begin(); refresh(); }).show();
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(activity); view.setText(text); view.setTextSize(size);
        view.setTextColor(color); view.setPadding(0, dp(4), 0, dp(8));
        card.addView(view, new LinearLayout.LayoutParams(-1, -2)); return view;
    }
    private Button button(String text, Runnable action, String tag) {
        Button button = new Button(activity); button.setText(text); button.setAllCaps(false);
        button.setMinHeight(dp(52)); button.setTag(tag); button.setOnClickListener(v -> action.run());
        card.addView(button, new LinearLayout.LayoutParams(-1, -2)); return button;
    }
    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
    private static String value(String value) { return value == null || value.isEmpty() ? "Unknown" : value; }
    private static String bytes(long value) {
        if (value >= 1024L * 1024L) return String.format(Locale.ROOT, "%.1f MiB", value / (1024d * 1024d));
        if (value >= 1024L) return String.format(Locale.ROOT, "%.1f KiB", value / 1024d);
        return value + " B";
    }
}

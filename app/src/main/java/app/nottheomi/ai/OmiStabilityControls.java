package app.nottheomi.ai;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/** Optional standby recovery controls. Refresh is strictly read-only. */
final class OmiStabilityControls {
    private final Activity activity;
    private final OmiCompanion companion;
    private final Switch restore;
    private final TextView restoreStatus, companionStatus, diagnostics;
    private final Button associate, remove;
    private boolean binding;
    private String saveNotice = "";

    static OmiStabilityControls attach(Activity activity, LinearLayout page, Bundle state) {
        return new OmiStabilityControls(activity, page, state);
    }

    private OmiStabilityControls(Activity activity, LinearLayout page, Bundle state) {
        this.activity = activity;
        companion = new OmiCompanion(activity, state, this::refresh);
        label(page, "Connection stability", 22);
        restore = new Switch(activity); restore.setText("Restore standby controls");
        restore.setTag("omi.stability.restore"); restore.setSaveEnabled(false);
        restore.setTextSize(16); restore.setMinHeight(dp(52));
        page.addView(restore, new LinearLayout.LayoutParams(-1, -2));
        restoreStatus = label(page, "", 14); restoreStatus.setTag("omi.stability.restore.status");
        label(page, "Off by default. When enabled, only a previously connected standby session may restart after Android reclaims the app. It never starts recording. If disconnected, tap Connect explicitly first. Disconnect Omi, Forget or changing the selected device disarms restoration. Stop & save still returns to standby. Android force-stop and power restrictions can prevent recovery.", 13);
        restore.setOnCheckedChangeListener((view, enabled) -> {
            if (binding) return;
            boolean saved = OmiControlsPersistence.setEnabled(activity, enabled);
            boolean synchronizedOwner = saved && OmiCaptureService.synchronizeControlsRestoration(activity);
            saveNotice = !saved ? "Could not save the switch. Restoration is inhibited."
                    : !synchronizedOwner ? "Setting saved, but standby restoration could not be armed. Connect explicitly to retry."
                    : "";
            OmiCompanion.reconcileObservation(activity);
            refresh();
        });
        companionStatus = label(page, "", 14); companionStatus.setTag("omi.companion.status");
        associate = button(page, "Approve Android companion setup", "omi.companion.associate", () ->
                new AlertDialog.Builder(activity).setTitle("Associate the selected Omi?")
                        .setMessage("Android will show its consent chooser filtered to this exact selected Bluetooth device. Approval lets Android recognize your companion; it does not connect, pair on behalf of the chooser, confirm button readiness or start recording. Presence monitoring requires Android 12+ and Restore standby controls enabled. Cancel does not retry.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Continue to Android", (dialog, which) -> companion.associate()).show());
        remove = button(page, "Remove selected companion association", "omi.companion.remove", () ->
                new AlertDialog.Builder(activity).setTitle("Remove companion association?")
                        .setMessage("This disarms standby restoration before asking Android to remove the selected association. It does not stop an active recording. The restore preference and Android association are separate.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Remove", (dialog, which) -> companion.remove()).show());
        label(page, "Samsung: Settings → Battery → Background usage limits → Never sleeping apps. Add this app there if you want standby recovery. Menu names vary by One UI version. This app cannot verify that list or change it for you; no battery exemption is requested automatically.", 13)
                .setTag("omi.stability.samsung.guidance");
        button(page, "Open this app's Android settings", "omi.stability.settings", () -> {
            try { activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + activity.getPackageName()))); }
            catch (RuntimeException unavailable) { saveNotice = "Open Android Settings → Apps → NotTheOmiAIApp manually."; refresh(); }
        });
        diagnostics = label(page, "", 12); diagnostics.setTag("omi.stability.diagnostics");
        diagnostics.setVisibility(android.view.View.GONE); diagnostics.setTextIsSelectable(true);
        button(page, "Show connection diagnostics", "omi.stability.diagnostics.toggle", () -> {
            diagnostics.setVisibility(diagnostics.getVisibility() == android.view.View.VISIBLE
                    ? android.view.View.GONE : android.view.View.VISIBLE);
            refresh();
        });
        refresh();
    }

    void refresh() {
        boolean enabled = OmiControlsPersistence.isEnabled(activity);
        binding = true;
        try { restore.setChecked(enabled); } finally { binding = false; }
        restoreStatus.setText((!enabled ? "Off — no standby restoration."
                : OmiControlsPersistence.shouldRestore(activity)
                ? "On — standby intent armed. Recovery is best-effort, never recording."
                : "On — not armed. Connect explicitly; no recording will start.")
                + (saveNotice.isEmpty() ? "" : "\n" + saveNotice));
        companionStatus.setText(companion.status() + (companion.notice().isEmpty() ? "" : "\n" + companion.notice()));
        boolean pending = companion.pending();
        associate.setEnabled(!pending && OmiCompanion.available(activity)
                && android.bluetooth.BluetoothAdapter.checkBluetoothAddress(OmiCompanion.selectedAddress(activity))
                && !companion.associated());
        remove.setEnabled(!pending && companion.associated());
        if (diagnostics.getVisibility() == android.view.View.VISIBLE)
            diagnostics.setText("Approximate, payload-free connection snapshot (no audio, transcript or device address):\n"
                    + OmiCaptureService.connectionHealthSnapshot());
    }

    void save(Bundle state) { companion.save(state); }
    void detach() { companion.detach(); }
    boolean activityResult(int request, int result, Intent data) { return companion.activityResult(request, result, data); }
    void selectionChanging() { companion.selectionChanging(); }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
    private TextView label(LinearLayout page, String text, int size) {
        TextView view = new TextView(activity); view.setText(text); view.setTextSize(size); view.setTextColor(0xff191c18);
        view.setPadding(0, dp(8), 0, dp(6)); page.addView(view); return view;
    }
    private Button button(LinearLayout page, String text, String tag, Runnable action) {
        Button button = new Button(activity); button.setText(text); button.setAllCaps(false); button.setTag(tag);
        button.setMinHeight(dp(48)); button.setOnClickListener(view -> action.run());
        page.addView(button, new LinearLayout.LayoutParams(-1, -2)); return button;
    }
}

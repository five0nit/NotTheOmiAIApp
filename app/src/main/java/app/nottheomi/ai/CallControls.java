package app.nottheomi.ai;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/** Optional native Phone-call controls. Merely opening this UI never requests permission or connects. */
final class CallControls {
    static final int PHONE_PERMISSION = 45;
    private static final int INK = 0xff191c18, MUTED = 0xff646a61;
    private final Activity activity;
    private final Switch enabled, repeat;
    private final TextView status;
    private final Button permission;
    private boolean binding;

    static CallControls attach(Activity activity, LinearLayout page) {
        return new CallControls(activity, page);
    }

    private CallControls(Activity activity, LinearLayout page) {
        this.activity = activity;
        label(page, "Incoming Phone calls", 22, INK);
        label(page, "For normal mobile calls, separate from notification filtering. Off by default. Uses your existing Omi connection; never connects or starts recording by itself.", 13, MUTED);
        enabled = toggle(page, "Vibrate for incoming Phone calls", "omi.calls.enabled");
        repeat = toggle(page, "Repeat while ringing", "omi.calls.repeat");
        status = label(page, "", 14, INK);
        status.setTag("omi.calls.status");
        permission = new Button(activity);
        permission.setAllCaps(false);
        permission.setTag("omi.calls.permission");
        permission.setMinHeight(dp(50));
        page.addView(permission, new LinearLayout.LayoutParams(-1, -2));
        permission.setOnClickListener(v -> {
            if (CallVibrations.permissionGranted(activity)) openAppPermissions();
            else explainPermission();
        });
        enabled.setOnCheckedChangeListener((view, value) -> {
            if (binding) return;
            CallVibrations.setEnabled(activity, value);
            refresh();
            if (value && !CallVibrations.permissionGranted(activity)) explainPermission();
        });
        repeat.setOnCheckedChangeListener((view, value) -> {
            if (binding) return;
            CallVibrations.setRepeat(activity, value);
            refresh();
        });
        label(page, "Repeat sends a 500 ms pulse about every 2 seconds until the call is answered, rejected or ends. With Repeat off, requests one pulse per ringing episode. A pulse already sent can finish; busy or disconnected pulses are skipped. A 3-minute safety limit prevents a stuck ring loop. Phone silent mode and Do Not Disturb do not disable this separate Omi alert. This does not add WhatsApp/VoIP call detection.", 13, MUTED);
        label(page, "Optional Android Phone permission reads ringing / in-call / idle state only. No caller numbers, contacts, call history or call audio are read or stored. Notification access is not required for this feature. Turn the switch off to stop future call pulses; revoke Phone permission in app settings if desired.", 13, MUTED);
        refresh();
    }

    void refresh() {
        boolean on = CallVibrations.enabled(activity);
        binding = true;
        try {
            enabled.setChecked(on);
            repeat.setChecked(CallVibrations.repeat(activity));
            repeat.setEnabled(on);
        } finally { binding = false; }
        status.setText(CallVibrations.status(activity));
        permission.setText(CallVibrations.permissionGranted(activity)
                ? "Manage Phone permission" : "Allow Phone-state permission");
        permission.setEnabled(on || CallVibrations.permissionGranted(activity));
    }

    void onPermissionResult() {
        OmiCaptureService.refreshCallVibrations();
        refresh();
    }

    private void explainPermission() {
        new AlertDialog.Builder(activity).setTitle("Allow incoming-call vibrations?")
            .setMessage("Android calls this Phone permission. This app uses it only to check whether a normal mobile call is ringing, answered or ended. It does not read caller numbers or call history and cannot answer, place or record calls through this feature. Allow permission, then keep your Omi connected for buttons or recording. If Android no longer shows a permission prompt, enable Phone in this app's permissions settings.")
            .setNegativeButton("Not now", null)
            .setNeutralButton("App permissions", (d, w) -> openAppPermissions())
            .setPositiveButton("Allow Phone state", (d, w) ->
                activity.requestPermissions(new String[]{Manifest.permission.READ_PHONE_STATE}, PHONE_PERMISSION))
            .show();
    }

    private void openAppPermissions() {
        try {
            activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + activity.getPackageName())));
        } catch (RuntimeException unavailable) {
            status.setText("Open Android Settings → Apps → NotTheOmiAIApp → Permissions → Phone.");
        }
    }

    private Switch toggle(LinearLayout page, String title, String tag) {
        Switch view = new Switch(activity);
        view.setText(title); view.setTag(tag); view.setSaveEnabled(false);
        view.setTextColor(INK); view.setTextSize(16); view.setMinHeight(dp(56));
        view.setTextOff("Off"); view.setTextOn("On"); view.setShowText(true);
        page.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    private TextView label(LinearLayout page, String text, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(text); view.setTextSize(size); view.setTextColor(color);
        view.setPadding(0, dp(10), 0, dp(6));
        if (size >= 22) view.setTypeface(null, Typeface.BOLD);
        page.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }
    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
}

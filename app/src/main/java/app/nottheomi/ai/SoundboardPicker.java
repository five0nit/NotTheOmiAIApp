package app.nottheomi.ai;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Explicit original-audio selection; browsing never changes a gesture or plays audio. */
final class SoundboardPicker {
    private static final int INK = 0xff191c18, MUTED = 0xff646a61;
    private final Activity activity;
    private final int event;
    private final Runnable saved;
    private final String profile, openingClip;
    private final long configuration;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<String> categories = new ArrayList<>();
    private List<SoundCatalog.Item> filtered = new ArrayList<>();
    private AlertDialog dialog;
    private EditText search;
    private Spinner category;
    private RadioGroup rows;
    private RadioButton randomChoice;
    private TextView detail, result, playbackStatus, count;
    private Button assign, previewButton, stop;
    private SpeechPlayback preview;
    // Deliberately no first-row/current-mapping default: Assign requires an explicit choice.
    private String selectedId = "";
    private boolean closed;

    static SoundboardPicker show(Activity activity, int event, Runnable saved) {
        if (!ButtonActions.gesture(event)) throw new IllegalArgumentException("Unsupported button gesture");
        SoundboardPicker picker = new SoundboardPicker(activity, event, saved);
        picker.open();
        return picker;
    }

    private SoundboardPicker(Activity activity, int event, Runnable saved) {
        this.activity = activity;
        this.event = event;
        this.saved = saved;
        synchronized (ButtonActions.class) {
            profile = ButtonActions.profile(activity);
            configuration = ButtonActions.configurationGeneration();
            openingClip = Soundboard.selected(activity, event);
        }
    }

    private void open() {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(4), dp(20), dp(12));
        body.setSaveEnabled(false);
        String profileLabel = profile;
        for (int i = 0; i < ButtonActions.PROFILE_IDS.length; i++)
            if (profile.equals(ButtonActions.PROFILE_IDS[i])) profileLabel = ButtonActions.PROFILE_LABELS[i];
        label(body, profileLabel + " profile · " + ButtonEvent.label(event), "scope", INK);
        SoundCatalog.Item current = SoundCatalog.find(openingClip);
        label(body, Soundboard.RANDOM_ID.equals(openingClip) ? "Current clip: Random"
            : current != null ? "Current clip: " + current.title
            : openingClip == null || openingClip.isEmpty() ? "Current clip: none" : "Current clip unavailable",
            "current", MUTED);
        label(body, "Choose original audio, not a recreated voice. Assign replaces this gesture's action; "
            + "any saved spoken text is kept. Browsing is silent. Preview plays aloud on this phone.", "help", MUTED);

        detail = label(body, "No clip selected", "detail", INK);
        detail.setTextSize(16);
        result = label(body, "Select a clip, then Preview or Assign. Nothing is assigned automatically.", "status", MUTED);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        playbackStatus = label(body, "", "playback", MUTED);
        stop = new Button(activity);
        stop.setText("Stop preview");
        stop.setAllCaps(false);
        identify(stop, "stop", "Stop only this soundboard preview");
        stop.setMinHeight(dp(48));
        stop.setOnClickListener(view -> {
            stopPreview();
            result.setText("Preview stopped. Your gesture is unchanged.");
            refreshPlayback();
        });
        body.addView(stop, new LinearLayout.LayoutParams(-1, -2));

        // Random is a mode, not a pretend WAV or a search-filtered subset.
        randomChoice = new RadioButton(activity);
        identify(randomChoice, "item.random", "Random — choose from all clips on each press");
        randomChoice.setText("Random\nPick from all clips on each press");
        randomChoice.setTextColor(INK);
        randomChoice.setTextSize(15);
        randomChoice.setMinHeight(dp(56));
        randomChoice.setOnClickListener(view -> {
            if (closed) return;
            stopPreview();
            rows.clearCheck();
            selectedId = Soundboard.RANDOM_ID;
            result.setText("Selected: Random. Tap Assign to pick a random clip on each press.");
            refreshSelection();
        });
        body.addView(randomChoice, new LinearLayout.LayoutParams(-1, -2));

        search = new EditText(activity);
        identify(search, "search", "Search audio clips");
        search.setHint("Search audio clips");
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        search.setFilters(new InputFilter[] {new InputFilter.LengthFilter(200)});
        search.setMinHeight(dp(48));
        body.addView(search, new LinearLayout.LayoutParams(-1, -2));
        category = new Spinner(activity);
        identify(category, "category", "Audio clip category");
        LinkedHashSet<String> names = new LinkedHashSet<>();
        names.add("All");
        names.add("Movie clips");
        names.add("TV clips");
        names.add("Sound effects");
        for (SoundCatalog.Item item : SoundCatalog.ITEMS)
            if (item.category != null && !item.category.isEmpty()) names.add(item.category);
        categories.addAll(names);
        ArrayAdapter<String> categoryAdapter = new ArrayAdapter<>(activity,
            android.R.layout.simple_spinner_item, categories);
        categoryAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        category.setAdapter(categoryAdapter);
        category.setMinimumHeight(dp(52));
        body.addView(category, new LinearLayout.LayoutParams(-1, -2));
        count = label(body, "", "count", MUTED);
        rows = new RadioGroup(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setTag("omi.sound.results");
        rows.setSaveEnabled(false);
        body.addView(rows, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(activity);
        scroll.setTag("omi.sound.scroll");
        scroll.setSaveEnabled(false);
        scroll.setFillViewport(true);
        scroll.addView(body);
        dialog = new AlertDialog.Builder(activity)
            .setTitle(ButtonEvent.label(event) + " · soundboard")
            .setView(scroll).setNegativeButton("Cancel", null)
            .setPositiveButton("Assign", null).setNeutralButton("Preview", null).create();
        dialog.setOnDismissListener(ignored -> {
            closed = true;
            main.removeCallbacks(ticker);
            stopPreview();
        });
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            public void onTextChanged(CharSequence text, int start, int before, int count) { filter(); }
            public void afterTextChanged(Editable text) {}
        });
        category.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { filter(); }
            public void onNothingSelected(AdapterView<?> parent) { filter(); }
        });
        filter();
        dialog.show();
        // Configure synchronously after button inflation, before yielding to queued input.
        assign = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        identify(assign, "assign", "Assign selected audio clip");
        assign.setOnClickListener(view -> assign());
        previewButton = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        identify(previewButton, "preview", "Preview selected audio clip aloud");
        previewButton.setOnClickListener(view -> preview());
        identify(dialog.getButton(AlertDialog.BUTTON_NEGATIVE), "cancel", "Cancel soundboard selection");
        refreshSelection();
        main.post(ticker);
        if (dialog.getWindow() != null)
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void filter() {
        if (closed) return;
        int position = category.getSelectedItemPosition();
        String categoryName = position >= 0 && position < categories.size() ? categories.get(position) : "All";
        filtered = SoundCatalog.search(search.getText().toString(), categoryName);
        if (!selectedId.isEmpty() && !visible(selectedId)) {
            stopPreview();
            selectedId = "";
            result.setText("Selection cleared by this filter. Choose a visible clip before assigning.");
        }
        rows.removeAllViews();
        rows.clearCheck();
        for (SoundCatalog.Item item : filtered) {
            RadioButton row = new RadioButton(activity);
            row.setId(View.generateViewId());
            identify(row, "item." + item.id, item.title + ", " + item.category);
            row.setText(item.title + "\n" + item.category);
            row.setTextSize(15);
            row.setTextColor(INK);
            row.setMinHeight(dp(56));
            row.setPadding(dp(4), dp(8), dp(4), dp(8));
            row.setChecked(item.id.equals(selectedId));
            row.setOnClickListener(view -> {
                if (closed || !visible(item.id)) return;
                stopPreview();
                selectedId = item.id;
                result.setText("Selected: " + item.title + ". Tap Assign to use this clip for this gesture.");
                refreshSelection();
            });
            rows.addView(row, new RadioGroup.LayoutParams(-1, -2));
        }
        count.setText(filtered.isEmpty() ? SoundCatalog.ITEMS.isEmpty()
            ? "No audio clips available. Close this picker and check the soundboard setup."
            : "No matches. Try another search or category."
            : filtered.size() + (filtered.size() == 1 ? " clip" : " clips"));
        refreshSelection();
    }

    private boolean visible(String id) {
        if (Soundboard.RANDOM_ID.equals(id)) return true;
        for (SoundCatalog.Item item : filtered) if (item.id.equals(id)) return true;
        return false;
    }

    private String selection() {
        return selectedId.isEmpty() || !visible(selectedId) ? "" : selectedId;
    }

    private boolean configurationCurrent() {
        synchronized (ButtonActions.class) {
            return configuration == ButtonActions.configurationGeneration()
                && profile.equals(ButtonActions.profile(activity));
        }
    }

    private void refreshSelection() {
        String id = selection();
        SoundCatalog.Item item = SoundCatalog.find(id);
        boolean random = Soundboard.RANDOM_ID.equals(id);
        boolean chosen = random || item != null;
        randomChoice.setChecked(random);
        detail.setText(random ? "Random\nEach press plays one clip chosen from the full library. Repeats are possible."
            : item == null ? "No clip selected"
            : item.title + "\n" + item.category + " · original audio\n" + item.text);
        boolean current = configurationCurrent();
        if (assign != null) {
            assign.setEnabled(!closed && chosen && current);
            assign.setContentDescription(random ? "Assign Random"
                : item == null ? "Assign selected audio clip" : "Assign " + item.title);
        }
        if (previewButton != null) previewButton.setEnabled(!closed && chosen);
        if (!current) result.setText("Profile or controls changed — close and reopen soundboard before assigning.");
        refreshPlayback();
    }

    private void preview() {
        if (closed || !dialog.isShowing()) return;
        String id = selection();
        if (id.isEmpty()) { refreshSelection(); return; }
        stopPreview();
        try {
            preview = Soundboard.preview(activity, id);
            result.setText("Preview only — your gesture is unchanged.");
        } catch (Exception unavailable) {
            result.setText("This clip could not be previewed. Check that its original audio is available.");
        }
        refreshPlayback();
    }

    private void assign() {
        if (closed || !dialog.isShowing()) return;
        String id = selection();
        if (id.isEmpty()) { refreshSelection(); return; }
        stopPreview();
        try {
            // Hold the same monitor as ButtonActions setters through validation and publication.
            synchronized (ButtonActions.class) {
                if (!configurationCurrent()) { refreshSelection(); return; }
                Soundboard.assign(activity, profile, event, id);
            }
        } catch (Exception unavailable) {
            result.setText("Could not assign this clip. Check the gesture's current action before retrying.");
            return;
        }
        try { if (saved != null) saved.run(); }
        finally { dismiss(); }
    }

    private void stopPreview() {
        SpeechPlayback owned = preview;
        preview = null;
        if (owned != null) owned.stopOwned();
        if (stop != null) stop.setEnabled(false);
    }

    /** The host calls this from onPause; returning never automatically resumes playback. */
    void pause() {
        boolean hadPreview = preview != null;
        stopPreview();
        if (!closed && hadPreview) result.setText("Preview stopped. Tap Preview to play again.");
        if (!closed) refreshPlayback();
    }

    void dismiss() {
        closed = true;
        main.removeCallbacks(ticker);
        stopPreview();
        if (dialog != null) dialog.dismiss();
    }

    private void refreshPlayback() {
        if (stop != null) stop.setEnabled(!closed && preview != null && SpeechPlayback.busy());
        String status = "Audio: " + SpeechPlayback.status();
        if (playbackStatus != null && !status.contentEquals(playbackStatus.getText())) playbackStatus.setText(status);
    }

    private final Runnable ticker = new Runnable() {
        public void run() {
            if (closed || dialog == null || !dialog.isShowing()) return;
            if (!configurationCurrent()) {
                if (assign != null) assign.setEnabled(false);
                result.setText("Profile or controls changed — close and reopen soundboard before assigning.");
            }
            refreshPlayback();
            main.postDelayed(this, 200);
        }
    };

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }

    private void identify(View view, String name, String description) {
        view.setTag("omi.sound." + name);
        view.setContentDescription(description);
        view.setSaveEnabled(false);
    }

    private TextView label(LinearLayout parent, String text, String name, int color) {
        TextView label = new TextView(activity);
        label.setTag("omi.sound." + name);
        label.setSaveEnabled(false);
        label.setText(text);
        label.setTextSize(14);
        label.setTextColor(color);
        label.setPadding(0, dp(8), 0, dp(6));
        parent.addView(label, new LinearLayout.LayoutParams(-1, -2));
        return label;
    }
}

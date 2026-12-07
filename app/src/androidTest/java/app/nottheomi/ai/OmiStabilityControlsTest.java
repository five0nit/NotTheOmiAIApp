package app.nottheomi.ai;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.test.ActivityInstrumentationTestCase2;
import android.view.View;
import android.widget.Switch;
import android.widget.TextView;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Dedicated speechtest emulator only. No wearable, chooser approval or recording. */
@SuppressWarnings({"deprecation", "unchecked"})
public final class OmiStabilityControlsTest extends ActivityInstrumentationTestCase2<OmiSettingsActivity> {
    private Context context;
    private SharedPreferences prefs, companionPrefs;
    private Map<String, ?> saved, savedCompanion;
    private OmiSettingsActivity activity;
    private String oldControlsState;
    public OmiStabilityControlsTest() { super(OmiSettingsActivity.class); }

    @Override protected void setUp() throws Exception {
        super.setUp();
        context = getInstrumentation().getTargetContext();
        assertEquals("app.nottheomi.ai.speechtest", context.getPackageName());
        assertTrue("Dedicated emulator only", "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive); assertFalse(CaptureService.active);
        assertFalse("Do not overwrite an armed test environment", OmiControlsPersistence.shouldRestore(context));
        prefs = OmiSettingsActivity.preferences(context); companionPrefs = OmiCompanion.prefs(context);
        saved = new HashMap<>(prefs.getAll()); savedCompanion = new HashMap<>(companionPrefs.getAll());
        assertTrue(OmiControlsPersistence.setEnabled(context, false));
        assertTrue(prefs.edit().remove("restore_controls_enabled").remove("address").remove("name").commit());
        oldControlsState = OmiCaptureService.controlsState;
        setActivityIntent(new Intent(context, OmiSettingsActivity.class));
        setActivityInitialTouchMode(true);
    }

    @Override protected void tearDown() throws Exception {
        try {
            OmiCaptureService.controlsActive = false; OmiCaptureService.controlsState = oldControlsState;
            if (activity != null) main(() -> activity.finish());
            assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive); assertFalse(CaptureService.active);
            if (prefs != null && saved != null) restore(prefs, saved);
            if (companionPrefs != null && savedCompanion != null) restore(companionPrefs, savedCompanion);
        } finally { super.tearDown(); }
    }

    static void restore(SharedPreferences prefs, Map<String, ?> values) {
        SharedPreferences.Editor editor = prefs.edit().clear();
        for (Map.Entry<String, ?> item : values.entrySet()) {
            String key = item.getKey(); Object value = item.getValue();
            if (value instanceof String) editor.putString(key, (String) value);
            else if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
            else if (value instanceof Integer) editor.putInt(key, (Integer) value);
            else if (value instanceof Long) editor.putLong(key, (Long) value);
            else if (value instanceof Float) editor.putFloat(key, (Float) value);
            else if (value instanceof Set) editor.putStringSet(key, (Set<String>) value);
        }
        assertTrue(editor.commit());
    }
    private void main(Runnable action) { getInstrumentation().runOnMainSync(action); getInstrumentation().waitForIdleSync(); }
    private View view(String tag) { return activity.getWindow().getDecorView().findViewWithTag(tag); }
    private String text(String tag) { return ((TextView) view(tag)).getText().toString(); }
    private void open() { activity = getActivity(); getInstrumentation().waitForIdleSync(); }

    public void testPanelIsDefaultOffAndOpeningDoesNotConnect() {
        open();
        assertFalse(((Switch) view("omi.stability.restore")).isChecked());
        assertFalse(OmiControlsPersistence.isEnabled(context)); assertNull(OmiControlsPersistence.restoreIntent(context));
        assertTrue(text("omi.stability.restore.status").contains("Off"));
        assertNotNull(view("omi.controls.connect")); assertNotNull(view("omi.connection.status"));
        assertNotNull(view("omi.companion.associate")); assertNotNull(view("omi.companion.remove"));
        assertFalse(view("omi.companion.associate").isEnabled());
        assertTrue(text("omi.stability.samsung.guidance").contains("Never sleeping apps"));
        assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive);
    }

    public void testEnablingDisconnectedNeedsExplicitConnectAndNeverRecords() {
        prefs.edit().putString("address", "AA:BB:CC:DD:EE:FF").commit(); open();
        main(() -> ((Switch) view("omi.stability.restore")).setChecked(true));
        assertTrue(OmiControlsPersistence.isEnabled(context)); assertFalse(OmiControlsPersistence.shouldRestore(context));
        assertNull(OmiControlsPersistence.restoreIntent(context));
        assertTrue(text("omi.stability.restore.status").contains("Connect explicitly"));
        assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive);
        main(() -> ((Switch) view("omi.stability.restore")).setChecked(false));
        assertFalse(OmiControlsPersistence.isEnabled(context)); assertNull(OmiControlsPersistence.restoreIntent(context));
    }

    public void testConnectionStatusUsesHealthNotGattBoolean() {
        String[] health = {"Linked — preparing button controls", "Buttons ready", "Linked — button controls unavailable (degraded)", "Reconnecting"};
        try {
            OmiCaptureService.controlsActive = true;
            for (String value : health) {
                OmiCaptureService.controlsState = value;
                assertEquals(value + " — no audio saved", OmiSettingsActivity.connectionStatus());
            }
        } finally { OmiCaptureService.controlsActive = false; OmiCaptureService.controlsState = oldControlsState; }
    }

    public void testApprovalExplanationBackDoesNotCreateRequest() {
        prefs.edit().putString("address", "AA:BB:CC:DD:EE:FF").commit(); open();
        if (!OmiCompanion.available(context)) {
            assertFalse(view("omi.companion.associate").isEnabled()); return;
        }
        Map<String, ?> before = new HashMap<>(companionPrefs.getAll());
        assertTrue(view("omi.companion.associate").isEnabled());
        main(() -> view("omi.companion.associate").performClick());
        getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        getInstrumentation().waitForIdleSync();
        assertFalse("Back should dismiss the explanation, not finish the Activity", activity.isFinishing());
        assertEquals(before, companionPrefs.getAll());
        assertFalse(OmiControlsPersistence.isEnabled(context));
        assertNull(OmiControlsPersistence.restoreIntent(context));
        assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive);
    }

    public void testReadOnlyDiagnosticsAndStaleChooserResultCannotStart() {
        open();
        main(() -> view("omi.stability.diagnostics.toggle").performClick());
        String diagnostics = text("omi.stability.diagnostics");
        assertTrue(diagnostics.contains("payload-free")); assertTrue(diagnostics.contains("controls_active=false"));
        assertFalse(diagnostics.contains("AA:BB:CC:DD:EE:FF"));
        main(() -> activity.onActivityResult(OmiCompanion.REQUEST_ASSOCIATION, android.app.Activity.RESULT_OK, new Intent()));
        assertNull(OmiControlsPersistence.restoreIntent(context));
        assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive);
    }
}

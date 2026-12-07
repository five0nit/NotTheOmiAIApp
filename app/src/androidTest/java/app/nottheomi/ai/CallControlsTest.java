package app.nottheomi.ai;

import android.Manifest;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.test.ActivityInstrumentationTestCase2;
import android.view.View;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Disposable emulator only; UI/permission boundary tests, never grants permission or connects BLE. */
@SuppressWarnings("deprecation")
public final class CallControlsTest extends ActivityInstrumentationTestCase2<OmiSettingsActivity> {
    private static final String PREFIX = "incoming_calls_";
    private Context context;
    private SharedPreferences prefs;
    private Map<String, ?> saved;
    private OmiSettingsActivity activity;
    public CallControlsTest() { super(OmiSettingsActivity.class); }

    @Override protected void setUp() throws Exception {
        super.setUp();
        assertTrue("Dedicated emulator only", "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        assertNoCapture();
        context = getInstrumentation().getTargetContext();
        prefs = context.getSharedPreferences("omi", Context.MODE_PRIVATE);
        saved = new HashMap<>(prefs.getAll());
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : saved.keySet()) if (key.startsWith(PREFIX)) editor.remove(key);
        assertTrue(editor.commit());
        setActivityInitialTouchMode(true);
    }

    @Override protected void tearDown() throws Exception {
        try {
            main(() -> { if (activity != null) activity.finish(); });
            if (prefs != null && saved != null) {
                CallVibrations.setEnabled(context, false);
                SharedPreferences.Editor editor = prefs.edit();
                for (String key : prefs.getAll().keySet()) if (key.startsWith(PREFIX)) editor.remove(key);
                for (Map.Entry<String, ?> entry : saved.entrySet()) {
                    String key = entry.getKey(); Object value = entry.getValue();
                    if (!key.startsWith(PREFIX)) continue;
                    if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
                    else if (value instanceof String) editor.putString(key, (String) value);
                    else if (value instanceof Integer) editor.putInt(key, (Integer) value);
                    else if (value instanceof Long) editor.putLong(key, (Long) value);
                    else if (value instanceof Float) editor.putFloat(key, (Float) value);
                    else if (value instanceof Set) editor.putStringSet(key, (Set<String>) value);
                }
                assertTrue(editor.commit());
            }
            assertNoCapture();
        } finally { super.tearDown(); }
    }

    public void testDefaultsAndOpeningSettingsArePassive() throws Exception {
        assertFalse(CallVibrations.enabled(context));
        assertTrue(CallVibrations.repeat(context));
        boolean permissionBefore = CallVibrations.permissionGranted(context);
        Map<String, ?> before = new HashMap<>(prefs.getAll());
        open();
        main(() -> {
            assertFalse(enabled().isChecked()); assertTrue(repeat().isChecked());
            assertFalse(repeat().isEnabled());
            assertTrue(status().getText().length() > 0);
            assertEquals(permissionBefore, permission().isEnabled());
        });
        for (Map.Entry<String, ?> entry : before.entrySet())
            if (entry.getKey().startsWith(PREFIX)) assertEquals(entry.getValue(), prefs.getAll().get(entry.getKey()));
        assertEquals(permissionBefore, CallVibrations.permissionGranted(context));
        assertNoCapture();
        captureCallSection();
    }

    public void testSavedPreferencesSurviveActualActivityRecreation() throws Exception {
        CallVibrations.setEnabled(context, true);
        CallVibrations.setRepeat(context, false);
        open();
        main(() -> { assertTrue(enabled().isChecked()); assertFalse(repeat().isChecked()); });
        Instrumentation.ActivityMonitor monitor = getInstrumentation().addMonitor(OmiSettingsActivity.class.getName(), null, false);
        try {
            main(() -> activity.recreate());
            android.app.Activity recreated = getInstrumentation().waitForMonitorWithTimeout(monitor, 5000);
            assertNotNull("Activity recreation not observed", recreated);
            assertNotSame(activity, recreated);
            activity = (OmiSettingsActivity) recreated;
            getInstrumentation().waitForIdleSync();
            main(() -> { assertTrue(enabled().isChecked()); assertFalse(repeat().isChecked()); assertTrue(repeat().isEnabled()); });
        } finally { getInstrumentation().removeMonitor(monitor); }
        assertTrue(CallVibrations.enabled(context)); assertFalse(CallVibrations.repeat(context));
        assertNoCapture();
    }

    public void testToggleOffAndRepeatChangeDoNotTouchNotificationPreferences() throws Exception {
        Map<String, Object> notificationBefore = notificationPreferences();
        CallVibrations.setEnabled(context, true); CallVibrations.setRepeat(context, true);
        open();
        main(() -> { repeat().performClick(); enabled().performClick(); });
        assertFalse(CallVibrations.repeat(context)); assertFalse(CallVibrations.enabled(context));
        main(() -> { assertFalse(repeat().isEnabled()); assertFalse(enabled().isChecked()); });
        assertEquals(notificationBefore, notificationPreferences());
        assertNoCapture();
    }

    public void testPermissionResultRefreshDoesNotConnectOrEnable() throws Exception {
        open();
        boolean before = CallVibrations.permissionGranted(context);
        main(() -> activity.onRequestPermissionsResult(CallControls.PHONE_PERMISSION,
                new String[]{Manifest.permission.READ_PHONE_STATE}, new int[]{PackageManager.PERMISSION_DENIED}));
        assertFalse(CallVibrations.enabled(context));
        assertEquals(before, CallVibrations.permissionGranted(context));
        assertNoCapture();
    }

    public void testResumeRefreshesExistingControllerWithoutPhoneOrBleEvent() throws Exception {
        open();
        java.util.concurrent.atomic.AtomicBoolean granted = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger pulses = new java.util.concurrent.atomic.AtomicInteger();
        CallVibrations controller = new CallVibrations(new CallVibrations.Scheduler() {
            public void after(Runnable task, long delay) {} public void remove(Runnable task) {}
        }, () -> 1000, () -> granted.get() ? 1 : -1,
                () -> new CallVibrations.Policy(true, true, 0), () -> true,
                guard -> { if (guard.getAsBoolean()) pulses.incrementAndGet(); }, new CallVibrations.Lease() {
            public boolean acquire(long timeout) { return true; } public void release() {}
        });
        java.lang.reflect.Field owner = OmiCaptureService.class.getDeclaredField("owner");
        java.lang.reflect.Field ble = OmiCaptureService.class.getDeclaredField("ble");
        java.lang.reflect.Field call = OmiCaptureService.class.getDeclaredField("callVibrations");
        owner.setAccessible(true); ble.setAccessible(true); call.setAccessible(true);
        assertNull("No real service owner may be replaced", owner.get(null));
        OmiCaptureService[] synthetic = new OmiCaptureService[1];
        try {
            main(() -> {
                synthetic[0] = new OmiCaptureService();
                // Constructor only. No BLE connection, service start, capture or system permission change.
                OmiBle dormant = new OmiBle(activity, new OmiBle.Listener() {
                    public void onDevice(String a, String n) {} public void onPcm(short[] s) {}
                    public void onStatus(String s) {} public void onGap() {} public void onButton(int e) {}
                });
                try { ble.set(synthetic[0], dormant); call.set(synthetic[0], controller); owner.set(null, synthetic[0]); }
                catch (ReflectiveOperationException e) { throw new AssertionError(e); }
                OmiCaptureService.controlsActive = true;
                controller.refresh();
            });
            assertEquals("Synthetic permission denial blocks ring", 0, pulses.get());
            granted.set(true);
            main(() -> { activity.onPause(); activity.onResume(); });
            assertEquals("Actual onResume must reach existing controller after grant", 1, pulses.get());
            main(() -> { activity.onPause(); activity.onResume(); });
            assertEquals("Repeated resume must not duplicate first pulse", 1, pulses.get());
        } finally {
            main(() -> {
                controller.close();
                try { owner.set(null, null); if (synthetic[0] != null) { ble.set(synthetic[0], null); call.set(synthetic[0], null); } }
                catch (ReflectiveOperationException e) { throw new AssertionError(e); }
                OmiCaptureService.controlsActive = false;
            });
        }
        assertFalse(CallVibrations.enabled(context));
        assertNoCapture();
    }

    public void testManifestPermissionAndReceiverPrivacyBoundary() throws Exception {
        PackageManager manager = context.getPackageManager();
        PackageInfo info = manager.getPackageInfo(context.getPackageName(), PackageManager.GET_PERMISSIONS | PackageManager.GET_CONFIGURATIONS);
        assertTrue(Arrays.asList(info.requestedPermissions).contains(Manifest.permission.READ_PHONE_STATE));
        for (String forbidden : new String[]{Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_PHONE_NUMBERS,
                Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.READ_CONTACTS,
                Manifest.permission.INTERNET}) {
            assertFalse("Unexpected permission " + forbidden, Arrays.asList(info.requestedPermissions).contains(forbidden));
        }
        ActivityInfo receiver = manager.getReceiverInfo(new ComponentName(context, PhoneCallReceiver.class), 0);
        assertTrue(receiver.exported);
        assertEquals("android.permission.MODIFY_PHONE_STATE", receiver.permission);
        boolean optionalTelephony = false;
        for (FeatureInfo feature : info.reqFeatures) {
            if (PackageManager.FEATURE_TELEPHONY.equals(feature.name)) {
                optionalTelephony = true;
                assertEquals(0, feature.flags & FeatureInfo.FLAG_REQUIRED);
            }
        }
        assertTrue("Telephony must remain optional", optionalTelephony);
    }

    public void testReceiverNeverReadsCallerExtrasOrStartsConnection() {
        Intent unexpected = new Intent("synthetic.unrelated");
        new PhoneCallReceiver().onReceive(context, unexpected);
        Intent phone = new Intent("android.intent.action.PHONE_STATE") {
            @Override public String getStringExtra(String key) { throw new AssertionError("Receiver read private extras: " + key); }
        };
        new PhoneCallReceiver().onReceive(context, phone);
        assertNoCapture();
    }

    private void captureCallSection() throws Exception {
        main(() -> {
            android.widget.LinearLayout page = (android.widget.LinearLayout) enabled().getParent();
            View heading = page.getChildAt(page.indexOfChild(enabled()) - 2);
            android.view.ViewParent parent = page.getParent();
            while (!(parent instanceof android.widget.ScrollView)) parent = parent.getParent();
            android.widget.ScrollView scroll = (android.widget.ScrollView) parent;
            android.graphics.Rect bounds = new android.graphics.Rect(0, 0, heading.getWidth(), heading.getHeight());
            scroll.offsetDescendantRectToMyCoords(heading, bounds);
            scroll.scrollTo(0, bounds.top);
        });
        android.os.SystemClock.sleep(250);
        main(() -> {
            android.graphics.Rect bounds = new android.graphics.Rect();
            assertTrue(enabled().getGlobalVisibleRect(bounds));
            assertTrue(repeat().getGlobalVisibleRect(bounds));
            assertTrue(permission().getGlobalVisibleRect(bounds));
        });
        android.graphics.Bitmap image = getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull("Actual Android system screenshot", image);
        try (java.io.FileOutputStream output = new java.io.FileOutputStream(
                new java.io.File(context.getExternalFilesDir(null), "incoming-calls-settings.png"))) {
            assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output));
        } finally { image.recycle(); }
    }
    private void open() { activity = getActivity(); getInstrumentation().waitForIdleSync(); }
    private View view(String tag) { return activity.getWindow().getDecorView().findViewWithTag(tag); }
    private Switch enabled() { return (Switch) view("omi.calls.enabled"); }
    private Switch repeat() { return (Switch) view("omi.calls.repeat"); }
    private Button permission() { return (Button) view("omi.calls.permission"); }
    private TextView status() { return (TextView) view("omi.calls.status"); }
    private void main(Runnable task) throws Exception { getInstrumentation().runOnMainSync(task); getInstrumentation().waitForIdleSync(); }
    private Map<String, Object> notificationPreferences() {
        Map<String, Object> result = new HashMap<>();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet())
            if (entry.getKey().startsWith("notification_vibrations_")) result.put(entry.getKey(), entry.getValue());
        return result;
    }
    private void assertNoCapture() {
        assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive);
        assertFalse(CaptureService.active);
    }
}

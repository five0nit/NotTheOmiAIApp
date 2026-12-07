package app.nottheomi.ai;

import android.app.Activity;
import android.bluetooth.le.ScanFilter;
import android.companion.AssociationRequest;
import android.companion.BluetoothLeDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.test.ActivityInstrumentationTestCase2;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Real Android boundary fixtures. No actual association/consent, wearable or service launch. */
@SuppressWarnings("deprecation")
public final class CompanionPresenceTest extends ActivityInstrumentationTestCase2<OmiSettingsActivity> {
    private static final String ADDRESS = "AA:BB:CC:DD:EE:FF";
    private Context context;
    private SharedPreferences prefs, companionPrefs;
    private Map<String, ?> saved, savedCompanion;
    private OmiSettingsActivity activity;
    public CompanionPresenceTest() { super(OmiSettingsActivity.class); }

    @Override protected void setUp() throws Exception {
        super.setUp(); context = getInstrumentation().getTargetContext();
        assertEquals("app.nottheomi.ai.speechtest", context.getPackageName());
        assertTrue("Dedicated emulator only", "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive); assertFalse(CaptureService.active);
        assertFalse(OmiControlsPersistence.shouldRestore(context));
        prefs = OmiSettingsActivity.preferences(context); companionPrefs = OmiCompanion.prefs(context);
        saved = new HashMap<>(prefs.getAll()); savedCompanion = new HashMap<>(companionPrefs.getAll());
        assertTrue(OmiControlsPersistence.setEnabled(context, false));
        assertTrue(prefs.edit().putString("address", ADDRESS).commit());
        assertTrue(companionPrefs.edit().clear().commit());
        // These tests must not observe, revoke, or reuse any real approved association.
        if (OmiCompanion.available(context)) assertTrue(new OmiCompanion.Boundary(context).associations().isEmpty());
        setActivityIntent(new Intent(context, OmiSettingsActivity.class));
    }

    @Override protected void tearDown() throws Exception {
        try {
            if (activity != null) main(() -> activity.finish());
            assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive); assertFalse(CaptureService.active);
            if (prefs != null && saved != null) OmiStabilityControlsTest.restore(prefs, saved);
            if (companionPrefs != null && savedCompanion != null) OmiStabilityControlsTest.restore(companionPrefs, savedCompanion);
        } finally { super.tearDown(); }
    }
    private void main(Runnable action) { getInstrumentation().runOnMainSync(action); getInstrumentation().waitForIdleSync(); }
    private void open() { activity = getActivity(); getInstrumentation().waitForIdleSync(); }
    private Bundle pending(String epoch) {
        assertTrue(companionPrefs.edit().putString("request_epoch", epoch).putString("request_address", ADDRESS).commit());
        Bundle bundle = new Bundle(); bundle.putString("companion.address", ADDRESS);
        bundle.putString("companion.epoch", epoch); bundle.putBoolean("companion.chooser", true); return bundle;
    }

    public void testExactSelectedMacFilterAndNoCompanionProfile() {
        AssociationRequest actual = OmiCompanion.associationRequest(ADDRESS);
        BluetoothLeDeviceFilter expected = new BluetoothLeDeviceFilter.Builder().setScanFilter(
                new ScanFilter.Builder().setDeviceAddress(ADDRESS).build()).build();
        assertEquals(expected, OmiCompanion.selectedDeviceFilter(ADDRESS));
        assertFalse(expected.equals(OmiCompanion.selectedDeviceFilter("11:22:33:44:55:66")));
        assertTrue(actual.isSingleDevice());
        // AssociationRequest.equals includes hidden creationTime on Android 13;
        // comparing independently built requests would be a timing-dependent test.
        android.os.Parcel parcel = android.os.Parcel.obtain();
        try {
            actual.writeToParcel(parcel, 0); parcel.setDataPosition(0);
            assertEquals(actual, AssociationRequest.CREATOR.createFromParcel(parcel));
        } finally { parcel.recycle(); }
        if (Build.VERSION.SDK_INT >= 31) assertNull(actual.getDeviceProfile());
        if (Build.VERSION.SDK_INT >= 33) assertFalse(actual.isSelfManaged());
        try { OmiCompanion.associationRequest("not-a-mac"); fail("Malformed selection accepted"); }
        catch (IllegalArgumentException expectedFailure) { }
    }

    public void testManifestServiceIsSystemBoundAndApiGuarded() throws Exception {
        ComponentName component = new ComponentName(context.getPackageName(), "app.nottheomi.ai.OmiCompanionService");
        ServiceInfo service = context.getPackageManager().getServiceInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS);
        assertTrue(service.exported); assertEquals("android.permission.BIND_COMPANION_DEVICE_SERVICE", service.permission);
        assertEquals(Build.VERSION.SDK_INT >= 31, service.enabled);
        PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), PackageManager.GET_PERMISSIONS);
        assertTrue(Arrays.asList(info.requestedPermissions).contains("android.permission.REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE"));
        assertTrue(Arrays.asList(info.requestedPermissions).contains("android.permission.REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND"));
        assertFalse(Arrays.asList(info.requestedPermissions).contains("android.permission.REQUEST_COMPANION_RUN_IN_BACKGROUND"));
        if (Build.VERSION.SDK_INT >= 31) {
            assertNotNull(Class.forName("app.nottheomi.ai.OmiCompanionService"));
            OmiCompanionService serviceObject = new OmiCompanionService();
            serviceObject.onDeviceDisappeared(ADDRESS); // No context or owner is touched.
            if (Build.VERSION.SDK_INT >= 33) {
                serviceObject.onDeviceDisappeared((android.companion.AssociationInfo) null);
                serviceObject.onDeviceAppeared((android.companion.AssociationInfo) null);
            }
            if (Build.VERSION.SDK_INT >= 36) serviceObject.onDevicePresenceEvent(null);
        }
    }

    public void testCancelledChooserAndSuccessWithoutSystemReadbackNeverAssociate() {
        open();
        OmiCompanion[] helper = new OmiCompanion[1]; Bundle state = pending("cancel-epoch");
        main(() -> {
            helper[0] = new OmiCompanion(activity, state, () -> { });
            assertTrue(helper[0].pending());
            assertTrue(helper[0].activityResult(45, Activity.RESULT_CANCELED, new Intent()));
            assertFalse(helper[0].pending()); assertTrue(helper[0].notice().contains("cancelled"));
            assertFalse(helper[0].associated());
        });
        Bundle next = pending("ok-epoch");
        main(() -> {
            helper[0] = new OmiCompanion(activity, next, () -> { });
            helper[0].activityResult(45, Activity.RESULT_OK, new Intent());
            assertFalse(helper[0].associated());
            assertTrue(helper[0].notice().contains("not confirmed") || helper[0].notice().contains("unavailable"));
        });
        assertNull(OmiControlsPersistence.restoreIntent(context)); assertFalse(OmiCaptureService.controlsActive);
    }

    public void testSavedRequestEpochFencesSelectionAbaAndDetachedHelper() {
        open(); Bundle original = pending("old-epoch"); OmiCompanion[] helper = new OmiCompanion[1];
        main(() -> helper[0] = new OmiCompanion(activity, original, () -> { }));
        // The production pre-selection hook runs before both writes, not just an address comparison.
        main(() -> helper[0].selectionChanging());
        prefs.edit().putString("address", "11:22:33:44:55:66").commit();
        main(() -> helper[0].selectionChanging());
        prefs.edit().putString("address", ADDRESS).commit();
        main(() -> {
            OmiCompanion restored = new OmiCompanion(activity, original, () -> { });
            assertFalse(restored.pending()); restored.activityResult(45, Activity.RESULT_OK, new Intent());
            assertFalse(restored.associated()); restored.detach(); restored.associate(); assertFalse(restored.pending());
        });
        assertFalse(OmiCaptureService.controlsActive); assertNull(OmiControlsPersistence.restoreIntent(context));
    }

    public void testAndroidBoundaryStartsOnlyFreshControlsIntentAndRestrictionsFailClosed() {
        RecordingContext recording = new RecordingContext(context);
        OmiCompanion.Boundary boundary = new OmiCompanion.Boundary(recording);
        assertFalse(boundary.requestControlsRestore()); assertEquals(0, recording.starts);
        assertTrue(OmiControlsPersistence.setEnabled(context, true));
        assertFalse(boundary.requestControlsRestore()); assertEquals(0, recording.starts); // enabled, but never connected
        assertTrue(OmiControlsPersistence.arm(context, ADDRESS)); // Synthetic fixture; no BLE owner is started.
        assertTrue(boundary.requestControlsRestore()); assertEquals(1, recording.starts);
        assertEquals(OmiCaptureService.ACTION_RESTORE_CONTROLS, recording.last.getAction());
        assertEquals(new ComponentName(context, OmiCaptureService.class), recording.last.getComponent());
        assertEquals(ADDRESS, recording.last.getStringExtra("address"));
        assertTrue(OmiControlsPersistence.accepts(context, recording.last));
        recording.restricted = true; assertFalse(boundary.requestControlsRestore()); assertEquals(2, recording.starts);
        assertTrue(OmiControlsPersistence.disarm(context));
        assertFalse(boundary.requestControlsRestore()); assertEquals(2, recording.starts);
        assertFalse(OmiControlsPersistence.accepts(context, recording.last));
        assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive);
    }

    private static final class RecordingContext extends ContextWrapper {
        int starts; Intent last; boolean restricted;
        RecordingContext(Context context) { super(context); }
        @Override public ComponentName startForegroundService(Intent intent) {
            starts++; last = new Intent(intent);
            if (restricted) throw new IllegalStateException("Synthetic Android start restriction");
            return intent.getComponent();
        }
        @Override public ComponentName startService(Intent intent) { throw new AssertionError("Unexpected service launch"); }
    }
}

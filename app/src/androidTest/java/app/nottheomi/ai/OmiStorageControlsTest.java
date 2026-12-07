package app.nottheomi.ai;

import android.os.Build;
import android.test.ActivityInstrumentationTestCase2;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

/** Real Android rendering; synthetic state fixtures never connect or import. */
@SuppressWarnings("deprecation")
public final class OmiStorageControlsTest extends ActivityInstrumentationTestCase2<OmiSettingsActivity> {
    private OmiSettingsActivity activity;
    public OmiStorageControlsTest() { super(OmiSettingsActivity.class); }
    @Override protected void setUp() throws Exception {
        super.setUp();
        assertTrue("Owned emulator only", "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        assertEquals("app.nottheomi.ai.speechtest", getInstrumentation().getTargetContext().getPackageName());
        noCapture(); setActivityInitialTouchMode(true);
        activity = getActivity(); getInstrumentation().waitForIdleSync();
    }
    @Override protected void tearDown() throws Exception {
        try { if (activity != null) main(() -> activity.finish()); noCapture(); }
        finally { super.tearDown(); }
    }
    public void testDisconnectedScreenPassiveAndButtonsDisabled() throws Exception {
        main(() -> {
            assertFalse(button("check").isEnabled()); assertFalse(button("import").isEnabled());
            assertFalse(button("cancel").isEnabled());
            assertTrue(details().getText().toString().contains("No device-memory report"));
            assertTrue(progress().getText().toString().contains("Nothing is downloaded automatically"));
        });
        noCapture();
        capture();
    }
    public void testSyntheticUnknownFirmwareDoesNotInventCapacity() throws Exception {
        main(() -> {
            controller().render(new OmiStorageSession.View(new OmiBle.StorageState(false, false, false,
                    "Unknown", "9.0.0", "Unknown", "Unsupported storage schema", -1,-1,-1,-1,-1,-1,null),
                    "Synthetic unsupported firmware", false,true,false,-1));
            String text = details().getText().toString();
            assertTrue(text.contains("9.0.0")); assertTrue(text.contains("Unsupported storage schema"));
            assertFalse(text.contains("Stored:")); assertFalse(text.contains("Free:"));
            assertFalse(button("import").isEnabled()); assertTrue(button("check").isEnabled());
        }); noCapture();
    }
    public void testSyntheticReadyBusyAndCompleteStatesRender() throws Exception {
        main(() -> {
            OmiBle.StorageState status = new OmiBle.StorageState(true,false,true,"Omi CV 1","3.0.24","5.0",
                    "Synthetic verified capability snapshot",4440,44400,10,100,110,2,7L);
            controller().render(new OmiStorageSession.View(status,"Synthetic ready",false,true,true,100));
            assertTrue(button("import").isEnabled()); assertFalse(button("cancel").isEnabled());
            assertTrue(details().getText().toString().contains("10 records"));
            assertTrue(details().getText().toString().contains("Dropped: 2"));
            controller().render(new OmiStorageSession.View(status,"Synthetic encrypting",true,false,false,100));
            assertFalse(button("import").isEnabled()); assertFalse(button("check").isEnabled());
            assertTrue(button("cancel").isEnabled()); assertEquals("Import in progress…",button("import").getText().toString());
            controller().render(new OmiStorageSession.View(status,"Synthetic saved",false,true,false,110));
            assertFalse(button("import").isEnabled());
            assertTrue(details().getText().toString().contains("snapshot is copied or empty"));
        }); noCapture();
    }
    private OmiStorageControls controller() {
        try {
            java.lang.reflect.Field field=OmiSettingsActivity.class.getDeclaredField("storageControls");
            field.setAccessible(true); return (OmiStorageControls)field.get(activity);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }
    private void capture() throws Exception {
        main(() -> {
            View card=(View)details().getParent(); android.view.ViewParent parent=card.getParent();
            while (!(parent instanceof android.widget.ScrollView)) parent=parent.getParent();
            android.widget.ScrollView scroll=(android.widget.ScrollView)parent;
            android.graphics.Rect bounds=new android.graphics.Rect(0,0,card.getWidth(),card.getHeight());
            scroll.offsetDescendantRectToMyCoords(card,bounds); scroll.scrollTo(0,bounds.top);
        });
        android.os.SystemClock.sleep(250);
        main(() -> {
            android.graphics.Rect bounds=new android.graphics.Rect();
            assertTrue(button("check").getGlobalVisibleRect(bounds));
            assertTrue(button("import").getGlobalVisibleRect(bounds));
            assertTrue(button("cancel").getGlobalVisibleRect(bounds));
        });
        android.graphics.Bitmap image=getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull(image);
        try (java.io.FileOutputStream out=new java.io.FileOutputStream(new java.io.File(
                getInstrumentation().getTargetContext().getExternalFilesDir(null),"wearable-storage-settings.png"))) {
            assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out));
        } finally { image.recycle(); }
    }
    private View tagged(String suffix) { return activity.getWindow().getDecorView().findViewWithTag("omi.storage."+suffix); }
    private Button button(String suffix) { return (Button)tagged(suffix); }
    private TextView details() { return (TextView)tagged("details"); }
    private TextView progress() { return (TextView)tagged("progress"); }
    private void main(Runnable task) { getInstrumentation().runOnMainSync(task); getInstrumentation().waitForIdleSync(); }
    private void noCapture() {
        assertFalse(CaptureService.active); assertFalse(OmiCaptureService.active);
        assertFalse(OmiCaptureService.controlsActive); assertFalse(OmiStorageSession.busy());
    }
}

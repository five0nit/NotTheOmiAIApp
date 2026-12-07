package app.nottheomi.ai;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.test.ActivityInstrumentationTestCase2;
import android.widget.Button;
import android.widget.TextView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Synthetic UI state only. Run on the dedicated emulator, never a private phone. */
@SuppressWarnings("deprecation")
public final class HomeActivityTest extends ActivityInstrumentationTestCase2<MainActivity> {
    private MainActivity activity;
    private Recordings recordings;
    private String savedId;

    public HomeActivityTest(){super(MainActivity.class);}

    @Override protected void setUp() throws Exception {
        super.setUp();
        assertTrue("Synthetic emulator only", "ranchu".equals(Build.HARDWARE)||"goldfish".equals(Build.HARDWARE));
        assertFalse(CaptureService.active);assertFalse(OmiCaptureService.active);
        OmiSettingsActivity.preferences(getInstrumentation().getTargetContext()).edit().clear().putString("source","omi").commit();
        OmiCaptureService.controlsActive=false;OmiCaptureService.controlsState="Disconnected";OmiCaptureService.battery=-1;OmiCaptureService.batteryUpdatedAt=android.os.SystemClock.elapsedRealtime();
        OmiCaptureService.display.reset(null);CaptureService.display.reset(null);
        recordings=Recordings.get(getInstrumentation().getTargetContext());
        activity=getActivity();
        long deadline=android.os.SystemClock.elapsedRealtime()+10000;
        while(!Boolean.TRUE.equals(field("ready"))&&android.os.SystemClock.elapsedRealtime()<deadline)Thread.sleep(50);
        assertEquals(true,field("ready"));
    }

    @Override protected void tearDown() throws Exception {
        OmiCaptureService.active=false;OmiCaptureService.controlsActive=false;OmiCaptureService.controlsState="Disconnected";OmiCaptureService.startedAt=0;OmiCaptureService.sessionId=null;OmiCaptureService.state="Stopped";OmiCaptureService.battery=-1;
        OmiCaptureService.display.reset(null);CaptureService.display.reset(null);
        java.util.concurrent.ExecutorService reader=(java.util.concurrent.ExecutorService)field("io");
        super.tearDown();
        assertTrue("Activity reads must finish before deleting the fixture",reader.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS));
        if(savedId!=null){recordings.finish(savedId,"saved");recordings.delete(savedId);}
    }

    private Object field(String name) throws Exception {Field f=MainActivity.class.getDeclaredField(name);f.setAccessible(true);return f.get(activity);}
    private void call(String name) throws Exception {
        Method method=MainActivity.class.getDeclaredMethod(name);method.setAccessible(true);
        Throwable[] failure={null};getInstrumentation().runOnMainSync(()->{try{method.invoke(activity);}catch(Throwable e){failure[0]=e;}});
        if(failure[0]!=null)throw new AssertionError(name,failure[0]);
    }
    private String text(String name) throws Exception {return ((TextView)field(name)).getText().toString();}

    public void testHomeHasConnectAndTranscriptSectionsWithoutStartingCapture() throws Exception {
        call("refreshCapture");assertEquals("●  Start recording",text("recordButton"));
        assertTrue(text("preview").contains("Connect for battery without recording"));
        assertEquals(android.view.View.VISIBLE,((Button)field("standbyButton")).getVisibility());assertTrue(text("finalText").contains("Finished phrases"));
        assertNotNull(field("historyRows"));assertFalse(CaptureService.active);assertFalse(OmiCaptureService.active);
        assertEquals(0,activity.getWindow().getAttributes().flags&android.view.WindowManager.LayoutParams.FLAG_SECURE);
        getInstrumentation().waitForIdleSync();
        android.graphics.Bitmap screenshot=getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull("Android can capture Home",screenshot);
        try(java.io.FileOutputStream out=new java.io.FileOutputStream(new java.io.File(activity.getExternalFilesDir(null),"home-system-screenshot.png"))){
            assertTrue(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out));
        } finally {screenshot.recycle();}
    }

    public void testSavedDetailOffersPeopleEmailAndPendingWhisperRetry() throws Exception {
        savedId=recordings.create().id;
        recordings.appendAudio(savedId,new byte[640],640);
        recordings.appendText(savedId,"Synthetic two-person transcript.");
        recordings.finish(savedId,"saved");
        Method detail=MainActivity.class.getDeclaredMethod("detail",String.class);detail.setAccessible(true);
        getInstrumentation().runOnMainSync(()->{try{detail.invoke(activity,savedId);}catch(Exception e){throw new AssertionError(e);}});
        long deadline=android.os.SystemClock.elapsedRealtime()+5000;
        while(android.os.SystemClock.elapsedRealtime()<deadline){
            final boolean[] shown={false};
            getInstrumentation().runOnMainSync(()->{try{
                android.view.View content=(android.view.View)field("content");
                shown[0]=contains(content,"Email transcript")&&contains(content,"Manual people labels")&&contains(content,"Export people-labeled text")
                    &&field("detailRetry")!=null&&((Button)field("detailRetry")).getVisibility()==android.view.View.VISIBLE;
            }catch(Exception e){throw new AssertionError(e);}});
            if(shown[0])return;Thread.sleep(50);
        }
        fail("Saved detail missing people/email controls or pending retry");
    }

    public void testLivePartialAndPersistedFinalRemainSeparate() throws Exception {
        savedId=recordings.create().id;OmiCaptureService.display.reset(savedId);
        recordings.appendText(savedId,"Synthetic finished sentence.");OmiCaptureService.display.finalized("Synthetic finished sentence.");
        OmiCaptureService.display.partial("synthetic changing preview");
        OmiCaptureService.active=true;OmiCaptureService.sessionId=savedId;OmiCaptureService.startedAt=android.os.SystemClock.elapsedRealtime();
        call("refreshCapture");assertEquals("■  Stop & save",text("recordButton"));
        assertEquals("Disconnect Omi & save",text("disconnectButton"));
        assertEquals("synthetic changing preview",text("preview"));assertTrue(text("finalText").contains("Synthetic finished sentence."));
        assertFalse(text("finalText").contains("changing preview"));assertFalse(((Button)field("sourceButton")).isEnabled());
        OmiCaptureService.display.partial("");call("refreshCapture");assertEquals("Listening…",text("preview"));
        assertTrue(text("finalText").contains("Synthetic finished sentence."));
    }

    public void testStoppingKeepsFinalLogAndRestoresConnect() throws Exception {
        OmiCaptureService.display.reset("synthetic-stop");OmiCaptureService.display.finalized("Synthetic retained final.");
        OmiCaptureService.active=true;call("refreshCapture");
        OmiCaptureService.active=false;OmiCaptureService.display.partial("");call("refreshCapture");
        assertEquals("●  Start recording",text("recordButton"));assertTrue(text("finalText").contains("Synthetic retained final."));
        assertTrue(text("finalHint").contains("Last session"));
    }

    public void testConnectingCanBeCancelledAndDoesNotClaimRecording() throws Exception {
        OmiCaptureService.active=true;OmiCaptureService.startedAt=0;OmiCaptureService.state="Connecting to selected Omi…";
        call("refreshCapture");assertEquals("Cancel connection",text("recordButton"));assertEquals("00:00",text("timer"));
        assertEquals("Waiting for Omi audio…",text("preview"));
    }

    public void testButtonOnlyStandbyHasNoRecordingTimerAndSeparateDisconnect() throws Exception {
        OmiCaptureService.active=false;OmiCaptureService.controlsActive=true;
        OmiCaptureService.controlsState="Omi buttons connected · no audio saved";
        int before=recordings.recent(100).size();
        call("refreshCapture");
        assertEquals("●  Start recording",text("recordButton"));
        assertEquals("Disconnect Omi",text("disconnectButton"));
        assertEquals(android.view.View.VISIBLE,((Button)field("disconnectButton")).getVisibility());
        assertEquals("00:00",text("timer"));assertTrue(text("preview").contains("Connecting for battery. No audio saved."));
        assertEquals(android.view.View.GONE,((Button)field("standbyButton")).getVisibility());
        assertTrue(text("stateLabel").contains("buttons connected"));
        assertFalse(CaptureService.active);assertFalse(OmiCaptureService.active);
        assertEquals(before,recordings.recent(100).size());
    }

    public void testStopToStandbyKeepsFinalLogAndShowsIdleControls() throws Exception {
        OmiCaptureService.display.reset("synthetic-standby");OmiCaptureService.display.finalized("Synthetic retained standby final.");
        OmiCaptureService.active=true;call("refreshCapture");
        OmiCaptureService.active=false;OmiCaptureService.controlsActive=true;
        OmiCaptureService.controlsState="Omi buttons connected · no audio saved";
        OmiCaptureService.display.partial("");call("refreshCapture");
        assertEquals("●  Start recording",text("recordButton"));
        assertTrue(text("finalText").contains("Synthetic retained standby final."));
        assertTrue(text("finalHint").contains("Last session"));
        assertTrue(text("captureNote").contains("Disconnect Omi ends the connection"));
    }

    public void testPickerCancellationDoesNotStartEitherService() throws Exception {
        Method result=MainActivity.class.getDeclaredMethod("onActivityResult",int.class,int.class,Intent.class);result.setAccessible(true);
        getInstrumentation().runOnMainSync(()->{try{result.invoke(activity,30,Activity.RESULT_CANCELED,null);}catch(Exception e){throw new AssertionError(e);}});
        assertEquals(false,field("resumeStart"));assertFalse(CaptureService.active);assertFalse(OmiCaptureService.active);
    }

    public void testFreshHomeReloadsSavedHistoryAfterRamReset() throws Exception {
        savedId=recordings.create().id;recordings.rename(savedId,"Synthetic home history");recordings.appendText(savedId,"Synthetic persisted words.");recordings.finish(savedId,"saved");
        OmiCaptureService.display.reset(null);call("loadHomeHistory");
        long deadline=android.os.SystemClock.elapsedRealtime()+5000;
        while(android.os.SystemClock.elapsedRealtime()<deadline){
            final boolean[] found={false};
            getInstrumentation().runOnMainSync(()->{try{found[0]=contains((android.view.View)field("historyRows"),"Synthetic persisted words.");}catch(Exception e){throw new AssertionError(e);}});
            if(found[0])return;Thread.sleep(50);
        }
        fail("Saved history did not appear on Home");
    }
    public void testOpeningSavedHistoryResetsScrollPosition() throws Exception {
        savedId=recordings.create().id;recordings.appendText(savedId,"Synthetic scroll regression.");recordings.finish(savedId,"saved");
        Method detail=MainActivity.class.getDeclaredMethod("detail",String.class);detail.setAccessible(true);
        getInstrumentation().runOnMainSync(()->{try{
            android.widget.ScrollView scroll=(android.widget.ScrollView)((android.view.View)field("content")).getParent();
            scroll.scrollTo(0,500);assertTrue(scroll.getScrollY()>0);detail.invoke(activity,savedId);
        }catch(Exception e){throw new AssertionError(e);}});
        long deadline=android.os.SystemClock.elapsedRealtime()+5000;
        while(android.os.SystemClock.elapsedRealtime()<deadline){
            final boolean[] shown={false};
            getInstrumentation().runOnMainSync(()->{try{
                android.view.View content=(android.view.View)field("content");
                shown[0]=contains(content,"Synthetic scroll regression.")&&((android.widget.ScrollView)content.getParent()).getScrollY()==0;
            }catch(Exception e){throw new AssertionError(e);}});
            if(shown[0])return;Thread.sleep(50);
        }
        fail("Saved detail did not return to the top");
    }

    public void testBatteryHeaderShowsStandbyAndZeroWithoutRecording() throws Exception {
        int before=recordings.recent(100).size();
        call("refreshCapture");assertTrue(text("batteryButton").contains("Not connected"));
        OmiCaptureService.controlsActive=true;
        OmiCaptureService.batteryUpdatedAt=android.os.SystemClock.elapsedRealtime();
        for(int percent:new int[]{87,0,100}){
            OmiCaptureService.battery=percent;call("refreshCapture");
            assertTrue(text("batteryButton").contains("Omi battery · —"));
            assertTrue(text("batteryButton").contains("Battery "+percent+"% · stale"));
            assertEquals("00:00",text("timer"));assertFalse(OmiCaptureService.active);assertFalse(CaptureService.active);
        }
        assertEquals(before,recordings.recent(100).size());
        saveBatteryScreenshot("battery-standby.png");
    }

    public void testBatteryHeaderDropsStaleOrInvalidValues() throws Exception {
        OmiCaptureService.batteryUpdatedAt=android.os.SystemClock.elapsedRealtime();
        OmiCaptureService.controlsActive=true;OmiCaptureService.battery=61;call("refreshCapture");
        assertTrue(text("batteryButton").contains("61% · stale"));
        for(int percent:new int[]{-1,101}){
            OmiCaptureService.battery=percent;call("refreshCapture");
            assertTrue(text("batteryButton").contains("Unavailable"));assertFalse(text("batteryButton").contains("%"));
        }
        OmiCaptureService.battery=61;OmiCaptureService.controlsActive=false;call("refreshCapture");
        assertTrue(text("batteryButton").contains("Not connected"));assertFalse(text("batteryButton").contains("61%"));
    }

    public void testBatteryHeaderIgnoresRecordingSourceAndSurvivesStop() throws Exception {
        OmiSettingsActivity.preferences(activity).edit().putString("source","phone").commit();
        OmiCaptureService.controlsActive=true;OmiCaptureService.battery=42;call("refreshCapture");
        assertEquals("PHONE MICROPHONE",text("connectionLabel"));assertTrue(text("batteryButton").contains("42%"));
        OmiCaptureService.controlsActive=false;OmiCaptureService.active=true;call("refreshCapture");
        assertTrue(text("batteryButton").contains("42%"));
        OmiCaptureService.active=false;OmiCaptureService.controlsActive=true;call("refreshCapture");
        assertTrue(text("batteryButton").contains("42%"));assertFalse(OmiCaptureService.active);
    }

    public void testBatteryHeaderStaysPinnedAndUpdatesInLibraryAndDetail() throws Exception {
        OmiCaptureService.controlsActive=true;OmiCaptureService.battery=73;call("refreshCapture");
        android.view.View battery=(android.view.View)field("batteryButton");
        assertSame(field("page"),battery.getParent());
        int[] before=new int[2],after=new int[2];
        getInstrumentation().runOnMainSync(()->{
            battery.getLocationOnScreen(before);
            try{((android.widget.ScrollView)((android.view.View)field("content")).getParent()).scrollTo(0,500);}
            catch(Exception e){throw new AssertionError(e);}
            battery.getLocationOnScreen(after);
        });
        assertEquals(before[1],after[1]);assertTrue(battery.isShown());
        saveBatteryScreenshot("battery-scrolled.png");
        Field library=MainActivity.class.getDeclaredField("library");library.setAccessible(true);
        getInstrumentation().runOnMainSync(()->{try{library.setBoolean(activity,true);}catch(Exception e){throw new AssertionError(e);}});
        call("draw");OmiCaptureService.battery=72;call("refreshCapture");assertTrue(text("batteryButton").contains("72%"));
        saveBatteryScreenshot("battery-library.png");
        savedId=recordings.create().id;recordings.appendText(savedId,"Synthetic battery detail.");recordings.finish(savedId,"saved");
        Method detail=MainActivity.class.getDeclaredMethod("detail",String.class);detail.setAccessible(true);
        getInstrumentation().runOnMainSync(()->{try{detail.invoke(activity,savedId);}catch(Exception e){throw new AssertionError(e);}});
        long deadline=android.os.SystemClock.uptimeMillis()+5000;
        while(field("detailTranscript")==null&&android.os.SystemClock.uptimeMillis()<deadline){getInstrumentation().waitForIdleSync();Thread.sleep(25);}
        assertNotNull(field("detailTranscript"));
        OmiCaptureService.battery=71;call("refreshCapture");assertTrue(text("batteryButton").contains("71%"));
        assertSame(field("page"),((android.view.View)field("batteryButton")).getParent());
        saveBatteryScreenshot("battery-detail.png");
    }

    public void testBatteryHeaderOpensSettingsWithoutAutoConnect() throws Exception {
        android.app.Instrumentation.ActivityMonitor monitor=getInstrumentation().addMonitor(OmiSettingsActivity.class.getName(),null,false);
        Activity opened=null;
        try{
            getInstrumentation().runOnMainSync(()->{try{((Button)field("batteryButton")).performClick();}catch(Exception e){throw new AssertionError(e);}});
            opened=getInstrumentation().waitForMonitorWithTimeout(monitor,5000);assertNotNull(opened);
            assertFalse(opened.getIntent().getBooleanExtra(OmiSettingsActivity.CONNECT_AFTER_SELECTION,false));
            assertFalse(CaptureService.active);assertFalse(OmiCaptureService.active);assertFalse(OmiCaptureService.controlsActive);
        }finally{
            if(opened!=null){Activity target=opened;getInstrumentation().runOnMainSync(target::finish);}
            getInstrumentation().removeMonitor(monitor);
        }
    }

    private void saveBatteryScreenshot(String name) throws Exception {
        getInstrumentation().waitForIdleSync();
        android.graphics.Bitmap image=getInstrumentation().getUiAutomation().takeScreenshot();assertNotNull(image);
        try(java.io.FileOutputStream out=new java.io.FileOutputStream(new java.io.File(activity.getExternalFilesDir(null),name))){
            assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out));
        }finally{image.recycle();}
    }

    private static boolean contains(android.view.View view,String expected){
        if(view instanceof TextView&&((TextView)view).getText().toString().contains(expected))return true;
        if(view instanceof android.view.ViewGroup){android.view.ViewGroup group=(android.view.ViewGroup)view;for(int i=0;i<group.getChildCount();i++)if(contains(group.getChildAt(i),expected))return true;}
        return false;
    }
}

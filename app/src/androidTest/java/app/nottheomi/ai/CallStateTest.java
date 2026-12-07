package app.nottheomi.ai;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import android.test.InstrumentationTestCase;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

/** Dedicated emulator-console test: real Android telephony/Handler/wake lease, synthetic motor sink. */
@SuppressWarnings("deprecation")
public final class CallStateTest extends InstrumentationTestCase {
    public void testRealEmulatorRingAnswerEndAndOnce() throws Exception {
        assertTrue("Dedicated emulator only", "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
        Context context = getInstrumentation().getTargetContext();
        assertTrue("Host grants Phone permission only on disposable emulator", CallVibrations.permissionGranted(context));
        assertFalse(OmiCaptureService.active); assertFalse(OmiCaptureService.controlsActive);
        TelephonyManager phone = context.getSystemService(TelephonyManager.class);
        assertEquals(TelephonyManager.CALL_STATE_IDLE, phone.getCallState());
        SharedPreferences prefs = context.getSharedPreferences("omi", Context.MODE_PRIVATE);
        boolean hadEnabled = prefs.contains(CallVibrations.ENABLED_KEY), hadRepeat = prefs.contains(CallVibrations.REPEAT_KEY);
        boolean enabled = CallVibrations.enabled(context), repeat = CallVibrations.repeat(context);
        CopyOnWriteArrayList<BooleanSupplier> pulses = new CopyOnWriteArrayList<>();
        Handler handler = new Handler(Looper.getMainLooper());
        CallVibrations controller = new CallVibrations(context, handler, () -> true, pulses::add);
        BroadcastReceiver trigger = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                // Same authoritative refresh as the production receiver/service; no broadcast extras read.
                controller.refresh();
            }
        };
        context.registerReceiver(trigger, new IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED), Context.RECEIVER_EXPORTED);
        try {
            CallVibrations.setEnabled(context, true); CallVibrations.setRepeat(context, true);
            getInstrumentation().runOnMainSync(controller::refresh);
            assertEquals(0, pulses.size());
            phase("ring");
            await(() -> phone.getCallState() == TelephonyManager.CALL_STATE_RINGING && pulses.size() >= 3, "first and repeated pulses", 15000);
            BooleanSupplier ringing = pulses.get(pulses.size() - 1);
            assertTrue(ringing.getAsBoolean());
            phase("answer");
            await(() -> phone.getCallState() == TelephonyManager.CALL_STATE_OFFHOOK, "answered state", 10000);
            assertFalse("queued pulse fenced immediately by actual answer", ringing.getAsBoolean());
            int stopped = pulses.size(); SystemClock.sleep(2500);
            assertEquals("no repeat after answer", stopped, pulses.size());
            phase("end");
            await(() -> phone.getCallState() == TelephonyManager.CALL_STATE_IDLE, "idle after call ends", 10000);
            CallVibrations.setRepeat(context, false);
            getInstrumentation().runOnMainSync(controller::refresh);
            phase("ring_once");
            await(() -> phone.getCallState() == TelephonyManager.CALL_STATE_RINGING && pulses.size() > stopped, "next incoming ring", 10000);
            assertEquals(stopped + 1, pulses.size());
            SystemClock.sleep(4500);
            assertEquals("repeat off means once only", stopped + 1, pulses.size());
            BooleanSupplier once = pulses.get(pulses.size() - 1);
            phase("reject");
            await(() -> phone.getCallState() == TelephonyManager.CALL_STATE_IDLE, "rejected incoming call", 10000);
            assertFalse("rejection fences queued pulse", once.getAsBoolean());
            SystemClock.sleep(2500);
            assertEquals(stopped + 1, pulses.size());
            phase("complete");
        } finally {
            getInstrumentation().runOnMainSync(controller::close);
            context.unregisterReceiver(trigger);
            CallVibrations.setEnabled(context, enabled); CallVibrations.setRepeat(context, repeat);
            SharedPreferences.Editor restore = prefs.edit();
            if (!hadEnabled) restore.remove(CallVibrations.ENABLED_KEY);
            if (!hadRepeat) restore.remove(CallVibrations.REPEAT_KEY);
            assertTrue(restore.commit());
        }
    }
    private void phase(String value) {
        Bundle status = new Bundle(); status.putString("call_test_phase", value);
        getInstrumentation().sendStatus(2, status);
    }
    private void await(BooleanSupplier condition, String label, long timeout) {
        long end = SystemClock.elapsedRealtime() + timeout;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(50);
        assertTrue(label, condition.getAsBoolean());
    }
}

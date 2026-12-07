package app.nottheomi.ai;

import android.content.Context;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;

/** Executable contracts for the composed Android doubles, in isolated JVMs. */
public final class CompositionDoublesHostTest {
    private static int assertions;
    private static void check(boolean value, String message) {
        assertions++; if (!value) throw new AssertionError(message);
    }
    private static void rejects(Runnable action, String message) {
        boolean rejected = false;
        try { action.run(); }
        catch (AssertionError expected) { rejected = expected.getMessage().contains(message); }
        check(rejected, "expected rejection: " + message);
    }
    private static void contracts() {
        Context context = new Context();
        PowerManager power = context.getSystemService(PowerManager.class);
        check(power == context.power && power == context.getSystemService(Context.POWER_SERVICE),
            "capture and BLE must use the same power-service object");
        check(context.getApplicationContext() == context, "application context preserves service identity");
        check(context.getSystemService(Context.BLUETOOTH_SERVICE) == context.getSystemService(android.bluetooth.BluetoothManager.class),
            "Bluetooth string and typed lookup agree");
        check(context.getSystemService("missing") == null, "unknown service is not a BluetoothManager");
        check(SystemClock.elapsedRealtime() == 1000 + Handler.now(), "composition monotonic clock");
        rejects(() -> power.newWakeLock(2, PowerManager.BUTTON_TAG), "screen must stay off");
        rejects(() -> power.newWakeLock(1, "untracked"), "untracked wake owner");
        PowerManager.WakeLock capture = power.newWakeLock(1, PowerManager.CAPTURE_TAG);
        PowerManager.WakeLock button = power.newWakeLock(1, PowerManager.BUTTON_TAG);
        PowerManager.WakeLock call = power.newWakeLock(1, "nottheomi:incoming-call");
        rejects(() -> button.setReferenceCounted(true), "bounded renewable lease");
        capture.setReferenceCounted(false); button.setReferenceCounted(false); call.setReferenceCounted(false);
        for (long invalid : new long[]{-1, 0, 5001, 600000})
            rejects(() -> button.acquire(invalid), "bounded wake lease");
        rejects(() -> capture.acquire(5000), "bounded wake lease");
        rejects(() -> capture.acquire(600001), "bounded wake lease");
        rejects(() -> call.acquire(0), "bounded wake lease");
        rejects(() -> call.acquire(180001), "bounded wake lease");
        button.acquire(5000);
        check(PowerManager.held == 0 && PowerManager.acquires == 0 && PowerManager.buttonHeld == 1 && PowerManager.buttonAcquires == 1,
            "button ingress never masquerades as capture ownership");
        RefinementJobService.schedule(context); // A transient button lease must not block capture teardown.
        capture.acquire(600000); capture.acquire(600000);
        check(PowerManager.held == 1 && PowerManager.acquires == 2 && PowerManager.buttonHeld == 1,
            "capture renewal is one held owner, separate from the button lease");
        rejects(() -> RefinementJobService.schedule(context), "schedule before owner teardown");
        button.release();
        check(PowerManager.buttonHeld == 0 && PowerManager.held == 1 && capture.isHeld(),
            "button release cannot hide a leaked capture owner");
        rejects(() -> RefinementJobService.schedule(context), "schedule before owner teardown");
        capture.release();
        check(PowerManager.held == 0 && PowerManager.releases == 1, "capture release is observable");
        RefinementJobService.schedule(context);
        button.acquire(5000); Handler.advance(4999);
        check(button.isHeld() && PowerManager.buttonHeld == 1, "button lease survives until its bound");
        button.acquire(5000); Handler.advance(1);
        check(button.isHeld() && PowerManager.buttonHeld == 1, "renewal replaces the old expiry without reference counting");
        Handler.advance(4999); PowerManager.expireLeases();
        check(!button.isHeld() && PowerManager.buttonHeld == 0 && PowerManager.buttonExpirations == 1,
            "button lease expires at its renewed deadline without worker dispatch");
        button.release();
        check(PowerManager.buttonReleases == 1 && PowerManager.buttonHeld == 0, "release after timeout cannot double-decrement");
        button.acquire(1); Handler.advance(1); PowerManager.expireLeases();
        check(PowerManager.buttonExpirations == 2 && PowerManager.buttonHeld == 0, "short positive button bound also expires");
        call.acquire(180000); capture.acquire(600000);
        check(PowerManager.callHeld == 1 && PowerManager.held == 1 && PowerManager.callAcquires == 1,
            "incoming-call lease is separately accounted");
        Handler.advance(180000); PowerManager.expireLeases();
        check(PowerManager.callHeld == 0 && PowerManager.callExpirations == 1 && capture.isHeld(),
            "call expiry cannot clear capture ownership");
        Handler.advance(419999);
        check(capture.isHeld() && PowerManager.held == 1, "capture remains held just before its own deadline");
        Handler.advance(1); PowerManager.expireLeases();
        check(!capture.isHeld() && PowerManager.held == 0 && PowerManager.expirations == 1,
            "capture uses its own bounded monotonic lease");
        PowerManager.WakeLock recovery = power.newWakeLock(1, PowerManager.RECOVERY_TAG);
        recovery.setReferenceCounted(false);
        rejects(() -> recovery.acquire(60001), "bounded wake lease");
        recovery.acquire(60000);
        check(PowerManager.recoveryHeld == 1 && PowerManager.held == 0 && PowerManager.acquires == 3,
            "recovery is not capture ownership");
        Handler.advance(60000); PowerManager.expireLeases();
        check(PowerManager.recoveryHeld == 0 && PowerManager.recoveryExpirations == 1, "recovery lease independently expires");
        System.out.println("CompositionDoublesHostTest PASS: " + assertions + " assertions; shared services, tag-aware ownership, bounded expiry.");
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0) { contracts(); return; }
        // Do not replace or rewrite any existing scenario assertions. Add final
        // transient-owner checks after the original test's complete teardown.
        Class.forName(args[0]).getMethod("main", String[].class).invoke(null, (Object) new String[]{args[1]});
        PowerManager.expireLeases();
        check(PowerManager.held == 0 && PowerManager.buttonHeld == 0 && PowerManager.callHeld == 0 && PowerManager.recoveryHeld == 0,
            "all capture, button, and incoming-call leases are retired after " + args[1]);
        if (args[1].equals("controls_media") || args[1].equals("capture_media")) {
            check(PowerManager.buttonAcquires == 2, "both real wire-button events acquire the shared ingress lease");
            check(args[1].equals("controls_media") ? PowerManager.acquires == 0 : PowerManager.acquires > 0,
                "button acquisition cannot replace or introduce capture ownership");
        }
        System.out.println("Composition wake ownership PASS " + args[1] + ": " + assertions
            + " assertions; captureAcquires=" + PowerManager.acquires + "; buttonAcquires=" + PowerManager.buttonAcquires);
    }
}

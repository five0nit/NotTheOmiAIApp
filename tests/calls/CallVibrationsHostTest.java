package app.nottheomi.ai;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.telephony.TelephonyManager;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Deterministic inputs, unchanged production controller. No sleeping cadence or copied policy. */
public final class CallVibrationsHostTest {
    static int assertions, scenarios;
    static void check(boolean ok, String message) { assertions++; if (!ok) throw new AssertionError(message); }
    static final class Fixture implements CallVibrations.Scheduler, CallVibrations.Lease {
        long now, scheduledAt, generation;
        int state = 1, attempts, acquires, releases;
        boolean enabled = true, repeat = true, owner = true, leaseAllowed = true, held;
        Runnable pending, onState;
        final List<BooleanSupplier> guards = new ArrayList<>();
        final List<Long> times = new ArrayList<>();
        CallVibrations controller = new CallVibrations(this, () -> now, () -> {
            if (onState != null) onState.run(); return state;
        }, () -> new CallVibrations.Policy(enabled, repeat, generation), () -> owner,
        guard -> { attempts++; guards.add(guard); times.add(now); }, this);
        public void after(Runnable task, long delay) {
            check(pending == null && delay > 0, "only one positive-delay tick"); pending = task; scheduledAt = now + delay;
        }
        public void remove(Runnable task) { if (pending == task) pending = null; }
        public boolean acquire(long timeout) {
            check(timeout > 0 && timeout <= CallVibrations.MAX_RING_MS, "bounded ring wake lease");
            acquires++; held = leaseAllowed; return held;
        }
        public void release() { check(held, "release only owned lease"); releases++; held = false; }
        void advance(long millis) {
            long end = now + millis;
            while (pending != null && scheduledAt <= end) {
                now = scheduledAt; Runnable task = pending; pending = null; task.run();
            }
            now = end;
        }
        BooleanSupplier guard() { return guards.get(guards.size() - 1); }
        void start() { controller.refresh(); }
        void end() { controller.close(); check(!held && pending == null, "close releases wake/tick"); scenarios++; }
    }
    static void cadence() {
        Fixture f = new Fixture(); f.start();
        check(f.attempts == 1 && f.guard().getAsBoolean(), "first ringing pulse immediate");
        for (int i = 0; i < 39; i++) { f.advance(100); f.start(); }
        check(f.times.equals(List.of(0L, 2000L)), "duplicates preserve cadence, no burst");
        f.advance(100); check(f.times.equals(List.of(0L, 2000L, 4000L)), "continued ring third pulse");
        check(f.acquires == 1, "duplicates never extend wake lease"); f.end();
    }
    static void terminal(int state) {
        Fixture f = new Fixture(); f.start(); BooleanSupplier old = f.guard();
        f.state = state; check(!old.getAsBoolean(), "latest answer/idle/unknown blocks queued motor");
        f.start(); f.advance(10000); check(f.attempts == 1 && !f.held, "terminal cancels repeats");
        f.state = 1; check(!old.getAsBoolean(), "old guard never revives"); f.end();
    }
    static void once() {
        Fixture f = new Fixture(); f.repeat = false; f.start();
        f.advance(60000); f.start(); check(f.attempts == 1, "once mode not repeated by ticks/broadcasts");
        f.state = 0; f.start(); f.state = 1; f.start(); check(f.attempts == 2, "next actual ring gets a new first pulse"); f.end();
    }
    static void bound() {
        Fixture f = new Fixture(); f.start(); f.advance(179999);
        check(f.attempts == 90, "3-minute bound has 90 attempts, not unbounded polling");
        BooleanSupplier old = f.guard(); f.advance(1); f.start(); f.start();
        check(f.attempts == 90 && !f.held && f.pending == null && !old.getAsBoolean(), "exact bound retires timer, lease and guard");
        f.advance(180000); f.start(); check(f.attempts == 90, "continued RINGING cannot rearm exhausted episode");
        f.state = 2; f.start(); f.state = 1; f.start(); check(f.attempts == 91, "confirmed next episode rearms"); f.end();
    }
    static void edits() {
        Fixture f = new Fixture(); f.start(); BooleanSupplier old = f.guard();
        f.enabled = false; f.generation++; f.enabled = true; f.generation++;
        check(!old.getAsBoolean(), "off/on before refresh permanently invalidates queued guard");
        f.start(); check(f.attempts == 1, "settings edit cannot burst immediate duplicates");
        f.advance(2000); check(f.attempts == 2 && f.guard().getAsBoolean(), "fresh current ring can continue");
        BooleanSupplier repeating = f.guard(); f.repeat = false; f.generation++;
        check(!repeating.getAsBoolean(), "repeat edit invalidates prior queued pulse");
        f.start(); f.advance(10000); check(f.attempts == 2, "switch to once stops future repeats"); f.end();
    }
    static void disabled() {
        Fixture f = new Fixture(); f.enabled = false; f.start();
        check(f.attempts == 0 && f.pending == null && !f.held, "disabled never pulses, polls, leases");
        f.enabled = true; f.generation++; f.state = 0; f.start(); check(f.attempts == 0, "idle never pulses");
        f.state = 2; f.start(); check(f.attempts == 0, "outgoing/offhook never pulses"); f.end();
    }
    static void owner() {
        Fixture f = new Fixture(); f.owner = false; f.start(); check(f.attempts == 0, "no owner no backlog");
        f.owner = true; f.start(); BooleanSupplier old = f.guard();
        f.owner = false; check(!old.getAsBoolean(), "owner loss fences guard");
        f.owner = true; check(!old.getAsBoolean(), "owner revival cannot restore stale guard"); f.end();
    }
    static void noCatchup() {
        Fixture f = new Fixture(); f.start(); f.now = 10000; f.start();
        check(f.times.equals(List.of(0L, 10000L)), "late tick skips missed pulses rather than replaying backlog");
        f.now = 190000; f.start(); check(f.attempts == 2 && !f.held, "delayed execution cannot cross deadline"); f.end();
    }
    static void leaseFailure() {
        Fixture f = new Fixture(); f.leaseAllowed = false; f.start();
        check(f.attempts == 0 && f.pending == null && !f.held, "wake lease failure fails closed"); f.end();
    }
    static void staleCallback() {
        Fixture f = new Fixture(); f.start(); Runnable queued = f.pending; BooleanSupplier guard = f.guard();
        f.controller.close(); queued.run(); check(f.attempts == 1 && !guard.getAsBoolean(), "close fences uncancellable dispatch"); f.end();
    }
    static void configurationRace() {
        Fixture f = new Fixture(); f.start(); BooleanSupplier guard = f.guard();
        f.onState = () -> f.generation++;
        check(!guard.getAsBoolean(), "settings changing during authoritative state read cannot slip old motor guard"); f.end();
    }
    static void sinkLockOrder() throws Exception {
        Fixture f = new Fixture();
        CallVibrations[] controller = new CallVibrations[1];
        controller[0] = new CallVibrations(f, () -> 0, () -> 1,
            () -> new CallVibrations.Policy(true, true, 0), () -> true, guard -> {
                Thread close = new Thread(controller[0]::close); close.start();
                try { close.join(1000); } catch (InterruptedException e) { throw new AssertionError(e); }
                check(!close.isAlive(), "sink does not retain controller lock while taking service lock");
                check(!guard.getAsBoolean(), "concurrent close wins queued write");
            }, f);
        controller[0].refresh(); controller[0].close(); scenarios++;
    }
    static void api() {
        Context context = new Context();
        check(!CallVibrations.enabled(context) && CallVibrations.repeat(context), "opt-in disabled, repeat enabled defaults");
        SharedPreferences.booleans.put(CallVibrations.ENABLED_KEY, "bad");
        SharedPreferences.booleans.put(CallVibrations.REPEAT_KEY, "bad");
        check(!CallVibrations.enabled(context) && !CallVibrations.repeat(context), "malformed booleans restrictive");
        CallVibrations.setEnabled(context, true); CallVibrations.setRepeat(context, true);
        check(CallVibrations.enabled(context) && CallVibrations.repeat(context), "real API preference publication");
        check(OmiCaptureService.refreshes == 2, "each setter refreshes existing owner entrypoint");
        Context.denied = "phone"; check(!CallVibrations.permissionGranted(context), "optional phone grant checked");
        check(CallVibrations.status(context).contains("permission"), "denial status explicit"); Context.denied = null;
        TelephonyManager.state = 1;
        List<BooleanSupplier> guards = new ArrayList<>();
        CallVibrations controller = new CallVibrations(context, new Handler(Looper.getMainLooper()), () -> true, guards::add);
        controller.refresh(); check(guards.size() == 1, "real TelephonyManager adapter ringing first pulse");
        BooleanSupplier old = guards.get(0);
        CallVibrations.setEnabled(context, false); CallVibrations.setEnabled(context, true);
        check(!old.getAsBoolean(), "production setter generation survives off/on collapse"); controller.close();
        Context missing = new Context() { @Override public <T>T getSystemService(Class<T> type) {
            if (type == TelephonyManager.class) return null; return super.getSystemService(type);
        }};
        CallVibrations absent = new CallVibrations(missing, new Handler(Looper.getMainLooper()), () -> true,
            g -> { throw new AssertionError("null telephony pulse"); });
        absent.refresh(); absent.close();
        TelephonyManager.fail = true;
        CallVibrations denied = new CallVibrations(context, new Handler(Looper.getMainLooper()), () -> true,
            g -> { throw new AssertionError("denied telephony pulse"); });
        denied.refresh(); denied.close(); TelephonyManager.fail = false;
        scenarios++;
    }
    public static void main(String[] args) throws Exception {
        cadence(); terminal(0); terminal(2); terminal(-1); once(); bound(); edits(); disabled(); owner();
        noCatchup(); leaseFailure(); staleCallback(); configurationRace(); sinkLockOrder(); api();
        System.out.println("CallVibrationsHostTest PASS: " + scenarios + " scenarios; " + assertions + " assertions; unchanged production controller");
    }
}

package app.nottheomi.ai;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import java.util.function.BooleanSupplier;

/** Native Phone calls only. No caller identity, broadcast payload, listener access or capture. */
public final class CallVibrations {
    static final String ENABLED_KEY = "incoming_calls_enabled";
    static final String REPEAT_KEY = "incoming_calls_repeat";
    static final long INTERVAL_MS = 2000L, MAX_RING_MS = 180000L;
    private static final Object SETTINGS = new Object();
    private static long configuration;

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("omi", Context.MODE_PRIVATE);
    }
    public static boolean enabled(Context context) {
        synchronized (SETTINGS) { return readBoolean(context, ENABLED_KEY, false); }
    }
    public static boolean repeat(Context context) {
        synchronized (SETTINGS) { return readBoolean(context, REPEAT_KEY, true); }
    }
    private static boolean readBoolean(Context context, String key, boolean fallback) {
        try { return preferences(context).getBoolean(key, fallback); }
        catch (RuntimeException unavailable) { return false; }
    }
    public static void setEnabled(Context context, boolean value) { set(context, ENABLED_KEY, value); }
    public static void setRepeat(Context context, boolean value) { set(context, REPEAT_KEY, value); }
    private static void set(Context context, String key, boolean value) {
        synchronized (SETTINGS) {
            // Invalidate BEFORE publication, while snapshots/guards hold the same fence.
            // Even off -> on before main dispatch must permanently retire earlier work.
            configuration++;
            preferences(context).edit().putBoolean(key, value).apply();
        }
        // Never acquire the service lifecycle lock while holding the settings fence.
        OmiCaptureService.refreshCallVibrations();
    }
    public static boolean permissionGranted(Context context) {
        try { return context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED; }
        catch (RuntimeException unavailable) { return false; }
    }
    public static String status(Context context) {
        if (!enabled(context)) return "Incoming Phone-call vibrations off";
        if (!permissionGranted(context)) return "Phone permission required for incoming-call vibrations";
        if (!OmiCaptureService.active && !OmiCaptureService.controlsActive)
            return "Connect your Omi for incoming Phone-call vibrations";
        return repeat(context) ? "Incoming Phone calls: repeat while ringing (up to 3 minutes)"
                : "Incoming Phone calls: one vibration per ring";
    }
    private static Policy policy(Context context) {
        synchronized (SETTINGS) { return new Policy(enabled(context), repeat(context), configuration); }
    }

    // Instance-local dependency seams: host tests execute this exact state machine.
    interface Scheduler { void after(Runnable task, long delay); void remove(Runnable task); }
    interface Clock { long now(); }
    interface State { int current(); default void stop() {} default void close() {} }
    interface Settings { Policy current(); }
    interface Sink { void pulse(BooleanSupplier guard); }
    interface Lease { boolean acquire(long timeout); void release(); }
    static final class Policy {
        final boolean enabled, repeat;
        final long generation;
        Policy(boolean enabled, boolean repeat, long generation) {
            this.enabled = enabled; this.repeat = repeat; this.generation = generation;
        }
    }
    private final Scheduler scheduler;
    private final Clock clock;
    private final State state;
    private final Settings settings;
    private final BooleanSupplier owner;
    private final Sink sink;
    private final Lease lease;
    private final Object lock = new Object();
    private final Runnable tick = this::refresh;
    private boolean closed, ringing, attempted, leased;
    private long deadline, nextPulse, generation = -1, token;

    CallVibrations(Context context, Handler handler, BooleanSupplier owner, Sink sink) {
        this.scheduler = new Scheduler() {
            public void after(Runnable task, long delay) { handler.postDelayed(task, delay); }
            public void remove(Runnable task) { handler.removeCallbacks(task); }
        };
        this.clock = SystemClock::elapsedRealtime;
        this.state = new NativeCallState(context, handler, this::refresh);
        this.settings = () -> policy(context);
        this.owner = owner; this.sink = sink;
        this.lease = new Lease() {
            private PowerManager.WakeLock wake;
            public boolean acquire(long timeout) {
                try {
                    PowerManager power = context.getSystemService(PowerManager.class);
                    if (power == null) return false;
                    wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NotTheOmiAIApp:incoming-call");
                    wake.setReferenceCounted(false); wake.acquire(timeout); return true;
                } catch (RuntimeException unavailable) { release(); return false; }
            }
            public void release() {
                try { if (wake != null && wake.isHeld()) wake.release(); }
                catch (RuntimeException ignored) { /* Platform timeout remains the hard upper bound. */ }
                wake = null;
            }
        };
    }
    CallVibrations(Scheduler scheduler, Clock clock, State state, Settings settings,
            BooleanSupplier owner, Sink sink, Lease lease) {
        this.scheduler = scheduler; this.clock = clock; this.state = state;
        this.settings = settings; this.owner = owner; this.sink = sink; this.lease = lease;
    }

    /** Main-thread ingress/tick. Owner/sink may take LIFECYCLE, never while lock is held. */
    void refresh() {
        boolean currentOwner = safeOwner();
        BooleanSupplier pulse = null;
        synchronized (lock) {
            if (closed) return;
            scheduler.remove(tick);
            Policy policy = settings.current();
            if (policy.generation != generation) {
                retire(); generation = policy.generation;
            }
            if (!policy.enabled) { state.stop(); retire(); return; }
            int call = safeState();
            if (call == TelephonyManager.CALL_STATE_IDLE || call == TelephonyManager.CALL_STATE_OFFHOOK) {
                retire(); ringing = attempted = false; return;
            }
            if (call != TelephonyManager.CALL_STATE_RINGING) {
                retire(); return;
            }
            long now = clock.now();
            if (!ringing) {
                ringing = true; attempted = false; deadline = now + MAX_RING_MS; nextPulse = now;
            }
            // Observe an episode while connecting, but never consume its first pulse or keep a backlog.
            if (!currentOwner) { retire(); return; }
            // Duplicate broadcasts, settings edits and late handlers never extend this episode.
            if (now >= deadline) { retire(); return; }
            if (!leased) {
                if (!lease.acquire(deadline - now)) { retire(); return; }
                leased = true;
            }
            if ((!attempted || policy.repeat) && now >= nextPulse) {
                attempted = true; nextPulse = now + INTERVAL_MS;
                long capturedToken = token, capturedGeneration = generation;
                pulse = () -> permitted(capturedToken, capturedGeneration);
            }
            // Also observes answer/revocation when the framework drops a broadcast, even in once mode.
            long delay = policy.repeat ? Math.max(1, nextPulse - now) : INTERVAL_MS;
            scheduler.after(tick, Math.min(delay, deadline - now));
        }
        if (pulse != null && pulse.getAsBoolean()) sink.pulse(pulse);
    }
    private int safeState() {
        try { return state.current(); } catch (RuntimeException unavailable) { return -1; }
    }
    private boolean safeOwner() {
        try { return owner.getAsBoolean(); } catch (RuntimeException unavailable) { return false; }
    }
    private boolean permitted(long capturedToken, long capturedGeneration) {
        // Never retain our lock across the service owner's lock (BLE invokes this guard too).
        if (!safeOwner()) { synchronized (lock) { retire(); } return false; }
        synchronized (lock) {
            if (closed || token != capturedToken || clock.now() >= deadline) return false;
            Policy policy = settings.current();
            int call = safeState();
            if (call == TelephonyManager.CALL_STATE_IDLE || call == TelephonyManager.CALL_STATE_OFFHOOK)
                ringing = attempted = false;
            boolean permitted = policy.enabled && policy.generation == capturedGeneration
                    && call == TelephonyManager.CALL_STATE_RINGING
                    && settings.current().generation == capturedGeneration;
            if (!permitted) retire(); // Observed revocation/non-ring permanently fences queued work.
            return permitted && token == capturedToken;
        }
    }
    /** Immediate cancellation from any thread, including Stop and native transport loss. */
    void close() {
        synchronized (lock) { closed = true; retire(); }
        state.close();
    }
    /** A natural BLE gap retires old guards but retains this ring's deadline/once-only latch. */
    void suspend() { synchronized (lock) { retire(); } }
    private void retire() {
        token++; scheduler.remove(tick);
        if (leased) { leased = false; lease.release(); }
    }
}

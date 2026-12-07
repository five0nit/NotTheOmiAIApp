package android.os;

import java.util.ArrayList;
import java.util.List;

/** Bounded, tag-aware leases. Legacy held/acquires are strictly capture owners. */
public final class PowerManager {
    public static final int PARTIAL_WAKE_LOCK = 1;
    public static final String CAPTURE_TAG = "NotTheOmiAIApp:omi-capture", BUTTON_TAG = "nottheomi:button";
    public static volatile int held, acquires, expirations, releases;
    public static volatile int buttonHeld, buttonAcquires, buttonExpirations, buttonReleases;
    public static volatile int callHeld, callAcquires, callExpirations, callReleases;
    public static volatile int recoveryHeld, recoveryAcquires, recoveryExpirations, recoveryReleases;
    public static final String RECOVERY_TAG = "nottheomi:controls-recovery";
    private static final List<WakeLock> ALL = new ArrayList<>();
    public final List<WakeLock> locks = new ArrayList<>();

    public WakeLock newWakeLock(int level, String tag) {
        if (level != PARTIAL_WAKE_LOCK) throw new AssertionError("screen must stay off");
        if (!CAPTURE_TAG.equals(tag) && !BUTTON_TAG.equals(tag) && !RECOVERY_TAG.equals(tag) && !tag.endsWith(":incoming-call"))
            throw new AssertionError("untracked wake owner: " + tag);
        synchronized (PowerManager.class) {
            WakeLock lock = new WakeLock(tag); locks.add(lock); ALL.add(lock); return lock;
        }
    }
    /** Expiry does not depend on the BLE worker dispatching a timer. */
    public static synchronized void expireLeases() { ALL.forEach(WakeLock::isHeld); }

    public static final class WakeLock {
        public final String tag;
        private boolean acquired;
        public long until;
        private WakeLock(String tag) { this.tag = tag; }
        private boolean capture() { return CAPTURE_TAG.equals(tag); }
        private boolean button() { return BUTTON_TAG.equals(tag); }
        private boolean recovery() { return RECOVERY_TAG.equals(tag); }
        public void setReferenceCounted(boolean enabled) {
            if (enabled) throw new AssertionError("bounded renewable lease expected");
        }
        private void changeHeld(int delta) {
            if (capture()) held += delta;
            else if (button()) buttonHeld += delta;
            else if (recovery()) recoveryHeld += delta;
            else callHeld += delta;
        }
        public boolean isHeld() {
            synchronized (PowerManager.class) {
                if (acquired && SystemClock.elapsedRealtime() >= until) {
                    acquired = false; changeHeld(-1);
                    if (capture()) expirations++;
                    else if (button()) buttonExpirations++;
                    else if (recovery()) recoveryExpirations++;
                    else callExpirations++;
                }
                return acquired;
            }
        }
        public void acquire(long timeout) {
            synchronized (PowerManager.class) {
                if (capture() ? timeout != 600000L : timeout <= 0 || timeout > (button() ? 5000L : recovery() ? 60000L : 180000L))
                    throw new AssertionError("bounded wake lease: " + tag + " timeout=" + timeout);
                if (!isHeld()) changeHeld(1);
                acquired = true; until = SystemClock.elapsedRealtime() + timeout;
                if (capture()) acquires++;
                else if (button()) buttonAcquires++;
                else if (recovery()) recoveryAcquires++;
                else callAcquires++;
            }
        }
        public void release() {
            synchronized (PowerManager.class) {
                if (isHeld()) {
                    changeHeld(-1);
                    if (capture()) releases++;
                    else if (button()) buttonReleases++;
                    else if (recovery()) recoveryReleases++;
                    else callReleases++;
                }
                acquired = false;
            }
        }
    }
}

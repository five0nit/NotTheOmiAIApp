package app.nottheomi.ai;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.telephony.PhoneStateListener;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Mobile subscriptions only: never Telecom's aggregate getCallState(), never caller identity. */
@SuppressWarnings("deprecation")
final class NativeCallState implements CallVibrations.State {
    private final Context context;
    private final Handler main;
    private final Runnable changed;
    private final Map<Integer, Legacy> legacy = new HashMap<>();
    private boolean closed;

    NativeCallState(Context context, Handler main, Runnable changed) {
        this.context = context; this.main = main; this.changed = changed;
    }

    @Override public synchronized int current() {
        if (closed || !CallVibrations.permissionGranted(context)) { stop(); return -1; }
        try {
            SubscriptionManager subscriptions = context.getSystemService(SubscriptionManager.class);
            TelephonyManager phone = context.getSystemService(TelephonyManager.class);
            if (subscriptions == null || phone == null) { stop(); return -1; }
            List<SubscriptionInfo> active = subscriptions.getActiveSubscriptionInfoList();
            if (active == null) { stop(); return -1; }
            Set<Integer> ids = new HashSet<>();
            for (SubscriptionInfo info : active) {
                if (info == null || info.getSubscriptionId() < 0) { stop(); return -1; }
                ids.add(info.getSubscriptionId());
            }
            if (Build.VERSION.SDK_INT >= 31) {
                int result = TelephonyManager.CALL_STATE_IDLE;
                for (int id : ids) {
                    int state = phone.createForSubscriptionId(id).getCallStateForSubscription();
                    result = merge(result, state);
                }
                return result;
            }
            // API26–30 lack the public subscription-scoped synchronous getter.
            // Keep one native listener per active SIM, initialized on the main looper.
            for (int id : new HashSet<>(legacy.keySet())) {
                if (!ids.contains(id)) detach(legacy.remove(id));
            }
            int result = TelephonyManager.CALL_STATE_IDLE;
            for (int id : ids) {
                Legacy entry = legacy.get(id);
                if (entry == null) {
                    entry = new Legacy(id, phone.createForSubscriptionId(id));
                    legacy.put(id, entry);
                    Legacy pending = entry;
                    main.post(() -> attach(pending));
                }
                result = merge(result, entry.state);
            }
            return result;
        } catch (SecurityException unavailable) { stop(); return -1; }
        catch (RuntimeException unavailable) { stop(); return -1; }
    }

    private static int merge(int first, int second) {
        if (first < 0 || second < 0 || first > 2 || second > 2) return -1;
        if (first == TelephonyManager.CALL_STATE_RINGING || second == TelephonyManager.CALL_STATE_RINGING)
            return TelephonyManager.CALL_STATE_RINGING;
        return Math.max(first, second);
    }

    private synchronized void attach(Legacy entry) {
        if (closed || legacy.get(entry.id) != entry || !CallVibrations.permissionGranted(context)) return;
        entry.listener = new PhoneStateListener() {
            @Override public void onCallStateChanged(int state, String ignoredCaller) {
                synchronized (NativeCallState.this) {
                    if (closed || legacy.get(entry.id) != entry || !CallVibrations.permissionGranted(context)) return;
                    entry.state = state;
                }
                // Never call the controller while holding this adapter's lock.
                main.post(changed);
            }
        };
        try { entry.phone.listen(entry.listener, PhoneStateListener.LISTEN_CALL_STATE); }
        catch (RuntimeException unavailable) {
            if (legacy.get(entry.id) == entry) legacy.remove(entry.id);
            detach(entry);
        }
    }

    private void detach(Legacy entry) {
        if (entry == null) return;
        entry.state = -1;
        main.post(() -> {
            if (entry.listener != null) {
                try { entry.phone.listen(entry.listener, PhoneStateListener.LISTEN_NONE); }
                catch (RuntimeException ignored) { /* Detached entry can no longer publish state. */ }
            }
        });
    }

    @Override public synchronized void stop() {
        for (Legacy entry : legacy.values()) detach(entry);
        legacy.clear();
    }
    @Override public synchronized void close() { closed = true; stop(); }

    private static final class Legacy {
        final int id;
        final TelephonyManager phone;
        int state = -1;
        PhoneStateListener listener;
        Legacy(int id, TelephonyManager phone) { this.id = id; this.phone = phone; }
    }
}

package app.nottheomi.ai;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telephony.PhoneStateListener;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Actual production adapter/controller with synthetic Android subscription services. */
public final class NativeCallStateHostTest {
    static int checks, scenarios;
    static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    static void reset(int api, Integer... ids) {
        Handler.drain(); Build.VERSION.SDK_INT = api; Context.denied = null;
        SubscriptionManager.fail = false;
        SubscriptionManager.active = new ArrayList<>();
        for (int id : ids) SubscriptionManager.active.add(new SubscriptionInfo(id));
        TelephonyManager.state = 0; TelephonyManager.aggregateState = 1; TelephonyManager.aggregateReads = 0;
        TelephonyManager.fail = false; TelephonyManager.states.clear(); TelephonyManager.queried.clear();
        check(TelephonyManager.listeners.isEmpty(), "previous listeners all removed");
    }
    static NativeCallState adapter() {
        return new NativeCallState(new Context(), new Handler(Looper.getMainLooper()), () -> {});
    }
    static void modern() {
        reset(31, 7, 22); NativeCallState source = adapter();
        check(source.current() == 0, "Telecom-only VoIP ring excluded");
        check(new HashSet<>(TelephonyManager.queried).equals(Set.of(7,22)), "every active SIM queried");
        TelephonyManager.states.put(22,1);
        check(source.current() == 1, "non-default SIM ring detected");
        TelephonyManager.states.put(7,2);
        check(source.current() == 1, "ringing on another SIM wins over active call");
        TelephonyManager.states.put(22,0);
        check(source.current() == 2, "answer/end observed without waiting for callback");
        TelephonyManager.states.put(22,1); SubscriptionManager.active.remove(1);
        check(source.current() == 2, "removed SIM cannot continue ringing");
        SubscriptionManager.active.clear(); check(source.current() == 0, "no active SIM no ring");
        check(TelephonyManager.aggregateReads == 0, "aggregate Telecom API never queried");
        source.close(); scenarios++;
    }
    static void unavailable() {
        reset(34,1); NativeCallState source = adapter();
        TelephonyManager.state = 1; Context.denied = "phone";
        check(source.current() == -1 && TelephonyManager.queried.isEmpty(), "permission denied before subscription lookup");
        Context.denied = null; check(source.current() == 1, "permission grant refresh sees ongoing ring");
        TelephonyManager.fail = true; check(source.current() == -1, "per-SIM read failure closed");
        TelephonyManager.fail = false; SubscriptionManager.fail = true;
        check(source.current() == -1, "subscription inventory failure closed");
        SubscriptionManager.fail = false; SubscriptionManager.active = null;
        check(source.current() == -1, "unavailable inventory not fabricated as idle/ringing");
        SubscriptionManager.active = List.of(new SubscriptionInfo(-1));
        check(source.current() == -1, "invalid subscription rejected");
        source.close(); check(source.current() == -1, "closed adapter cannot rearm"); scenarios++;
    }
    static void legacy(int api) {
        reset(api,3,19); NativeCallState source = adapter();
        check(source.current() == -1, "legacy waits for initial authoritative callbacks"); Handler.drain();
        check(source.current() == 0, "legacy native idle ignores aggregate VoIP ring");
        check(TelephonyManager.listeners.keySet().equals(Set.of(3,19)), "scoped listener for both SIMs");
        TelephonyManager.emit(19,1); Handler.drain();
        check(source.current() == 1, "legacy non-default incoming call");
        PhoneStateListener old = TelephonyManager.listeners.get(19);
        SubscriptionManager.active.remove(1); check(source.current() == 0, "legacy removed SIM retired immediately");
        old.onCallStateChanged(1, "ignored-private-fixture"); Handler.drain();
        check(source.current() == 0 && !TelephonyManager.listeners.containsKey(19), "stale callback cannot restore removed SIM");
        SubscriptionManager.active.add(new SubscriptionInfo(27)); TelephonyManager.states.put(27,1);
        check(source.current() == -1, "new SIM unknown until callback"); Handler.drain();
        check(source.current() == 1, "new SIM current ring observed");
        Context.denied = "phone"; check(source.current() == -1, "revocation clears legacy states"); Handler.drain();
        check(TelephonyManager.listeners.isEmpty(), "revocation unregisters all listeners");
        Context.denied = null; check(source.current() == -1, "regrant cannot use stale ring cache"); Handler.drain();
        check(source.current() == 1, "regrant obtains fresh native state");
        source.stop(); Handler.drain(); check(TelephonyManager.listeners.isEmpty(), "opt-out stops legacy subscriptions");
        check(source.current() == -1, "opt-in requires fresh listener snapshots");
        source.close(); Handler.drain(); check(TelephonyManager.listeners.isEmpty(), "close fences pending registration");
        check(TelephonyManager.aggregateReads == 0, "legacy never falls back to aggregate query"); scenarios++;
    }
    static void legacyFailure() {
        reset(26,1); NativeCallState source = adapter(); TelephonyManager.fail = true;
        source.current(); Handler.drain(); check(source.current() == -1, "legacy registration failure closed");
        source.close(); Handler.drain(); check(TelephonyManager.listeners.isEmpty(), "failed registrations not retained"); scenarios++;
    }
    static void controller(int api) {
        reset(api,4,20); Context context = new Context();
        CallVibrations.setEnabled(context,true); CallVibrations.setRepeat(context,true);
        List<BooleanSupplier> pulses = new ArrayList<>();
        CallVibrations calls = new CallVibrations(context,new Handler(Looper.getMainLooper()),()->true,pulses::add);
        Context.denied = "phone"; TelephonyManager.states.put(20,1);
        calls.refresh(); Handler.drain(); check(pulses.isEmpty(), "missing permission stops controller");
        Context.denied = null; calls.refresh(); Handler.drain();
        check(pulses.size() == 1 && pulses.get(0).getAsBoolean(), "settings refresh after permission grant starts ongoing ring");
        TelephonyManager.emit(20,2); Handler.drain();
        check(!pulses.get(0).getAsBoolean(), "native answer fences controller guard");
        calls.refresh(); check(pulses.size() == 1, "no further pulse after answer");
        CallVibrations.setEnabled(context,false); calls.refresh(); Handler.drain();
        check(TelephonyManager.listeners.isEmpty(), "disabled production controller releases legacy listeners");
        calls.close(); Handler.drain(); scenarios++;
    }
    public static void main(String[] args) {
        modern(); unavailable(); legacy(26); legacy(30); legacyFailure(); controller(34); controller(26);
        System.out.println("NativeCallStateHostTest PASS: "+scenarios+" scenarios; "+checks+" assertions; production adapter/controller");
    }
}

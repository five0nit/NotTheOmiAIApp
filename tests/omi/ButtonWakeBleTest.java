package app.nottheomi.ai;

import android.bluetooth.*;
import android.os.Handler;
import java.util.List;
import static app.nottheomi.ai.ButtonBleTest.*;
import static app.nottheomi.ai.ControlsBleTest.*;

/** Actual transport callbacks, simulated power/clock. NOT hardware sleep acceptance. */
public final class ButtonWakeBleTest {
    static void ingressAndExpiry() {
        for (boolean legacy : new boolean[]{false, true}) {
            scenario("standby wake acquired at native ingress, API legacy=" + legacy);
            Fixture f = new Fixture(); readyControls(f); f.sink.maxTaps = 5;
            check(!f.context.power.held(), "idle standby must not hold CPU");
            f.sink.buttonHook = () -> check(f.context.power.held(), "gesture and main handoff have wake coverage");
            if (legacy) {
                f.button.setValue(event(1, 8)); f.remote.callback.onCharacteristicChanged(f.remote, f.button);
            } else f.remote.callback.onCharacteristicChanged(f.remote, f.button, event(1, 8));
            check(f.context.power.held(), "wake must precede worker Handler dispatch");
            check(f.context.power.acquisitions("nottheomi:button") == 1, "one lease per valid ingress");
            Handler.drain(); Handler.advance(1500);
            check(f.sink.buttons.equals(List.of(1)), "single resolves normally without a second notification");
            noAudio(f, f.remote);
            Handler.elapseWithoutDispatch(5000);
            check(!f.context.power.held(), "timeout releases even when application handler cannot run");
            f.ble.stop(); Handler.drain();
        }
    }
    static void rejectAndStop() {
        scenario("malformed, foreign, stale and stopped notifications never acquire wake");
        Fixture f = new Fixture(); readyControls(f);
        f.notify(f.button, event(0, 8)); f.notify(f.button, event(1, 7));
        f.notify(characteristic(BUTTON, true), event(1, 8));
        f.remote.callback.onCharacteristicChanged(new BluetoothGatt(), f.button, event(1, 8));
        Handler.drain(); check(f.context.power.acquisitions("nottheomi:button") == 0, "invalid traffic has no power effect");
        f.remote.callback.onCharacteristicChanged(f.remote, f.button, event(1, 8));
        check(f.context.power.held(), "valid fresh press covered");
        f.ble.stop();
        int before = f.context.power.acquisitions("nottheomi:button");
        f.remote.callback.onCharacteristicChanged(f.remote, f.button, event(1, 8));
        check(f.context.power.acquisitions("nottheomi:button") == before, "generation invalidated synchronously at stop");
        Handler.drain();
        check(!f.context.power.held() && f.sink.buttons.isEmpty(), "stop releases and queued press cannot escape");
        f.remote.callback.onCharacteristicChanged(f.remote, f.button, event(1, 8)); Handler.drain();
        check(f.context.power.acquisitions("nottheomi:button") == before, "late callback cannot recreate lease");
    }
    static void renewAndFailure() {
        scenario("bounded renewal and denied wake preserve existing foreground controls");
        Fixture f = new Fixture(); readyControls(f);
        f.notify(f.button, event(1, 8)); Handler.advance(4000);
        f.notify(f.button, event(2, 8)); Handler.advance(1500);
        check(f.context.power.held(), "new valid press extends the lease");
        check(f.context.power.locks.stream().filter(l -> "nottheomi:button".equals(l.tag)).count() == 1, "renew without accumulating lock objects");
        Handler.advance(3500); check(!f.context.power.held(), "renewed lease expires at bound");
        f.ble.stop(); Handler.drain();
        f = new Fixture(); readyControls(f); f.context.power.denied = true;
        f.notify(f.button, event(1, 8));
        check(!f.context.power.held() && f.sink.buttons.equals(List.of(1)), "platform wake failure does not crash BLE");
        f.ble.stop(); Handler.drain();
    }
    static void ingressMetadataBeforeWake() {
        for (boolean legacy : new boolean[]{false, true}) {
            scenario("configuration captured before blocking wake, API legacy=" + legacy);
            Fixture changed = new Fixture(); readyControls(changed);
            changed.context.power.beforeAcquire = () -> changed.sink.configuration++;
            if (legacy) {
                changed.button.setValue(event(1, 8));
                changed.remote.callback.onCharacteristicChanged(changed.remote, changed.button);
            } else changed.remote.callback.onCharacteristicChanged(changed.remote, changed.button, event(1, 8));
            Handler.drain();
            check(changed.sink.buttons.isEmpty(), "press predating configuration change must not use new mapping");
            changed.context.power.beforeAcquire = null;
            changed.notify(changed.button, event(1, 8));
            check(changed.sink.buttons.equals(List.of(1)), "fresh press uses current configuration");
            changed.ble.stop(); Handler.drain();

            scenario("gesture clock captured before blocking wake, API legacy=" + legacy);
            Fixture delayed = new Fixture(); readyControls(delayed); delayed.sink.maxTaps = 5;
            delayed.context.power.beforeAcquire = () -> Handler.elapseWithoutDispatch(1500);
            if (legacy) {
                delayed.button.setValue(event(1, 8));
                delayed.remote.callback.onCharacteristicChanged(delayed.remote, delayed.button);
            } else delayed.remote.callback.onCharacteristicChanged(delayed.remote, delayed.button, event(1, 8));
            Handler.drain();
            check(delayed.sink.buttons.equals(List.of(1)), "wake wait must not extend gesture window beyond ingress");
            delayed.ble.stop(); Handler.drain();
        }
    }
    public static void main(String[] args) {
        ingressAndExpiry(); rejectAndStop(); renewAndFailure(); ingressMetadataBeforeWake();
        System.out.println("BUTTON WAKE HOST PASS: " + scenarios + " scenarios, " + assertions + " assertions");
    }
}

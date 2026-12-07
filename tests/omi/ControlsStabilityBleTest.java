package app.nottheomi.ai;

import android.bluetooth.*;
import android.os.Handler;
import java.util.List;
import static app.nottheomi.ai.ButtonBleTest.*;
import static app.nottheomi.ai.ControlsBleTest.*;
import static app.nottheomi.ai.BatteryBleTest.*;

/** Production callbacks; fake clocks/power/ATT, not Android sleep or RF acceptance. */
public final class ControlsStabilityBleTest {
    static final String WAKE = "nottheomi:controls-recovery";
    static void buttonFirst() {
        scenario("mandatory button CCC precedes hanging optional BAS");
        Fixture f = new Fixture(); addBattery(f); connectControls(f); discoverControls(f);
        check(f.remote.pending == f.buttonCcc && f.remote.reads.isEmpty(), "BAS cannot own ATT before mandatory button CCC");
        check(!f.sink.status().contains("button controls ready"), "linked is not buttons ready");
        check(f.context.power.held(WAKE), "initial connection through CCC covered");
        f.ack(f.buttonCcc, 0);
        check(f.remote.pending == battery(f), "initial battery available immediately after CCC");
        check(!f.context.power.held(WAKE), "optional BAS cannot retain recovery wake");
        Handler.advance(15000);
        check(!f.remote.closed && (Boolean)field(f.ble, "buttonReady"), "hanging BAS quarantines ATT but preserves buttons");
        f.notify(f.button, event(1, 8)); check(f.sink.buttons.equals(List.of(1)), "button arrives despite initial battery hang");
        int reads = f.remote.reads.size(); read(f, new byte[]{90}, 0, false); Handler.advance(180000);
        check(f.remote.reads.size() == reads && f.sink.battery() == -1, "late timed-out BAS cannot reopen ATT lane");
        noAudio(f, f.remote); stop(f);
    }
    static void cccFailures() {
        for (String mode : List.of("notify-false", "notify-throws", "write-false", "write-throws", "ack", "timeout")) {
            scenario("bounded fresh-GATT button recovery: " + mode);
            Fixture f = new Fixture();
            for (int attempt = 0; attempt < 3; attempt++) {
                addBattery(f);
                switch (mode) {
                    case "notify-false": f.remote.rejectNotify.add(BUTTON); break;
                    case "notify-throws": f.remote.throwNotify.add(BUTTON); break;
                    case "write-false": f.remote.rejectWrite.add(BUTTON); break;
                    case "write-throws": f.remote.throwWrite.add(BUTTON); break;
                }
                if (attempt == 0) connectControls(f);
                discoverControls(f);
                if (mode.equals("ack")) f.ack(f.buttonCcc, 133);
                if (mode.equals("timeout")) { Handler.advance(14999); check(!f.remote.closed, "CCC deadline not early"); Handler.advance(1); }
                check(f.remote.closed && f.remote.disconnected, "transient CCC failure retires native GATT");
                check(f.remote.reads.isEmpty(), "failed button lane never starts BAS");
                check(!f.ble.controlsConnected(), "retired link cannot claim standby connected");
                int connections = f.context.adapter.connections;
                BluetoothGatt old = f.remote; BluetoothGattDescriptor oldCcc = f.buttonCcc;
                old.callback.onDescriptorWrite(old, oldCcc, 0); Handler.drain();
                check(!(Boolean)field(f.ble, "buttonReady"), "late ack cannot revive failed generation");
                if (attempt < 2) {
                    check(f.sink.status().contains("reconnecting"), "bounded retry explicitly says reconnecting");
                    f.nextRemote(); Handler.advance(attempt == 0 ? 1000 : 2000);
                    check(f.context.adapter.connections == connections + 1, "one retry owner opens exactly one fresh GATT");
                }
            }
            check(f.sink.status().contains("degraded") && !f.context.power.held(WAKE), "exhausted CCC recovery reports degraded and releases wake");
            Handler.advance(600000); check(f.context.adapter.connections == 3, "CCC failures stop after initial plus two fresh retries");
            stop(f);
        }
    }
    static void wakeBudget() {
        scenario("failed opens never renew elapsed budget; cooldown throttles future bursts");
        Fixture f = new Fixture(); f.context.adapter.enabled = false; connectControls(f);
        check(f.context.power.held(WAKE) && f.context.power.acquisitions(WAKE) == 1, "initial offline attempt has one bounded lease");
        Handler.advance(60000);
        check(!f.context.power.held(WAKE) && f.context.power.acquisitions(WAKE) == 1, "all failed opens share one 60-second budget");
        Handler.advance(299999);
        check(f.context.power.acquisitions(WAKE) == 1, "five-minute cooldown cannot be shortened by retries");
        Handler.advance(30001);
        check(f.context.power.acquisitions(WAKE) == 2, "later direct attempt may receive one new bounded burst after cooldown");
        f.ble.stop(); check(!f.context.power.held(WAKE), "Stop releases recovery wake synchronously before worker teardown");
        Handler.drain(); Handler.advance(600000); check(f.context.power.acquisitions(WAKE) == 2, "Stop cancels expiry/retry without resurrection");

        scenario("native loss acquires before worker; stale loss and retry opens cannot extend lease");
        f = new Fixture(); readyControls(f); Handler.sleep(600000);
        BluetoothGatt old = f.remote;
        old.callback.onConnectionStateChange(old, 133, BluetoothProfile.STATE_DISCONNECTED);
        check(f.context.power.held(WAKE), "native-loss ingress covered before any Handler drain");
        long until = f.context.power.locks.get(f.context.power.locks.size()-1).until;
        int acquisitions = f.context.power.acquisitions(WAKE);
        old.callback.onConnectionStateChange(old, 133, BluetoothProfile.STATE_DISCONNECTED);
        check(f.context.power.acquisitions(WAKE) == acquisitions, "duplicate loss does not renew budget");
        Handler.drain(); f.nextRemote(); Handler.advance(1000); discoverControls(f);
        old.callback.onConnectionStateChange(old, 133, BluetoothProfile.STATE_DISCONNECTED);
        check(f.context.power.acquisitions(WAKE) == acquisitions, "stale GATT cannot own replacement power");
        check(f.context.power.locks.get(f.context.power.locks.size()-1).until == until, "retry open inherits exact native-ingress deadline");
        f.ack(f.buttonCcc, 0); check(!f.context.power.held(WAKE), "CCC success releases recovery lease");
        stop(f);

        scenario("deep sleep cannot turn expired budget into a new retry lease");
        f = new Fixture(); f.context.adapter.enabled = false; connectControls(f);
        Handler.sleep(60001); check(!f.context.power.held(WAKE), "platform timeout expires independent of BLE worker");
        Handler.advance(1000);
        check(f.context.power.acquisitions(WAKE) == 1, "elapsed budget, not uptime, prevents renewal after sleep");
        check(f.sink.status().contains("requested delay"), "retry request is not advertised as elapsed recovery bound");
        stop(f);
    }
    static void failureAndFences() {
        for (String mode : List.of("denied", "permission", "stop-during-acquire", "replacement")) {
            scenario("recovery power failure/cancellation: " + mode);
            Fixture f = new Fixture();
            if (mode.equals("denied")) f.context.power.denied = true;
            if (mode.equals("permission")) f.context.adapter.failure = new SecurityException("fixture");
            if (mode.equals("stop-during-acquire")) f.context.power.beforeAcquire = f.ble::stop;
            connectControls(f);
            if (mode.equals("replacement")) { f.nextRemote(); f.ble.connect(ADDRESS); check(!f.context.power.held(WAKE), "reselection releases standby power synchronously"); Handler.drain(); }
            if (mode.equals("denied")) { discoverControls(f); f.ack(f.buttonCcc, 0); check(f.ble.controlsConnected(), "power denial preserves foreground BLE"); }
            check(!f.context.power.held(WAKE), "failed/cancelled/succeeded path leaves no recovery wake");
            if (mode.equals("stop-during-acquire")) check(f.context.adapter.connections == 0, "reentrant Stop fences initial open");
            stop(f);
        }
        scenario("capture never acquires controls recovery wake");
        Fixture f = new Fixture(); f.connect(); Handler.advance(15000);
        check(f.context.power.acquisitions(WAKE) == 0, "capture retry remains service wake owner's responsibility"); stop(f);
    }
    static void staleLeaseAndSelection() {
        scenario("reselection cannot extend burst or let stale expiry/Stop release its replacement");
        Fixture f = new Fixture(); connectControls(f);
        long deadline = f.context.power.locks.get(0).until;
        Runnable staleExpiry = (Runnable)field(f.ble, "controlsWakeExpiry");
        Handler.advance(1000); f.nextRemote(); f.ble.connectControls(ADDRESS);
        check(f.context.power.held(WAKE), "replacement protected before worker dispatch");
        check(f.context.power.locks.get(f.context.power.locks.size()-1).until == deadline,
            "explicit reselection reuses remaining budget rather than granting a fresh minute");
        staleExpiry.run();
        check(f.context.power.held(WAKE), "old expiry cannot release current selection's lease");
        Handler.drain();
        int[] completions = {0}; f.ble.stop(() -> completions[0]++);
        check(!f.context.power.held(WAKE), "Stop completion barrier releases synchronously");
        f.nextRemote(); f.ble.connectControls(ADDRESS); Handler.drain();
        check(completions[0] == 1 && f.context.power.held(WAKE),
            "old mandatory closure barrier still completes without releasing newer selection's power");
        check(f.context.power.locks.get(f.context.power.locks.size()-1).until == deadline,
            "Stop/start also retains original elapsed budget");
        stop(f);
        int acquisitions = f.context.power.acquisitions(WAKE);
        Handler.sleep(60001); f.nextRemote(); connectControls(f);
        check(!f.context.power.held(WAKE) && f.context.power.acquisitions(WAKE) == acquisitions,
            "explicit Stop/start cannot bypass elapsed cooldown");
        stop(f);

        for (String mode : List.of("no-service", "no-characteristic", "no-notify", "no-ccc")) {
            scenario("known unsupported input promptly releases recovery power: " + mode);
            f = new Fixture();
            switch (mode) {
                case "no-service": f.remote.services.remove(BUTTON_SERVICE); break;
                case "no-characteristic": f.remote.services.get(BUTTON_SERVICE).chars.clear(); break;
                case "no-notify": f.button.properties = 0; break;
                case "no-ccc": f.button.descriptors.clear(); break;
            }
            connectControls(f); discoverControls(f);
            check(!f.context.power.held(WAKE) && field(f.ble, "controlsWakeExpiry") == null,
                "unsupported is terminal for input setup, not a retained lease or timer");
            check(f.sink.status().contains("Bluetooth linked") && f.sink.status().contains("degraded")
                && !f.sink.status().contains("button controls ready"), "unsupported link is not ready input");
            stop(f);
        }
    }
    static void selectionDuringAck() {
        scenario("selection crossing old CCC completion cannot release newer recovery lease");
        Fixture f = new Fixture(); connectControls(f); discoverControls(f);
        Handler.beforeRemove = () -> { f.nextRemote(); f.ble.connectControls(ADDRESS); };
        f.ack(f.buttonCcc, 0);
        check(f.context.power.acquisitions(WAKE) == 2 && f.context.power.held(WAKE),
            "old CCC completion cannot drop replacement protection and force reacquisition");
        check(f.sink.statuses.stream().noneMatch(s -> s.contains("button controls ready")),
            "stale CCC does not publish ready after the selection has changed");
        stop(f);
    }
    static void diagnostics() {
        scenario("retry clocks, native ingress, current CCC and valid last-button diagnostics");
        Fixture f = new Fixture(); readyControls(f); Handler.sleep(600000);
        long generation = f.ble.connectionGeneration();
        f.remote.callback.onCharacteristicChanged(f.remote, f.button, event(1, 8));
        String d = f.ble.diagnostics();
        check(d.contains("button_ingress_packets=1") && d.contains("button_ingress_elapsed_ms=600000"), "valid current button stamped before worker");
        check(d.contains("button_ccc_current=true") && d.contains("button_ccc_generation=" + generation), "ACK proof belongs to current connection");
        f.remote.callback.onConnectionStateChange(f.remote, 133, BluetoothProfile.STATE_DISCONNECTED);
        d = f.ble.diagnostics(); check(d.contains("event=NATIVE_LOSS_INGRESS") && d.contains("button_ccc_current=false"), "native loss observable and CCC revoked before worker");
        Handler.drain(); f.nextRemote(); Handler.sleep(10000); Handler.advance(1000);
        d = f.ble.diagnostics();
        check(d.contains("event=RETRY_ENQUEUE") && d.contains("event=RETRY_FIRE") && d.contains("requested_delay_ms=1000"), "enqueue and fire separately visible");
        check(d.contains("elapsed_slip_ms=10000") && d.contains("uptime_slip_ms=0"), "sleep delay distinguishable from worker delay");
        check(!d.contains(ADDRESS) && !d.contains("11:22:33:44:55:66"), "diagnostics never expose selected address");
        stop(f);
    }
    public static void main(String[] args) {
        buttonFirst(); cccFailures(); wakeBudget(); failureAndFences(); staleLeaseAndSelection(); selectionDuringAck(); diagnostics();
        System.out.println("CONTROLS STABILITY HOST PASS: " + scenarios + " scenarios, " + assertions + " assertions");
    }
}

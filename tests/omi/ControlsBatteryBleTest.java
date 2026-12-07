package app.nottheomi.ai;

import android.bluetooth.*;
import android.os.Handler;
import java.util.*;
import org.concentus.*;
import static app.nottheomi.ai.ButtonBleTest.*;
import static app.nottheomi.ai.BatteryBleTest.*;
import static app.nottheomi.ai.ControlsBleTest.*;

/** Production controls-only BAS polling on the existing single-flight GATT fake. */
public final class ControlsBatteryBleTest {
    static void independentInitialRead() {
        for (String mode : List.of("supported", "no-service", "no-characteristic", "no-notify", "no-ccc", "notify-false", "write-false", "ack-fails")) {
            scenario("controls BAS follows ready or unsupported buttons, recovers after transient failure: " + mode);
            Fixture f = new Fixture(); addBattery(f);
            f.remote.services.remove(OmiBle.SERVICE);
            switch (mode) {
                case "no-service": f.remote.services.remove(BUTTON_SERVICE); break;
                case "no-characteristic": f.remote.services.get(BUTTON_SERVICE).chars.clear(); break;
                case "no-notify": f.button.properties = 0; break;
                case "no-ccc": f.button.descriptors.clear(); break;
                case "notify-false": f.remote.rejectNotify.add(BUTTON); break;
                case "write-false": f.remote.rejectWrite.add(BUTTON); break;
            }
            connectControls(f); discoverControls(f);
            boolean transientFailure = List.of("notify-false", "write-false", "ack-fails").contains(mode);
            if (mode.equals("supported") || mode.equals("ack-fails")) {
                check(f.remote.pending == f.buttonCcc && f.remote.reads.isEmpty(), "mandatory CCC precedes optional BAS");
                f.ack(f.buttonCcc, mode.equals("supported") ? 0 : 133);
            }
            if (transientFailure) {
                check(f.remote.closed && f.remote.reads.isEmpty(), "transient CCC failure never submits BAS on failed lane");
                f.nextRemote(); addBattery(f); Handler.advance(1000); discoverControls(f); f.ack(f.buttonCcc, 0);
            }
            check(f.remote.pending == battery(f), "ready or known unsupported buttons permit immediate BAS");
            read(f, new byte[]{64}, 0, false);
            check(f.sink.battery() == 64 && !f.remote.closed && f.context.adapter.connections == (transientFailure ? 2 : 1),
                "verified battery survives unsupported buttons and resumes after fresh transient recovery");
            check(f.sink.status().contains((mode.equals("supported") || transientFailure) ? "button controls ready" : "button controls unavailable"),
                "button support is reported separately from battery connection");
            int reads = f.remote.reads.size(); Handler.advance(59999);
            check(f.remote.reads.size() == reads, "periodic BAS not early");
            Handler.advance(1); check(f.remote.pending == battery(f), "periodic BAS does not require button readiness");
            read(f, new byte[]{63}, 0, true);
            check(f.sink.battery() == 63, "battery-only connection refreshes device-reported percentage");
            noAudio(f, f.remote); stop(f);
        }
    }
    static void initialReadFailures() {
        for (String mode : List.of("reject", "invalid", "status", "timeout", "runtime", "security", "after-submit")) {
            scenario("initial BAS failure preserves optional setup serialization: " + mode);
            Fixture f = new Fixture(); addBattery(f);
            if (mode.equals("after-submit")) {
                BluetoothGatt uncertain = new BluetoothGatt() {
                    @Override public boolean readCharacteristic(BluetoothGattCharacteristic c) {
                        boolean accepted = super.readCharacteristic(c);
                        if (LEVEL.equals(c.getUuid())) throw new IllegalStateException("fixture accepted then threw");
                        return accepted;
                    }
                };
                uncertain.services.putAll(f.remote.services); f.remote = uncertain; f.context.adapter.next = uncertain;
            }
            if (mode.equals("reject")) f.remote.rejectRead = true;
            if (mode.equals("runtime")) f.remote.readFailure = new IllegalStateException("fixture read uncertain");
            if (mode.equals("security")) f.remote.readFailure = new SecurityException("fixture permission loss");
            connectControls(f); discoverControls(f); f.ack(f.buttonCcc, 0);
            if (mode.equals("invalid")) read(f, new byte[]{101}, 0, false);
            if (mode.equals("status")) read(f, new byte[]{80}, 133, true);
            if (mode.equals("timeout")) Handler.advance(15000);
            boolean uncertain = !List.of("reject", "invalid", "status").contains(mode);
            check((Boolean)field(f.ble, "ledQuarantined") == uncertain && f.sink.battery() == -1,
                "unknown BAS result never invents a percentage; uncertain native work quarantines");
            if (uncertain) {
                check(f.remote.writes.equals(List.of(f.buttonCcc)) && field(f.ble, "batteryPoll") == null,
                    "uncertain initial read cannot be followed by another CCC or BAS read");
                int reads = f.remote.reads.size(); f.remote.pending = null; f.remote.readFailure = null;
                read(f, new byte[]{99}, 0, false); Handler.advance(180000);
                check(f.remote.reads.size() == reads && f.remote.writes.equals(List.of(f.buttonCcc)) && f.sink.battery() == -1,
                    "late initial completion never reopens optional setup");
            } else {
                check(f.remote.pending == null && (Boolean)field(f.ble, "buttonReady"), "known BAS failure preserves already-ready controls");
                f.remote.rejectRead = false;
                Handler.advance(60000); check(f.remote.pending == battery(f), "known initial failure retries next interval");
                read(f, new byte[]{40}, 0, false); check(f.sink.battery() == 40, "periodic BAS can recover");
            }
            check(!f.remote.closed && f.ble.controlsConnected() && f.context.adapter.connections == 1,
                "optional failure never forces audio or a reconnect loop");
            noAudio(f, f.remote); stop(f);
        }
        for (String mode : List.of("timeout", "notify-throws", "write-throws")) {
            scenario("uncertain optional button setup cancels BAS without overlapping native work: " + mode);
            Fixture f = new Fixture(); addBattery(f);
            if (mode.equals("notify-throws")) f.remote.throwNotify.add(BUTTON);
            if (mode.equals("write-throws")) f.remote.throwWrite.add(BUTTON);
            connectControls(f); discoverControls(f);
            if (mode.equals("timeout")) Handler.advance(15000);
            check(f.remote.closed && f.sink.battery() == -1 && f.remote.reads.isEmpty(),
                "uncertain CCC closes before optional BAS and clears freshness");
            int reads = f.remote.reads.size(); f.ack(f.buttonCcc, 0);
            check(f.remote.reads.size() == reads && field(f.ble, "batteryPoll") == null && f.remote.closed,
                "late CCC ack cannot reopen retired native ATT lane");
            noAudio(f, f.remote); stop(f);
        }
        scenario("native-loss ingress rejects initial BAS completion already queued on worker");
        Fixture f = new Fixture(); addBattery(f); connectControls(f); discoverControls(f); f.ack(f.buttonCcc, 0);
        check(f.ble.controlsConnected(), "services-ready standby is connected before first battery result");
        f.remote.pending = null;
        f.remote.callback.onCharacteristicRead(f.remote, battery(f), new byte[]{88}, 0);
        f.remote.callback.onConnectionStateChange(f.remote, 133, BluetoothProfile.STATE_DISCONNECTED);
        check(!f.ble.controlsConnected(), "native-loss ingress immediately revokes connected helper");
        Handler.drain();
        check(!f.sink.batteries.contains(88) && f.sink.battery() == -1 && f.remote.writes.equals(List.of(f.buttonCcc)),
            "lost generation cannot publish BAS or advance optional setup before teardown");
        stop(f);
    }
    static Fixture readyBattery() {
        // Focus the remaining fault/coexistence tests on the periodic read.
        // Initial BAS and optional-button ordering are covered above.
        Fixture f = new Fixture(); HapticBleTest.addHaptic(f);
        f.remote.services.remove(OmiBle.SERVICE); readyControls(f); addBattery(f); return f;
    }
    static void idleUnaffected(Fixture f, int gaps) {
        noAudio(f, f.remote);
        check(!f.remote.closed && f.context.adapter.connections == 1 && f.sink.gaps == gaps,
            "optional battery work neither closes/reopens GATT nor emits capture gaps");
        check(f.context.adapter.scanner.starts == 0 && !f.remote.calls.contains("mtu"),
            "telemetry never scans or negotiates audio MTU");
        check(!(Boolean)field(f.ble, "audioReady") && (Boolean)field(f.ble, "buttonReady"),
            "battery never promotes controls readiness to audio readiness");
        int buttons = f.sink.buttons.size(); f.notify(f.button, event(1, 8));
        check(f.sink.buttons.size() == buttons + 1, "controls remain responsive during battery work");
    }
    static void setupAndRefresh() {
        for (boolean legacy : new boolean[]{false, true}) {
            scenario("controls BAS reads after button ACK then refreshes without audio; legacy=" + legacy);
            Fixture f = new Fixture(); addBattery(f);
            if (legacy) f.remote.services.remove(OmiBle.SERVICE);
            connectControls(f); Handler.advance(1000);
            check(f.remote.reads.isEmpty() && field(f.ble, "batteryPoll") == null, "no battery read while connecting");
            discoverControls(f);
            check(f.remote.pending == f.buttonCcc && f.remote.reads.isEmpty(), "button CCC owns initial setup lane");
            f.ack(f.buttonCcc, 0);
            check(f.remote.pending == battery(f), "button ACK releases lane for initial optional BAS");
            read(f, new byte[]{65}, 0, legacy);
            check(f.sink.battery() == 65 && f.remote.pending == null, "initial BAS publishes only acknowledged percentage");
            int gaps = f.sink.gaps;
            String status = f.sink.status(); Handler.advance(59999);
            check(f.remote.reads.size() == 1, "controls periodic battery read is not early");
            Handler.advance(1);
            check(f.remote.pending == battery(f) && field(f.ble, "operation").equals(11),
                "controls-only readiness starts one BAS read each interval");
            for (int value : new int[]{0, 100, 64, 63}) {
                Object deadline = field(f.ble, "deadline"); int states = f.sink.batteries.size();
                f.remote.callback.onCharacteristicRead(f.remote, characteristic(LEVEL, false), new byte[]{50}, 0);
                f.remote.callback.onCharacteristicRead(new BluetoothGatt(), battery(f), new byte[]{50}, 0);
                f.notify(battery(f), new byte[]{50});
                check(f.sink.batteries.size() == states && field(f.ble, "deadline") == deadline,
                    "foreign characteristic/GATT and unsolicited notifications cannot satisfy BAS read");
                read(f, new byte[]{(byte)value}, 0, legacy);
                check(f.sink.battery() == value && field(f.ble, "operation").equals(6)
                    && field(f.ble, "deadline") == null, "exact percentage snapshot releases only BAS operation");
                states = f.sink.batteries.size();
                f.remote.callback.onCharacteristicRead(f.remote, battery(f), new byte[]{50}, 0); Handler.drain();
                check(f.sink.batteries.size() == states, "duplicate read cannot republish");
                f.remote.callback.onCharacteristicRead(f.remote, f.codec, new byte[]{20}, 0);
                f.ack(f.audioCcc, 0); f.audio(); f.audio();
                idleUnaffected(f, gaps);
                check(f.sink.status().equals(status) && f.remote.commands.isEmpty()
                    && f.remote.writes.equals(List.of(f.buttonCcc)), "telemetry adds no writes, subscriptions or capture status");
                if (value != 63) {
                    int reads = f.remote.reads.size(); Handler.advance(59999);
                    check(f.remote.reads.size() == reads, "60s refresh not early despite silent audio");
                    Handler.advance(1);
                    check(f.remote.reads.size() == reads + 1 && f.remote.pending == battery(f),
                        "recurring controls BAS read uses same native GATT");
                }
            }
            stop(f); int reads = f.remote.reads.size(); Handler.advance(180000);
            check(f.remote.reads.size() == reads && f.sink.battery() == -1
                && field(f.ble, "batteryPoll") == null, "Stop cancels periodic telemetry and clears value");
        }
    }
    static void missingAndInvalid() {
        for (String mode : List.of("no-service", "no-characteristic", "notify-only", "wrong-service", "wrong-characteristic")) {
            scenario("controls BAS unavailable remains unknown without capture: " + mode);
            Fixture f = readyBattery(); BluetoothGattCharacteristic target = battery(f);
            switch (mode) {
                case "no-service": f.remote.services.remove(BAS); break;
                case "no-characteristic": f.remote.getService(BAS).chars.clear(); break;
                case "notify-only": target.properties = BluetoothGattCharacteristic.PROPERTY_NOTIFY; break;
                case "wrong-service":
                    BluetoothGattService wrong = new BluetoothGattService(OmiBle.SERVICE); wrong.add(target);
                    f.remote.services.put(BAS, wrong); break;
                case "wrong-characteristic": f.remote.getService(BAS).chars.put(LEVEL, characteristic(AUDIO, false)); break;
            }
            int gaps = f.sink.gaps; Handler.advance(181000);
            check(f.remote.reads.isEmpty() && f.sink.battery() == -1
                && field(f.ble, "operation").equals(6) && !(Boolean)field(f.ble, "ledQuarantined"),
                "absent/unverified BAS never submits optional reads or poisons shared lane");
            idleUnaffected(f, gaps); stop(f);
        }
        for (String mode : List.of("null", "empty", "long", "101", "255", "status", "read-reject", "lost-read", "replacement")) {
            scenario("controls invalid BAS clears known value and recovers at next bounded interval: " + mode);
            Fixture f = readyBattery(); int gaps = f.sink.gaps;
            Handler.advance(60000); read(f, new byte[]{90}, 0, false);
            if (mode.equals("read-reject")) f.remote.rejectRead = true;
            Handler.advance(60000);
            switch (mode) {
                case "null": read(f, null, 0, false); break;
                case "empty": read(f, new byte[0], 0, true); break;
                case "long": read(f, new byte[]{80, 0}, 0, false); break;
                case "101": read(f, new byte[]{101}, 0, true); break;
                case "255": read(f, new byte[]{(byte)255}, 0, false); break;
                case "status": read(f, new byte[]{80}, 133, false); break;
                case "lost-read": battery(f).properties = 16; read(f, new byte[]{80}, 0, false); break;
                case "replacement":
                    BluetoothGattCharacteristic old = battery(f); addBattery(f); f.remote.pending = null;
                    f.remote.callback.onCharacteristicRead(f.remote, old, new byte[]{80}, 0); Handler.drain(); break;
            }
            check(f.sink.battery() == -1 && field(f.ble, "operation").equals(6)
                && !(Boolean)field(f.ble, "ledQuarantined"), "known invalid result clears value without quarantine");
            idleUnaffected(f, gaps); f.remote.rejectRead = false; battery(f).properties = 2;
            int reads = f.remote.reads.size(); Handler.advance(59999);
            check(f.remote.reads.size() == reads, "invalid battery is not tight-loop retried");
            Handler.advance(1); check(f.remote.pending == battery(f), "next interval submits fresh controls read");
            read(f, new byte[]{75}, 0, false); check(f.sink.battery() == 75, "valid controls refresh recovers"); stop(f);
        }
    }
    static void hapticCoexistence() throws Exception {
        for (int stage : new int[]{16, 13, 14, 15}) {
            scenario("controls battery skips occupied haptic lane without altering work: operation=" + stage);
            Fixture f = readyBattery(); int gaps = f.sink.gaps;
            Handler.advance(stage == 15 ? 59500 : 59800);
            HapticBleTest.begin(f, HapticBleTest.ALLOW);
            if (stage != 16) HapticBleTest.allowFeatures(f);
            if (stage == 14 || stage == 15) HapticBleTest.ack(f, 0);
            if (stage == 15) Handler.advance(220);
            Object deadline = field(f.ble, "deadline"), gap = field(f.ble, "hapticGap"), pending = f.remote.pending;
            int reads = f.remote.reads.size(), writes = f.remote.commands.size();
            Handler.advance(60000 - Handler.elapsed());
            check(field(f.ble, "operation").equals(stage) && field(f.ble, "deadline") == deadline
                && field(f.ble, "hapticGap") == gap && f.remote.pending == pending,
                "due BAS preserves haptic feature/read/write/gap state and timers");
            check(f.remote.reads.size() == reads && f.remote.commands.size() == writes, "busy poll creates no ATT operation");
            if (stage == 16) HapticBleTest.allowFeatures(f);
            if (stage == 16 || stage == 13) HapticBleTest.finish(f);
            else { if (stage == 14) Handler.advance(20); HapticBleTest.ack(f, 0); }
            HapticBleTest.released(f, "haptic completion"); HapticBleTest.exactWrites(f, 2);
            Handler.advance(119999 - Handler.elapsed());
            check(f.remote.reads.size() == reads, "skipped BAS waits a full interval, not immediate haptic replay");
            Handler.advance(1); check(f.remote.pending == battery(f), "idle lane available for next controls poll");
            read(f, new byte[]{41}, 0, false); check(f.sink.battery() == 41, "controls telemetry resumes after busy haptic");
            idleUnaffected(f, gaps); stop(f);
        }
        scenario("controls BAS busy rejects haptic requests without deferred replay");
        Fixture f = readyBattery(); Handler.advance(60000);
        Object deadline = field(f.ble, "deadline"); int reads = f.remote.reads.size();
        HapticBleTest.begin(f, HapticBleTest.ALLOW);
        check(f.remote.reads.size() == reads && f.remote.commands.isEmpty() && field(f.ble, "deadline") == deadline,
            "haptic cannot steal pending BAS lane");
        f.remote.pending = null; f.remote.callback.onCharacteristicRead(f.remote, battery(f), new byte[]{42}, 0);
        HapticBleTest.begin(f, HapticBleTest.ALLOW);
        check(f.sink.battery() == 42 && f.remote.reads.size() == reads && f.remote.commands.isEmpty(),
            "busy-at-ingress haptic cannot replay after queued BAS completion");
        HapticBleTest.request(f); HapticBleTest.finish(f); HapticBleTest.exactWrites(f, 2);
        noAudio(f, f.remote); stop(f);
    }
    static void controlsQuarantine() throws Exception {
        for (String mode : List.of("timeout", "runtime", "security", "after-submit", "haptic-timeout")) {
            scenario("uncertain controls optional operation quarantines polling until natural reconnect: " + mode);
            Fixture f = new Fixture(); HapticBleTest.addHaptic(f);
            if (mode.equals("after-submit")) {
                BluetoothGatt uncertain = new BluetoothGatt() {
                    @Override public boolean readCharacteristic(BluetoothGattCharacteristic c) {
                        boolean accepted = super.readCharacteristic(c);
                        if (LEVEL.equals(c.getUuid())) throw new IllegalStateException("fixture BAS accepted then threw");
                        return accepted;
                    }
                };
                uncertain.services.putAll(f.remote.services); f.remote = uncertain; f.context.adapter.next = uncertain;
            }
            readyControls(f); addBattery(f); int gaps = f.sink.gaps;
            if (mode.equals("runtime")) f.remote.readFailure = new IllegalStateException("fixture BAS uncertain");
            if (mode.equals("security")) f.remote.readFailure = new SecurityException("fixture permission loss");
            Handler.advance(60000);
            if (mode.equals("haptic-timeout")) {
                read(f, new byte[]{85}, 0, false); HapticBleTest.request(f); Handler.advance(1500);
            } else if (mode.equals("timeout")) {
                Handler.advance(14999); check(!(Boolean)field(f.ble, "ledQuarantined"), "BAS timeout not early");
                Handler.advance(1);
            }
            check((Boolean)field(f.ble, "ledQuarantined") && field(f.ble, "batteryPoll") == null
                && f.sink.battery() == -1, "uncertainty clears BAS and cancels polling");
            idleUnaffected(f, gaps); int reads = f.remote.reads.size(), writes = f.remote.commands.size();
            f.remote.readFailure = null; f.remote.pending = null;
            f.remote.callback.onCharacteristicRead(f.remote, battery(f), new byte[]{99}, 0); Handler.drain();
            HapticBleTest.begin(f, HapticBleTest.ALLOW); Handler.advance(180000);
            check(f.remote.reads.size() == reads && f.remote.commands.size() == writes && f.sink.battery() == -1,
                "late optional callback and elapsed polls cannot unquarantine controls");
            BluetoothGatt old = f.remote; old.callback.onConnectionStateChange(old, 133, BluetoothProfile.STATE_DISCONNECTED); Handler.drain();
            f.nextRemote(); addBattery(f); Handler.advance(1000); discoverControls(f);
            check(f.remote.pending == f.buttonCcc && f.remote.reads.isEmpty(), "natural replacement restores mandatory button setup first");
            f.ack(f.buttonCcc, 0);
            check(f.remote.pending == battery(f), "fresh ACK restores initial BAS");
            read(f, new byte[]{38}, 0, false); check(f.sink.battery() == 38 && !(Boolean)field(f.ble, "ledQuarantined"),
                "new GATT releases optional quarantine, not prior battery value");
            noAudio(f, f.remote); stop(f);
        }
    }
    static void lifecycle() {
        for (String mode : List.of("stop", "selection", "native-loss")) for (String stage : List.of("poll-due", "read-pending", "read-queued")) {
            scenario("controls BAS stale poll/read/deadline fenced across " + mode + ": " + stage);
            Fixture f = readyBattery(); Handler.advance(60000); read(f, new byte[]{84}, 0, false);
            BluetoothGatt old = f.remote; BluetoothGattCharacteristic oldBattery = battery(f);
            Runnable oldPoll = (Runnable)field(f.ble, "batteryPoll"), oldDeadline = null;
            if (stage.equals("poll-due")) Handler.elapseWithoutDispatch(60000);
            else {
                Handler.advance(60000); oldDeadline = (Runnable)field(f.ble, "deadline");
                if (stage.equals("read-queued") && !mode.equals("native-loss")) {
                    old.pending = null; old.callback.onCharacteristicRead(old, oldBattery, new byte[]{85}, 0);
                }
            }
            int reads = old.reads.size();
            if (mode.equals("stop")) f.ble.stop();
            else if (mode.equals("selection")) { f.nextRemote(); addBattery(f); f.ble.connectControls("11:22:33:44:55:66"); }
            else {
                old.callback.onConnectionStateChange(old, 133, BluetoothProfile.STATE_DISCONNECTED);
                // Native loss is handled before a subsequently arriving stale read.
                if (stage.equals("read-queued")) old.callback.onCharacteristicRead(old, oldBattery, new byte[]{85}, 0);
            }
            Handler.drain();
            check(old.closed && f.sink.battery() == -1 && !f.sink.batteries.contains(85),
                "lifecycle clears battery and rejects invalidated queued read");
            // Native loss is worker-serialized, unlike synchronous selection/Stop.
            // A poll already ahead of its loss event may submit before teardown;
            // once loss closes GATT, no retained runnable or late result may act.
            int earlierPoll = mode.equals("native-loss") && stage.equals("poll-due") ? 1 : 0;
            check(old.reads.size() == reads + earlierPoll, "only a poll ahead of native-loss processing can run before close");
            reads = old.reads.size();
            if (!mode.equals("stop")) {
                if (mode.equals("native-loss")) { f.nextRemote(); addBattery(f); Handler.advance(1000); }
                discoverControls(f);
                check(f.remote.pending == f.buttonCcc && f.remote.reads.isEmpty(), "replacement requires fresh button CCC first");
                f.ack(f.buttonCcc, 0);
                check(f.remote.pending == battery(f), "replacement controls waits for fresh BAS result");
            }
            int states = f.sink.batteries.size(); Object freshDeadline = field(f.ble, "deadline");
            oldPoll.run(); if (oldDeadline != null) oldDeadline.run();
            old.callback.onCharacteristicRead(old, oldBattery, new byte[]{90}, 0); Handler.drain();
            check(f.sink.batteries.size() == states && old.reads.size() == reads && field(f.ble, "deadline") == freshDeadline,
                "old GATT result/poll/deadline cannot affect replacement or stopped telemetry");
            if (mode.equals("stop")) {
                Handler.advance(180000);
                check(field(f.ble, "handler") == null && field(f.ble, "worker") == null
                    && f.context.adapter.connections == 1, "late telemetry cannot resurrect stopped worker/connection");
            } else {
                read(f, new byte[]{35}, 0, false); check(f.sink.battery() == 35, "only replacement native result is accepted");
                f.ack(f.buttonCcc, 0);
            }
            noAudio(f, f.remote); stop(f);
        }
    }
    public static void main(String[] args) throws Exception {
        OpusEncoder encoder = new OpusEncoder(16000, 1, OpusApplication.OPUS_APPLICATION_VOIP);
        short[] samples = new short[320];
        for (int i = 0; i < samples.length; i++) samples[i] = (short)(10000 * Math.sin(2 * Math.PI * 440 * i / 16000));
        byte[] encoded = new byte[1275]; int size = encoder.encode(samples, 0, samples.length, encoded, 0, encoded.length);
        check(size > 0, "real encoded payload for unsolicited controls-audio rejection"); opus = Arrays.copyOf(encoded, size);
        independentInitialRead(); initialReadFailures(); setupAndRefresh(); missingAndInvalid(); hapticCoexistence(); controlsQuarantine(); lifecycle();
        System.out.println("PASS: " + assertions + " assertions across " + scenarios + " controls-battery/BLE host scenarios");
        System.out.println("HOST ONLY: production OmiBle; single-flight GATT/Handler fakes; no device battery accuracy or Android runtime acceptance");
    }
}

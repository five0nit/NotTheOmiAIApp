package app.nottheomi.ai;

import static app.nottheomi.ai.OmiCompositionHostTest.*;
import static app.nottheomi.ai.ControlsCompositionHostTest.*;
import android.app.Service;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import java.util.concurrent.CountDownLatch;

/** Production service/persistence/BLE composition, including separate-JVM restarts.
 * The host disk fixture models commit() changing memory before returning false.
 * This proves neither Android scheduling nor physical BLE/power-loss behavior.
 */
public final class RestorationCompositionHostTest {
    static final String A = "AA:BB:CC:DD:EE:FF", B = "AA:BB:CC:DD:EE:01";
    static int send(Intent intent) { return service.onStartCommand(intent, 0, 42); }
    static Intent action(String value) { return new Intent().setAction(value); }
    static void consent() {
        check(OmiControlsPersistence.setEnabled(service, true), "consent commits synchronously");
        check(OmiControlsPersistence.isEnabled(service), "saved consent reads enabled");
    }
    static void connect() throws Exception {
        check(send(action(OmiCaptureService.ACTION_CONTROLS)) == Service.START_STICKY, "opted-in explicit Connect records sticky standby policy");
        until(() -> service.adapter.connections > 0 && remote.callback != null);
        controlsReady();
        check(OmiControlsPersistence.shouldRestore(service), "explicit Connect arms selected standby");
    }
    static void idle() throws Exception {
        until(() -> !OmiCaptureService.active && !OmiCaptureService.controlsActive && workersExited()
            && Service.foregroundStarts == Service.foregroundStops);
    }
    static void retired() throws Exception {
        service.onDestroy(); idle();
        check(OmiControlsPersistence.shouldRestore(service), "Android destruction is not user Disconnect");
        service = new OmiCaptureService(); service.onCreate(); prepareRemote();
    }
    static void rejected(Intent intent) throws Exception {
        int starts = Service.foregroundStarts, connections = service.adapter.connections;
        int stops = Service.selfStops;
        check(send(intent) == Service.START_NOT_STICKY, "unarmed/stale restore is non-sticky");
        Handler.advance(180000);
        check(service.adapter.connections == connections && Service.foregroundStarts == starts,
            "rejected restore opens no GATT or foreground lifetime and never loops");
        check(Service.selfStops > stops && !OmiCaptureService.active && !OmiCaptureService.controlsActive,
            "rejected foreground-service request stops promptly without recording");
    }
    static void restored(Intent intent) throws Exception {
        check(send(intent) == Service.START_STICKY, "armed restart remains standby-sticky");
        until(() -> service.adapter.connections > 0 && remote.callback != null);
        controlsReady(); noCaptureResources();
        check(OmiCaptureService.controlsConnected(), "readiness derives from acknowledged real button CCC");
        check(OmiCaptureService.connectionHealthSnapshot().contains("controls_link_connected=true"), "payload-free health snapshot names link status, not button readiness");
        check(!OmiCaptureService.connectionHealthSnapshot().contains("controls_ready="), "no misleading aggregate readiness label");
        check(!OmiCaptureService.connectionHealthSnapshot().contains(A), "health snapshot excludes selected identity");
    }
    static void seed(String name) throws Exception {
        create();
        if (!name.equals("seed_capture_unarmed")) { consent(); connect(); }
        if (name.equals("seed_capture") || name.equals("seed_capture_unarmed")) {
            int connections = service.adapter.connections;
            prepareRemote(); send(action(OmiCaptureService.ACTION_START));
            until(() -> service.adapter.connections > connections && OmiCaptureService.active);
            audioReady(); firstPcm();
            check(Recordings.total() > 0 && OmiCaptureService.active, "producer really recorded before process exit");
        }
        if (name.equals("seed_failed_disarm")) {
            SharedPreferences.failCommits = true;
            check(!OmiControlsPersistence.disarm(service), "failed disarm explicitly reports no persisted success");
            check(!OmiControlsPersistence.shouldRestore(service), "failed disarm inhibits current process");
        }
        System.out.println("Restoration seed PASS " + name + ": " + assertions + " assertions; exit without onDestroy/Disconnect");
        // Deliberately skip cleanup, as process death does. A new JVM reads disk.
        System.exit(0);
    }
    static void scenario(String name) throws Exception {
        switch (name) {
            case "restore_no_consent":
                create();
                check(!OmiControlsPersistence.isEnabled(service) && OmiControlsPersistence.restoreIntent(service) == null,
                    "fresh install defaults off without restore intent");
                rejected(null);
                rejected(action(OmiCaptureService.ACTION_RESTORE_CONTROLS).putExtra("address", A).putExtra("controls_restore_epoch", "forged"));
                noCaptureResources(); break;
            case "restore_optin_unarmed":
                create(); consent();
                check(OmiCaptureService.synchronizeControlsRestoration(service), "disconnected preference synchronization is a successful no-op");
                check(Context.serviceIntent == null && OmiControlsPersistence.restoreIntent(service) == null,
                    "consent/app opening alone never starts a service or arms a device");
                rejected(null); noCaptureResources(); break;
            case "restore_null_armed":
            case "restore_intent_armed":
            case "restore_capture_death":
                service.onCreate(); prepareRemote();
                check(OmiControlsPersistence.shouldRestore(service), "fresh JVM reads opted-in armed disk state");
                restored(name.equals("restore_intent_armed") ? OmiControlsPersistence.restoreIntent(service) : null); break;
            case "restore_capture_unarmed_death":
            case "restore_failed_disarm_death":
                service.onCreate(); prepareRemote();
                check(OmiControlsPersistence.restoreIntent(service) == null, "fresh process cannot infer consent from capture or stale failed disk state");
                rejected(null); noCaptureResources(); break;
            case "restore_destroy": {
                create(); consent(); connect(); Intent token = OmiControlsPersistence.restoreIntent(service);
                retired(); restored(token); break;
            }
            case "restore_disconnect_stale": {
                create(); consent(); connect(); Intent stale = OmiControlsPersistence.restoreIntent(service);
                send(action(OmiCaptureService.ACTION_DISCONNECT)); idle();
                check(OmiControlsPersistence.isEnabled(service) && !OmiControlsPersistence.shouldRestore(service),
                    "Disconnect preserves preference but retires session");
                rejected(stale); prepareRemote(); connect();
                Intent current = OmiControlsPersistence.restoreIntent(service);
                check(!stale.getStringExtra("controls_restore_epoch").equals(current.getStringExtra("controls_restore_epoch")),
                    "explicit reconnect creates a new session epoch for same device");
                retired(); rejected(stale); restored(current); break;
            }
            case "restore_bad_token": {
                create(); consent(); connect(); retired();
                rejected(action(OmiCaptureService.ACTION_RESTORE_CONTROLS).putExtra("address", A));
                Intent wrongAddress = OmiControlsPersistence.restoreIntent(service).putExtra("address", B);
                rejected(wrongAddress);
                restored(OmiControlsPersistence.restoreIntent(service)); break;
            }
            case "restore_no_owner_disconnect": {
                create(); consent(); connect(); Intent stale = OmiControlsPersistence.restoreIntent(service);
                retired(); OmiCaptureService.requestDisconnect(service);
                check(!OmiControlsPersistence.shouldRestore(service), "context Disconnect disarms even without a live owner");
                rejected(stale); break;
            }
            case "restore_retiring_owner":
            case "restore_retiring_revoked":
            case "restore_retiring_denied": {
                create(); consent(); connect(); Intent token = OmiControlsPersistence.restoreIntent(service);
                HandlerThread old = worker(ble()); old.exitGate = gate();
                service.onDestroy(); until(() -> old.exitEntered.getCount() == 0);
                service = new OmiCaptureService(); service.onCreate(); prepareRemote();
                int stops = Service.selfStops;
                check(send(token) == Service.START_NOT_STICKY && Service.selfStops > stops,
                    "replacement resolves its FGS obligation while prior instance is retiring");
                send(token); send(null);
                check(service.adapter.connections == 0 && Context.foregroundServiceStarts == 0,
                    "retiring overlap creates no parallel transport or immediate retry");
                if (name.equals("restore_retiring_revoked")) OmiCaptureService.requestDisconnect(service);
                if (name.equals("restore_retiring_denied")) Context.failForegroundService = true;
                old.exitGate.countDown(); idle();
                if (name.equals("restore_retiring_owner")) {
                    until(() -> Context.foregroundServiceStarts == 1);
                    check(OmiControlsPersistence.accepts(service, Context.serviceIntent),
                        "retirement redelivers one valid controls token without capture");
                    restored(Context.serviceIntent);
                } else {
                    check(Context.foregroundServiceStarts == 0 && !OmiControlsPersistence.shouldRestore(service),
                        "revocation or denied restart fails closed without retry loop");
                    rejected(token);
                }
                noCaptureResources(); break;
            }
            case "restore_toggle_aba": {
                create(); consent(); connect(); Intent stale = OmiControlsPersistence.restoreIntent(service);
                check(OmiControlsPersistence.setEnabled(service, false), "disable persists");
                check(!OmiControlsPersistence.shouldRestore(service), "disable invalidates armed session");
                consent();
                check(!OmiControlsPersistence.accepts(service, stale), "disable-enable ABA never validates old epoch");
                check(OmiCaptureService.synchronizeControlsRestoration(service), "enable while controls active safely synchronizes owner");
                Intent current = Context.serviceIntent;
                check(current != null && OmiControlsPersistence.accepts(service, current), "synchronization redelivers valid standby token through Android");
                check(send(current) == Service.START_STICKY, "redelivery updates Android restart policy without duplicate BLE");
                check(service.adapter.connections == 1 && !OmiCaptureService.active, "toggle creates no duplicate connection or capture");
                retired(); rejected(stale); restored(current); break;
            }
            case "restore_selection_mismatch": {
                create(); consent(); connect(); Intent stale = OmiControlsPersistence.restoreIntent(service);
                SharedPreferences.values.put("address", B);
                check(!OmiControlsPersistence.shouldRestore(service), "selected-address mismatch retires armed session");
                SharedPreferences.values.put("address", A);
                check(!OmiControlsPersistence.shouldRestore(service), "observed selection A-B-A cannot revive old session");
                check(OmiCaptureService.synchronizeControlsRestoration(service), "existing matching owner can explicitly rearm");
                OmiControlsPersistence.disarm(service); SharedPreferences.values.put("address", B);
                SharedPreferences.values.put("address", A);
                check(!OmiControlsPersistence.accepts(service, Context.serviceIntent), "UI disarm before selection catches unobserved ABA");
                OmiCaptureService.requestDisconnect(service); idle(); rejected(stale);
                check(send(action(OmiCaptureService.ACTION_CONTROLS).putExtra("address", B)) == Service.START_NOT_STICKY,
                    "explicit Connect cannot arm an unselected address");
                check(!OmiControlsPersistence.shouldRestore(service), "mismatched explicit Connect remains disarmed"); break;
            }
            case "restore_duplicate_active": {
                create(); consent(); connect(); Intent token = OmiControlsPersistence.restoreIntent(service);
                send(action(OmiCaptureService.ACTION_CONTROLS)); send(token); send(null);
                check(service.adapter.connections == 1 && OmiControlsPersistence.accepts(service, token),
                    "duplicate Connect and restores are idempotent without rotating valid epoch");
                HandlerThread old = worker(ble()); old.exitGate = gate();
                prepareRemote(); send(action(OmiCaptureService.ACTION_START));
                until(() -> old.exitEntered.getCount() == 0);
                send(token); send(null); send(action(OmiCaptureService.ACTION_CONTROLS));
                check(service.adapter.connections == 1 && !OmiCaptureService.active,
                    "restore/Connect during switching cannot bypass worker exit or cancel explicit capture");
                old.exitGate.countDown();
                until(() -> service.adapter.connections == 2 && OmiCaptureService.active);
                audioReady(); firstPcm(); int total = Recordings.total();
                send(token); send(null);
                check(OmiCaptureService.active && !OmiCaptureService.controlsActive && service.adapter.connections == 2
                    && Recordings.total() == total, "restore cannot interrupt active recording or allocate standby");
                frame(opus); until(() -> Recordings.total() > total);
                check(Recordings.ids().size() == 1, "active capture archive remains the original episode"); break;
            }
            case "restore_commit_failure": {
                create(); SharedPreferences.failCommits = true;
                check(!OmiControlsPersistence.setEnabled(service, true), "failed commit reports false");
                check(SharedPreferences.booleans.get("restore_controls_enabled").equals(true), "fixture reproduces speculative memory mutation");
                check(!OmiControlsPersistence.isEnabled(service) && OmiControlsPersistence.restoreIntent(service) == null,
                    "failed-memory consent is never claimed saved or eligible");
                rejected(null); SharedPreferences.failCommits = false; consent();
                check(!OmiControlsPersistence.shouldRestore(service), "successful consent retry does not Connect");
                connect(); SharedPreferences.throwCommits = true;
                check(!OmiControlsPersistence.setEnabled(service, false), "exceptional commit is handled without crash");
                check(!OmiControlsPersistence.shouldRestore(service), "exceptional commit also fails closed"); break;
            }
            case "restore_sync_failure":
            case "restore_sync_null":
                create(); send(action(OmiCaptureService.ACTION_CONTROLS));
                until(() -> service.adapter.connections == 1); controlsReady(); consent();
                Context.failStartService = name.equals("restore_sync_failure");
                Context.nullStartService = name.equals("restore_sync_null");
                check(!OmiCaptureService.synchronizeControlsRestoration(service), "sync denial reports failure");
                check(!OmiControlsPersistence.shouldRestore(service) && OmiCaptureService.controlsActive,
                    "sync failure disarms restoration without interrupting existing standby"); break;
            case "restore_start_permission":
            case "restore_start_foreground":
            case "restore_start_create":
            case "restore_start_notifications": {
                create(); consent(); connect(); retired();
                if (name.endsWith("create")) {
                    NotificationManager.failChannel = true;
                    service = new OmiCaptureService(); service.onCreate(); prepareRemote();
                }
                if (name.endsWith("permission")) Context.denied = "connect";
                if (name.endsWith("foreground")) Service.failForeground = true;
                if (name.endsWith("notifications")) NotificationManager.enabled = false;
                rejected(OmiControlsPersistence.restoreIntent(service));
                check(!OmiControlsPersistence.shouldRestore(service), "startup failure disarms retry to avoid service loop");
                noCaptureResources(); break;
            }
            default: throw new AssertionError(name);
        }
    }
    public static void main(String[] args) throws Exception {
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> { backgroundFailure.compareAndSet(null, error); error.printStackTrace(); });
        try {
            encodeFixture();
            if (args[0].startsWith("seed_")) seed(args[0]);
            try { scenario(args[0]); }
            finally {
                gates.forEach(CountDownLatch::countDown);
                SharedPreferences.failCommits = SharedPreferences.throwCommits = false;
                Service.failForeground = false; Context.denied = null; NotificationManager.enabled = true;
                NotificationManager.failChannel = false;
                Context.failStartService = Context.nullStartService = false;
                Context.failForegroundService = false;
                OmiCaptureService.requestDisconnect(service); idle();
            }
            check(backgroundFailure.get() == null, "no background exception");
            check(PowerManager.held == 0 && PreviewModel.created == PreviewModel.closed && PreviewRecognizer.created == PreviewRecognizer.closed,
                "capture/native resources fully retired");
            check(Service.foregroundStarts == Service.foregroundStops && workersExited(), "foreground and worker teardown complete");
            System.out.println("RestorationCompositionHostTest PASS " + args[0] + ": " + assertions + " assertions; real service/persistence/BLE");
        } catch (Throwable failure) { failure.printStackTrace(); System.exit(1); }
    }
}

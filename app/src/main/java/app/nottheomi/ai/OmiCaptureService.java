package app.nottheomi.ai;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Explicit service-owned BLE capture. No microphone, cloud, or automatic capture restart.
 * Opted-in process restoration is restricted to a separately armed standby session.
 * Recoverable gaps stay inside the user's active session; Stop always cancels retry.
 * BLE callbacks only enqueue bounded PCM/control events. Audio is durably encrypted
 * before it enters the independent, bounded offline recognizer queue.
 */
public final class OmiCaptureService extends Service {
    public static final String ACTION_START = "app.nottheomi.ai.OMI_START";
    public static final String ACTION_STOP = "app.nottheomi.ai.OMI_STOP";
    public static final String ACTION_CONTROLS = "app.nottheomi.ai.OMI_CONTROLS";
    public static final String ACTION_RESTORE_CONTROLS = "app.nottheomi.ai.OMI_RESTORE_CONTROLS";
    public static final String ACTION_DISCONNECT = "app.nottheomi.ai.OMI_DISCONNECT";
    public static volatile boolean active;
    public static volatile boolean controlsActive;
    public static volatile String controlsState = "Disconnected";
    public static volatile String state = "Stopped", sessionId, partial = "";
    public static final LiveTranscript display = new LiveTranscript();
    public static volatile String transport = "Disconnected", lastButton = "No press received";
    public static volatile long startedAt;
    public static volatile float level;
    public static volatile int battery = -1;
    /** Monotonic receipt time for a verified BAS value, never a wall-clock estimate. */
    public static volatile long batteryUpdatedAt = -1;
    public static final long BATTERY_STALE_MS = 120000L;
    private static long batteryConnectionGeneration = -1;
    public static volatile OmiBle.LedState ledState = unknownLed();
    public static volatile String notificationPulseStatus = "Connect your Omi before testing notification vibrations";

    private static final Object LIFECYCLE = new Object();
    private static final String CHANNEL = "omi_capture";
    private static final int NOTIFICATION_ID = 42;
    private static final int SAMPLE_RATE = 16000;
    private static final long WAKE_TIMEOUT_MS = 10 * 60 * 1000L;
    private static final long STARTUP_TIMEOUT_MS = 120000L;
    private static final String GAP_MARKER = "[Omi audio gap — recording stopped; earlier audio retained]";
    private static final String RECOVERY_MARKER = "[Omi audio gap — audio missing; recovery attempted; earlier audio retained]";
    private static final String RESUME_MARKER = "[Omi audio resumed after a gap — separate recording segment; missing audio not reconstructed]";
    private static final String BOOKMARK = "[Omi button bookmark]";
    private static final String INCOMPLETE_MARKER = "[Offline transcript incomplete — encrypted audio retained]";
    private static final long ASR_ROLLOVER_WAIT_MS = 250L;
    private static final long ASR_STOP_DRAIN_MS = 30000L;
    private static final int ASR_MAX_BYTES = SAMPLE_RATE * 2 * 30;
    private static final int ASR_MAX_EVENTS = 512;
    private static OmiCaptureService owner;

    // Numeric diagnostic codes only. These describe the archive consumer, not ASR's
    // internals or the cause of a stall. Stores/reads never acquire storage/output locks.
    private static final int PHASE_IDLE = 0, PHASE_PREPARE = 1, PHASE_POLL = 2,
            PHASE_APPEND = 3, PHASE_ROLLOVER_WAIT = 4, PHASE_SPEECH_RETIRE = 5,
            PHASE_FINISH = 6, PHASE_CREATE = 7, PHASE_MARKER = 8,
            PHASE_SPEECH_OUTPUT = 9, PHASE_SPEECH_DRAIN = 10,
            PHASE_TRANSPORT_STOP = 11, PHASE_CLEANUP = 12, PHASE_DONE = 13,
            PHASE_DISPATCH = 14;
    // Last failed PCM offer in this process; deliberately survives service teardown
    // and later starts. Bounded immutable numeric-only text, never archive contents.
    private static volatile String lastQueueRejection = "omi_queue_rejection=0";
    private volatile int consumerPhase = PHASE_IDLE;
    private volatile long consumerPhaseAt = SystemClock.elapsedRealtime();
    private volatile long appendRecentMs = -1, appendMaxMs = -1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean cancelled, receivedPcm, recovering, hadGap, archiveBacklog;
    private volatile long lastPcmAt;
    private volatile long lastArchivedAt = -1, archivedSamples;
    private volatile long stopDeadlineNanos;
    private volatile String fatalReason, speechIssue, failureMarker;
    private volatile Thread transportWorker;
    private CountDownLatch transportThreadKnown;
    private boolean connectEnqueued;
    private boolean foreground;
    private boolean creationFailed, destroyed;
    private Intent deferredControlsRestore;
    private String lastNotificationState;
    private String selectedAddress;
    private boolean switching, disconnectRequested, returnToControls;
    private long transportEpoch;
    private Thread worker;
    private OmiBle ble;
    private OmiPcmQueue incoming;
    private CallVibrations callVibrations;
    private long callConnectionGeneration;

    @Override public void onCreate() {
        super.onCreate();
        try {
            NotificationChannel channel = new NotificationChannel(CHANNEL,
                    "Omi wearable recording", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Explicit wearable recording, encrypted and kept on this phone");
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        } catch (RuntimeException failure) {
            creationFailed = true;
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        synchronized (LIFECYCLE) {
            if (owner != null && owner != this) {
                // Android may recreate this Service before the destroyed owner's
                // BLE/native drain exits. Resolve this instance's FGS obligation
                // now; never steal its worker or leave an unpromoted service alive.
                if (ACTION_DISCONNECT.equals(action)) {
                    OmiControlsPersistence.disarm(this); owner.disconnect();
                } else if (ACTION_STOP.equals(action)) owner.stopCapture(null, null);
                else if (owner.destroyed && (intent == null || ACTION_RESTORE_CONTROLS.equals(action))) {
                    Intent restore = intent == null ? OmiControlsPersistence.restoreIntent(this) : intent;
                    if (OmiControlsPersistence.accepts(this, restore)) owner.deferredControlsRestore = restore;
                }
                stopSelf(startId); return START_NOT_STICKY;
            }
            if (ACTION_DISCONNECT.equals(action)) {
                OmiControlsPersistence.disarm(this);
                if (owner != null) owner.disconnect();
                else stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (ACTION_STOP.equals(action)) {
                if (owner != null) owner.stopCapture(null, null);
                else stopSelf(startId);
                return restartPolicy();
            }
            if (intent == null || ACTION_RESTORE_CONTROLS.equals(action)) {
                // A restore is never a mode transition. In particular, leave a
                // recording, its draining archive and pending user start intact.
                if (owner != null) return restartPolicy();
                Intent restore = intent == null ? OmiControlsPersistence.restoreIntent(this) : intent;
                if (!OmiControlsPersistence.accepts(this, restore)) {
                    stopSelf(startId); return START_NOT_STICKY;
                }
                // Check again under the persistence monitor through admission;
                // selection/consent revocation cannot race the first BLE enqueue.
                synchronized (OmiControlsPersistence.class) {
                    if (!OmiControlsPersistence.accepts(this, restore)) {
                        stopSelf(startId); return START_NOT_STICKY;
                    }
                    return startSession(ACTION_CONTROLS, restore.getStringExtra("address"));
                }
            }
            if (!ACTION_START.equals(action) && !ACTION_CONTROLS.equals(action)) {
                if (owner == null) stopSelf(startId);
                return restartPolicy();
            }
            if (active || switching) return restartPolicy();
            if (ACTION_START.equals(action) && OmiStorageSession.busy()) {
                state = "Finish or cancel the stored-audio import before recording";
                if (owner == null) stopSelf(startId);
                return restartPolicy();
            }
            if (ACTION_CONTROLS.equals(action)) {
                String selected = getSharedPreferences("omi", MODE_PRIVATE).getString("address", "");
                String requested = intent.getStringExtra("address");
                if (requested == null) requested = selected;
                if (!BluetoothAdapter.checkBluetoothAddress(requested) || !requested.equals(selected)
                        || (controlsActive && !requested.equals(selectedAddress))) {
                    OmiControlsPersistence.disarm(this);
                    if (owner == null) return reject("Select a valid Omi device first — nothing recorded");
                    return restartPolicy();
                }
                if (OmiControlsPersistence.isEnabled(this)) OmiControlsPersistence.arm(this, requested);
            }
            if (controlsActive) {
                if (ACTION_START.equals(action)) closeControls(true);
                return restartPolicy();
            }
            return startSession(action, intent.getStringExtra("address"));
        }
    }

    /** Called under LIFECYCLE, including internal transitions without Android start IDs. */
    private int startSession(String action, String address) {
        try { return startSessionChecked(action, address); }
        catch (RuntimeException | LinkageError failure) {
            OmiControlsPersistence.disarm(this);
            state = "Omi service unavailable — open the app to reconnect";
            if (owner == this) disconnect(); else stopSelf();
            return START_NOT_STICKY;
        }
    }

    private int startSessionChecked(String action, String address) {
        if (creationFailed || destroyed) return reject("Omi service unavailable — open the app to reconnect");
        if (ACTION_START.equals(action) && OmiStorageSession.busy())
            return reject("Finish or cancel the stored-audio import before recording");
        if (CaptureService.active && ACTION_START.equals(action)) return reject("Stop the phone microphone recording first");
        if (!hasBluetoothPermissions()) return reject("Bluetooth permissions are required — nothing recorded");
        if (!notificationsVisible()) return reject("Enable recording notifications before starting — nothing recorded");
        if (address == null) address = getSharedPreferences("omi", MODE_PRIVATE).getString("address", "");
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return reject("Select a valid Omi device first — nothing recorded");
        selectedAddress = address;
        disconnectRequested = returnToControls = false;
        owner = this;
        if (ACTION_CONTROLS.equals(action)) {
            startControls();
            return restartPolicy();
        }
        active = true;
        RefinementJobService.pauseForCapture();
        cancelled = receivedPcm = recovering = hadGap = archiveBacklog = false;
        lastPcmAt = 0;
        stopDeadlineNanos = 0;
        fatalReason = speechIssue = failureMarker = null;
        transportWorker = null;
        transportThreadKnown = new CountDownLatch(1);
        connectEnqueued = false;
        sessionId = null; startedAt = 0; level = 0; partial = "";
        display.reset(null);
        clearBattery(); ledState = unknownLed(); lastButton = "No press received";
        transport = "Disconnected";
        incoming = new OmiPcmQueue();
        appendRecentMs = appendMaxMs = -1;
        setConsumerPhase(PHASE_PREPARE);
        state = "Preparing offline speech model…";
        final String selected = address;
        try {
            ensureForeground();
            worker = new Thread(() -> capture(selected), "omi-capture");
            worker.start();
        } catch (RuntimeException | LinkageError failure) {
            state = "Omi capture could not start — open the app and check Bluetooth/notification access";
            setConsumerPhase(PHASE_DONE);
            endForeground(); stopSelf(); worker = null; owner = null; active = false;
            RefinementJobService.schedule(this);
            OmiControlsPersistence.disarm(this);
        }
        return restartPolicy();
    }

    /** Sticky means standby-only recovery, including after an interrupted capture. */
    private int restartPolicy() {
        return owner != null && !owner.disconnectRequested && !owner.destroyed
                && OmiControlsPersistence.shouldRestore(this) ? START_STICKY : START_NOT_STICKY;
    }

    private int reject(String reason) {
        OmiControlsPersistence.disarm(this);
        state = "Stopped — " + reason;
        finishDisconnected();
        return START_NOT_STICKY;
    }

    private boolean hasBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return allowed(Manifest.permission.BLUETOOTH_CONNECT) && allowed(Manifest.permission.BLUETOOTH_SCAN);
        }
        return allowed(Manifest.permission.BLUETOOTH) && allowed(Manifest.permission.BLUETOOTH_ADMIN)
                && allowed(Manifest.permission.ACCESS_FINE_LOCATION);
    }

    private boolean allowed(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean notificationsVisible() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return manager.areNotificationsEnabled()
                && (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }

    private void ensureForeground() {
        if (foreground) { updateNotification(); return; }
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(NOTIFICATION_ID, notification());
        foreground = true;
        lastNotificationState = notificationText();
    }

    /** No archive, recognizer, PCM queue or capture wake lock exists in standby. */
    private void startControls() {
        controlsActive = true; cancelled = true;
        clearBattery();
        incoming = null; startedAt = 0; level = 0;
        controlsState = "Connecting for battery — no audio recorded";
        try {
            ensureForeground();
            ble = new OmiBle(this, listener(++transportEpoch, true));
            OmiStorageSession.attach(this, ble);
            ble.connectControls(selectedAddress);
        } catch (RuntimeException | LinkageError failure) {
            controlsState = "Battery and controls connection unavailable";
            OmiControlsPersistence.disarm(this);
            if (!foreground && ble == null) {
                // Foreground promotion failed: cancel the start synchronously,
                // not after an unrelated BLE-close thread/main-queue handoff.
                disconnectRequested = true; finishDisconnected();
            } else disconnect();
        }
    }

    private void disconnect() {
        cancelCallVibrations();
        disconnectRequested = true; returnToControls = false;
        if (active) stopCapture(null, null);
        else if (controlsActive) closeControls(false);
        else if (!switching) finishDisconnected();
    }

    /** A native close callback precedes worker exit. Join off-main before reuse. */
    private void closeControls(boolean startRecording) {
        if (!controlsActive || switching) return;
        if (startRecording && OmiStorageSession.busy()) {
            lastButton = "Finish or cancel the stored-audio import before recording";
            return;
        }
        OmiStorageSession.detach(ble);
        cancelCallVibrations();
        controlsActive = false;
        clearBattery();
        controlsState = startRecording ? "Preparing recording…" : "Disconnecting…";
        switching = true;
        long epoch = ++transportEpoch;
        OmiBle closing = ble;
        Runnable complete = () -> {
            Thread closedOn = Thread.currentThread();
            new Thread(() -> {
                boolean interrupted = false;
                if (closedOn.getName().equals("OmiBle")) {
                    while (closedOn.isAlive()) {
                        try { closedOn.join(); } catch (InterruptedException e) { interrupted = true; }
                    }
                }
                final boolean failed = interrupted;
                main.post(() -> {
                    synchronized (LIFECYCLE) {
                        if (owner != this || transportEpoch != epoch) return;
                        switching = false; ble = null;
                        if (startRecording && !disconnectRequested && !failed) {
                            startSession(ACTION_START, selectedAddress);
                        } else finishDisconnected();
                    }
                });
            }, "omi-controls-close").start();
        };
        if (closing != null) closing.stop(complete); else complete.run();
    }

    private void finishDisconnected() {
        cancelCallVibrations();
        OmiStorageSession.detach(ble);
        controlsActive = false; controlsState = "Disconnected";
        transport = "Disconnected"; clearBattery(); ledState = unknownLed();
        ble = null; owner = null;
        endForeground(); stopSelf();
        final Intent restore = deferredControlsRestore;
        deferredControlsRestore = null;
        if (restore != null) main.post(() -> {
            synchronized (LIFECYCLE) {
                // One deferred delivery, not a timer/retry loop. Disconnect,
                // selection/consent changes and a newer owner cancel it again.
                if (owner != null || !OmiControlsPersistence.accepts(this, restore)) return;
                Context app = getApplicationContext();
                try {
                    if (app.startForegroundService(restore) == null) OmiControlsPersistence.disarm(app);
                } catch (RuntimeException failure) { OmiControlsPersistence.disarm(app); }
            }
        });
    }

    private static OmiBle.LedState unknownLed() {
        return new OmiBle.LedState(false, false, -1, "LED brightness unknown; start an explicit Omi recording to read it");
    }

    /** Call only under LIFECYCLE, so value and receipt time change together. */
    private static void clearBattery() {
        battery = -1; batteryUpdatedAt = -1; batteryConnectionGeneration = -1;
    }

    /** Unlike controlsActive, this excludes connecting/retrying/disconnected links. */
    public static boolean controlsConnected() {
        synchronized (LIFECYCLE) {
            return controlsActive && owner != null && owner.ble != null && owner.ble.controlsConnected();
        }
    }

    public static long batteryAgeMs() {
        synchronized (LIFECYCLE) {
            return batteryUpdatedAt < 0 ? -1 : Math.max(0, SystemClock.elapsedRealtime() - batteryUpdatedAt);
        }
    }

    /** Only a current-connection, recent device report may be styled as live. */
    public static int freshBatteryPercent() {
        synchronized (LIFECYCLE) {
            long age = batteryAgeMs();
            return battery >= 0 && battery <= 100 && age >= 0 && age < BATTERY_STALE_MS
                    && owner != null && owner.ble != null
                    && batteryConnectionGeneration == owner.ble.connectionGeneration()
                    && (controlsActive || (active && !owner.cancelled)) ? battery : -1;
        }
    }

    /** Shared UI label; an expired report is explicitly historical, not live. */
    public static String batteryStatus() {
        synchronized (LIFECYCLE) {
            if (battery < 0 || battery > 100 || batteryUpdatedAt < 0) return "Battery unknown";
            return freshBatteryPercent() >= 0 ? "Battery " + battery + "%"
                    : "Battery " + battery + "% · stale (last reported)";
        }
    }

    public static boolean waitingForOmi() {
        synchronized (LIFECYCLE) { return owner != null && active && !owner.cancelled && owner.recovering; }
    }
    @Override protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter out, String[] args) {
        // Read-only counters only; no database, audio, text, device identifiers,
        // exception strings or recording IDs. Never waits on BLE/ASR workers.
        long now = SystemClock.elapsedRealtime(), accepted = lastPcmAt, written = lastArchivedAt;
        out.println("omi_capture_snapshot=approximate active=" + (owner == this && active)
            + " cancelled=" + cancelled + " waiting=" + recovering + " received_pcm=" + receivedPcm
            + " archive_backlog=" + (archiveBacklog ? 1 : 0)
            + " accepted_pcm_age_ms=" + (!receivedPcm ? -1 : Math.max(0, now-accepted))
            + " archived_samples=" + archivedSamples
            + " archive_write_age_ms=" + (written < 0 ? -1 : Math.max(0, now-written)));
        out.println(consumerDiagnostics());
        dumpQueueRejection(out);
        OmiBle currentBle = ble;
        if (currentBle != null) out.println(currentBle.diagnostics());
    }
    private void setConsumerPhase(int phase) {
        consumerPhaseAt = SystemClock.elapsedRealtime();
        consumerPhase = phase;
    }
    private String consumerDiagnostics() {
        // Volatile reads are deliberately approximate across a concurrent phase
        // transition. No output/storage/LIFECYCLE lock, even at a blocked commit.
        int phase = consumerPhase;
        long since = consumerPhaseAt;
        return "consumer_approximate=1 consumer_phase=" + phase
                + " consumer_phase_age_ms=" + Math.max(0, SystemClock.elapsedRealtime() - since)
                + " append_recent_ms=" + appendRecentMs + " append_max_ms=" + appendMaxMs;
    }
    static void dumpQueueRejection(java.io.PrintWriter out) {
        out.println(lastQueueRejection);
    }
    public static void requestStopCapture() {
        synchronized (LIFECYCLE) { if (owner != null) owner.stopCapture(null, null); }
    }
    public static void requestDisconnect() {
        synchronized (LIFECYCLE) {
            if (owner != null) { OmiControlsPersistence.disarm(owner); owner.disconnect(); }
        }
    }
    /** Use when no live owner is guaranteed (e.g. selection/Forget UI). */
    public static void requestDisconnect(Context context) {
        synchronized (LIFECYCLE) {
            OmiControlsPersistence.disarm(context);
            if (owner != null) owner.disconnect();
        }
    }
    /** Call after a successful setEnabled. Arms only the existing standby owner.
     * Redelivers its validated controls token through Android (not a fabricated
     * start ID), so ActivityManager records the new START_STICKY policy. No capture.
     */
    public static boolean synchronizeControlsRestoration(Context context) {
        synchronized (LIFECYCLE) {
            if (!OmiControlsPersistence.isEnabled(context)) return true;
            if (owner == null || !controlsActive || owner.switching || owner.disconnectRequested || owner.destroyed)
                return true; // Consent alone is not a Connect.
            if (!OmiControlsPersistence.arm(context, owner.selectedAddress)) return false;
            Intent restore = OmiControlsPersistence.restoreIntent(context);
            if (restore == null) return false;
            try {
                if (context.startService(restore) != null) return true;
                OmiControlsPersistence.disarm(context); return false;
            }
            catch (RuntimeException failure) {
                OmiControlsPersistence.disarm(context); return false;
            }
        }
    }
    /** Payload-free, approximate health snapshot for settings; no IDs or audio/text. */
    public static String connectionHealthSnapshot() {
        synchronized (LIFECYCLE) {
            return "controls_active=" + controlsActive + " capture_active=" + active
                    + " controls_link_connected=" + controlsConnected()
                    + (owner == null || owner.ble == null ? " transport_owner=0" : " " + owner.ble.diagnostics());
        }
    }
    /** Broadcast/settings ingress only. Never starts a service, connects or records. */
    public static void refreshCallVibrations() {
        synchronized (LIFECYCLE) {
            if (owner == null || !owner.callOwnerCurrent()) return;
            OmiCaptureService target = owner;
            OmiBle source = target.ble;
            long epoch = target.transportEpoch, connection = source.connectionGeneration();
            target.main.post(() -> target.refreshCallVibrations(source, epoch, connection));
        }
    }
    private boolean callOwnerCurrent() {
        return owner == this && ble != null && !switching && !disconnectRequested
                && (controlsActive || (active && !cancelled));
    }
    private void refreshCallVibrations(OmiBle source, long epoch, long connection) {
        CallVibrations controller;
        synchronized (LIFECYCLE) {
            if (!callOwnerCurrent() || ble != source || transportEpoch != epoch
                    || source.connectionGeneration() != connection) return;
            if (callVibrations != null && callConnectionGeneration != connection) callVibrations.suspend();
            callConnectionGeneration = connection;
            if (callVibrations == null) {
                java.util.function.BooleanSupplier current = () -> {
                    synchronized (LIFECYCLE) {
                        return callOwnerCurrent() && ble.callVibrationsReady();
                    }
                };
                callVibrations = new CallVibrations(this, main, current, guard -> {
                    synchronized (LIFECYCLE) {
                        if (!current.getAsBoolean() || !guard.getAsBoolean()) return;
                        OmiBle target = ble;
                        long targetEpoch = transportEpoch, targetConnection = target.connectionGeneration();
                        java.util.function.BooleanSupplier bound = () -> {
                            synchronized (LIFECYCLE) {
                                return callOwnerCurrent() && ble == target && transportEpoch == targetEpoch
                                        && target.connectionGeneration() == targetConnection && guard.getAsBoolean();
                            }
                        };
                        target.requestPattern(HapticPatterns.LONG, bound);
                    }
                });
            }
            controller = callVibrations;
        }
        // Controller never holds its own state lock while entering the service/transport sink.
        controller.refresh();
    }
    /** LIFECYCLE held. Fence guards synchronously, not behind the main queue. */
    private void cancelCallVibrations() {
        if (callVibrations != null) callVibrations.close();
        callVibrations = null;
    }
    public static void readLedBrightness() {
        synchronized (LIFECYCLE) {
            if (owner != null && !owner.cancelled && owner.ble != null) owner.ble.readLedBrightness();
        }
    }
    /** Optional output on the existing owner only; never starts recording or connects. */
    public static void requestNotificationPulse(java.util.function.BooleanSupplier allowed) {
        requestNotificationPulse("double", allowed);
    }
    public static void requestNotificationPulse(String pattern, java.util.function.BooleanSupplier allowed) {
        if (allowed == null || !allowed.getAsBoolean()) return;
        synchronized (LIFECYCLE) {
            if (owner == null || owner.ble == null || owner.switching ||
                    !(controlsActive || (active && !owner.cancelled))) {
                notificationPulseStatus = "Connect your Omi for buttons or recording first";
                return;
            }
            owner.ble.requestPattern(pattern, allowed);
        }
    }
    public static void setLedBrightness(int value) {
        synchronized (LIFECYCLE) {
            if (owner != null && !owner.cancelled && owner.ble != null) owner.ble.setLedBrightness(value);
        }
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onDestroy() {
        synchronized (LIFECYCLE) {
            destroyed = true;
            // Android teardown is not a user Disconnect. Keep only persisted
            // standby intent; stop/drain capture normally and never restart it.
            if (owner == this) disconnect();
        }
        super.onDestroy();
    }

    /** Stop is a FIFO terminal boundary, not an interrupt of an encrypted commit. */
    private void stopCapture(String reason, String marker) {
        synchronized (LIFECYCLE) {
            if (owner != this) return;
            cancelCallVibrations();
            if (!active) {
                if (switching) { disconnectRequested = true; returnToControls = false; }
                return;
            }
            if (reason != null && fatalReason == null) fatalReason = reason;
            if (fatalReason != null) {
                returnToControls = false;
                OmiControlsPersistence.disarm(this);
            }
            // Speech/storage failure can arrive after normal Stop's terminal.
            if (marker != null) failureMarker = marker;
            if (cancelled) return;
            returnToControls = receivedPcm && fatalReason == null && !disconnectRequested;
            cancelled = true;
            clearBattery();
            stopDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ASR_STOP_DRAIN_MS);
            publishPartial("");
            incoming.close(marker);
            state = receivedPcm ? "Saving encrypted Omi recording…" : "Cancelling Omi preparation…";
            updateNotification();
            // Invalidates queued transport callbacks/retries immediately. stop() also
            // closes GATT and quits its own FIFO worker; callbacks are gated below.
            if (ble != null) ble.stop();
        }
    }

    private boolean listening() { return owner == this && active && !cancelled && foreground; }

    private OmiBle.Listener listener(long epoch, boolean controls) { return new OmiBle.Listener() {
        private boolean current() { return owner == OmiCaptureService.this && epoch == transportEpoch; }
        private boolean accepting() { return current() && (controls ? controlsActive : listening()); }
        @Override public void onDevice(String address, String name) { /* UI owns selection. */ }
        @Override public void onPcm(short[] samples) {
            synchronized (LIFECYCLE) {
                if (controls || !accepting()) return;
                // An earlier radio gap already owns this missing-audio episode,
                // even if its marker has been consumed. Capacity still needs a
                // fence after all accepted controls, but not another speech reset.
                int result = incoming.offerRecovering(samples, recovering ? null : RECOVERY_MARKER);
                if (result == OmiPcmQueue.Rejection.PAUSED) return;
                if (result != 0) {
                    // PCM producers are serialized by LIFECYCLE. Read the immutable
                    // failed-offer state before Stop closes/teardown clears the queue.
                    OmiPcmQueue.Rejection rejection = incoming.lastRejection();
                    lastQueueRejection = "omi_queue_rejection=1 " + rejection.diagnostics()
                            + " " + consumerDiagnostics();
                    if (result == OmiPcmQueue.Rejection.EVENT_CAPACITY
                            || result == OmiPcmQueue.Rejection.BYTE_CAPACITY) {
                        // The queue installed a single reserved fence atomically.
                        // Keep this capture's BLE owner/retry alive while storage drains.
                        publishRecovery(true);
                    } else stopCapture(rejection.stopReason(), GAP_MARKER);
                    return;
                }
                lastPcmAt = SystemClock.elapsedRealtime();
                boolean resumed = recovering;
                recovering = false;
                if (!receivedPcm) {
                    receivedPcm = true;
                    startedAt = lastPcmAt;
                    updateRecordingState();
                } else if (resumed) {
                    transport = "Omi connected: receiving audio · PCM arriving";
                    updateRecordingState();
                }
            }
        }
        @Override public void onGap() {
            // Every gap, including final stopInternal, runs on OmiBle's FIFO.
            // Remember it even after cancellation to JOIN actual transport exit.
            synchronized (LIFECYCLE) {
                if (!current()) return;
                if (callVibrations != null) callVibrations.suspend();
                if (controls) return;
                transportWorker = Thread.currentThread();
                transportThreadKnown.countDown();
                if (!accepting()) return;
                // Reset, packet loss and reconnect all use this callback. Initial
                // resets lost no audio. Coalesce repeated gaps until real PCM
                // returns; retain an ordered speech-reset marker, not silent splice.
                beginRecovery();
            }
        }
        @Override public void onStatus(String value) {
            synchronized (LIFECYCLE) {
                if (!accepting()) return;
                refreshCallVibrations();
                if (controls) {
                    transport = value;
                    controlsState = value + " · no audio recorded";
                    updateNotification();
                    if (value.contains("controls disconnected") || value.startsWith("Invalid selected Bluetooth address"))
                        main.post(() -> { synchronized (LIFECYCLE) {
                            if (accepting()) { OmiControlsPersistence.disarm(OmiCaptureService.this); disconnect(); }
                        } });
                    return;
                }
                // Transport diagnostics cannot claim this service has ASR running.
                transport = value.replace("local transcription active", "PCM arriving")
                        .replace("incomplete task discarded", "audio gap marked; waiting for valid audio");
                if (value.contains("capture disconnected")
                        || value.startsWith("Invalid selected Bluetooth address")) {
                    stopCapture("Omi connection failed: " + transport, receivedPcm ? GAP_MARKER : null);
                } else {
                    if (archiveBacklog) transport = "Omi audio paused — archive backlog draining";
                    if (!receivedPcm) setProgress("Connecting to Omi — waiting for audio…");
                }
            }
        }
        @Override public boolean tripleEnabled() {
            return !"ignore".equals(ButtonActions.action(OmiCaptureService.this, ButtonEvent.TRIPLE));
        }
        @Override public int maxButtonTaps() { return ButtonActions.maxButtonTaps(OmiCaptureService.this); }
        @Override public long buttonConfigurationGeneration() { return ButtonActions.configurationGeneration(); }
        @Override public void onButton(int event) {
            synchronized (LIFECYCLE) {
                if (accepting() && ble != null) onButton(event, ble.connectionGeneration());
            }
        }
        @Override public void onButton(int event, long generation) {
            onButton(event, generation, buttonConfigurationGeneration());
        }
        @Override public void onButton(int event, long generation, long configuration) {
            synchronized (LIFECYCLE) {
                // LONG/PRESS/RELEASE remain firmware-reserved.
                if (!accepting() || !ButtonEvent.isGesture(event)
                        || configuration != buttonConfigurationGeneration()) return;
                OmiBle source = ble;
                if (source == null || generation != source.connectionGeneration()) return;
                String action = ButtonActions.resolvedAction(OmiCaptureService.this, event, !controls);
                // Preparation is cancelled explicitly in the UI; legacy capture
                // gestures arm only after actual PCM. Media stays independent.
                if (!controls && !receivedPcm && ("bookmark".equals(action)
                        || "stop".equals(action) || "toggle".equals(action))) return;
                lastButton = ButtonEvent.label(event) + " — " + action;
                // Archive controls share the PCM FIFO; UI/media work may use main.
                if (!controls && ("stop".equals(action) || "toggle".equals(action))) {
                    stopCapture(null, null); return;
                }
                if (!controls && "bookmark".equals(action)) {
                    if (receivedPcm && !incoming.bookmark(BOOKMARK)) {
                        // Nothing after a reserved fence may overtake it. Rejection
                        // is visible and bounded; previously accepted controls survive.
                        if (incoming.paused()) lastButton = ButtonEvent.label(event)
                                + " — bookmark not saved: archive backlog; try again after audio resumes";
                        else stopCapture("Omi control queue overflow; earlier audio retained", GAP_MARKER);
                    }
                    return;
                }
                main.post(() -> {
                    synchronized (LIFECYCLE) {
                        if (!accepting() || source != ble || generation != source.connectionGeneration()
                                || configuration != buttonConfigurationGeneration()) return;
                        if (ButtonActions.isMediaAction(action)) lastButton = ButtonActions.dispatchMediaAction(OmiCaptureService.this, action);
                        else if ("flashlight".equals(action)) lastButton = TorchControl.toggle(OmiCaptureService.this);
                        else if ("shortcut".equals(action)) lastButton = ButtonActions.launchShortcut(OmiCaptureService.this, event);
                        else if ("speak_text".equals(action)) lastButton = SpeechPlayback.playMapping(OmiCaptureService.this, event);
                        else if ("soundboard".equals(action)) lastButton = Soundboard.playMapping(OmiCaptureService.this, event);
                        else if ("pause_start".equals(action)) {
                            lastButton = ButtonActions.dispatchMediaAction(OmiCaptureService.this, "media_pause");
                            // A bounded two-step chain: no timers, recursion or duplicate session.
                            // Media dispatch is a request, not proof that the player paused.
                            if (controls) closeControls(true);
                        }
                        else if (controls && ("start".equals(action) || "toggle".equals(action))) closeControls(true);
                    }
                });
            }
        }
        @Override public void onHapticStatus(String value) {
            synchronized (LIFECYCLE) { if (accepting()) notificationPulseStatus = value; }
        }
        @Override public void onLedState(OmiBle.LedState value) {
            synchronized (LIFECYCLE) { if (accepting()) ledState = value; }
        }
        @Override public void onStorageState(OmiBle.StorageState value) {
            synchronized (LIFECYCLE) { if (accepting()) OmiStorageSession.update(ble, value); }
        }
        @Override public void onStorageBatch(OmiBle.StorageBatch value) {
            synchronized (LIFECYCLE) { if (accepting()) OmiStorageSession.received(ble, value); }
        }
        @Override public void onStorageTransferFailed(String reason) {
            synchronized (LIFECYCLE) { if (accepting()) OmiStorageSession.failed(ble, reason); }
        }
        @Override public void onBattery(int percent) {
            synchronized (LIFECYCLE) {
                if (!accepting()) return;
                if (percent < 0 || percent > 100 || ble == null) clearBattery();
                else {
                    battery = percent;
                    batteryUpdatedAt = SystemClock.elapsedRealtime();
                    batteryConnectionGeneration = ble.connectionGeneration();
                }
            }
        }
    }; }

    /** Called under LIFECYCLE; one gap per missing-audio episode, not per retry. */
    private void beginRecovery() {
        if (!listening() || !receivedPcm || recovering) return;
        if (!incoming.recover(RECOVERY_MARKER)) return; // Closed only by a terminal boundary.
        publishRecovery(incoming.paused());
    }

    /** LIFECYCLE held; backlog and radio waiting share segmentation, not diagnosis. */
    private void publishRecovery(boolean backlog) {
        recovering = hadGap = true;
        archiveBacklog = backlog;
        level = 0;
        publishPartial("");
        if (backlog) {
            transport = "Omi audio paused — archive backlog draining";
            setProgress("Saving archive backlog — audio paused; missing audio marked; resumes automatically; Stop cancels recording");
        } else setProgress("Waiting for Omi — audio paused; reconnecting automatically; Stop cancels retry");
    }

    private void capture(String address) {
        PowerManager.WakeLock wakeLock = null;
        PreviewModel model = null;
        PreviewRecognizer recognizer = null;
        SpeechWorker speech = null;
        SpeechWorker retiredSpeech = null; // At most one native owner; no replacement on stall.
        Recordings recordings = null;
        String id = null;
        boolean recorded = false;
        boolean rotateBeforePcm = false;
        boolean incompleteMarked = false;
        String terminalMarker = null;
        try {
            wakeLock = getSystemService(PowerManager.class).newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "NotTheOmiAIApp:omi-capture");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(WAKE_TIMEOUT_MS);
            long lastWakeRenewal = SystemClock.elapsedRealtime();
            File directory = PreviewModelInstaller.prepare(this, () -> cancelled);
            checkCancelled();
            try {
                model = new PreviewModel(directory.getAbsolutePath());
                checkCancelled();
                recognizer = new PreviewRecognizer(model, SAMPLE_RATE);
            } catch (InterruptedIOException stopped) { throw stopped; }
            catch (Exception | LinkageError nativeFailure) {
                speechIssue = "offline speech unavailable";
                closeRecognizer(recognizer); recognizer = null;
                closeModel(model); model = null;
            }
            checkCancelled();
            if (CaptureService.active) {
                fatalReason = "Phone microphone capture became active — Omi was not connected";
                return;
            }
            // Preparation consumes the original bounded lease. Do not restart its
            // renewal clock at connect; renew promptly when preparation returns.
            // A preparation blocked beyond that lease can still let it expire.
            long preparedAt = SystemClock.elapsedRealtime();
            if (!wakeLock.isHeld() || preparedAt - lastWakeRenewal >= WAKE_TIMEOUT_MS / 2) {
                wakeLock.acquire(WAKE_TIMEOUT_MS);
                lastWakeRenewal = SystemClock.elapsedRealtime();
            }
            try {
                setConsumerPhase(PHASE_CREATE);
                recordings = Recordings.get(this); id = recordings.create().id; sessionId = id;
                display.reset(id);
            }
            catch (Exception storageFailure) {
                fatalReason = "Encrypted storage unavailable or full — nothing recorded";
                return;
            }
            if (recognizer != null) {
                speech = new SpeechWorker(recordings, id, model, recognizer);
                speech.start(); model = null; recognizer = null;
            }
            synchronized (LIFECYCLE) {
                checkCancelled();
                if (!hasBluetoothPermissions() || !notificationsVisible()) {
                    fatalReason = "Bluetooth or notification access was removed — nothing recorded";
                    return;
                }
                // Stop shares this exact monitor: cancelled preparation cannot connect.
                ble = new OmiBle(this, listener(++transportEpoch, false));
                OmiStorageSession.attach(this, ble);
                setProgress("Connecting to Omi — waiting for audio…");
                ble.connect(address);
                connectEnqueued = true;
            }
            long connectedAt = SystemClock.elapsedRealtime();
            long lastPermissionCheck = connectedAt;
            while (true) {
                setConsumerPhase(PHASE_DISPATCH);
                long now = SystemClock.elapsedRealtime();
                if (!wakeLock.isHeld() || now - lastWakeRenewal >= WAKE_TIMEOUT_MS / 2) {
                    wakeLock.acquire(WAKE_TIMEOUT_MS); lastWakeRenewal = SystemClock.elapsedRealtime();
                }
                if (!cancelled && now - lastPermissionCheck >= 1000) {
                    if (!hasBluetoothPermissions() || !notificationsVisible()) {
                        stopCapture("Bluetooth or notification access was removed", GAP_MARKER);
                    } else if (CaptureService.active) {
                        stopCapture("Competing phone microphone capture detected", GAP_MARKER);
                    }
                    lastPermissionCheck = now;
                }
                // Only initial startup expires. Once real PCM established this
                // explicit session, absence means waiting, not implicit Stop.
                // Fence against concurrent PCM; status/battery cannot resume it.
                synchronized (LIFECYCLE) {
                    if (!cancelled && !receivedPcm && now - connectedAt >= STARTUP_TIMEOUT_MS) {
                        stopCapture("Omi startup timed out without audio", GAP_MARKER);
                    } else if (!cancelled && receivedPcm && now - lastPcmAt >= STARTUP_TIMEOUT_MS) {
                        beginRecovery();
                    }
                }
                setConsumerPhase(PHASE_POLL);
                OmiPcmQueue.Event event = incoming.pollBatch(200);
                setConsumerPhase(PHASE_DISPATCH);
                if (event == null) continue;
                if (event.terminal) { terminalMarker = event.marker; break; }
                if (event.pcm != null) {
                    try {
                        if (rotateBeforePcm) {
                            // Text markers alone cannot prevent WAV/playback from
                            // splicing audio. Bound ASR drain; on timeout fence late
                            // writes and transfer pending controls, without waiting
                            // for native return or closing its owner underneath it.
                            // No empty segment per retry: rotation needs real PCM.
                            if (speech != null) {
                                setConsumerPhase(PHASE_ROLLOVER_WAIT);
                                if (!speech.awaitIdle()) {
                                    if (fatalReason == null) {
                                        speechFailed("offline speech stalled during recovery; transcript may be incomplete");
                                        retiredSpeech = speech; speech = null;
                                        setConsumerPhase(PHASE_SPEECH_RETIRE);
                                        retiredSpeech.retireToArchive();
                                    }
                                } else {
                                    setConsumerPhase(PHASE_SPEECH_OUTPUT);
                                    speech.useRecording(null);
                                }
                            }
                            if (fatalReason != null) {
                                terminalMarker = GAP_MARKER;
                                break;
                            }
                            if (speechIssue != null && !incompleteMarked) {
                                incompleteMarked = true; // Attempt once, even if commit outcome is ambiguous.
                                setConsumerPhase(PHASE_MARKER);
                                recordings.appendText(id, INCOMPLETE_MARKER);
                                display.finalized(INCOMPLETE_MARKER);
                            }
                            setConsumerPhase(PHASE_FINISH);
                            recordings.finish(id, speechIssue == null ? "saved" : "audio_only");
                            id = null; // Never append to/re-finalize the closed prefix.
                            setConsumerPhase(PHASE_CREATE);
                            id = recordings.create().id; sessionId = id;
                            incompleteMarked = false;
                            display.reset(id);
                            setConsumerPhase(PHASE_MARKER);
                            recordings.appendText(id, RESUME_MARKER);
                            display.finalized(RESUME_MARKER);
                            if (speech != null) {
                                setConsumerPhase(PHASE_SPEECH_OUTPUT);
                                speech.useRecording(id);
                            }
                            rotateBeforePcm = false;
                            // Stop still drains PCM accepted BEFORE its FIFO fence.
                            // Creating an archive segment is not a capture restart.
                        }
                        setConsumerPhase(PHASE_APPEND);
                        long appendStarted = SystemClock.elapsedRealtime();
                        try { recordings.appendAudio(id, event.pcm, event.pcm.length); }
                        finally {
                            long duration = Math.max(0, SystemClock.elapsedRealtime() - appendStarted);
                            appendRecentMs = duration;
                            appendMaxMs = Math.max(appendMaxMs, duration);
                            setConsumerPhase(PHASE_DISPATCH);
                        }
                        archivedSamples += event.pcm.length / 2;
                        lastArchivedAt = SystemClock.elapsedRealtime();
                        recorded = true;
                        level = recovering ? 0 : rms(event.pcm);
                        if (speech != null) {
                            setConsumerPhase(PHASE_SPEECH_OUTPUT);
                            speech.offerAudio(event.pcm);
                        }
                    } catch (Exception storageFailure) {
                        fatalReason = "Encrypted storage unavailable or full — earlier audio retained";
                        terminalMarker = GAP_MARKER;
                        break; // Never retry an ambiguously failed encrypted commit.
                    } finally { Arrays.fill(event.pcm, (byte) 0); }
                } else if (event.marker != null) {
                    setConsumerPhase(PHASE_SPEECH_OUTPUT);
                    if (speech != null && !speech.offerMarker(event.marker)) {
                        // Controls cannot be silently lost on an ASR-overloaded FIFO.
                        // Fence/retire without waiting for a stalled native call.
                        if (fatalReason != null) { terminalMarker = GAP_MARKER; break; }
                        speechFailed("speech controls fell behind; transcript may be incomplete");
                        retiredSpeech = speech; speech = null;
                        setConsumerPhase(PHASE_SPEECH_RETIRE);
                        retiredSpeech.retireToArchive();
                        if (fatalReason != null) { terminalMarker = GAP_MARKER; break; }
                    }
                    if (speech == null) {
                        setConsumerPhase(PHASE_MARKER);
                        recordings.appendText(id, event.marker);
                        display.finalized(event.marker);
                    }
                    if (RECOVERY_MARKER.equals(event.marker)) rotateBeforePcm = true;
                }
                synchronized (LIFECYCLE) {
                    // A null-marker fence only acknowledges an existing gap. The
                    // whole accepted prefix (including later controls) is handled
                    // before ingress reopens; the original marker already installed
                    // rotateBeforePcm and the ordered speech reset. Stop stays closed.
                    if (incoming.completeRecovery(event)) {
                        archiveBacklog = false;
                        if (listening()) {
                            transport = "Omi audio paused — archive backlog drained; waiting for new audio";
                            setProgress("Waiting for Omi — archive backlog drained; waiting for new audio; Stop cancels recording");
                        }
                    }
                }
            }
        } catch (InterruptedIOException | InterruptedException stopped) {
            if (!cancelled) fatalReason = "Omi capture worker was interrupted";
            Thread.interrupted();
        } catch (SecurityException permissionFailure) {
            fatalReason = "Bluetooth permission or foreground access was removed";
            if (receivedPcm) terminalMarker = GAP_MARKER;
        } catch (Exception | LinkageError failure) {
            fatalReason = receivedPcm ? "Omi capture failed — committed audio retained"
                    : "Offline model or Omi capture unavailable — nothing recorded";
            if (receivedPcm) terminalMarker = GAP_MARKER;
        } finally {
            setConsumerPhase(PHASE_CLEANUP);
            stopCapture(null, null);
            setProgress("Saving encrypted Omi recording…");
            setConsumerPhase(PHASE_TRANSPORT_STOP);
            awaitTransportStop();
            // BLE has already been invalidated; no callback can enqueue later data.
            incoming.clear();
            level = 0;
            setConsumerPhase(PHASE_SPEECH_DRAIN);
            if (speech != null) speech.finishAndJoin();
            // Native cleanup still belongs to its worker. Stop already fenced BLE;
            // a permanently stuck native call can still delay final teardown.
            if (retiredSpeech != null) retiredSpeech.finishAndJoin();
            setConsumerPhase(PHASE_CLEANUP);
            closeRecognizer(recognizer); closeModel(model); publishPartial("");
            if (recordings != null && id != null) {
                if (speechIssue != null && !incompleteMarked) {
                    try {
                        incompleteMarked = true;
                        setConsumerPhase(PHASE_MARKER);
                        recordings.appendText(id, INCOMPLETE_MARKER);
                        display.finalized(INCOMPLETE_MARKER);
                    } catch (Exception storageFailure) {
                        fatalReason = "Encrypted transcript warning could not be saved; earlier audio retained";
                    }
                }
                if (failureMarker != null) terminalMarker = failureMarker;
                if (terminalMarker != null) {
                    try {
                        setConsumerPhase(PHASE_MARKER);
                        recordings.appendText(id, terminalMarker);
                        display.finalized(terminalMarker);
                    }
                    catch (Exception storageFailure) {
                        fatalReason = "Encrypted gap marker could not be saved; earlier audio retained";
                    }
                }
                String status = fatalReason != null ? "error" : !recorded ? "cancelled"
                        : speechIssue != null ? "audio_only" : "saved";
                setConsumerPhase(PHASE_FINISH);
                try { recordings.finish(id, status); }
                catch (Exception storageFailure) {
                    fatalReason = "Save finalization failed — committed audio needs recovery on next launch";
                }
            }
            setConsumerPhase(PHASE_CLEANUP);
            if (wakeLock != null) {
                try { if (wakeLock.isHeld()) wakeLock.release(); }
                catch (RuntimeException failure) { fatalReason = "Wake-lock cleanup failed"; }
            }
            String finalState = fatalReason != null ? "Stopped — " + fatalReason
                    : !recorded ? "Stopped — no audio recorded"
                    : speechIssue != null ? "Stopped — audio saved; " + speechIssue
                    : hadGap ? "Stopped — Omi audio saved; gaps marked, resumed audio kept in separate segments"
                    : "Stopped — Omi recording saved on this phone";
            setConsumerPhase(PHASE_DONE);
            main.post(() -> {
                synchronized (LIFECYCLE) {
                    if (owner != this) return;
                    state = finalState;
                    OmiStorageSession.detach(ble);
                    ble = null; worker = null;
                    // Last: native speech, archive commits/finalization and wake lock
                    // are finished before deletion, recovery or restart sees idle.
                    active = false;
                    RefinementJobService.schedule(this);
                    if (returnToControls && fatalReason == null && !disconnectRequested) startControls();
                    else finishDisconnected();
                }
            });
        }
    }

    private void checkCancelled() throws InterruptedIOException {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Stopped");
    }
    private void awaitTransportStop() {
        if (!connectEnqueued) return;
        boolean interrupted = false;
        // Never hold LIFECYCLE while waiting: final BLE callbacks take it. If
        // Stop beat connect dispatch, stopInternal still emits onGap before exit.
        while (true) {
            try { transportThreadKnown.await(); break; }
            catch (InterruptedException failure) { interrupted = true; }
        }
        Thread closing = transportWorker;
        while (closing != null && closing.isAlive()) {
            try { closing.join(); }
            catch (InterruptedException failure) { interrupted = true; }
        }
        if (interrupted && fatalReason == null) fatalReason = "Bluetooth teardown was interrupted";
    }
    private void setProgress(String value) {
        synchronized (LIFECYCLE) { state = value; updateNotification(); }
    }
    private void updateRecordingState() {
        if (!receivedPcm || cancelled || recovering) return;
        setProgress(speechIssue == null ? "Recording Omi — offline transcription"
                : "Recording Omi — audio only (" + speechIssue + ")");
    }
    private void speechFailed(String reason) {
        synchronized (LIFECYCLE) { speechIssue = reason; publishPartial(""); updateRecordingState(); }
    }
    /** Stop/errors and preview writes share a boundary: late ASR cannot revive it. */
    private void publishPartial(String text) {
        synchronized (LIFECYCLE) {
            display.partial(cancelled || recovering || speechIssue != null || fatalReason != null ? "" : text);
            partial = display.snapshot().partial;
        }
    }
    private static float rms(byte[] pcm) {
        double sum = 0;
        for (int i = 0; i < pcm.length; i += 2) {
            int sample = (short) ((pcm[i] & 255) | (pcm[i + 1] << 8));
            sum += (double) sample * sample;
        }
        return (float) Math.min(1.0, Math.sqrt(sum / (pcm.length / 2)) / 32768.0);
    }
    private void closeRecognizer(PreviewRecognizer value) {
        if (value == null) return;
        try { value.close(); }
        catch (RuntimeException | LinkageError failure) { speechIssue = "speech engine cleanup failed"; }
    }
    private void closeModel(PreviewModel value) {
        if (value == null) return;
        try { value.close(); }
        catch (RuntimeException | LinkageError failure) { speechIssue = "speech model cleanup failed"; }
    }

    private Notification notification() {
        Intent stop = new Intent(this, OmiCaptureService.class).setAction(controlsActive ? ACTION_DISCONNECT : ACTION_STOP);
        PendingIntent stopAction = PendingIntent.getService(this, 3, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_wave).setContentTitle("NotTheOmiAIApp · Omi")
                .setContentText(notificationText()).setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_SECRET).setOnlyAlertOnce(true).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, controlsActive ? "Disconnect" : "Stop & save", stopAction).build());
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch != null) builder.setContentIntent(PendingIntent.getActivity(this, 4, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return builder.build();
    }
    private void updateNotification() {
        synchronized (LIFECYCLE) {
            if (!foreground || notificationText().equals(lastNotificationState)) return;
            // Startup diagnostics may arrive at packet frequency. Only foreground
            // text changes need Binder IPC; transport diagnostics still reach the UI.
            try {
                getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification());
                lastNotificationState = notificationText();
            } catch (RuntimeException ignored) {
                // Do not cache failed publication. A later update can retry; the
                // periodic visibility/permission check still stops hidden capture.
            }
        }
    }
    private String notificationText() { return controlsActive ? controlsState : state; }
    private void endForeground() {
        if (!foreground) return;
        try { stopForeground(STOP_FOREGROUND_REMOVE); }
        finally { foreground = false; lastNotificationState = null; }
    }

    /** Owns Vosk preview; archive writes end on join OR the output retirement fence. */
    private final class SpeechWorker extends Thread {
        private final Recordings recordings;
        private String id; // Switched only with the speech FIFO idle, under queue.
        private final PreviewModel model;
        private final PreviewRecognizer recognizer;
        private final Object nativeLifetime = new Object();
        private boolean nativeClosed;
        private final ArrayDeque<OmiPcmQueue.Event> queue = new ArrayDeque<>();
        // Never hold output across any native call. Lock order: output, then queue.
        private final Object output = new Object();
        private final ArrayDeque<OmiPcmQueue.Event> pendingControls = new ArrayDeque<>();
        private volatile boolean retired;
        private int bytes;
        private boolean acceptingAudio = true, closing, failed, processing;
        SpeechWorker(Recordings recordings, String id, PreviewModel model, PreviewRecognizer recognizer) {
            super("omi-offline-speech");
            this.recordings = recordings; this.id = id; this.model = model; this.recognizer = recognizer;
        }
        void offerAudio(byte[] pcm) {
            boolean overloaded = false;
            synchronized (queue) {
                if (!acceptingAudio || closing || failed) return;
                if (queue.size() >= ASR_MAX_EVENTS || bytes + pcm.length > ASR_MAX_BYTES) {
                    acceptingAudio = false; overloaded = true;
                } else {
                    queue.addLast(new OmiPcmQueue.Event(pcm.clone(), null, false));
                    bytes += pcm.length; queue.notifyAll();
                }
            }
            if (overloaded) speechFailed("speech processing fell behind; transcript may be incomplete");
        }
        boolean offerMarker(String marker) {
            synchronized (output) {
                synchronized (queue) {
                    if (retired || closing || failed || queue.size() >= ASR_MAX_EVENTS) return false;
                    OmiPcmQueue.Event event = new OmiPcmQueue.Event(null, marker, false);
                    pendingControls.addLast(event); queue.addLast(event); queue.notifyAll(); return true;
                }
            }
        }
        /** Archive worker is the sole producer; idle stays idle until it offers PCM. */
        boolean awaitIdle() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ASR_ROLLOVER_WAIT_MS);
            synchronized (queue) {
                while (!failed && (processing || !queue.isEmpty())) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) return false;
                    TimeUnit.NANOSECONDS.timedWait(queue, remaining);
                }
                return !failed;
            }
        }
        void useRecording(String nextId) {
            synchronized (output) {
                synchronized (queue) {
                    if (retired || processing || !queue.isEmpty() || closing || failed || !pendingControls.isEmpty()) {
                        throw new IllegalStateException("Speech must be idle before archive rollover");
                    }
                    id = nextId;
                }
            }
        }
        /** Archive thread takes pending controls once; native results can no longer write. */
        void retireToArchive() throws Exception {
            synchronized (output) {
                if (retired) return;
                retired = true;
                synchronized (nativeLifetime) {
                    // Sticky, nonblocking cancellation; inference's owner alone closes.
                    if (!nativeClosed) model.cancel();
                }
                synchronized (queue) {
                    closing = true; acceptingAudio = false;
                    for (OmiPcmQueue.Event pending : queue) if (pending.pcm != null) Arrays.fill(pending.pcm, (byte) 0);
                    queue.clear(); bytes = 0; queue.notifyAll();
                }
                // Never retry an ambiguously failed transcript commit.
                if (fatalReason != null) return;
                for (OmiPcmQueue.Event control : pendingControls) {
                    recordings.appendText(id, control.marker); display.finalized(control.marker);
                }
                pendingControls.clear();
            }
        }
        @Override public void run() {
            boolean nativeUsable = true;
            OmiPcmQueue.Event event = null;
            try {
                while (true) {
                    synchronized (queue) {
                        while (queue.isEmpty() && !closing) queue.wait(100);
                        if (queue.isEmpty() && closing) break;
                        event = queue.removeFirst();
                        processing = true;
                        if (event.pcm != null) bytes -= event.pcm.length;
                    }
                    if (event.pcm != null) {
                        if (nativeUsable) {
                            try {
                                if (recognizer.acceptWaveForm(event.pcm, event.pcm.length)) {
                                    appendResult(recognizer.getResult()); publishPartial("");
                                } else if (!retired) {
                                    publishPartial(new JSONObject(recognizer.getPartialResult())
                                            .optString("partial", "").trim());
                                }
                            } catch (TranscriptStorageException storageFailure) { throw storageFailure; }
                            catch (Exception | LinkageError nativeFailure) {
                                nativeUsable = false;
                                synchronized (queue) { acceptingAudio = false; }
                                speechFailed("offline speech failed; transcript may be incomplete");
                            }
                        }
                        Arrays.fill(event.pcm, (byte) 0);
                    } else {
                        if (nativeUsable) {
                            try { appendResult(recognizer.getFinalResult()); recognizer.reset(); publishPartial(""); }
                            catch (TranscriptStorageException storageFailure) { throw storageFailure; }
                            catch (Exception | LinkageError nativeFailure) {
                                nativeUsable = false;
                                synchronized (queue) { acceptingAudio = false; }
                                speechFailed("offline speech failed; transcript may be incomplete");
                            }
                        }
                        synchronized (output) {
                            if (!retired) {
                                appendText(event.marker); pendingControls.remove(event);
                            }
                        }
                    }
                    event = null;
                    synchronized (queue) { processing = false; queue.notifyAll(); }
                }
                if (!retired && id != null) {
                    if (nativeUsable) appendResult(recognizer.getFinalResult());
                }
            } catch (TranscriptStorageException storageFailure) {
                stopCapture("Encrypted transcript storage unavailable or full; captured audio retained", GAP_MARKER);
            } catch (Exception | LinkageError nativeFailure) {
                speechFailed("offline speech failed; transcript may be incomplete");
            } finally {
                if (event != null && event.pcm != null) Arrays.fill(event.pcm, (byte) 0);
                synchronized (queue) {
                    acceptingAudio = false; closing = failed = true; processing = false;
                    for (OmiPcmQueue.Event pending : queue) if (pending.pcm != null) Arrays.fill(pending.pcm, (byte) 0);
                    queue.clear(); bytes = 0;
                    queue.notifyAll();
                }
                synchronized (nativeLifetime) {
                    closeRecognizer(recognizer); closeModel(model);
                    nativeClosed = true;
                }
                publishPartial("");
            }
        }
        private void publishPartial(String text) {
            synchronized (output) {
                if (!retired) OmiCaptureService.this.publishPartial(text);
            }
        }
        private void speechFailed(String reason) {
            synchronized (output) {
                if (!retired) OmiCaptureService.this.speechFailed(reason);
            }
        }
        private void appendResult(String json) throws Exception {
            String text = new JSONObject(json).optString("text", "").trim();
            if (!text.isEmpty()) appendText(text);
        }
        private void appendText(String text) throws TranscriptStorageException {
            synchronized (output) {
                if (retired || id == null) return;
                try { recordings.appendText(id, text); }
                catch (Exception storageFailure) {
                    // Publish storage failure inside the fence before retirement
                    // can take controls, so failed commits are never retried.
                    stopCapture("Encrypted transcript storage unavailable or full; captured audio retained", GAP_MARKER);
                    throw new TranscriptStorageException();
                }
                display.finalized(text);
            }
        }
        void finishAndJoin() {
            synchronized (queue) { closing = true; acceptingAudio = false; queue.notifyAll(); }
            boolean interrupted = false;
            while (isAlive()) {
                if (!retired && System.nanoTime() >= stopDeadlineNanos) {
                    speechFailed("offline speech drain timed out; transcript may be incomplete");
                    setConsumerPhase(PHASE_SPEECH_RETIRE);
                    try { retireToArchive(); }
                    catch (Exception storageFailure) {
                        stopCapture("Encrypted transcript storage unavailable or full; captured audio retained", GAP_MARKER);
                    }
                    setConsumerPhase(PHASE_SPEECH_DRAIN);
                }
                try { join(100); }
                catch (InterruptedException failure) { interrupted = true; }
            }
            if (interrupted && fatalReason == null) fatalReason = "Saving was interrupted";
        }
    }
    private static final class TranscriptStorageException extends Exception { }
}

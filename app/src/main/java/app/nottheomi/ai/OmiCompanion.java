package app.nottheomi.ai;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.ScanFilter;
import android.companion.AssociationRequest;
import android.companion.BluetoothLeDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Android consent adapter. Never opens GATT and never requests a capture action. */
@SuppressWarnings("deprecation")
final class OmiCompanion {
    static final int REQUEST_ASSOCIATION = 45;
    private static final String EPOCH = "request_epoch", ADDRESS = "request_address";
    private static volatile String observationNotice = "Presence has not been confirmed.";
    private static volatile boolean requestStorageFault;
    private final Activity activity;
    private final Runnable changed;
    private final Boundary boundary;
    private final OmiCompanionPolicy policy;
    private String pendingAddress = "", pendingEpoch = "", notice = "";
    // Activity results contain only requestCode, not our token. Retain the epoch
    // that actually launched the chooser even after selection retires its request.
    private String launchedAddress = "", launchedEpoch = "";
    private boolean chooserLaunched, detached;

    OmiCompanion(Activity activity, Bundle state, Runnable changed) {
        this.activity = activity; this.changed = changed;
        boundary = new Boundary(activity); policy = new OmiCompanionPolicy(boundary);
        if (state != null) {
            pendingAddress = state.getString("companion.address", "");
            pendingEpoch = state.getString("companion.epoch", "");
            chooserLaunched = state.getBoolean("companion.chooser", false);
            launchedAddress = state.getString("companion.launched_address", chooserLaunched ? pendingAddress : "");
            launchedEpoch = state.getString("companion.launched_epoch", chooserLaunched ? pendingEpoch : "");
            if (!policy.currentRequest(pendingAddress, pendingEpoch)) clearLocal();
            else if (!chooserLaunched) {
                // The old Activity's discovery callback cannot safely open a chooser after rotation.
                invalidateRequest(activity); clearLocal();
                notice = "Companion setup interrupted before the chooser opened. Tap setup to try again.";
            }
        }
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("omi_companion", Context.MODE_PRIVATE);
    }

    static String selectedAddress(Context context) {
        try { return OmiSettingsActivity.preferences(context).getString("address", ""); }
        catch (RuntimeException unavailable) { return ""; }
    }

    static boolean available(Context context) {
        try {
            return Build.VERSION.SDK_INT >= 26
                    && context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)
                    && context.getSystemService(CompanionDeviceManager.class) != null;
        } catch (RuntimeException unavailable) { return false; }
    }

    static AssociationRequest associationRequest(String address) {
        return new AssociationRequest.Builder().addDeviceFilter(selectedDeviceFilter(address))
                .setSingleDevice(true).build();
    }

    static BluetoothLeDeviceFilter selectedDeviceFilter(String address) {
        if (!BluetoothAdapter.checkBluetoothAddress(address)) throw new IllegalArgumentException("Invalid selection");
        ScanFilter filter = new ScanFilter.Builder().setDeviceAddress(address).build();
        return new BluetoothLeDeviceFilter.Builder().setScanFilter(filter).build();
    }

    boolean pending() {
        if (!pendingEpoch.isEmpty() && !policy.currentRequest(pendingAddress, pendingEpoch)) clearLocal();
        return !pendingEpoch.isEmpty();
    }
    String notice() { return notice; }
    void detach() { detached = true; }
    void save(Bundle state) {
        state.putString("companion.address", pendingAddress);
        state.putString("companion.epoch", pendingEpoch);
        state.putBoolean("companion.chooser", chooserLaunched);
        state.putString("companion.launched_address", launchedAddress);
        state.putString("companion.launched_epoch", launchedEpoch);
    }
    private void notifyChanged() { if (!detached) changed.run(); }
    private void clearLocal() { pendingAddress = ""; pendingEpoch = ""; chooserLaunched = false; }

    /** Called only by the positive button of the app's consent explanation. */
    void associate() {
        if (pending() || detached) return;
        String address = selectedAddress(activity);
        if (!available(activity) || !BluetoothAdapter.checkBluetoothAddress(address)) {
            notice = "Companion setup unavailable. Select your Omi first."; notifyChanged(); return;
        }
        try {
            if (policy.selectedAssociation() != null) {
                notice = "Android already lists this selected Omi. Association is not a BLE connection.";
                notifyChanged(); return;
            }
            String epoch = UUID.randomUUID().toString();
            if (!prefs(activity).edit().putString(EPOCH, epoch).putString(ADDRESS, address).commit()) {
                requestStorageFault = true;
                notice = "Could not save the consent request. Nothing was started."; notifyChanged(); return;
            }
            requestStorageFault = false;
            pendingAddress = address; pendingEpoch = epoch; chooserLaunched = false;
            CompanionDeviceManager manager = activity.getSystemService(CompanionDeviceManager.class);
            CompanionDeviceManager.Callback callback = Build.VERSION.SDK_INT >= 33
                    ? Api33.callback(this, address, epoch) : legacyCallback(address, epoch);
            // A filtered Android chooser, never self-managed/silent association or a companion profile.
            manager.associate(associationRequest(address), callback, new Handler(Looper.getMainLooper()));
            notice = "Waiting for Android companion consent. Cancel leaves restoration unchanged.";
        } catch (RuntimeException unavailable) { fail(pendingAddress, pendingEpoch, "Companion setup unavailable. No automatic retry."); }
        notifyChanged();
    }

    private CompanionDeviceManager.Callback legacyCallback(String address, String epoch) {
        return new CompanionDeviceManager.Callback() {
            @Override public void onDeviceFound(IntentSender chooser) { launchChooser(address, epoch, chooser); }
            @Override public void onFailure(CharSequence ignored) { fail(address, epoch, "Companion setup failed. No automatic retry."); }
        };
    }

    private void launchChooser(String address, String epoch, IntentSender chooser) {
        if (detached || !policy.currentRequest(address, epoch) || chooserLaunched) return;
        if (!launchedEpoch.isEmpty()) {
            fail(address, epoch, "A previous Android chooser has not returned. Finish it, then tap setup again.");
            return;
        }
        try {
            chooserLaunched = true;
            launchedAddress = address; launchedEpoch = epoch;
            activity.startIntentSenderForResult(chooser, REQUEST_ASSOCIATION, null, 0, 0, 0);
        } catch (IntentSender.SendIntentException | RuntimeException unavailable) {
            launchedAddress = ""; launchedEpoch = "";
            fail(address, epoch, "Android's companion chooser could not open. No automatic retry.");
        }
    }

    private void fail(String address, String epoch, String message) {
        if (!policy.currentRequest(address, epoch)) return;
        invalidateRequest(activity); clearLocal(); notice = message; notifyChanged();
    }

    private void complete(String address, String epoch, int expectedId) {
        if (!policy.currentRequest(address, epoch)) return;
        try {
            OmiCompanionPolicy.Association found = policy.completedRequest(address, epoch, expectedId);
            if (found == null) {
                // RESULT_OK alone never establishes association, pairing, presence or CCC readiness.
                notice = "Android has not confirmed the selected association. Nothing was connected.";
                notifyChanged(); return;
            }
            invalidateRequest(activity); clearLocal();
            notice = "Android association confirmed. This does not confirm presence or button readiness.";
            reconcileObservation(activity); notifyChanged();
        } catch (RuntimeException unavailable) {
            fail(address, epoch, "Association readback unavailable. Presence restoration is not confirmed.");
        }
    }

    boolean activityResult(int request, int result, Intent ignored) {
        if (request != REQUEST_ASSOCIATION) return false;
        String address = launchedAddress, epoch = launchedEpoch;
        launchedAddress = ""; launchedEpoch = "";
        // Do not interpret an old cancellation/success as belonging to a new A
        // request after A -> B -> A. Only one chooser may be outstanding at once.
        if (!policy.currentRequest(address, epoch) || !epoch.equals(pendingEpoch)) return true;
        if (!pending()) return true;
        if (result != Activity.RESULT_OK) {
            fail(pendingAddress, pendingEpoch, result == Activity.RESULT_CANCELED
                    ? "Companion setup cancelled. No automatic retry."
                    : "Companion setup did not complete. No automatic retry.");
        } else {
            complete(pendingAddress, pendingEpoch, -1);
            // API 26–32 have no onAssociationCreated callback. Do not leave the UI stuck on an unverifiable result.
            if (Build.VERSION.SDK_INT < 33 && pending()) {
                invalidateRequest(activity); clearLocal();
            }
        }
        notifyChanged(); return true;
    }

    /** Read-only; polling the panel never observes, connects or starts a service. */
    String status() {
        // Positive callback messages are historical, never a substitute for this
        // fresh system readback after revocation or a binder/readback failure.
        if (notice.startsWith("Android association confirmed.") || notice.startsWith("Android already lists")) notice = "";
        if (!available(activity)) return "Companion setup is unavailable on this phone. Manual Connect remains available.";
        try {
            OmiCompanionPolicy.Association found = policy.selectedAssociation();
            if (found == null) {
                return "No Android companion association for the selected Omi."
                        + (OmiControlsPersistence.isEnabled(activity) ? " Presence restoration unavailable until you approve one." : "");
            }
            return "Android lists the selected Omi as associated; this is not a live connection. "
                    + (Build.VERSION.SDK_INT < 31 ? "Presence monitoring needs Android 12 or newer."
                    : !OmiControlsPersistence.isEnabled(activity) ? "Presence restoration is off."
                    : observationNotice);
        } catch (RuntimeException unavailable) { return "Android association readback unavailable. Presence restoration is not confirmed."; }
    }

    boolean associated() {
        try { return available(activity) && policy.selectedAssociation() != null; }
        catch (RuntimeException unavailable) { return false; }
    }

    /** Explicit remove action only. Active capture is never stopped. */
    void remove() {
        invalidateRequest(activity); clearLocal();
        if (!OmiControlsPersistence.disarm(activity)) {
            notice = "Could not persist restoration disarm. Association was not removed; restoration is inhibited.";
            notifyChanged(); return;
        }
        try {
            OmiCompanionPolicy.Association association = policy.selectedAssociation();
            if (association == null) { notice = "No selected association remains in Android."; notifyChanged(); return; }
            stopObservation(activity, association);
            CompanionDeviceManager manager = activity.getSystemService(CompanionDeviceManager.class);
            if (Build.VERSION.SDK_INT >= 33) Api33.remove(manager, association.id);
            else manager.disassociate(association.address);
            // Read the exact target back, not just the chooser/IPC result.
            for (OmiCompanionPolicy.Association current : boundary.associations()) {
                if (current.id == association.id && OmiCompanionPolicy.sameAddress(current.address, association.address)) {
                    notice = "Android still lists the association. Restoration is disarmed; removal is not confirmed.";
                    notifyChanged(); return;
                }
            }
            notice = "Association removal confirmed. Restoration is disarmed; active recording is unchanged.";
            observationNotice = "Presence restoration is disarmed.";
        } catch (RuntimeException unavailable) {
            notice = "Association removal unavailable or unconfirmed. Restoration is disarmed; active recording is unchanged.";
        }
        notifyChanged();
    }

    static void invalidateRequest(Context context) {
        // Clear memory synchronously even if durable storage fails; callers still fail closed for restoration.
        requestStorageFault = true;
        try { requestStorageFault = !prefs(context).edit().putString(EPOCH, UUID.randomUUID().toString()).remove(ADDRESS).commit(); }
        catch (RuntimeException unavailable) { /* No pending result is trusted after a storage failure. */ }
    }

    /** Must run BEFORE the selection write, including A -> B -> A. */
    void selectionChanging() {
        invalidateRequest(activity); clearLocal();
        stopAllObservations(activity);
        notice = "Selection changed. Approve companion setup separately if needed.";
    }

    static void reconcileObservation(Context context) {
        if (Build.VERSION.SDK_INT < 31) { observationNotice = "Presence monitoring needs Android 12 or newer."; return; }
        try {
            Boundary boundary = new Boundary(context);
            OmiCompanionPolicy policy = new OmiCompanionPolicy(boundary);
            List<OmiCompanionPolicy.Association> associations = boundary.associations();
            OmiCompanionPolicy.Association selected = policy.selectedAssociation();
            boolean enable = selected != null && policy.mayObserve(selected);
            boolean stopped = true;
            for (OmiCompanionPolicy.Association association : associations) {
                if (!enable || association.id != selected.id
                        || !OmiCompanionPolicy.sameAddress(association.address, selected.address))
                    stopped &= stopObservation(context, association);
            }
            if (!enable) {
                observationNotice = stopped ? "Presence restoration is off or has no selected association."
                        : "Restoration is off or unavailable; Android observation removal is unconfirmed.";
                return;
            }
            CompanionDeviceManager manager = context.getSystemService(CompanionDeviceManager.class);
            if (Build.VERSION.SDK_INT >= 36) Api36.observe(manager, selected.id, true);
            else Api31.observe(manager, selected.address, true);
            observationNotice = "Presence monitoring requested; this does not confirm presence."
                    + (!stopped ? " Previous observation removal is unconfirmed." : "");
        } catch (RuntimeException unavailable) {
            observationNotice = "Presence monitoring unavailable. Manual Connect remains available; no automatic retry.";
        }
    }

    private static void stopAllObservations(Context context) {
        if (Build.VERSION.SDK_INT < 31) return;
        try {
            boolean stopped = true;
            for (OmiCompanionPolicy.Association association : new Boundary(context).associations())
                stopped &= stopObservation(context, association);
            observationNotice = stopped ? "Presence monitoring stop requested." : "Android observation removal is unconfirmed.";
        } catch (RuntimeException unavailable) { observationNotice = "Android observation removal is unconfirmed."; }
    }

    private static boolean stopObservation(Context context, OmiCompanionPolicy.Association association) {
        if (Build.VERSION.SDK_INT < 31) return true;
        try {
            CompanionDeviceManager manager = context.getSystemService(CompanionDeviceManager.class);
            if (Build.VERSION.SDK_INT >= 36) Api36.observe(manager, association.id, false);
            else Api31.observe(manager, association.address, false);
            return true;
        } catch (RuntimeException unavailable) { return false; }
    }

    static void presenceResult(OmiCompanionPolicy.Result result) {
        if (result == OmiCompanionPolicy.Result.REQUESTED)
            observationNotice = "Presence reported; standby restoration requested, not yet confirmed connected.";
        else if (result == OmiCompanionPolicy.Result.UNAVAILABLE)
            observationNotice = "Presence restoration unavailable or restricted by Android. Connect manually; no automatic retry.";
    }

    static final class Boundary implements OmiCompanionPolicy.Boundary {
        private final Context context;
        Boundary(Context context) { this.context = context; }
        public int api() { return Build.VERSION.SDK_INT; }
        public String selectedAddress() { return OmiCompanion.selectedAddress(context); }
        public String requestEpoch() {
            if (requestStorageFault) return "";
            try { return prefs(context).getString(EPOCH, ""); }
            catch (RuntimeException unavailable) { return ""; }
        }
        public boolean restorationEnabled() { return OmiControlsPersistence.isEnabled(context); }
        public boolean restoreEligible() { return OmiControlsPersistence.shouldRestore(context); }
        public long elapsedRealtime() { return SystemClock.elapsedRealtime(); }
        public List<OmiCompanionPolicy.Association> associations() {
            if (!available(context)) throw new IllegalStateException("Companion setup unavailable");
            CompanionDeviceManager manager = context.getSystemService(CompanionDeviceManager.class);
            if (Build.VERSION.SDK_INT >= 33) return Api33.associations(manager);
            List<OmiCompanionPolicy.Association> result = new ArrayList<>();
            for (String address : manager.getAssociations()) result.add(new OmiCompanionPolicy.Association(-1, address));
            return result;
        }
        public boolean requestControlsRestore() {
            Intent restore = OmiControlsPersistence.restoreIntent(context);
            if (restore == null || !OmiCaptureService.ACTION_RESTORE_CONTROLS.equals(restore.getAction())) return false;
            // The service revalidates the persisted session after queuing and owns all GATT work.
            try { return context.startForegroundService(restore) != null; }
            catch (RuntimeException restricted) { return false; }
        }
    }

    @android.annotation.TargetApi(31)
    private static final class Api31 {
        static void observe(CompanionDeviceManager manager, String address, boolean start) {
            if (start) manager.startObservingDevicePresence(address); else manager.stopObservingDevicePresence(address);
        }
    }
    @android.annotation.TargetApi(33)
    private static final class Api33 {
        static List<OmiCompanionPolicy.Association> associations(CompanionDeviceManager manager) {
            List<OmiCompanionPolicy.Association> result = new ArrayList<>();
            // isSelfManaged became public only in API35. The legacy registry excludes
            // self-managed associations and remains the public filter on API33/34.
            List<String> managed = Build.VERSION.SDK_INT < 35 ? manager.getAssociations() : null;
            for (android.companion.AssociationInfo info : manager.getMyAssociations()) {
                if (info.getDeviceMacAddress() == null) continue;
                String address = info.getDeviceMacAddress().toString();
                if (Build.VERSION.SDK_INT >= 35) {
                    if (info.isSelfManaged()) continue;
                } else {
                    boolean found = false;
                    for (String known : managed) if (OmiCompanionPolicy.sameAddress(known, address)) found = true;
                    if (!found) continue;
                }
                result.add(new OmiCompanionPolicy.Association(info.getId(), address));
            }
            return result;
        }
        static void remove(CompanionDeviceManager manager, int id) { manager.disassociate(id); }
        static CompanionDeviceManager.Callback callback(OmiCompanion owner, String address, String epoch) {
            return new CompanionDeviceManager.Callback() {
                @Override public void onAssociationPending(IntentSender chooser) { owner.launchChooser(address, epoch, chooser); }
                @Override public void onAssociationCreated(android.companion.AssociationInfo association) {
                    if (association == null || (Build.VERSION.SDK_INT >= 35 && association.isSelfManaged())
                            || association.getDeviceMacAddress() == null
                            || !OmiCompanionPolicy.sameAddress(address, association.getDeviceMacAddress().toString())) {
                        owner.fail(address, epoch, "Android returned a different association. Nothing was connected."); return;
                    }
                    owner.complete(address, epoch, association.getId());
                }
                @Override public void onFailure(CharSequence ignored) { owner.fail(address, epoch, "Companion setup failed. No automatic retry."); }
            };
        }
    }
    @android.annotation.TargetApi(36)
    private static final class Api36 {
        static void observe(CompanionDeviceManager manager, int id, boolean start) {
            android.companion.ObservingDevicePresenceRequest request = new android.companion.ObservingDevicePresenceRequest.Builder()
                    .setAssociationId(id).build();
            if (start) manager.startObservingDevicePresence(request); else manager.stopObservingDevicePresence(request);
        }
    }
}

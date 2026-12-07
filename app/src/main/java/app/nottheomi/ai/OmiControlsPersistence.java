package app.nottheomi.ai;

import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.UUID;

/** Opted-in standby intent, never capture intent. All methods are non-starting.
 * Consent and the armed address/session are separate; enabling while disconnected
 * is not a Connect. The UI must disarm BEFORE changing/forgetting its selection.
 */
public final class OmiControlsPersistence {
    private static final String ENABLED = "restore_controls_enabled";
    private static final String ADDRESS = "restore_controls_address";
    private static final String EPOCH = "restore_controls_epoch";
    private static final String EXTRA_EPOCH = "controls_restore_epoch";
    private static final String INHIBIT_FILE = "omi-controls-restoration-inhibited";
    // SharedPreferences updates memory even when commit() fails. Never consume
    // that speculative memory as persisted consent, even on a subsequent read.
    private static boolean persistenceFault;

    private OmiControlsPersistence() { }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("omi", Context.MODE_PRIVATE);
    }

    private static File inhibitor(Context context) throws IOException {
        File directory = context.getNoBackupFilesDir();
        if (directory == null || (!directory.isDirectory() && !directory.mkdirs()))
            throw new IOException("Restoration state unavailable");
        return new File(directory, INHIBIT_FILE);
    }

    public static synchronized boolean isEnabled(Context context) {
        try { return !persistenceFault && !inhibitor(context).exists() && prefs(context).getBoolean(ENABLED, false); }
        catch (RuntimeException | IOException failure) { return false; }
    }

    /** Save consent synchronously and invalidate all old restore intents.
     * A false return is NOT a persisted preference. Restoration is inhibited.
     * After success, the UI may call synchronizeControlsRestoration(context).
     */
    public static synchronized boolean setEnabled(Context context, boolean enabled) {
        return save(context, enabled, "");
    }

    /** Invalidate synchronously before Disconnect, selection change or Forget.
     * False means disk persistence failed; the process and inhibitor fail closed.
     */
    public static synchronized boolean disarm(Context context) {
        return save(context, isEnabled(context), "");
    }

    /** Only the service's explicit Connect/settings synchronization may arm. */
    static synchronized boolean arm(Context context, String address) {
        if (!isEnabled(context)) return false;
        try {
            if (!BluetoothAdapter.checkBluetoothAddress(address)
                    || !address.equals(prefs(context).getString("address", ""))) {
                disarm(context); return false;
            }
            if (eligible(context) && address.equals(prefs(context).getString(ADDRESS, ""))) return true;
            return save(context, true, address);
        } catch (RuntimeException failure) { disarm(context); return false; }
    }

    public static synchronized boolean shouldRestore(Context context) {
        return eligible(context);
    }

    /** Token bound to one selected address AND one explicit controls session. */
    public static synchronized Intent restoreIntent(Context context) {
        if (!eligible(context)) return null;
        try {
            SharedPreferences preferences = prefs(context);
            return new Intent(context, OmiCaptureService.class)
                    .setAction(OmiCaptureService.ACTION_RESTORE_CONTROLS)
                    .putExtra("address", preferences.getString(ADDRESS, ""))
                    .putExtra(EXTRA_EPOCH, preferences.getString(EPOCH, ""));
        } catch (RuntimeException failure) { return null; }
    }

    /** Revalidate on delivery, not just when a companion callback builds it. */
    static synchronized boolean accepts(Context context, Intent intent) {
        if (intent == null || !OmiCaptureService.ACTION_RESTORE_CONTROLS.equals(intent.getAction())
                || !eligible(context)) return false;
        try {
            SharedPreferences preferences = prefs(context);
            return preferences.getString(ADDRESS, "").equals(intent.getStringExtra("address"))
                    && preferences.getString(EPOCH, "").equals(intent.getStringExtra(EXTRA_EPOCH));
        } catch (RuntimeException failure) { return false; }
    }

    private static boolean eligible(Context context) {
        if (!isEnabled(context)) return false;
        try {
            SharedPreferences preferences = prefs(context);
            String address = preferences.getString(ADDRESS, "");
            String epoch = preferences.getString(EPOCH, "");
            if (!BluetoothAdapter.checkBluetoothAddress(address) || epoch.isEmpty()) return false;
            if (!address.equals(preferences.getString("address", ""))) {
                // Seeing a mismatch permanently retires this session, including
                // A -> B -> A. UI disarms before mutation even if nobody reads B.
                disarm(context); return false;
            }
            return true;
        } catch (RuntimeException failure) { return false; }
    }

    private static boolean save(Context context, boolean enabled, String address) {
        persistenceFault = true;
        File inhibitor = null;
        try {
            // Retain this independent, no-backup inhibitor until commit succeeds.
            // Thus a failed SharedPreferences commit cannot resurrect the previous
            // armed disk session after process death. This is not power-loss proof.
            inhibitor = inhibitor(context);
            try (FileOutputStream output = new FileOutputStream(inhibitor)) {
                output.write(1); output.getFD().sync();
            }
            if (!prefs(context).edit().putBoolean(ENABLED, enabled)
                    .putString(ADDRESS, address).putString(EPOCH, UUID.randomUUID().toString()).commit()) return false;
            if (!inhibitor.delete()) return false;
            persistenceFault = false;
            return true;
        } catch (RuntimeException | IOException failure) {
            // If even the inhibitor could not be written, attempt durable consent
            // revocation independently. Never report successful persistence here.
            try { prefs(context).edit().putBoolean(ENABLED, false).putString(ADDRESS, "")
                    .putString(EPOCH, UUID.randomUUID().toString()).commit(); }
            catch (RuntimeException ignored) { /* process remains inhibited */ }
            return false;
        }
    }
}

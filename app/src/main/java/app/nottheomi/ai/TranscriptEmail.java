package app.nottheomi.ai;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.DialogFragment;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Explicit, user-controlled email composition. This app never sends email itself. */
@SuppressWarnings("deprecation")
public final class TranscriptEmail {
    private static final String CHOOSER_TAG = "transcript-email-chooser";
    private static final String NO_CLIENT = "No email app that accepts text attachments is installed. "
            + "Install an email app or use Export text.";
    private static final String FAILED = "Could not open the transcript attachment. "
            + "Check that the recording still exists, then retry Email transcript.";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor PREPARE = new ThreadPoolExecutor(0, 1, 15,
            TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
        Thread thread = new Thread(r, "transcript-email-prepare");
        thread.setDaemon(true);
        return thread;
    });

    private TranscriptEmail() { }

    /** Call on the UI thread only AFTER the user confirms disclosure to their selected email app.
     * Default/current transcript: open(activity, id, title, false).
     * Explicit manually labeled copy: open(activity, id, title, true).
     * A worker seals Recordings.exportText/exportLabeledText into an encrypted immutable snapshot,
     * never an Intent body or plaintext file. The email app receives authenticated bounded chunks.
     * The user chooses recipients and presses Send in the email app.
     * Tokens allow repeated client reads for 15 minutes; process death invalidates them. Activity
     * rotation preserves an already displayed chooser and never revokes a launched draft's grant.
     * No caller lifecycle callback or onActivityResult handler is required. Errors are shown here.
     */
    public static void open(Activity activity, String id, String title, boolean labeled) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("Email transcript must open on the UI thread.");
        }
        if (id == null || id.isEmpty()) throw new IllegalArgumentException("A recording is required.");
        if (!canShow(activity)) return;
        if (activity.getFragmentManager().findFragmentByTag(CHOOSER_TAG) != null) return;
        final WeakReference<Activity> owner = new WeakReference<>(activity);
        final Context context = activity.getApplicationContext();
        final String subject = subject(title, labeled);
        try {
            PREPARE.execute(() -> {
                Uri uri = null;
                String error = FAILED;
                try {
                    if (emailActivities(context.getPackageManager()).isEmpty()) {
                        error = NO_CLIENT;
                    } else {
                        Recordings store = Recordings.get(context);
                        // Preparation seals the selected authenticated export on this worker.
                        // Explicit labeled mode fails rather than substituting current text.
                        uri = TranscriptShareProvider.issue(context, store, id, labeled,
                                TranscriptShareProvider.LIFETIME_MILLIS);
                    }
                } catch (Exception unavailable) { /* Show a fixed message, never private error detail. */ }
                final Uri attachment = uri;
                final String message = error;
                MAIN.post(() -> {
                    Activity current = owner.get();
                    if (!canShow(current)) {
                        if (attachment != null) TranscriptShareProvider.revoke(attachment);
                        return;
                    }
                    if (attachment == null) { toast(current, message); return; }
                    if (current.getFragmentManager().findFragmentByTag(CHOOSER_TAG) != null) {
                        TranscriptShareProvider.revoke(attachment);
                        return;
                    }
                    EmailChooser chooser = new EmailChooser();
                    Bundle args = new Bundle();
                    args.putString("uri", attachment.toString());
                    args.putString("subject", subject);
                    chooser.setArguments(args);
                    try { chooser.show(current.getFragmentManager(), CHOOSER_TAG); }
                    catch (RuntimeException unavailable) {
                        TranscriptShareProvider.revoke(attachment);
                        toast(current, FAILED);
                    }
                });
            });
        } catch (RuntimeException busy) {
            toast(activity, "An email attachment is being prepared. Please retry in a moment.");
        }
    }

    private static boolean canShow(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed()
                && !activity.getFragmentManager().isStateSaved();
    }

    /** App-owned chooser avoids generic sharing targets and Android's small INITIAL_INTENTS cap.
     * A DialogFragment restores across rotation. Process restoration sees an expired in-memory
     * token and asks the user to reopen, rather than granting access to an unrelated recording.
     */
    public static final class EmailChooser extends DialogFragment {
        public EmailChooser() { }

        private Uri attachment() {
            String uri = getArguments() == null ? null : getArguments().getString("uri");
            return uri == null ? null : Uri.parse(uri);
        }

        @Override public Dialog onCreateDialog(Bundle state) {
            Activity activity = getActivity();
            Uri uri = attachment();
            AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle("Choose email app");
            if (!TranscriptShareProvider.available(uri)) {
                return dialog.setMessage("This attachment expired. Reopen Email transcript to try again.")
                        .setPositiveButton("OK", null).create();
            }
            final List<ResolveInfo> choices = emailActivities(activity.getPackageManager());
            if (choices.isEmpty()) {
                TranscriptShareProvider.revoke(uri);
                return dialog.setMessage(NO_CLIENT).setPositiveButton("OK", null).create();
            }
            CharSequence[] labels = new CharSequence[choices.size()];
            for (int i = 0; i < labels.length; i++) {
                ResolveInfo choice = choices.get(i);
                labels[i] = choice.loadLabel(activity.getPackageManager()) + " ("
                        + choice.activityInfo.packageName + ")";
            }
            return dialog.setItems(labels, (ignored, index) -> {
                if (!TranscriptShareProvider.available(uri)) {
                    toast(activity, "Attachment expired. Reopen Email transcript.");
                    return;
                }
                ActivityInfo selected = choices.get(index).activityInfo;
                try {
                    activity.startActivity(attachmentIntent(new ComponentName(selected.packageName,
                            selected.name), uri, getArguments().getString("subject")));
                    // Only this selected component receives a temporary read grant from Android.
                    // Do not grant URI access to every discovered email app before selection.
                } catch (RuntimeException unavailable) {
                    TranscriptShareProvider.revoke(uri);
                    toast(activity, "The selected email app could not open. Retry Email transcript.");
                }
            }).setNegativeButton("Cancel", (ignored, which) -> TranscriptShareProvider.revoke(uri)).create();
        }

        @Override public void onCancel(DialogInterface dialog) {
            TranscriptShareProvider.revoke(attachment());
            super.onCancel(dialog);
        }
        // Deliberately no onDismiss/onDestroy revocation: rotation and opening the email app
        // both destroy UI while the receiving app still legitimately needs its attachment.
    }

    static List<ResolveInfo> emailActivities(PackageManager packages) {
        Set<String> emailPackages = new HashSet<>();
        Intent email = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"));
        for (ResolveInfo info : packages.queryIntentActivities(email, PackageManager.MATCH_DEFAULT_ONLY)) {
            if (usable(info.activityInfo)) emailPackages.add(info.activityInfo.packageName);
        }
        List<ResolveInfo> result = new ArrayList<>();
        Set<ComponentName> seen = new HashSet<>();
        for (String packageName : emailPackages) {
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(packageName);
            for (ResolveInfo info : packages.queryIntentActivities(send, PackageManager.MATCH_DEFAULT_ONLY)) {
                ActivityInfo target = info.activityInfo;
                if (usable(target) && packageName.equals(target.packageName)
                        && seen.add(new ComponentName(target.packageName, target.name))) result.add(info);
            }
        }
        result.sort((first, second) -> first.loadLabel(packages).toString()
                .compareToIgnoreCase(second.loadLabel(packages).toString()));
        return result;
    }

    private static boolean usable(ActivityInfo info) {
        return info != null && info.exported && info.enabled && info.applicationInfo != null
                && info.applicationInfo.enabled && (info.permission == null || info.permission.isEmpty());
    }

    static Intent attachmentIntent(ComponentName target, Uri uri, String subject) {
        Intent send = new Intent(Intent.ACTION_SEND).setComponent(target).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, subject)
                .putExtra(Intent.EXTRA_TEXT, "Transcript attached.")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(new ClipData("Transcript attachment", new String[]{"text/plain"},
                new ClipData.Item(uri)));
        return send;
    }

    private static String subject(String title, boolean labeled) {
        StringBuilder safe = new StringBuilder();
        if (title != null) {
            for (int offset = 0; offset < title.length() && safe.length() < 120;) {
                int codePoint = title.codePointAt(offset);
                offset += Character.charCount(codePoint);
                if (!Character.isISOControl(codePoint) && Character.getType(codePoint) != Character.FORMAT) {
                    safe.appendCodePoint(codePoint);
                }
            }
        }
        return (safe.toString().trim().isEmpty() ? "Recording" : safe.toString().trim())
                + (labeled ? " — speaker-labeled transcript" : " — transcript");
    }

    private static void toast(Context context, String message) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }
}

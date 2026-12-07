package app.nottheomi.ai;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.List;

/** Android-scheduled, local-only saved-audio work. Never starts microphone or Bluetooth. */
public final class RefinementJobService extends JobService {
    static final int JOB_ID = 41008;
    private static final long PASS_MS = 7 * 60 * 1000L;
    private static final Object LOCK = new Object();
    private static Work owner;
    public static volatile String state = "Whisper runs after saving, while capture is idle";
    public static volatile long revision;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Work current;

    /** Safe on a service/main thread; no native close, model loading or archive reads. */
    public static void pauseForCapture() {
        synchronized (LOCK) {
            if (owner != null) owner.cancel();
        }
    }

    /** A pending manifest may outlive a failed scheduler/model startup. An explicit
     * Library retry can reschedule it without resetting any encrypted checkpoint.
     * This is only UI eligibility; schedule/onStartJob still enforce ownership.
     */
    public static boolean canRetryPending() {
        synchronized (LOCK) { return owner == null && !capturing(); }
    }

    /** Queue is in encrypted SQLite; scheduler requests may be safely repeated. */
    public static void schedule(Context context) {
        synchronized (LOCK) {
            if (owner != null) { owner.rescheduleRequested = true; return; }
            try {
                JobScheduler scheduler = context.getSystemService(JobScheduler.class);
                if (capturing()) return;
                if (scheduler == null) {
                    setState("Whisper scheduling unavailable · retry in Library; drafts kept");
                    return;
                }
                int result = scheduler.schedule(new JobInfo.Builder(JOB_ID,
                        new ComponentName(context, RefinementJobService.class))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                        .setRequiresStorageNotLow(true)
                        .setMinimumLatency(1000L)
                        .setBackoffCriteria(30000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                        .build());
                if (result != JobScheduler.RESULT_SUCCESS)
                    setState("Whisper scheduling unavailable · retry in Library; drafts kept");
            } catch (RuntimeException unavailable) {
                setState("Whisper scheduling unavailable · retry in Library; drafts kept");
            }
        }
    }

    private static void setState(String value) { state = value; revision++; }
    private static boolean capturing() { return CaptureService.active || OmiCaptureService.active || OmiStorageSession.busy(); }

    @Override public boolean onStartJob(JobParameters parameters) {
        synchronized (LOCK) {
            if (owner != null) {
                // A cancelled older native owner must exit before another model can start.
                owner.rescheduleRequested = true;
                main.post(() -> jobFinished(parameters, true));
                return true;
            }
            Work work = new Work(parameters);
            owner = current = work;
            work.thread = new Thread(() -> runWork(work), "saved-whisper-refinement");
            work.thread.start();
            main.post(work.monitor);
            return true;
        }
    }

    @Override public boolean onStopJob(JobParameters parameters) {
        synchronized (LOCK) {
            // Binder unmarshals a new JobParameters for stop; object identity is not stable.
            if (current != null && current.parameters.getJobId() == parameters.getJobId()) {
                current.platformStopped = true;
                current.cancel();
            }
        }
        // Android will reschedule. Checkpoints/drafts survive even abrupt process death.
        return true;
    }

    @Override public void onDestroy() {
        synchronized (LOCK) {
            if (current != null) { current.platformStopped = true; current.cancel(); }
        }
        super.onDestroy();
    }

    private void runWork(Work work) {
        boolean retry = false;
        boolean failureStatusUnsaved = false;
        String passFailure = null;
        String preparationStage = "private library access";
        try {
            if (work.shouldPause()) { retry = true; return; }
            Recordings store = Recordings.get(this);
            List<Recordings.Refinement> pending = store.pendingRefinements();
            List<SpeakerStore.State> speakerJobs = store.pendingSpeakers();
            if (pending.isEmpty() && speakerJobs.isEmpty()) { setState("Saved transcripts and speakers up to date"); return; }
            boolean needsWhisper = !pending.isEmpty();
            for (SpeakerStore.State job : speakerJobs) needsWhisper |= job.needsTiming();
            if (needsWhisper) {
                setState("Preparing Whisper for saved recordings");
                preparationStage = "model preparation";
                String path = ModelInstaller.prepare(this, work::shouldPause).getAbsolutePath();
                if (work.shouldPause()) { retry = true; return; }
                preparationStage = "native model initialization";
                work.model = new WhisperModel(path);
                if (work.shouldPause()) { work.cancel(); retry = true; return; }
            }
            preparationStage = "saved recording access";
            for (Recordings.Refinement entry : pending) {
                if (work.shouldPause()) { retry = true; break; }
                try {
                    Recordings.Refinement fresh = store.refinement(entry.id);
                    if (fresh == null || !"pending".equals(fresh.state)) continue;
                    setState("Refining saved transcript · live draft and audio available");
                    refine(store, fresh, work.model, work::shouldPause);
                    Recordings.Refinement result = store.refinement(entry.id);
                    if (result != null && "failed".equals(result.state)) {
                        // Storage deliberately keeps the draft when every decoded batch
                        // is blank. That is not evidence of a native engine exception.
                        passFailure = "Whisper found no usable speech in a recording · draft and audio kept; retry in Library";
                    }
                    revision++;
                } catch (Exception | LinkageError failure) {
                    if (work.shouldPause() || failure instanceof RefinementEngine.Paused) {
                        retry = true;
                        break;
                    }
                    // A failed item is not retried forever. The user can explicitly retry.
                    passFailure = "Whisper refinement failed · live draft and audio kept; retry in Library";
                    try { store.failRefinement(entry.id); }
                    catch (Exception missingOrDamaged) {
                        // Do not loop over a still-pending item when even its small
                        // failure update cannot be committed (for example low storage).
                        failureStatusUnsaved = true;
                        passFailure = "Whisper failed and its status could not be saved · originals kept; retry in Library";
                    }
                    setState(passFailure);
                }
            }
            // Existing recordings get a separate timed derivative. No plain/manual overwrite.
            preparationStage = "saved speech timing";
            for (SpeakerStore.State job : store.pendingSpeakers()) {
                if (work.shouldPause()) { retry = true; break; }
                if (!job.needsTiming()) continue;
                try {
                    setState("Timing saved speech for automatic speakers");
                    if (work.model == null) throw new IllegalStateException("Timing model unavailable");
                    SpeakerEngine.time(store, job, work.model, work::shouldPause);
                } catch (Exception | LinkageError failure) {
                    if (work.shouldPause() || failure instanceof RefinementEngine.Paused) { retry = true; break; }
                    store.failSpeakers(job.id);
                    passFailure = "Automatic speakers failed during timing · originals kept; retry in Library";
                }
            }
            // Do not hold Whisper and sherpa simultaneously. The worker retains ownership
            // until a bounded native call returns, even after capture has requested a pause.
            if (work.model != null) { work.model.close(); work.model = null; }
            if (!work.shouldPause()) {
                preparationStage = "automatic speaker model";
                List<SpeakerStore.State> ready = store.pendingSpeakers();
                ready.removeIf(SpeakerStore.State::needsTiming);
                if (!ready.isEmpty()) {
                    setState("Finding recording-local speakers offline");
                    try (DiarizationModel diarizer = new DiarizationModel(this, work::shouldPause)) {
                        for (SpeakerStore.State job : ready) {
                            if (work.shouldPause()) { retry = true; break; }
                            try { SpeakerEngine.run(store, job, diarizer, work::shouldPause); revision++; }
                            catch (Exception | LinkageError failure) {
                                if (work.shouldPause() || failure instanceof RefinementEngine.Paused) { retry = true; break; }
                                store.failSpeakers(job.id);
                                passFailure = "Automatic speakers failed · originals kept; retry in Library";
                            }
                        }
                    }
                }
            }
            if (!work.shouldPause() && !failureStatusUnsaved &&
                    (!store.pendingRefinements().isEmpty() || !store.pendingSpeakers().isEmpty())) retry = true;
            if (!retry && !work.shouldPause())
                setState(passFailure != null ? passFailure
                        : "Whisper pass finished · check each recording's transcript status");
        } catch (Exception | LinkageError failure) {
            if (work.shouldPause()) retry = true;
            // Only fixed phase labels reach UI: exception messages can contain paths
            // or private data. Pending work remains available for explicit retry.
            else setState("Whisper unavailable during " + preparationStage
                    + " · drafts and audio kept; retry in Library");
        } finally {
            // Native context belongs exclusively to this worker. Cancellation never frees it.
            if (work.model != null) {
                try { work.model.close(); } catch (RuntimeException | LinkageError ignored) { }
                work.model = null;
            }
            main.removeCallbacks(work.monitor);
            final boolean reschedule = retry;
            main.post(() -> {
                synchronized (LOCK) {
                    if (owner != work) return;
                    owner = null;
                    if (current == work) current = null;
                    // Retry-button eligibility changes only when native ownership is
                    // released. A prior error-status revision can reach UI sooner.
                    revision++;
                    boolean paused = work.shouldPause();
                    if (paused) setState("Whisper paused · queued until capture is idle");
                    if (!work.platformStopped)
                        jobFinished(work.parameters, reschedule || work.rescheduleRequested || paused);
                }
            });
        }
    }

    static void refine(Recordings store, Recordings.Refinement entry, WhisperModel model,
                       java.util.function.BooleanSupplier cancelled) throws Exception {
        RefinementEngine.runTimed(entry.totalBytes, entry.offsetBytes,
                consumer -> store.forEachPcm(entry.id, consumer::accept), model::transcribeTimed,
                new RefinementEngine.TimedSink() {
                    public void commit(long before, long after, TimedTranscript text) throws Exception {
                        store.commitTimedRefinementBatch(entry.id, before, after, text);
                        revision++;
                    }
                    public void complete() throws Exception { store.completeRefinement(entry.id); }
                }, cancelled);
    }

    private final class Work {
        final JobParameters parameters;
        final long deadline = SystemClock.elapsedRealtime() + PASS_MS;
        volatile boolean cancelled, platformStopped, rescheduleRequested;
        volatile WhisperModel model;
        Thread thread;
        Work(JobParameters parameters) { this.parameters = parameters; }
        boolean shouldPause() {
            return cancelled || capturing() || SystemClock.elapsedRealtime() >= deadline;
        }
        void cancel() {
            cancelled = true;
            WhisperModel nativeOwner = model;
            if (nativeOwner != null) nativeOwner.cancel();
        }
        final Runnable monitor = new Runnable() {
            @Override public void run() {
                if (shouldPause()) cancel();
                if (thread != null && thread.isAlive()) main.postDelayed(this, 100L);
            }
        };
    }
}

#!/usr/bin/env python3
"""Production JobService lifecycle tests with controlled Android/store/native doubles."""
from pathlib import Path
import argparse
import hashlib
import json
import re
import subprocess
import tempfile
from datetime import datetime, timezone

ROOT = Path(__file__).resolve().parents[2]
STUBS = {
    'android/content/Context.java': '''package android.content;
public class Context { public <T> T getSystemService(Class<T> type) { return type.cast(android.app.job.JobScheduler.INSTANCE); } }''',
    'android/content/ComponentName.java': '''package android.content;
public class ComponentName { public ComponentName(Context c, Class<?> type) {} }''',
    'android/os/Looper.java': '''package android.os; public class Looper { public static Looper getMainLooper(){return new Looper();} }''',
    'android/os/Handler.java': '''package android.os;
public class Handler {
 public static final java.util.Queue<Runnable> QUEUE = new java.util.concurrent.ConcurrentLinkedQueue<>();
 public Handler(Looper l){} public boolean post(Runnable r){QUEUE.add(r);return true;}
 public boolean postDelayed(Runnable r,long delay){return true;}
 public void removeCallbacks(Runnable r){QUEUE.remove(r);}
 public static void drain(){Runnable r; while((r=QUEUE.poll())!=null)r.run();}
}''',
    'android/os/SystemClock.java': '''package android.os; public class SystemClock { public static long elapsedRealtime(){return System.nanoTime()/1000000;} }''',
    'android/app/job/JobParameters.java': '''package android.app.job; public class JobParameters {
 private final int id; public JobParameters(int n){id=n;} public int getJobId(){return id;} }''',
    'android/app/job/JobInfo.java': '''package android.app.job; public class JobInfo {
 public static final int NETWORK_TYPE_NONE=0,BACKOFF_POLICY_EXPONENTIAL=1;
 public static class Builder { public Builder(int id,android.content.ComponentName c){}
 public Builder setRequiredNetworkType(int n){return this;} public Builder setRequiresStorageNotLow(boolean b){return this;}
 public Builder setMinimumLatency(long n){return this;} public Builder setBackoffCriteria(long n,int p){return this;}
 public JobInfo build(){return new JobInfo();} }
}''',
    'android/app/job/JobScheduler.java': '''package android.app.job; public class JobScheduler {
 public static final JobScheduler INSTANCE=new JobScheduler(); public static final int RESULT_SUCCESS=1;
 public int schedules; public int schedule(JobInfo i){schedules++;return RESULT_SUCCESS;} }''',
    'android/app/job/JobService.java': '''package android.app.job; public class JobService extends android.content.Context {
 public final java.util.List<JobParameters> finished = new java.util.ArrayList<>();
 public final java.util.List<Boolean> retry = new java.util.ArrayList<>();
 public boolean onStartJob(JobParameters p){return false;} public boolean onStopJob(JobParameters p){return false;}
 public void onDestroy(){} public void jobFinished(JobParameters p,boolean r){finished.add(p);retry.add(r);}
}''',
    'app/nottheomi/ai/CaptureService.java': '''package app.nottheomi.ai; public class CaptureService { public static volatile boolean active; }''',
    'app/nottheomi/ai/OmiCaptureService.java': '''package app.nottheomi.ai; public class OmiCaptureService { public static volatile boolean active; }''',
    # Explicit exclusion-boundary double; the coordinator is exercised separately.
    'app/nottheomi/ai/OmiStorageSession.java': '''package app.nottheomi.ai; public class OmiStorageSession {
 public static volatile boolean active; public static boolean busy(){return active;}
}''',
    'app/nottheomi/ai/ModelInstaller.java': '''package app.nottheomi.ai; public class ModelInstaller {
 public static java.io.File prepare(android.content.Context c,java.util.function.BooleanSupplier stop){return new java.io.File("fake-model");} }''',
    'app/nottheomi/ai/Recordings.java': '''package app.nottheomi.ai;
import java.util.*;
public class Recordings {
 static final Recordings INSTANCE=new Recordings(); static volatile int commits,completes,failures;
 static volatile int speakerQueries,speakerFailures; static String mode;
 static final SpeakerStore.State SPEAKER=new SpeakerStore.State("synthetic-speaker",2);
 static final Refinement ENTRY=new Refinement();
 public List<SpeakerStore.State> pendingSpeakers(){
  speakerQueries++;
  // Each call is a mutable query snapshot, like the production store. The new
  // untimed row appears only AFTER the timing loop has taken its snapshot.
  boolean visible=mode.equals("speaker-ready") || (mode.equals("late-untimed-speaker") && speakerQueries>=3);
  return visible && SPEAKER.status.equals("pending") ? new ArrayList<>(List.of(SPEAKER)) : new ArrayList<>();
 }
 public void failSpeakers(String id){if(!id.equals(SPEAKER.id))throw new AssertionError("unexpected speaker ID");speakerFailures++;SPEAKER.status="failed";}
 public static class Refinement { public String id="synthetic",state="pending"; public long totalBytes=2,offsetBytes=0; }
 interface Consumer{void accept(byte[] b)throws Exception;}
 public static Recordings get(android.content.Context c){return INSTANCE;}
 public List<Refinement> pendingRefinements(){return ENTRY.state.equals("pending")?List.of(ENTRY):List.of();}
 public Refinement refinement(String id){return ENTRY;}
 public void forEachPcm(String id,Consumer c)throws Exception{c.accept(new byte[]{1,0});}
 public void commitTimedRefinementBatch(String id,long before,long after,TimedTranscript text){
  if(before!=ENTRY.offsetBytes||after!=ENTRY.totalBytes||!text.text().equals("synthetic decoded")||text.segments.size()!=1||text.segments.get(0).endMs!=1)throw new AssertionError("invalid timed checkpoint");
  commits++;ENTRY.offsetBytes=after;
 }
 public void completeRefinement(String id){completes++;ENTRY.state="complete";}
 public void failRefinement(String id){failures++;ENTRY.state="failed";}
}''',
    'app/nottheomi/ai/WhisperModel.java': '''package app.nottheomi.ai;
import java.util.concurrent.*;
public class WhisperModel {
 static final CountDownLatch ENTERED=new CountDownLatch(1), RELEASE=new CountDownLatch(1), CLOSED=new CountDownLatch(1);
 static volatile int owners,maxOwners,opens,cancels; static volatile Thread inferenceThread,closeThread;
 public WhisperModel(String p){opens++;owners++;maxOwners=Math.max(owners,maxOwners);}
 public TimedTranscript transcribeTimed(short[] s)throws Exception{inferenceThread=Thread.currentThread();ENTERED.countDown();if(!RELEASE.await(5,TimeUnit.SECONDS))throw new AssertionError("test release timeout");return new TimedTranscript(java.util.List.of(new TimedTranscript.Segment(0,1,"synthetic decoded")));}
 public void cancel(){cancels++;}
 public void close(){closeThread=Thread.currentThread();owners--;CLOSED.countDown();}
}''',
    'app/nottheomi/ai/SpeakerStore.java': '''package app.nottheomi.ai;
final class SpeakerStore {
 static final class State {
  final String id;long totalBytes,timingOffset,offsetBytes;String status="pending";byte[] checkpoint=new byte[0];
  State(String id,long total){this.id=id;totalBytes=total;}
  boolean needsTiming(){return timingOffset<totalBytes;}
 }
}''',
    'app/nottheomi/ai/DiarizationModel.java': '''package app.nottheomi.ai;
final class DiarizationModel implements AutoCloseable {
 static volatile int opens,closes;static Thread openThread,closeThread;
 DiarizationModel(android.content.Context c,java.util.function.BooleanSupplier stop){
  if(WhisperModel.owners!=0||stop.getAsBoolean())throw new AssertionError("invalid diarization ownership");
  opens++;openThread=Thread.currentThread();
 }
 public void close(){closes++;closeThread=Thread.currentThread();}
}''',
    'app/nottheomi/ai/SpeakerEngine.java': '''package app.nottheomi.ai;
final class SpeakerEngine {
 static volatile int times,runs;static String lastRun;
 static void time(Recordings store,SpeakerStore.State job,WhisperModel model,java.util.function.BooleanSupplier stop){
  times++;throw new AssertionError("unexpected timing: no untimed row existed in the timing snapshot");
 }
 static void run(Recordings store,SpeakerStore.State job,DiarizationModel model,java.util.function.BooleanSupplier stop)throws Exception{
  runs++;lastRun=job.id;
  if(job.needsTiming())throw new java.io.IOException("synthetic missing timing");
  if(stop.getAsBoolean())throw new RefinementEngine.Paused();
  job.offsetBytes=job.totalBytes;job.status="complete";
 }
}'''
}
TEST = '''package app.nottheomi.ai;
import android.app.job.*; import android.os.Handler; import java.util.concurrent.TimeUnit;
public class RefinementJobHostTest {
 static int assertions; static void check(boolean value,String message){assertions++;if(!value)throw new AssertionError(message);}
 static void settled()throws Exception{long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(System.nanoTime()<deadline){Handler.drain();java.lang.reflect.Field f=RefinementJobService.class.getDeclaredField("owner");f.setAccessible(true);if(f.get(null)==null)return;Thread.sleep(5);}throw new AssertionError("worker did not exit");}
 public static void main(String[] args)throws Exception{
  String mode=args[0];Recordings.mode=mode;
  if(mode.equals("speaker-ready"))Recordings.SPEAKER.timingOffset=Recordings.SPEAKER.totalBytes;
  RefinementJobService service=new RefinementJobService();JobParameters start=new JobParameters(812);
  if(mode.equals("storage-active")){
   OmiStorageSession.active=true;
   check(!CaptureService.active&&!OmiCaptureService.active,"import exclusion independent of live capture");
   check(!RefinementJobService.canRetryPending(),"busy import disables pending retry");
   RefinementJobService.schedule(service);check(JobScheduler.INSTANCE.schedules==0,"busy import blocks scheduler dispatch");
   check(service.onStartJob(start),"already queued job still gets asynchronous lifecycle");
   // No sleeps: owner cannot be cleared until this harness drains main callbacks.
   java.lang.reflect.Field owner=RefinementJobService.class.getDeclaredField("owner");owner.setAccessible(true);
   Object work=owner.get(null);java.lang.reflect.Field thread=work.getClass().getDeclaredField("thread");thread.setAccessible(true);
   Thread worker=(Thread)thread.get(work);worker.join(3000);check(!worker.isAlive(),"busy import job worker exits without native work");
   Handler.drain();check(owner.get(null)==null,"busy import job releases exact worker owner");
   check(WhisperModel.opens==0&&Recordings.commits==0&&Recordings.completes==0&&Recordings.failures==0,"busy import performs no model/store work");
   check(service.finished.size()==1&&service.finished.get(0)==start&&service.retry.get(0),"busy import keeps pending job retryable");
   check(!RefinementJobService.canRetryPending(),"native owner exit cannot override import exclusion");
   OmiStorageSession.active=false;check(RefinementJobService.canRetryPending(),"completed import restores retry eligibility");
   RefinementJobService.schedule(service);check(JobScheduler.INSTANCE.schedules==1,"completed import permits exactly one scheduler dispatch");
  }
  else if(mode.equals("capture-active")){CaptureService.active=true;check(service.onStartJob(start),"async start");settled();check(WhisperModel.opens==0,"capture blocks model loading");check(Recordings.commits==0,"no capture-time commit");check(service.finished.size()==1&&service.retry.get(0),"idle retry");}
  else {
   check(service.onStartJob(start),"async start");check(WhisperModel.ENTERED.await(5,TimeUnit.SECONDS),"real worker entered double");
   check(!RefinementJobService.canRetryPending(),"pending retry stays hidden while native owner is active");
   if(mode.equals("stop")){
    JobParameters stop=new JobParameters(812);check(start!=stop,"distinct Binder objects");check(service.onStopJob(stop),"reschedule requested");check(WhisperModel.cancels>0,"same job ID cancelled immediately");
    service.onStartJob(new JobParameters(812));Handler.drain();check(WhisperModel.opens==1&&WhisperModel.owners==1,"blocked older worker retains sole native ownership");check(!service.finished.contains(start),"stopped job not finished early");
   } else if(mode.equals("different-job")) {service.onStopJob(new JobParameters(999));check(WhisperModel.cancels==0,"different job not cancelled");}
   else if(mode.equals("destroy")){service.onDestroy();check(WhisperModel.cancels>0,"destroy cancels without freeing");check(WhisperModel.owners==1,"destroy retains native owner");}
   else if(mode.equals("capture-preempt")){CaptureService.active=true;RefinementJobService.pauseForCapture();check(WhisperModel.cancels>0,"capture preempts immediately");check(WhisperModel.owners==1,"capture cancellation never frees worker");}
   else if(!mode.equals("success")&&!mode.equals("late-untimed-speaker")&&!mode.equals("speaker-ready"))throw new IllegalArgumentException(mode);
   WhisperModel.RELEASE.countDown();check(WhisperModel.CLOSED.await(5,TimeUnit.SECONDS),"worker closes native model");settled();
   check(WhisperModel.maxOwners==1&&WhisperModel.owners==0,"serialized native ownership");check(WhisperModel.inferenceThread==WhisperModel.closeThread,"inference thread owns close");
   boolean cancelled=mode.equals("stop")||mode.equals("destroy")||mode.equals("capture-preempt");
   check(Recordings.commits==(cancelled?0:1),"cancelled inference never publishes checkpoint");check(Recordings.completes==(cancelled?0:1),"cancelled inference never completes");check(Recordings.failures==0,"cancellation is not durable failure");
   if(mode.equals("stop")||mode.equals("destroy"))check(!service.finished.contains(start),"no jobFinished after platform stop");
   else {check(service.finished.contains(start),"live job finishes");
    if(!mode.equals("late-untimed-speaker"))check(service.retry.get(service.finished.indexOf(start))==mode.equals("capture-preempt"),"correct retry disposition");}
  }
  if(mode.equals("late-untimed-speaker")){
   check(Recordings.speakerQueries>=4,"post-timing query and final pending check executed");
   check(DiarizationModel.opens==0&&SpeakerEngine.runs==0&&Recordings.speakerFailures==0&&Recordings.SPEAKER.status.equals("pending")&&service.retry.get(service.finished.indexOf(start)),
    "new untimed job must remain pending for retry without diarizer/run/failure: opens="+DiarizationModel.opens+" runs="+SpeakerEngine.runs+" failures="+Recordings.speakerFailures+" status="+Recordings.SPEAKER.status+" retry="+service.retry);
   check(Recordings.SPEAKER.needsTiming()&&Recordings.SPEAKER.offsetBytes==0,"untimed checkpoint preserved");
   check(Recordings.INSTANCE.pendingSpeakers().size()==1,"filter changes snapshot, not durable pending job");
  } else if(mode.equals("speaker-ready")){
   check(DiarizationModel.opens==1&&DiarizationModel.closes==1,"ready job uses and closes diarizer");
   check(SpeakerEngine.runs==1&&Recordings.SPEAKER.id.equals(SpeakerEngine.lastRun),"ready job reaches speaker engine exactly once");
   check(Recordings.SPEAKER.status.equals("complete")&&Recordings.speakerFailures==0,"ready job completes without failure");
   check(DiarizationModel.openThread==WhisperModel.closeThread&&DiarizationModel.closeThread==WhisperModel.closeThread,"same worker owns sequential models");
  } else check(DiarizationModel.opens==0&&SpeakerEngine.runs==0&&Recordings.speakerFailures==0,"no phantom speaker work");
  check(SpeakerEngine.times==0,"no untimed row in earlier timing snapshot");
  System.out.println("RefinementJobHostTest PASS "+mode+": "+assertions+" assertions; production service with controlled doubles");
 }
}'''
PRODUCTION = ('RefinementJobService.java', 'RefinementEngine.java', 'TimedTranscript.java')
INTERFACES = ('SpeakerEngine.java', 'SpeakerStore.java', 'DiarizationModel.java',
              'WhisperModel.java', 'Recordings.java')
SCENARIOS = ('stop', 'different-job', 'destroy', 'capture-preempt', 'capture-active',
             'success', 'speaker-ready', 'late-untimed-speaker', 'storage-active')
FILTER = 'ready.removeIf(SpeakerStore.State::needsTiming);'
REGRESSION = 'new untimed job must remain pending for retry without diarizer/run/failure'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--receipt', type=Path, help='JSON evidence path outside the repository')
    args = parser.parse_args()
    if args.receipt and args.receipt.resolve().is_relative_to(ROOT):
        parser.error('receipt must be outside the repository')
    receipt_path = args.receipt or Path(tempfile.mkdtemp(prefix='nottheomi-job-receipt-'))/'receipt.json'
    source_dir = ROOT/'app/src/main/java/app/nottheomi/ai'
    bound = [source_dir/name for name in (*PRODUCTION, *INTERFACES)] + [Path(__file__).resolve()]
    snapshots = {path: path.read_bytes() for path in bound}
    hashes = {str(path.relative_to(ROOT)): hashlib.sha256(data).hexdigest()
              for path, data in snapshots.items()}
    receipt = {'scope': 'host-only; Android/store/Whisper/diarizer/SpeakerEngine doubles; not device/native acceptance',
               'created_utc': datetime.now(timezone.utc).isoformat(), 'root': str(ROOT),
               'source_sha256': hashes, 'unchanged_production_classes': list(PRODUCTION),
               'interface_reference_only': list(INTERFACES), 'doubles': sorted(STUBS),
               'commands': [], 'scenarios': [], 'status': 'failed'}

    def command(argv):
        result = subprocess.run(list(map(str, argv)), capture_output=True, text=True, timeout=30)
        receipt['commands'].append({'argv': list(map(str, argv)), 'returncode': result.returncode,
                                    'stdout': result.stdout, 'stderr': result.stderr})
        return result

    def compile_sources(work, mutation=False):
        sources = []
        texts = {**STUBS, 'app/nottheomi/ai/RefinementJobHostTest.java': TEST}
        for name in PRODUCTION:
            text = snapshots[source_dir/name].decode()
            if mutation and name == 'RefinementJobService.java':
                if text.count(FILTER) != 1:
                    raise AssertionError('expected exactly one production readiness filter')
                text = text.replace(FILTER, '// readiness filter removed in disposable mutation only')
                receipt['mutation_source_sha256'] = hashlib.sha256(text.encode()).hexdigest()
            texts['app/nottheomi/ai/'+name] = text
        for name, text in texts.items():
            path = work/name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text)
            sources.append(path)
        result = command(['javac', '--release', '17', '-d', work, *sources])
        if result.returncode:
            raise AssertionError('host compilation failed: '+result.stderr)

    try:
        with tempfile.TemporaryDirectory(prefix='nottheomi-hybrid-job-') as directory:
            work = Path(directory)
            clean = work/'clean'
            compile_sources(clean)
            for case in SCENARIOS:
                result = command(['java', '-cp', clean, 'app.nottheomi.ai.RefinementJobHostTest', case])
                if result.returncode:
                    raise AssertionError(case+' failed: '+result.stdout+result.stderr)
                match = re.fullmatch(r'RefinementJobHostTest PASS '+re.escape(case)+r': (\d+) assertions; production service with controlled doubles\n', result.stdout)
                if match is None or result.stderr:
                    raise AssertionError('missing clean result or unexpected worker error: '+result.stdout+result.stderr)
                receipt['scenarios'].append({'name': case, 'assertions': int(match[1]), 'status': 'passed'})
                print(result.stdout, end='')
            mutant = work/'without-readiness-filter'
            compile_sources(mutant, mutation=True)
            result = command(['java', '-cp', mutant, 'app.nottheomi.ai.RefinementJobHostTest', 'late-untimed-speaker'])
            expected = 'java.lang.AssertionError: '+REGRESSION
            if result.returncode == 0 or expected not in result.stderr:
                raise AssertionError('readiness-filter mutation was not rejected at intended invariant: '+result.stdout+result.stderr)
            receipt['mutation'] = {'status': 'rejected', 'removed': FILTER, 'expected_assertion': expected,
                                   'returncode': result.returncode, 'stderr': result.stderr}
            print('Readiness-filter mutation rejected at intended pending/retry invariant.')
        receipt['assertions'] = sum(item['assertions'] for item in receipt['scenarios'])
        receipt['scenario_count'] = len(receipt['scenarios'])
        receipt['status'] = 'passed'
    except Exception as failure:
        receipt['failure'] = str(failure)
        raise
    finally:
        receipt['source_unchanged'] = all(path.read_bytes() == data for path, data in snapshots.items())
        if not receipt['source_unchanged']:
            receipt['status'] = 'failed'
            receipt['failure'] = 'bound sources changed during verification'
        receipt_path.parent.mkdir(parents=True, exist_ok=True)
        receipt_path.write_text(json.dumps(receipt, indent=2)+'\n')
        print('Source-bound receipt: '+str(receipt_path))
    if receipt['status'] != 'passed':
        raise AssertionError(receipt.get('failure', 'verification failed'))
    print(f"JobService lifecycle PASS: {receipt['scenario_count']} scenarios, {receipt['assertions']} assertions, 1 rejected mutation; host-only, not Android/native acceptance.")


if __name__ == '__main__':
    main()

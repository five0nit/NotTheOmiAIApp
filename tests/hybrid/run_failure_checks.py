#!/usr/bin/env python3
"""Synthetic failure regressions against the real JobService; no Android/device/model.

Reuse lifecycle doubles without running their harness. Generated files live only in
TMPDIR; exception text contains a sentinel which must never enter user status.
"""
import ast
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
tree = ast.parse((Path(__file__).with_name('run_job_checks.py')).read_text())
STUBS = next(ast.literal_eval(node.value) for node in tree.body
             if isinstance(node, ast.Assign) and isinstance(node.targets[0], ast.Name)
             and node.targets[0].id == 'STUBS')
STUBS.update({
    'android/os/SystemClock.java': '''package android.os;
public class SystemClock {public static long now;public static long elapsedRealtime(){return now;}}''',
    'android/content/Context.java': '''package android.content;
public class Context { public <T> T getSystemService(Class<T> type) {
 return "scheduler-missing".equals(System.getProperty("probe")) ? null : type.cast(android.app.job.JobScheduler.INSTANCE); } }''',
    'android/app/job/JobScheduler.java': '''package android.app.job;
public class JobScheduler {
 public static final JobScheduler INSTANCE=new JobScheduler(); public static final int RESULT_SUCCESS=1;
 public int schedules; public int schedule(JobInfo i){schedules++;return "scheduler-rejected".equals(System.getProperty("probe")) ? 0 : RESULT_SUCCESS;}
}''',
    'app/nottheomi/ai/ModelInstaller.java': '''package app.nottheomi.ai;
public class ModelInstaller {
 public static java.io.File prepare(android.content.Context c,java.util.function.BooleanSupplier stop){
  if("prepare".equals(System.getProperty("probe")))throw new IllegalStateException("PRIVATE_SENTINEL");
  return new java.io.File("synthetic-model");
 }
}''',
    'app/nottheomi/ai/WhisperModel.java': '''package app.nottheomi.ai;
public class WhisperModel {
 public WhisperModel(String p){if("open".equals(System.getProperty("probe")))throw new UnsatisfiedLinkError("PRIVATE_SENTINEL");}
 public String transcribe(short[] s)throws Exception {
  String mode=System.getProperty("probe");
  if(mode.equals("decode")||mode.equals("failure-write"))throw new java.io.IOException("PRIVATE_SENTINEL");
  return mode.equals("empty")?"":"synthetic";
 }
 public void cancel(){} public void close(){if("close-deadline".equals(System.getProperty("probe")))android.os.SystemClock.now+=420001;}
}''',
    'app/nottheomi/ai/Recordings.java': '''package app.nottheomi.ai;
import java.util.*;
public class Recordings {
 static final Recordings INSTANCE=new Recordings(); static final Refinement ENTRY=new Refinement();
 static int commits,failures;
 public static class Refinement { public String id="synthetic",state="pending"; public long totalBytes=2,offsetBytes; }
 interface Consumer {void accept(byte[] p)throws Exception;}
 public static Recordings get(android.content.Context c){return INSTANCE;}
 public List<Refinement> pendingRefinements(){return ENTRY.state.equals("pending")?List.of(ENTRY):List.of();}
 public Refinement refinement(String id){return ENTRY;}
 public void forEachPcm(String id,Consumer c)throws Exception{c.accept(new byte[]{1,0});}
 public void commitRefinementBatch(String id,long before,long after,String text){commits++;ENTRY.offsetBytes=after;}
 public void completeRefinement(String id){ENTRY.state="empty".equals(System.getProperty("probe"))?"failed":"complete";}
 public void failRefinement(String id){if("failure-write".equals(System.getProperty("probe")))throw new IllegalStateException("PRIVATE_SENTINEL");failures++;ENTRY.state="failed";}
}''',
})
TEST = '''package app.nottheomi.ai;
import android.app.job.*;import android.os.Handler;
public final class RefinementFailureHostTest {
 static int checks;
 static void check(boolean ok,String reason){checks++;if(!ok)throw new AssertionError(reason);}
 static void settle()throws Exception {
  long until=System.nanoTime()+5000000000L;
  java.lang.reflect.Field f=RefinementJobService.class.getDeclaredField("owner");f.setAccessible(true);
  while(System.nanoTime()<until){Handler.drain();if(f.get(null)==null)return;Thread.sleep(2);}
  throw new AssertionError("worker timeout");
 }
 public static void main(String[]args)throws Exception {
  String mode=System.getProperty("probe");RefinementJobService service=new RefinementJobService();
  if(mode.startsWith("scheduler-")){
   RefinementJobService.schedule(service);
   check(RefinementJobService.state.contains("scheduling unavailable"),"unavailable scheduler must be visible");
  }else{
   service.onStartJob(new JobParameters(41008));settle();
   check(service.finished.size()==1,"worker finishes exactly once");
   check(service.retry.get(0)==mode.equals("close-deadline"),"failures do not spin; deadline during close still retries");
   if(mode.equals("prepare")||mode.equals("open")){
    check(Recordings.ENTRY.state.equals("pending")&&Recordings.commits==0,"startup failures preserve pending audio/checkpoint");
    check(RefinementJobService.state.contains(mode.equals("prepare")?"model preparation":"native model initialization"),"safe startup failure phase retained");
   }else if(mode.equals("decode")){
    check(Recordings.ENTRY.state.equals("failed"),"decoder failure retained");
    check(RefinementJobService.state.contains("refinement failed"),"failure not overwritten by pass finished");
   }else if(mode.equals("empty")){
    check(Recordings.ENTRY.state.equals("failed")&&Recordings.ENTRY.offsetBytes==2,"empty result preserves completed checkpoint and draft fallback");
    check(RefinementJobService.state.contains("no usable speech"),"empty result is not an engine crash");
   }else if(mode.equals("failure-write")){
    check(Recordings.ENTRY.state.equals("pending"),"failed failure write preserves pending manifest");
    check(RefinementJobService.state.contains("status could not be saved"),"failed status write is explicit");
   }else if(mode.equals("close-deadline")){
    check(RefinementJobService.state.contains("paused"),"paused status agrees with retry disposition");
   }
  }
  check(!RefinementJobService.state.contains("PRIVATE_SENTINEL"),"no arbitrary exception details in status");
  // Reflect so pre-fix runs fail on behavior, rather than compilation.
  java.lang.reflect.Method canRetry=RefinementJobService.class.getMethod("canRetryPending");
  check((Boolean)canRetry.invoke(null),"idle pending jobs expose explicit retry");
  CaptureService.active=true;check(!(Boolean)canRetry.invoke(null),"no pending retry during capture");CaptureService.active=false;
  if(mode.equals("prepare")||mode.equals("open")){
   System.setProperty("probe","success");RefinementJobService.schedule(service);
   check(JobScheduler.INSTANCE.schedules==1,"explicit retry schedules without resetting checkpoint");
   service.onStartJob(new JobParameters(41008));settle();
   check(Recordings.ENTRY.state.equals("complete")&&Recordings.commits==1,"retry after startup recovery completes once");
   check(!RefinementJobService.state.contains("unavailable"),"successful retry clears stale startup failure");
  }
  System.out.println("RefinementFailureHostTest PASS "+mode+": "+checks+" assertions; synthetic failures, production JobService");
 }
}'''
with tempfile.TemporaryDirectory(prefix='nottheomi-hybrid-failures-') as directory:
    work = Path(directory)
    sources = []
    for name, text in {**STUBS, 'app/nottheomi/ai/RefinementFailureHostTest.java': TEST}.items():
        path = work / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        sources.append(path)
    sources += [ROOT / 'app/src/main/java/app/nottheomi/ai' / name
                for name in ('RefinementJobService.java', 'RefinementEngine.java')]
    subprocess.run(['javac', '--release', '17', '-d', str(work), *map(str, sources)], check=True)
    scenarios = ['prepare', 'open', 'decode', 'empty', 'failure-write', 'scheduler-missing', 'scheduler-rejected', 'close-deadline']
    for case in scenarios:
        subprocess.run(['java', '-Dprobe=' + case, '-cp', str(work),
                        'app.nottheomi.ai.RefinementFailureHostTest'], check=True, timeout=15)
    print(f'JobService failure handling PASS: {len(scenarios)} scenarios; no device/native accuracy claim.')

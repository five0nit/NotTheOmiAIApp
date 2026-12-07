package app.nottheomi.ai;

import android.content.Context;
import android.os.PowerManager;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Executes the complete unchanged production coordinator, one fresh JVM per case. */
public final class OmiStorageSessionHostTest {
    static final Context context=new Context();
    static final OmiBle source=new OmiBle();
    static int assertions;
    static void check(boolean value,String message) { assertions++;if(!value)throw new AssertionError(message); }
    static OmiBle.StorageState state(long read,long write,Long ring) {
        return new OmiBle.StorageState(true,false,true,"fixture-model","3.0.24","fixture-hardware",
                "fixture-ready",4096,8192,write-read,read,write,0,ring);
    }
    static OmiBle.StorageState state() { return state(10,25,7L); }
    static OmiBle.StorageBatch batch(long start,Long ring) {
        return new OmiBle.StorageBatch("private-device-fixture",ring,start,new byte[]{11,22,33,44});
    }
    static OmiBle.StorageBatch batch() { return batch(10,7L); }
    static void ready() {
        source.connected=true;OmiStorageSession.attach(context,source);OmiStorageSession.update(source,state());
        check(OmiStorageSession.view().canImport,"ready standby may explicitly import");
        check(source.reads==0 && source.refreshes==0,"attachment and telemetry cannot download or query automatically");
    }
    static void entered()throws Exception {
        check(OmiStorageImporter.entered.await(3,TimeUnit.SECONDS),"controlled importer entered");
    }
    static void finishWriter()throws Exception {
        OmiStorageImporter.release.countDown();
        Thread worker=OmiStorageImporter.worker;
        check(worker!=null,"writer identity captured");worker.join(3000);
        check(!worker.isAlive(),"actual writer exit, not merely importer return");
    }
    static void saving(OmiBle.StorageBatch value,long next,boolean duplicate)throws Exception {
        OmiStorageImporter.configure(next,duplicate);OmiStorageSession.begin();OmiStorageSession.received(source,value);entered();
        check(OmiStorageSession.busy() && !OmiStorageSession.view().canImport && !OmiStorageSession.view().canRefresh,
                "writer owns busy and excludes further import or refresh");
        check(OmiStorageSession.view().nextSequence==value.startSequence,"cursor unchanged before committed importer result");
        check(PowerManager.held==1 && PowerManager.acquires==1 && PowerManager.timeout==120000L,
                "one bounded two-minute non-reference-counted import lease");
        check(RefinementJobService.pauses==1 && RefinementJobService.schedules==0,"refinement paused before writer, not resumed while blocked");
    }
    static void zero(byte[] bytes,String message) {
        check(Arrays.equals(bytes,new byte[bytes.length]),message);
    }
    static void readiness() {
        OmiStorageSession.View empty=OmiStorageSession.view();
        check(!empty.busy && !empty.canImport && !empty.canRefresh && empty.storage==null && empty.nextSequence==-1,"disconnected view is not ready");
        OmiStorageSession.refresh();OmiStorageSession.begin();OmiStorageSession.cancel();
        OmiStorageSession.attach(context,source);OmiStorageSession.refresh();
        check(source.refreshes==0 && source.reads==0,"disconnected transport receives no work");
        source.connected=true;
        check(OmiStorageSession.view().canRefresh && !OmiStorageSession.view().canImport,"first explicit refresh eligible without snapshot");
        OmiStorageSession.refresh();
        check(source.refreshes==1 && !OmiStorageSession.busy(),"first refresh dispatched exactly once, not a download");
        check(context.applicationCalls==1,"coordinator stores application context");
        OmiBle.StorageState current=state();OmiStorageSession.update(source,current);
        check(OmiStorageSession.view().storage==current && OmiStorageSession.view().canImport,"exact fresh telemetry shown");
        OmiStorageSession.attach(context,source);
        check(OmiStorageSession.view().storage==current && source.cancels==0,"idempotent attachment preserves checked state");
        OmiStorageSession.update(source,new OmiBle.StorageState(true,true,true,"m","3.0.24","h","querying",0,0,15,10,25,0,7L));
        check(!OmiStorageSession.view().canImport && !OmiStorageSession.view().canRefresh,"transport busy disables UI actions");
        OmiStorageSession.update(source,new OmiBle.StorageState(true,false,false,"m","future","h","status only",0,0,15,10,25,0,7L));
        OmiStorageSession.begin();
        check(!OmiStorageSession.busy() && source.reads==0 && OmiStorageSession.view().canRefresh,"status-only firmware never downloads");
        OmiStorageSession.update(source,state(25,25,7L));
        check(!OmiStorageSession.view().canImport,"empty cursor range cannot import");
        OmiStorageSession.detach(source);
        check(OmiStorageSession.view().storage==null && !OmiStorageSession.view().canRefresh,"detach clears telemetry readiness");
    }
    static void liveRefusal() {
        ready();
        CaptureService.active=true;OmiStorageSession.begin();
        check(!OmiStorageSession.busy() && !OmiStorageSession.view().canImport && source.reads==0,"phone live recording excludes historical import");
        CaptureService.active=false;OmiCaptureService.active=true;OmiStorageSession.begin();
        check(!OmiStorageSession.busy() && !OmiStorageSession.view().canImport && source.reads==0,"wearable live recording excludes historical import");
        OmiCaptureService.active=false;source.controls=false;OmiStorageSession.begin();
        check(!OmiStorageSession.busy() && !OmiStorageSession.view().canImport && source.reads==0,"audio-mode transport cannot historical-import");
        source.controls=true;OmiStorageSession.begin();
        check(OmiStorageSession.busy() && source.reads==1,"standby positive control can start");
    }
    static void bounds(String mode) {
        ready();long read=mode.equals("high")?4294967280L:10L;
        long remaining=mode.equals("one")?1:mode.equals("exact")?1024:mode.equals("high")?15:1025;
        OmiStorageSession.update(source,state(read,read+remaining,7L));OmiStorageSession.begin();
        check(source.requestedSequence==read && source.requestedCount==(int)Math.min(1024,remaining),"exact start and bounded remaining packet count");
        OmiStorageSession.begin();OmiStorageSession.refresh();
        check(source.reads==1 && source.refreshes==0 && OmiStorageSession.busy(),"repeated begin/refresh cannot enqueue a second operation");
        check(OmiStorageImporter.calls==0 && RefinementJobService.pauses==0,"transport request alone creates no import worker");
    }
    static void cancelQueued(boolean late) {
        ready();OmiStorageSession.begin();OmiStorageSession.cancel();OmiStorageSession.cancel();
        check(!OmiStorageSession.busy() && source.cancels==1 && OmiStorageSession.view().nextSequence==10,"queued cancellation is single shot and does not advance");
        if(late) {
            OmiBle.StorageBatch old=batch();OmiStorageSession.received(source,old);
            check(!OmiStorageSession.busy() && OmiStorageImporter.calls==0,"cancelled response never creates a writer");
            zero(old.records,"cancelled response must scrub rejected private records");
        } else {
            OmiStorageSession.begin();check(source.reads==2 && source.requestedSequence==10,"cancelled range can be retried exactly");
        }
    }
    static void committed(boolean duplicate)throws Exception {
        ready();OmiBle.StorageBatch value=batch();saving(value,14,duplicate);
        check(OmiStorageImporter.context==context.application && OmiStorageImporter.key.equals(value.deviceKey)
                && Objects.equals(OmiStorageImporter.ring,value.ringId) && OmiStorageImporter.start==10
                && OmiStorageImporter.records==value.records,"exact application context, identity, range and owned bytes passed to importer");
        finishWriter();
        check(!OmiStorageSession.busy() && OmiStorageSession.view().nextSequence==14,"only committed result advances connection-local cursor, including duplicate");
        check(OmiStorageSession.view().message.equals(OmiStorageImporter.result.message),"verified importer outcome displayed");
        zero(value.records,"successful owned payload scrubbed after writer exit");
        check(RefinementJobService.schedules==1 && PowerManager.held==0,"writer resumes refinement after wake release");
        OmiStorageSession.begin();
        check(source.requestedSequence==14 && source.requestedCount==11,"next explicit block continues from committed cursor");
    }
    static void cancelSaving(boolean committed)throws Exception {
        ready();OmiBle.StorageBatch value=batch();saving(value,14,false);OmiStorageImporter.committedBeforeCancel=committed;
        OmiStorageSession.cancel();
        check(OmiStorageSession.busy() && OmiStorageImporter.cancelled.getAsBoolean(),"cancel fences writer without releasing busy early");
        check(source.cancels==0 && RefinementJobService.schedules==0 && PowerManager.held==1,"in-flight encrypted writer keeps sole ownership");
        OmiStorageSession.begin();OmiStorageSession.refresh();
        check(source.reads==1 && source.refreshes==0 && OmiStorageImporter.calls==1,"cancel wait cannot create another transfer or writer");
        finishWriter();
        check(!OmiStorageSession.busy() && OmiStorageSession.view().nextSequence==(committed?14:10),
                "cancel before commit does not advance; already committed result remains authoritative");
        zero(value.records,"cancelled writer scrubs bytes at exit");
    }
    static void failure(String mode)throws Exception {
        ready();OmiBle.StorageBatch value=batch();saving(value,14,false);
        if(mode.equals("linkage"))OmiStorageImporter.linkageFailure=true;else OmiStorageImporter.fail=true;
        finishWriter();
        check(!OmiStorageSession.busy() && OmiStorageSession.view().nextSequence==10 && OmiStorageSession.view().canImport,"failed save retains retryable exact cursor");
        check(!OmiStorageSession.view().message.contains("private fixture"),"private exception text not rendered");
        zero(value.records,"failed writer scrubs bytes");
        OmiStorageImporter.configure(14,false);OmiStorageSession.begin();OmiStorageSession.received(source,batch());entered();finishWriter();
        check(OmiStorageSession.view().nextSequence==14 && OmiStorageImporter.calls==2,"fresh explicit retry succeeds after failure");
    }
    static void transferFailure(boolean rejected) {
        ready();source.rejectRead=rejected;OmiStorageSession.begin();
        if(!rejected)OmiStorageSession.failed(source,null);
        check(!OmiStorageSession.busy() && OmiStorageImporter.calls==0 && OmiStorageSession.view().nextSequence==10,"failure callback clears pending ownership without a save or cursor advance");
        check(OmiStorageSession.view().message!=null && !OmiStorageSession.view().message.isEmpty(),"rejection/fallback failure is visible");
        source.rejectRead=false;OmiStorageSession.begin();
        check(source.reads==2 && OmiStorageSession.busy(),"transport rejection is explicitly retryable");
        OmiStorageSession.failed(new OmiBle(),"retired failure");
        check(OmiStorageSession.busy(),"unrelated failure cannot stop current transfer");
    }
    static void replacement(boolean duringSave)throws Exception {
        ready();OmiBle.StorageBatch value=batch();
        if(duringSave){saving(value,14,false);OmiStorageImporter.committedBeforeCancel=true;}
        else OmiStorageSession.begin();
        OmiBle other=new OmiBle();other.connected=true;
        OmiStorageSession.attach(context,other);OmiBle.StorageState newer=state(100,120,8L);OmiStorageSession.update(other,newer);
        OmiStorageSession.detach(source);OmiStorageSession.update(source,state());OmiStorageSession.failed(source,"late old failure");
        check(OmiStorageSession.view().storage==newer && OmiStorageSession.view().nextSequence==100,"old lifecycle callbacks cannot mutate successor source");
        if(duringSave) {
            check(OmiStorageSession.busy() && OmiStorageImporter.cancelled.getAsBoolean(),"replacement waits for old encrypted writer");
            OmiStorageSession.begin();check(other.reads==0,"successor cannot overlap old writer");finishWriter();
            check(OmiStorageSession.view().nextSequence==100,"old committed result cannot advance replacement cursor");
            zero(value.records,"replaced writer scrubs payload");
        } else check(source.cancels==1 && !OmiStorageSession.busy(),"replacement cancels queued source transfer");
        OmiStorageSession.begin();check(other.requestedSequence==100 && other.reads==1,"successor starts on its own checked range");
        OmiStorageSession.detach(other);
    }
    static void detachSaving()throws Exception {
        ready();OmiBle.StorageBatch value=batch();saving(value,14,false);OmiStorageImporter.committedBeforeCancel=true;
        OmiStorageSession.detach(source);
        check(OmiStorageSession.busy() && OmiStorageSession.view().storage==null && !OmiStorageSession.view().canRefresh,"detached writer owns busy until real exit");
        finishWriter();check(!OmiStorageSession.busy() && OmiStorageSession.view().nextSequence==-1,"late committed result cannot restore detached cursor");
    }
    static void generationSaving()throws Exception {
        ready();OmiBle.StorageBatch value=batch();saving(value,14,false);OmiStorageImporter.committedBeforeCancel=true;
        source.generation++;OmiStorageSession.update(source,state(50,70,7L));
        check(OmiStorageImporter.cancelled.getAsBoolean() && OmiStorageSession.busy(),"new connection cancels old writer without premature idle");
        finishWriter();check(OmiStorageSession.view().nextSequence==50,"old generation committed result cannot advance new connection");
    }
    static void staleView(boolean refresh)throws Exception {
        ready();OmiBle.StorageBatch value=batch();saving(value,14,false);finishWriter();
        source.generation++;
        check(OmiStorageSession.view().storage==null && !OmiStorageSession.view().canImport && OmiStorageSession.view().canRefresh,"generation drift invalidates telemetry/import, permits explicit recheck");
        if(refresh) {
            OmiStorageSession.refresh();
            check(OmiStorageSession.view().storage==null && !OmiStorageSession.view().canImport,
                    "refresh submission cannot authenticate stale snapshot or continuation cursor as new generation");
        }
        OmiStorageSession.update(source,state(10,25,7L));
        check(OmiStorageSession.view().nextSequence==10,"reconnection resets local cursor even if ring ID stays equal");
    }
    static void ringChange()throws Exception {
        ready();saving(batch(),14,false);finishWriter();
        OmiStorageSession.update(source,state(11,30,8L));
        check(OmiStorageSession.view().nextSequence==11,"different ring ignores old local continuation");
        OmiStorageSession.update(source,state(20,30,7L));
        check(OmiStorageSession.view().nextSequence==20,"device read cursor may move ahead of committed local continuation");
    }
    static void mismatch(String mode) {
        ready();OmiStorageSession.begin();
        OmiBle.StorageBatch value=mode.equals("sequence")?batch(11,7L):mode.equals("ring")?batch(10,8L):batch();
        if(mode.equals("generation"))source.generation++;
        String before=OmiStorageSession.view().message;
        OmiStorageSession.received(source,value);
        check(OmiStorageImporter.calls==0,"mismatched response never dispatches unverified bytes");
        check(!OmiStorageSession.busy(),"mismatched current-source response must terminate pending import instead of hanging busy: "+mode);
        zero(value.records,"mismatched response private bytes scrubbed: "+mode);
        check(!Objects.equals(before,OmiStorageSession.view().message),"mismatch reports terminal error");
    }
    static void staleBatch() {
        ready();OmiStorageSession.begin();OmiStorageSession.detach(source);
        OmiBle other=new OmiBle();other.connected=true;OmiStorageSession.attach(context,other);OmiStorageSession.update(other,state(100,120,8L));OmiStorageSession.begin();
        OmiBle.StorageBatch old=batch();OmiStorageSession.received(source,old);
        check(OmiStorageSession.busy() && OmiStorageSession.view().nextSequence==100 && OmiStorageImporter.calls==0,"old response cannot terminate or advance successor");
        zero(old.records,"retired-source batch must scrub private records without touching successor");
        OmiStorageSession.detach(other);
    }
    static void secondaryWhileSaving()throws Exception {
        ready();OmiBle.StorageBatch first=batch();saving(first,14,false);
        OmiStorageSession.failed(source,"late transport failure");
        check(OmiStorageSession.busy() && !OmiStorageImporter.cancelled.getAsBoolean(),"transfer failure after complete batch cannot cancel encrypted writer");
        OmiBle.StorageBatch extra=batch();OmiStorageSession.received(source,extra);
        check(OmiStorageImporter.calls==1 && OmiStorageSession.busy(),"duplicate callback cannot create concurrent writer");
        zero(extra.records,"extra received payload scrubbed while first writer retains its owned bytes");
        check(Arrays.equals(first.records,new byte[]{11,22,33,44}),"rejecting extra callback must not scrub active writer payload");
        finishWriter();
    }
    public static void main(String[] args)throws Exception {
        String scenario=args[0];
        try {
            switch(scenario) {
                case "readiness" -> readiness();
                case "live_refusal" -> liveRefusal();
                case "bounds_one" -> bounds("one");case "bounds_exact" -> bounds("exact");
                case "bounds_over" -> bounds("over");case "bounds_high" -> bounds("high");
                case "cancel_queued" -> cancelQueued(false);case "cancelled_batch" -> cancelQueued(true);
                case "committed" -> committed(false);case "duplicate_committed" -> committed(true);
                case "cancel_saving" -> cancelSaving(false);case "cancel_after_commit" -> cancelSaving(true);
                case "save_failure" -> failure("io");case "linkage_failure" -> failure("linkage");
                case "transfer_failure" -> transferFailure(false);case "rejected_transfer" -> transferFailure(true);
                case "replace_queued" -> replacement(false);case "replace_saving" -> replacement(true);
                case "detach_saving" -> detachSaving();case "generation_saving" -> generationSaving();
                case "stale_view" -> staleView(false);case "refresh_generation" -> staleView(true);
                case "ring_change" -> ringChange();case "mismatch_sequence" -> mismatch("sequence");
                case "mismatch_ring" -> mismatch("ring");case "mismatch_generation" -> mismatch("generation");
                case "stale_batch" -> staleBatch();case "secondary_while_saving" -> secondaryWhileSaving();
                default -> throw new AssertionError("unknown scenario: "+scenario);
            }
        } finally {
            CaptureService.active=OmiCaptureService.active=false;OmiStorageSession.cancel();
            OmiStorageImporter.release.countDown();
            if(OmiStorageImporter.worker!=null){OmiStorageImporter.worker.join(3000);check(!OmiStorageImporter.worker.isAlive(),"no importer thread leak");}
            OmiStorageSession.detach(source);
            check(!OmiStorageSession.busy() && PowerManager.held==0,"cleanup releases coordinator and bounded wake ownership");
            check(RefinementJobService.pauses==RefinementJobService.schedules,"every actual writer resumes refinement exactly once");
        }
        System.out.println("OmiStorageSessionHostTest PASS "+scenario+": "+assertions+" assertions");
    }
}

package app.nottheomi.ai;

import android.app.Activity;
import android.companion.AssociationInfo;
import android.companion.AssociationRequest;
import android.companion.BluetoothLeDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.companion.DevicePresenceEvent;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.MemoryPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Real adapter/service/policy; only Android and sibling app boundaries are fake. */
public final class OmiCompanionAdapterHostTest {
    private static final String A="AA:BB:CC:DD:EE:01", B="AA:BB:CC:DD:EE:02";
    private static final int ID=41, OTHER_ID=42;
    private static int assertions;

    private static final class Fixture {
        final Activity activity;
        final CompanionDeviceManager manager;
        final OmiCompanion owner;
        int changes;
        Fixture(int api) {
            Build.VERSION.SDK_INT=api;
            SystemClock.now=100000;
            Context.test=new Context.Environment();
            OmiControlsPersistence.reset();
            OmiCaptureService.active=false;
            OmiCaptureService.controlsActive=false;
            activity=new Activity();
            manager=Context.test.manager;
            select(A);
            OmiCompanion.invalidateRequest(activity); // Reset storage-fault state through public production path.
            OmiControlsPersistence.onDisarm=() -> Context.test.log.add("disarm");
            owner=new OmiCompanion(activity,null,() -> changes++);
            Context.test.log.clear();
        }
        void select(String value) { OmiSettingsActivity.preferences(activity).edit().putString("address",value).commit(); }
        void allowRestore() { OmiControlsPersistence.enabled=true; OmiControlsPersistence.eligible=true; }
        AssociationInfo add(int id,String address) {
            AssociationInfo info=new AssociationInfo(id,address,false); manager.testAssociations.add(info); return info;
        }
        CompanionDeviceManager.Callback callback() { return manager.testCallbacks.get(manager.testCallbacks.size()-1); }
        void pending(CompanionDeviceManager.Callback callback, IntentSender sender) {
            if(Build.VERSION.SDK_INT<33) callback.onDeviceFound(sender); else callback.onAssociationPending(sender);
        }
        MemoryPreferences requestPrefs() { return (MemoryPreferences) OmiCompanion.prefs(activity); }
    }

    private static void eq(Object expected,Object actual,String label) {
        assertions++;
        if(!Objects.equals(expected,actual)) throw new AssertionError(label+": expected="+expected+", actual="+actual);
    }
    private static void yes(boolean value,String label) { eq(true,value,label); }
    private static void no(boolean value,String label) { eq(false,value,label); }
    private static void contains(String value,String fragment,String label) { yes(value.contains(fragment),label+" ["+value+"]"); }
    private static void noStart(String label) {
        eq(0,Context.test.foregroundAttempts,label+": no foreground request");
        eq(0,OmiControlsPersistence.restores,label+": no restore-intent creation");
        eq(0,Context.test.forbiddenCalls,label+": no capture/service stop");
    }
    private static DevicePresenceEvent event(int id,int kind) { return new DevicePresenceEvent(id,kind,null); }
    private static void appeared(OmiCompanionService service,int api,int id,String address) {
        if(api<33) service.onDeviceAppeared(address);
        else if(api<36) service.onDeviceAppeared(new AssociationInfo(id,address,false));
        else service.onDevicePresenceEvent(event(id,DevicePresenceEvent.EVENT_BLE_APPEARED));
    }
    private static String observation(int api,boolean start,int id,String address) {
        return (start?"start:":"stop:")+(api>=36?"id:"+id:"address:"+address);
    }

    private static void requestAndReadOnly() {
        for(int api:new int[]{26,31,32,33,36}) {
            Fixture f=new Fixture(api);
            f.owner.status(); f.owner.associated(); f.owner.pending(); f.owner.notice();
            Bundle state=new Bundle(); f.owner.save(state);
            new OmiCompanion(f.activity,state,() -> {}).status();
            eq(0,f.manager.testRequests.size(),"API "+api+" constructor/status/save never associate");
            eq(0,f.manager.testObservations.size(),"read-only UI never observes");
            noStart("read-only UI");
            f.owner.associate();
            eq(1,f.manager.testRequests.size(),"explicit associate only");
            yes(f.owner.pending(),"explicit request pending");
            AssociationRequest request=f.manager.testRequests.get(0);
            yes(request.isSingleDevice(),"single selected device");
            no(request.isSelfManaged(),"not self managed");
            eq(null,request.getDeviceProfile(),"no privileged companion profile");
            eq(1,request.testFilters.size(),"exactly one filter");
            yes(request.testFilters.get(0) instanceof BluetoothLeDeviceFilter,"BLE filter not generic discovery");
            BluetoothLeDeviceFilter filter=(BluetoothLeDeviceFilter) request.testFilters.get(0);
            eq(A,filter.testScanFilter.getDeviceAddress(),"filter binds exact selected MAC");
            eq(Looper.getMainLooper(),f.manager.testHandlers.get(0).looper,"main callback handler");
            eq(0,f.activity.testChoosers.size(),"chooser awaits actual CDM callback");
            f.owner.associate();
            eq(1,f.manager.testRequests.size(),"pending call does not duplicate association");
            noStart("explicit setup is not connect");
        }
    }

    private static void availabilityAndExisting() {
        for(int variant=0;variant<5;variant++) {
            Fixture f=new Fixture(variant==0?25:33);
            if(variant==1) Context.test.packages.companionFeature=false;
            if(variant==2) Context.test.manager=null;
            if(variant==3) f.select("not-a-MAC");
            if(variant==4) f.add(ID,A);
            f.owner.associate();
            eq(0,f.manager.testRequests.size(),"unavailable/invalid/already associated does not request "+variant);
            no(f.owner.pending(),"no pending setup");
            noStart("availability gate");
        }
    }

    private static void legacyCallbacks() {
        for(int api:new int[]{26,30,31,32}) {
            Fixture f=new Fixture(api);
            f.owner.associate();
            CompanionDeviceManager.Callback callback=f.callback();
            IntentSender chooser=new IntentSender();
            callback.onDeviceFound(chooser); callback.onDeviceFound(chooser);
            eq(Arrays.asList(chooser),f.activity.testChoosers,"legacy onDeviceFound launches once");
            eq(OmiCompanion.REQUEST_ASSOCIATION,f.activity.testRequestCode,"legacy request code");
            no(f.owner.activityResult(999,Activity.RESULT_OK,null),"unrelated activity result not consumed");
            f.add(ID,A);
            yes(f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_OK,null),"legacy activity result consumed");
            no(f.owner.pending(),"legacy completion retires request");
            contains(f.owner.notice(),"Android association confirmed.","legacy confirmation uses system readback");
            if(api<31) eq(0,f.manager.testObservations.size(),"no presence APIs before31");
            noStart("legacy completion does not connect");
        }
    }

    private static void modernCallbacks() {
        for(int api:new int[]{33,34,35,36}) {
            Fixture f=new Fixture(api);
            OmiControlsPersistence.enabled=true;
            f.owner.associate();
            CompanionDeviceManager.Callback callback=f.callback();
            IntentSender chooser=new IntentSender();
            callback.onAssociationPending(chooser); callback.onAssociationPending(chooser);
            eq(Arrays.asList(chooser),f.activity.testChoosers,"modern onAssociationPending launches once");
            AssociationInfo info=f.add(ID,A);
            callback.onAssociationCreated(info);
            no(f.owner.pending(),"modern created callback completes");
            contains(f.owner.notice(),"Android association confirmed.","modern readback confirmed");
            eq(Arrays.asList(observation(api,true,ID,A)),f.manager.testObservations,"completion observes only selected association");
            int changes=f.changes;
            callback.onAssociationCreated(info);
            eq(changes,f.changes,"duplicate created callback is retired");
            noStart("association callback only observes, never restores");
        }
    }

    private static void resultOkWithoutReadback() {
        for(int api:new int[]{31,33,36}) {
            Fixture f=new Fixture(api);
            f.owner.associate(); f.pending(f.callback(),new IntentSender());
            f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_OK,
                    new Intent().putExtra("address",A));
            contains(f.owner.notice(),"has not confirmed","RESULT_OK is not association proof");
            no(f.owner.associated(),"no actual Android association");
            eq(api>=33,f.owner.pending(),"legacy unverified result retires; modern awaits created callback");
            if(api>=33) {
                f.callback().onAssociationCreated(new AssociationInfo(ID,A,false));
                contains(f.owner.notice(),"has not confirmed","created callback alone is not system readback");
                yes(f.owner.pending(),"unverified created callback is not success");
            }
            eq(0,f.manager.testObservations.size(),"unverified result never observes");
            noStart("unverified result");
        }
    }

    private static void cancelledCallbacks() {
        for(int api:new int[]{31,33,36}) {
            Fixture f=new Fixture(api);
            f.owner.associate(); CompanionDeviceManager.Callback old=f.callback();
            f.pending(old,new IntentSender());
            f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_CANCELED,null);
            no(f.owner.pending(),"cancel clears request");
            contains(f.owner.notice(),"cancelled","cancel notice");
            AssociationInfo info=f.add(ID,A);
            int changes=f.changes;
            f.pending(old,new IntentSender()); old.onAssociationCreated(info); old.onFailure("late failure");
            f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_OK,null);
            eq(1,f.activity.testChoosers.size(),"cancelled callback cannot reopen chooser");
            eq(changes,f.changes,"retired callbacks do not notify");
            contains(f.owner.notice(),"cancelled","late success cannot claim cancelled association");
            eq(0,f.manager.testObservations.size(),"cancelled callback never observes");
            noStart("cancelled request");
        }
    }

    private static void staleEpochAndSelection() {
        for(int variant=0;variant<2;variant++) {
            Fixture f=new Fixture(33);
            f.owner.associate(); CompanionDeviceManager.Callback callback=f.callback();
            if(variant==0) OmiCompanion.invalidateRequest(f.activity); else f.select(B);
            AssociationInfo info=f.add(ID,A);
            int changes=f.changes;
            callback.onAssociationPending(new IntentSender()); callback.onAssociationCreated(info); callback.onFailure("stale");
            eq(0,f.activity.testChoosers.size(),"stale epoch or wrong selection blocks chooser");
            eq(changes,f.changes,"stale callback no UI mutation");
            no(f.owner.pending(),"stale local request cleared");
            no(f.owner.notice().startsWith("Android association confirmed."),"stale callback cannot confirm");
            eq(0,f.manager.testObservations.size(),"stale request never observes");
            noStart("stale request");
        }
    }

    private static void callbackAba() {
        for(int api:new int[]{31,33,36}) {
            Fixture f=new Fixture(api);
            f.owner.associate(); CompanionDeviceManager.Callback old=f.callback();
            f.owner.selectionChanging(); f.select(B);
            f.owner.selectionChanging(); f.select(A);
            f.owner.associate(); CompanionDeviceManager.Callback current=f.callback();
            eq(2,f.manager.testRequests.size(),"new A request after A-B-A");
            f.pending(old,new IntentSender()); old.onFailure("stale A");
            AssociationInfo info=f.add(ID,A);
            old.onAssociationCreated(info);
            eq(0,f.activity.testChoosers.size(),"old A callback cannot launch after A-B-A");
            yes(f.owner.pending(),"old A callback cannot retire current A request");
            no(f.owner.notice().startsWith("Android association confirmed."),"old A cannot complete new epoch");
            f.pending(current,new IntentSender());
            eq(1,f.activity.testChoosers.size(),"new A callback launches");
            if(api>=33) current.onAssociationCreated(info);
            else f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_OK,null);
            no(f.owner.pending(),"current A completes");
            contains(f.owner.notice(),"Android association confirmed.","new A confirmed");
            noStart("A-B-A consent callbacks");
        }
    }

    private static void invalidCreatedPayloads() {
        for(int variant=0;variant<5;variant++) {
            Fixture f=new Fixture(35); f.owner.associate();
            AssociationInfo actual=f.add(ID,A);
            AssociationInfo payload=variant==0?null:variant==1?new AssociationInfo(ID,B,false):
                    variant==2?new AssociationInfo(ID,null,false):variant==3?new AssociationInfo(ID,A,true):
                    new AssociationInfo(999,A,false);
            f.callback().onAssociationCreated(payload);
            no(f.owner.notice().startsWith("Android association confirmed."),"invalid created payload not confirmed "+variant);
            eq(variant==4,f.owner.pending(),"wrong identity readback remains unconfirmed; malformed payload fails");
            eq(0,f.manager.testObservations.size(),"invalid callback cannot observe");
            noStart("invalid created payload");
            yes(actual==f.manager.testAssociations.get(0),"callback handling does not mutate Android association");
        }
    }

    private static void callbackFailureAndReadbackError() {
        for(int api:new int[]{31,33,36}) {
            for(int variant=0;variant<2;variant++) {
                Fixture f=new Fixture(api); f.owner.associate();
                CompanionDeviceManager.Callback callback=f.callback();
                f.pending(callback,new IntentSender());
                if(variant==0) {
                    callback.onFailure("system reported failure");
                    contains(f.owner.notice(),"setup failed","current failure callback handled");
                } else {
                    AssociationInfo info=f.add(ID,A);
                    f.manager.testFailures.put(api<33?"read:legacy":"read:modern",new SecurityException("readback denied"));
                    if(api>=33) callback.onAssociationCreated(info);
                    else f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_OK,null);
                    contains(f.owner.notice(),"readback unavailable","completion read failure cannot confirm");
                }
                no(f.owner.pending(),"callback/readback failure retires pending request");
                eq(1,f.manager.testRequests.size(),"no automatic association retry");
                eq(0,f.manager.testObservations.size(),"failed callback never starts observation");
                noStart("callback/readback failure");
            }
        }
    }

    private static void observationRoutingAndOff() {
        for(int api:new int[]{30,31,32,33,35,36}) {
            Fixture f=new Fixture(api); f.add(ID,A); f.add(OTHER_ID,B);
            OmiControlsPersistence.enabled=true;
            OmiCompanion.reconcileObservation(f.activity);
            List<String> expected=api<31?new ArrayList<>():Arrays.asList(
                    observation(api,false,OTHER_ID,B),observation(api,true,ID,A));
            eq(expected,f.manager.testObservations,"API "+api+" observation routing");
            f.manager.testObservations.clear(); OmiControlsPersistence.enabled=false;
            OmiCompanion.reconcileObservation(f.activity);
            expected=api<31?new ArrayList<>():Arrays.asList(
                    observation(api,false,ID,A),observation(api,false,OTHER_ID,B));
            eq(expected,f.manager.testObservations,"switch off stops all observations via correct overload");
            if(api>=31) contains(f.owner.status(),"restoration is off","status reads off state");
            noStart("observing and switching off cannot connect");
        }
    }

    private static void observationFiltersAndSelection() {
        Fixture f=new Fixture(36);
        f.add(ID,A); f.add(OTHER_ID,B);
        f.manager.testAssociations.add(new AssociationInfo(90,A,true));
        f.manager.testAssociations.add(new AssociationInfo(91,null,false));
        OmiControlsPersistence.enabled=true;
        OmiCompanion.reconcileObservation(f.activity);
        eq(Arrays.asList("stop:id:42","start:id:41"),f.manager.testObservations,"self-managed/null MAC filtered out");
        f.manager.testObservations.clear();
        f.owner.selectionChanging(); f.select(B);
        eq(Arrays.asList("stop:id:41","stop:id:42"),f.manager.testObservations,"selection change stops every eligible observation first");
        f.manager.testObservations.clear(); OmiCompanion.reconcileObservation(f.activity);
        eq(Arrays.asList("stop:id:41","start:id:42"),f.manager.testObservations,"reconcile follows new selected association");
        noStart("selection observation");
    }

    private static void removeOrderAndReadback() {
        for(int api:new int[]{26,31,33,36}) {
            Fixture f=new Fixture(api); f.add(ID,A); f.add(OTHER_ID,B); f.allowRestore();
            Context.test.log.clear(); f.owner.remove();
            eq(1,OmiControlsPersistence.disarms,"remove disarms once");
            no(OmiControlsPersistence.eligible,"remove inhibits restoration");
            String removal=api>=33?"remove:id:41":"remove:address:"+A;
            eq("disarm",Context.test.log.get(0),"disarm precedes association read/stop/remove");
            int index=Context.test.log.indexOf(removal);
            yes(index>0,"selected removal called");
            if(api>=31) yes(Context.test.log.indexOf(observation(api,false,ID,A))<index,"observation stop precedes disassociation");
            yes(Context.test.log.subList(index+1,Context.test.log.size()).contains(api>=33?"read:modern":"read:legacy"),"exact removal read back after IPC");
            contains(f.owner.notice(),"removal confirmed","actual deletion confirms removal");
            eq(1,f.manager.testAssociations.size(),"other association retained");
            eq(OTHER_ID,f.manager.testAssociations.get(0).getId(),"only selected association removed");
            noStart("remove never alters capture");
        }
    }

    private static void removeFailureAndUnconfirmed() {
        for(int variant=0;variant<4;variant++) {
            Fixture f=new Fixture(36); f.add(ID,A); f.allowRestore();
            if(variant==0) OmiControlsPersistence.disarmSucceeds=false;
            if(variant==1) f.manager.testRemovalChangesSystem=false;
            if(variant==2) f.manager.testFailures.put("remove:id:41",new SecurityException("remove denied"));
            if(variant==3) f.manager.testAfterRemoval=() -> f.manager.testFailures.put("read:modern",new IllegalStateException("read unavailable"));
            f.owner.remove();
            no(OmiControlsPersistence.eligible,"failed/unconfirmed removal stays disarmed");
            no(f.owner.notice().startsWith("Association removal confirmed."),"failure cannot claim confirmed removal");
            if(variant==0) {
                eq(0,f.manager.testReads,"failed durable disarm prevents lookup");
                eq(0,f.manager.testRemovals.size(),"failed disarm prevents disassociation");
            }
            if(variant==1) contains(f.owner.notice(),"still lists","unchanged system record detected");
            noStart("failed removal");
        }
    }

    private static void presenceApiGuards() {
        for(int api:new int[]{26,30,31,32,33,34,35,36}) {
            for(int route=0;route<3;route++) {
                Fixture f=new Fixture(api); f.add(ID,A); f.allowRestore();
                OmiCompanionService service=new OmiCompanionService();
                if(route==0) service.onDeviceAppeared(A);
                if(route==1) service.onDeviceAppeared(new AssociationInfo(ID,A,false));
                if(route==2) service.onDevicePresenceEvent(event(ID,DevicePresenceEvent.EVENT_BLE_APPEARED));
                boolean accepted=route==0?api>=31&&api<33:route==1?api>=33&&api<36:api>=36;
                eq(accepted?1:0,Context.test.foregroundAttempts,"API "+api+" callback route "+route);
                eq(accepted?1:0,OmiControlsPersistence.restores,"restore intent only for supported callback route");
                for(Intent started:Context.test.foreground) {
                    eq(OmiCaptureService.ACTION_RESTORE_CONTROLS,started.getAction(),"only controls restore action");
                    eq(OmiCaptureService.class,started.testTarget,"exact restore service target");
                }
                eq(0,Context.test.forbiddenCalls,"no nonforeground start or capture stop");
                no(OmiCaptureService.active,"presence does not mark recording active");
                no(OmiCaptureService.controlsActive,"requested start is not connection proof");
            }
        }
    }

    private static void activeOwnerAndDefaultOff() {
        for(int api:new int[]{31,33,36}) {
            for(int mode=0;mode<4;mode++) {
                Fixture f=new Fixture(api); f.add(ID,A);
                if(mode!=0) f.allowRestore();
                if(mode==1) OmiControlsPersistence.eligible=false;
                if(mode==2) OmiCaptureService.active=true;
                if(mode==3) OmiCaptureService.controlsActive=true;
                int reads=f.manager.testReads;
                appeared(new OmiCompanionService(),api,ID,A);
                noStart("default-off/disarmed/existing-owner gate");
                if(mode>=2) eq(reads,f.manager.testReads,"existing owner returns before system lookup");
                eq(mode==2,OmiCaptureService.active,"active capture unchanged");
                eq(mode==3,OmiCaptureService.controlsActive,"existing standby unchanged");
            }
        }
    }

    private static void presencePayloadsAndDisappearance() {
        Fixture f=new Fixture(36); f.add(ID,A); f.allowRestore();
        OmiCompanionService service=new OmiCompanionService();
        service.onDevicePresenceEvent(null);
        for(int kind:new int[]{DevicePresenceEvent.EVENT_BLE_DISAPPEARED,
                DevicePresenceEvent.EVENT_BT_DISCONNECTED,DevicePresenceEvent.EVENT_SELF_MANAGED_APPEARED,
                DevicePresenceEvent.EVENT_SELF_MANAGED_DISAPPEARED,99}) service.onDevicePresenceEvent(event(ID,kind));
        service.onDeviceDisappeared(A); service.onDeviceDisappeared(new AssociationInfo(ID,A,false));
        service.onDevicePresenceEvent(event(OTHER_ID,DevicePresenceEvent.EVENT_BLE_APPEARED));
        noStart("disappearance/non-BLE/stale-ID events");
        service.onDevicePresenceEvent(event(ID,DevicePresenceEvent.EVENT_BT_CONNECTED));
        eq(1,Context.test.foregroundAttempts,"BT connected may request controls");
        service.onDevicePresenceEvent(event(ID,DevicePresenceEvent.EVENT_BLE_APPEARED));
        eq(1,Context.test.foregroundAttempts,"duplicate BLE appearance throttled across API36 event kinds");
        OmiCaptureService.active=true;
        service.onDeviceDisappeared(A); service.onDevicePresenceEvent(event(ID,DevicePresenceEvent.EVENT_BT_DISCONNECTED));
        yes(OmiCaptureService.active,"disappearance does not stop active recording");
        eq(0,Context.test.forbiddenCalls,"no stop side effect");
        for(int variant=0;variant<4;variant++) {
            f=new Fixture(35); f.add(ID,A); f.allowRestore(); service=new OmiCompanionService();
            AssociationInfo invalid=variant==0?null:variant==1?new AssociationInfo(ID,A,true):
                    variant==2?new AssociationInfo(ID,null,false):new AssociationInfo(ID,B,false);
            service.onDeviceAppeared(invalid);
            noStart("invalid association-info presence payload");
        }
    }

    private static void freshRestoreIntent() {
        Fixture f=new Fixture(36); f.add(ID,A); f.allowRestore();
        OmiCompanionService service=new OmiCompanionService();
        appeared(service,36,ID,A);
        eq(1,OmiControlsPersistence.restores,"first appearance gets fresh intent");
        eq(OmiControlsPersistence.produced.get(0),Context.test.foreground.get(0),"adapter passes exact freshly obtained intent");
        eq("controls-epoch-1",Context.test.foreground.get(0).getStringExtra("controls_restore_epoch"),"initial persisted epoch forwarded");
        OmiControlsPersistence.restoreEpoch="controls-epoch-2";
        SystemClock.now+=10000; appeared(service,36,ID,A);
        eq(2,OmiControlsPersistence.restores,"next eligible appearance gets new intent");
        eq(OmiControlsPersistence.produced.get(1),Context.test.foreground.get(1),"new boundary intent forwarded unchanged");
        no(Context.test.foreground.get(0)==Context.test.foreground.get(1),"not caching restore intent");
        eq("controls-epoch-2",Context.test.foreground.get(1).getStringExtra("controls_restore_epoch"),"latest controls epoch forwarded");
        eq(A,Context.test.foreground.get(1).getStringExtra("address"),"selected restore address forwarded");
        no(OmiCaptureService.active,"restore request is not capture");
    }

    private static void restoreIntentRejections() {
        for(int variant=0;variant<4;variant++) {
            Fixture f=new Fixture(36); f.add(ID,A); f.allowRestore();
            if(variant==0) OmiControlsPersistence.factory=context -> null;
            if(variant==1) OmiControlsPersistence.factory=context -> new Intent(context,OmiCaptureService.class).setAction("app.nottheomi.ai.OMI_CAPTURE");
            if(variant==2) OmiControlsPersistence.factory=context -> { OmiControlsPersistence.eligible=false; return null; };
            if(variant==3) OmiControlsPersistence.factory=context -> { throw new SecurityException("persistence unavailable"); };
            OmiCompanionService service=new OmiCompanionService(); appeared(service,36,ID,A);
            eq(1,OmiControlsPersistence.restores,"intent read attempted at event boundary");
            eq(0,Context.test.foregroundAttempts,"null/nonrestore/unavailable intent cannot start service");
            contains(f.owner.status(),"unavailable or restricted","rejected fresh intent is unavailable not connected");
            eq(0,Context.test.forbiddenCalls,"rejected intent no capture action");
        }
    }

    private static void runtimeRestrictions() {
        for(int variant=0;variant<3;variant++) {
            Fixture f=new Fixture(36); f.add(ID,A); f.allowRestore();
            if(variant==0) Context.test.startFailure=new SecurityException("foreground permission denied");
            if(variant==1) Context.test.startFailure=new IllegalStateException("background foreground-service restriction");
            if(variant==2) Context.test.startReturnsNull=true;
            OmiCompanionService service=new OmiCompanionService(); appeared(service,36,ID,A);
            eq(1,Context.test.foregroundAttempts,"restricted launch attempted once");
            eq(0,Context.test.foreground.size(),"restricted launch not accepted");
            contains(f.owner.status(),"unavailable or restricted","restriction status truthful");
            appeared(service,36,ID,A);
            eq(1,Context.test.foregroundAttempts,"restriction does not busy retry");
            Context.test.startFailure=null; Context.test.startReturnsNull=false;
            SystemClock.now+=10000; appeared(service,36,ID,A);
            eq(2,Context.test.foregroundAttempts,"later presence may retry after interval");
            eq(1,Context.test.foreground.size(),"later allowed launch accepted");
        }
    }

    private static void readAndObservationRestrictions() {
        Fixture f=new Fixture(36); f.add(ID,A); f.allowRestore();
        f.manager.testFailures.put("read:modern",new SecurityException("association read denied"));
        appeared(new OmiCompanionService(),36,ID,A);
        noStart("association-read failure");
        no(f.owner.associated(),"read failure never claims association");
        contains(f.owner.status(),"readback unavailable","read failure visible");
        f.manager.testFailures.clear();
        f.manager.testFailures.put("start:id:41",new SecurityException("observation denied"));
        OmiCompanion.reconcileObservation(f.activity);
        contains(f.owner.status(),"monitoring unavailable","observation restriction visible");
        noStart("observation restriction never starts service");
        f.manager.testFailures.clear();
        f.manager.testFailures.put("stop:id:41",new SecurityException("stop denied"));
        OmiControlsPersistence.enabled=false;
        OmiCompanion.reconcileObservation(f.activity);
        eq(0,f.manager.testObservations.size(),"failed stop not claimed by fake boundary");
        noStart("failed observation stop");
    }

    private static void setupRestrictionsAndStorage() {
        for(int variant=0;variant<4;variant++) {
            Fixture f=new Fixture(33);
            if(variant==0) f.manager.testFailures.put("associate",new SecurityException("consent unavailable"));
            if(variant==1) f.requestPrefs().commitSucceeds=false;
            f.owner.associate();
            if(variant==2) { f.activity.testChooserFailure=new IntentSender.SendIntentException("sender unavailable"); f.callback().onAssociationPending(new IntentSender()); }
            if(variant==3) { f.activity.testChooserRuntimeFailure=new IllegalStateException("activity unavailable"); f.callback().onAssociationPending(new IntentSender()); }
            no(f.owner.pending(),"setup restriction retires request");
            eq(0,f.activity.testChoosers.size(),"failed setup cannot open chooser");
            if(variant<=1) eq(0,f.manager.testRequests.size(),"associate not accepted when unavailable/storage fails");
            no(f.owner.notice().isEmpty(),"setup failure has notice");
            noStart("setup restriction");
        }
    }

    private static void revocationStatus() {
        for(int variant=0;variant<2;variant++) {
            Fixture f=new Fixture(33);
            f.owner.associate(); f.callback().onAssociationPending(new IntentSender());
            f.add(ID,A); f.callback().onAssociationCreated(new AssociationInfo(ID,A,false));
            contains(f.owner.notice(),"Android association confirmed.","approval read back before revocation");
            if(variant==0) f.manager.testAssociations.clear();
            else f.manager.testFailures.put("read:modern",new SecurityException("read unavailable"));
            contains(f.owner.status(),variant==0?"No Android companion association":"readback unavailable",
                    "fresh readback invalidates historical affirmative message");
            no(f.owner.notice().contains("Android association confirmed."),"no stale confirmation after failed readback");
            no(f.owner.associated(),"no associated claim after revocation/error");
            noStart("revocation/readback error");
        }
    }

    private static void rotationAndDetach() {
        Fixture f=new Fixture(33); f.owner.associate();
        CompanionDeviceManager.Callback old=f.callback(); Bundle beforeChooser=new Bundle();
        f.owner.save(beforeChooser); f.owner.detach();
        OmiCompanion replacement=new OmiCompanion(f.activity,beforeChooser,() -> {});
        no(replacement.pending(),"rotation before chooser invalidates callback owner");
        old.onAssociationPending(new IntentSender());
        eq(0,f.activity.testChoosers.size(),"detached owner cannot launch chooser");
        contains(replacement.notice(),"interrupted","interrupted setup explained");
        f=new Fixture(33); f.owner.associate(); f.callback().onAssociationPending(new IntentSender());
        Bundle afterChooser=new Bundle(); f.owner.save(afterChooser); f.owner.detach();
        replacement=new OmiCompanion(f.activity,afterChooser,() -> {});
        yes(replacement.pending(),"rotation after chooser keeps current request");
        f.add(ID,A); replacement.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_OK,null);
        no(replacement.pending(),"new owner can read back result");
        contains(replacement.notice(),"Android association confirmed.","rotated result confirmed by readback");
        noStart("rotation");
    }

    private static void staleActivityResult() {
        Fixture f=new Fixture(33);
        f.owner.associate(); f.callback().onAssociationPending(new IntentSender());
        f.owner.selectionChanging(); f.select(B);
        f.owner.selectionChanging(); f.select(A);
        f.owner.associate();
        yes(f.owner.pending(),"new A request pending before old chooser result");
        eq(2,f.manager.testRequests.size(),"two distinct request epochs exist");
        // The old chooser was launched; the new request has not launched any chooser yet.
        // A late result for the retired chooser must not cancel the replacement request.
        f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_CANCELED,null);
        yes(f.owner.pending(),"STALE_CHOOSER_RESULT_MUST_NOT_CANCEL_NEW_EPOCH");
        f.callback().onAssociationPending(new IntentSender());
        eq(2,f.activity.testChoosers.size(),"new chooser can launch after retired chooser result");
        f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_CANCELED,null);
        no(f.owner.pending(),"current chooser cancellation retires only current request");
        noStart("stale chooser epoch");

        f=new Fixture(33);
        f.owner.associate(); f.callback().onAssociationPending(new IntentSender());
        f.owner.selectionChanging(); f.select(B);
        f.owner.associate(); f.callback().onAssociationPending(new IntentSender());
        no(f.owner.pending(),"overlapping chooser rejected without replacing launched epoch");
        eq(1,f.activity.testChoosers.size(),"only one outstanding chooser");
        f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_CANCELED,null);
        f.owner.associate(); f.callback().onAssociationPending(new IntentSender());
        yes(f.owner.pending(),"new explicit setup works after old chooser is retired");
        eq(2,f.activity.testChoosers.size(),"new explicit chooser opened");
        f.owner.activityResult(OmiCompanion.REQUEST_ASSOCIATION,Activity.RESULT_CANCELED,null);
        no(f.owner.pending(),"latest chooser cancellation handled");
        noStart("overlapping chooser");
    }

    private static void managedRegistryApiGuards() {
        for(int api:new int[]{33,34,35,36}) {
            Fixture f=new Fixture(api); f.allowRestore();
            AssociationInfo self=new AssociationInfo(ID,A,true);
            f.manager.testAssociations.add(self);
            eq(0,new OmiCompanion.Boundary(f.activity).associations().size(),"self-managed registry excluded on API "+api);
            appeared(new OmiCompanionService(),api,ID,A);
            noStart("self-managed registry cannot restore on API "+api);
            f.owner.associate(); f.callback().onAssociationCreated(self);
            no(f.owner.notice().startsWith("Android association confirmed."),"callback needs managed registry readback on API "+api);
            eq(0,f.manager.testObservations.size(),"self-managed never observed");
            f=new Fixture(api); f.add(ID,A);
            eq(1,new OmiCompanion.Boundary(f.activity).associations().size(),"managed association retained on API "+api);
            if(api<35) {
                f.manager.testFailures.put("read:legacy",new SecurityException("legacy registry denied"));
                f.allowRestore(); appeared(new OmiCompanionService(),api,ID,A);
                noStart("unavailable public fallback fails closed");
            }
        }
    }

    public static void main(String[] args) {
        Map<String,Runnable> tests=new LinkedHashMap<>();
        tests.put("managed_registry_api_guards",OmiCompanionAdapterHostTest::managedRegistryApiGuards);
        tests.put("request_and_read_only",OmiCompanionAdapterHostTest::requestAndReadOnly);
        tests.put("availability_and_existing",OmiCompanionAdapterHostTest::availabilityAndExisting);
        tests.put("legacy_callbacks",OmiCompanionAdapterHostTest::legacyCallbacks);
        tests.put("modern_callbacks",OmiCompanionAdapterHostTest::modernCallbacks);
        tests.put("result_ok_without_readback",OmiCompanionAdapterHostTest::resultOkWithoutReadback);
        tests.put("cancelled_callbacks",OmiCompanionAdapterHostTest::cancelledCallbacks);
        tests.put("stale_epoch_and_selection",OmiCompanionAdapterHostTest::staleEpochAndSelection);
        tests.put("callback_aba",OmiCompanionAdapterHostTest::callbackAba);
        tests.put("invalid_created_payloads",OmiCompanionAdapterHostTest::invalidCreatedPayloads);
        tests.put("callback_failure_and_readback_error",OmiCompanionAdapterHostTest::callbackFailureAndReadbackError);
        tests.put("observation_routing_and_off",OmiCompanionAdapterHostTest::observationRoutingAndOff);
        tests.put("observation_filters_and_selection",OmiCompanionAdapterHostTest::observationFiltersAndSelection);
        tests.put("remove_order_and_readback",OmiCompanionAdapterHostTest::removeOrderAndReadback);
        tests.put("remove_failure_and_unconfirmed",OmiCompanionAdapterHostTest::removeFailureAndUnconfirmed);
        tests.put("presence_api_guards",OmiCompanionAdapterHostTest::presenceApiGuards);
        tests.put("active_owner_and_default_off",OmiCompanionAdapterHostTest::activeOwnerAndDefaultOff);
        tests.put("presence_payloads_and_disappearance",OmiCompanionAdapterHostTest::presencePayloadsAndDisappearance);
        tests.put("fresh_restore_intent",OmiCompanionAdapterHostTest::freshRestoreIntent);
        tests.put("restore_intent_rejections",OmiCompanionAdapterHostTest::restoreIntentRejections);
        tests.put("runtime_restrictions",OmiCompanionAdapterHostTest::runtimeRestrictions);
        tests.put("read_and_observation_restrictions",OmiCompanionAdapterHostTest::readAndObservationRestrictions);
        tests.put("setup_restrictions_and_storage",OmiCompanionAdapterHostTest::setupRestrictionsAndStorage);
        tests.put("rotation_and_detach",OmiCompanionAdapterHostTest::rotationAndDetach);
        tests.put("stale_activity_result",OmiCompanionAdapterHostTest::staleActivityResult);
        tests.put("revocation_status",OmiCompanionAdapterHostTest::revocationStatus);
        if(args.length>1 || (args.length==1 && !tests.containsKey(args[0]))) throw new IllegalArgumentException("Unknown scenario: "+Arrays.toString(args));
        int passed=0,failed=0;
        for(Map.Entry<String,Runnable> test:tests.entrySet()) {
            if(args.length==1 && !args[0].equals(test.getKey())) continue;
            int before=assertions;
            try {
                test.getValue().run(); passed++;
                System.out.println("PASS "+test.getKey()+": "+(assertions-before)+" assertions");
            } catch(AssertionError | RuntimeException failure) {
                failed++;
                System.out.println("FAIL "+test.getKey()+": "+(assertions-before)+" assertions; "+failure);
                failure.printStackTrace(System.err);
            }
        }
        System.out.println("OmiCompanionAdapterHostTest RESULT: "+passed+" passed; "+failed+" failed; "+assertions+" assertions");
        if(failed>0) System.exit(1);
    }
}

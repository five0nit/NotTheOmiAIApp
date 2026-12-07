package android.companion;
import android.content.Context;
import android.content.IntentSender;
import android.os.Build;
import android.os.Handler;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
public final class CompanionDeviceManager {
    public final List<AssociationInfo> testAssociations = new ArrayList<>();
    public final List<AssociationRequest> testRequests = new ArrayList<>();
    public final List<Callback> testCallbacks = new ArrayList<>();
    public final List<Handler> testHandlers = new ArrayList<>();
    public final List<String> testObservations = new ArrayList<>();
    public final List<String> testRemovals = new ArrayList<>();
    public final Map<String,RuntimeException> testFailures = new HashMap<>();
    public boolean testRemovalChangesSystem = true;
    public Runnable testAfterRemoval;
    public int testReads;
    private void call(String operation) {
        Context.test.log.add(operation);
        RuntimeException failure = testFailures.get(operation);
        if(failure != null) throw failure;
    }
    private static void api(int minimum) {
        if(Build.VERSION.SDK_INT < minimum) throw new AssertionError("API guard missing: " + minimum);
    }
    public void associate(AssociationRequest request, Callback callback, Handler handler) {
        api(26); call("associate"); testRequests.add(request); testCallbacks.add(callback); testHandlers.add(handler);
    }
    public List<String> getAssociations() {
        api(26); testReads++; call("read:legacy");
        List<String> result = new ArrayList<>();
        for(AssociationInfo info : testAssociations)
            if(!info.testSelfManaged() && info.getDeviceMacAddress()!=null) result.add(info.getDeviceMacAddress().toString());
        return result;
    }
    public List<AssociationInfo> getMyAssociations() {
        api(33); testReads++; call("read:modern"); return new ArrayList<>(testAssociations);
    }
    public void startObservingDevicePresence(String address) { api(31); observe("start:address:"+address); }
    public void stopObservingDevicePresence(String address) { api(31); observe("stop:address:"+address); }
    public void startObservingDevicePresence(ObservingDevicePresenceRequest request) { api(36); observe("start:id:"+request.getAssociationId()); }
    public void stopObservingDevicePresence(ObservingDevicePresenceRequest request) { api(36); observe("stop:id:"+request.getAssociationId()); }
    private void observe(String operation) { call(operation); testObservations.add(operation); }
    public void disassociate(int id) {
        api(33); call("remove:id:"+id); testRemovals.add("id:"+id);
        if(testRemovalChangesSystem) testAssociations.removeIf(info -> info.getId()==id);
        if(testAfterRemoval != null) testAfterRemoval.run();
    }
    public void disassociate(String address) {
        api(26); call("remove:address:"+address); testRemovals.add("address:"+address);
        if(testRemovalChangesSystem) testAssociations.removeIf(info -> info.getDeviceMacAddress()!=null && address.equalsIgnoreCase(info.getDeviceMacAddress().toString()));
        if(testAfterRemoval != null) testAfterRemoval.run();
    }
    public abstract static class Callback {
        public void onDeviceFound(IntentSender sender) { }
        public void onAssociationPending(IntentSender sender) { }
        public void onAssociationCreated(AssociationInfo info) { }
        public abstract void onFailure(CharSequence message);
        public void onFailure(int errorCode, CharSequence message) { onFailure(message); }
    }
}

package app.nottheomi.ai;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Executes the real policy; only its platform Boundary is replaced. */
public final class OmiCompanionPolicyHostTest {
    private static final String A = "AA:BB:CC:DD:EE:01";
    private static final String B = "AA:BB:CC:DD:EE:02";
    private static final int ID_A = 41;
    private static final int ID_B = 42;
    private static int assertions;

    private static final class FakeBoundary implements OmiCompanionPolicy.Boundary {
        int api = 33;
        String selected = A;
        String epoch = "request-A-1";
        List<OmiCompanionPolicy.Association> records = new ArrayList<>();
        boolean enabled; // Explicitly model default-off input, not Android preferences.
        boolean eligible;
        boolean startAllowed = true;
        long now = 100_000;
        int reads;
        int requests;
        int acceptedRequests;
        final List<String> calls = new ArrayList<>();
        final Map<String, RuntimeException> failures = new LinkedHashMap<>();
        final OmiCompanionPolicy policy = new OmiCompanionPolicy(this);

        private void call(String name) {
            calls.add(name);
            RuntimeException failure = failures.get(name);
            if (failure != null) throw failure;
        }

        @Override public int api() { call("api"); return api; }
        @Override public String selectedAddress() { call("selected"); return selected; }
        @Override public String requestEpoch() { call("epoch"); return epoch; }
        @Override public List<OmiCompanionPolicy.Association> associations() {
            reads++;
            call("associations");
            return new ArrayList<>(records); // Fresh readback, not a cached callback result.
        }
        @Override public boolean restorationEnabled() { call("enabled"); return enabled; }
        @Override public boolean restoreEligible() { call("eligible"); return eligible; }
        @Override public long elapsedRealtime() { call("clock"); return now; }
        @Override public boolean requestControlsRestore() {
            requests++;
            call("request");
            if (startAllowed) acceptedRequests++;
            return startAllowed;
        }
    }

    private static OmiCompanionPolicy.Association association(int id, String address) {
        return new OmiCompanionPolicy.Association(id, address);
    }

    private static FakeBoundary ready() {
        FakeBoundary fake = new FakeBoundary();
        fake.records.add(association(ID_A, A));
        fake.enabled = true;
        fake.eligible = true;
        return fake;
    }

    private static void equal(Object expected, Object actual, String label) {
        assertions++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(label + ": expected=" + expected + ", actual=" + actual);
        }
    }

    private static void yes(boolean actual, String label) { equal(true, actual, label); }
    private static void no(boolean actual, String label) { equal(false, actual, label); }
    private static void none(Object actual, String label) { equal(null, actual, label); }

    private static void throwsSame(RuntimeException expected, Runnable action, String label) {
        assertions++;
        try {
            action.run();
        } catch (RuntimeException actual) {
            if (actual != expected) throw new AssertionError(label + ": wrong exception", actual);
            return;
        }
        throw new AssertionError(label + ": read failure was not propagated");
    }

    private static void result(OmiCompanionPolicy.Result expected, FakeBoundary fake,
            int id, String address, String label) {
        equal(expected, fake.policy.appeared(id, address), label);
    }

    private static void addressMatching() {
        yes(OmiCompanionPolicy.sameAddress(A, A.toLowerCase(Locale.ROOT)), "case-insensitive MAC");
        no(OmiCompanionPolicy.sameAddress(A, B), "different MAC");
        no(OmiCompanionPolicy.sameAddress(null, A), "null first MAC");
        no(OmiCompanionPolicy.sameAddress(A, null), "null second MAC");
        no(OmiCompanionPolicy.sameAddress("", ""), "empty MACs are not a match");
        no(OmiCompanionPolicy.sameAddress(A, A + " "), "no whitespace normalization");
    }

    private static void defaultOff() {
        FakeBoundary fake = new FakeBoundary();
        fake.records.add(association(ID_A, A));
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "default-off appearance");
        no(fake.policy.mayObserve(fake.records.get(0)), "default-off observation");
        equal(0, fake.requests, "default-off never requests a start");
        equal(0, fake.acceptedRequests, "default-off never accepts a start");
        equal(0, fake.reads, "default-off avoids association lookup");
    }

    private static void disabledRestore() {
        FakeBoundary fake = ready();
        fake.enabled = false;
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "disabled even while eligible");
        equal(0, fake.requests, "disabled never requests");
        equal(0, fake.reads, "disabled short-circuits readback");
        fake.enabled = true;
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "ignored event does not throttle later opt-in");
        equal(1, fake.acceptedRequests, "enabled request accepted");
    }

    private static void disarmedRestore() {
        FakeBoundary fake = ready();
        fake.eligible = false;
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "disarmed restoration");
        equal(0, fake.requests, "disarmed never requests");
        equal(0, fake.reads, "disarmed short-circuits readback");
        fake.eligible = true;
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "rearmed event not throttled by ignored event");
        equal(1, fake.acceptedRequests, "rearmed request accepted");
    }

    private static void wrongDevice() {
        FakeBoundary fake = ready();
        fake.records.add(association(ID_B, B));
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_B, B, "associated but unselected device");
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, B, "right id with wrong address");
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_B, A, "wrong id with selected address");
        equal(0, fake.requests, "wrong devices never request");
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "wrong-device noise does not throttle selected device");
    }

    private static void staleAssociationId() {
        FakeBoundary fake = ready();
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, null, "original association");
        fake.records = new ArrayList<>(Arrays.asList(association(99, A)));
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "old id after same-MAC reassociation");
        equal(1, fake.requests, "stale association cannot request again");
        result(OmiCompanionPolicy.Result.REQUESTED, fake, 99, null, "replacement id is current and has independent throttle");
        equal(2, fake.acceptedRequests, "new association accepted");
    }

    private static void missingAndRevoked() {
        FakeBoundary fake = ready();
        OmiCompanionPolicy.Association old = fake.records.get(0);
        fake.records.clear();
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "missing association");
        none(fake.policy.selectedAssociation(), "no guessed selected association");
        none(fake.policy.completedRequest(A, fake.epoch, ID_A), "no callback-only completion");
        no(fake.policy.mayObserve(old), "missing association cannot be observed");
        equal(0, fake.requests, "missing never requests");
        fake.records.add(old);
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "association exists");
        fake.records.clear();
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "revocation precedes duplicate throttle");
        fake.now += 10_000;
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "revoked after throttle interval");
        no(fake.policy.mayObserve(old), "revoked cached object cannot be observed");
        equal(1, fake.requests, "revocation prevents additional request");
    }

    private static void associationReadError() {
        FakeBoundary fake = ready();
        RuntimeException denied = new SecurityException("association access revoked");
        fake.failures.put("associations", denied);
        result(OmiCompanionPolicy.Result.UNAVAILABLE, fake, ID_A, A, "appearance read failure fails closed");
        equal(0, fake.requests, "read failure never requests restore");
        throwsSame(denied, () -> fake.policy.selectedAssociation(), "selection read failure");
        throwsSame(denied, () -> fake.policy.completedRequest(A, fake.epoch, ID_A), "completion read failure");
        throwsSame(denied, () -> fake.policy.mayObserve(fake.records.get(0)), "observation read failure");
        fake.failures.clear();
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "read failure did not consume throttle");
        equal(1, fake.requests, "read recovered");
    }

    private static void epochAba() {
        FakeBoundary fake = ready();
        String original = fake.epoch;
        yes(fake.policy.currentRequest(A, original), "initial A request is current");
        fake.selected = B;
        fake.epoch = "request-B-2";
        no(fake.policy.currentRequest(A, original), "A request rejected during B selection");
        yes(fake.policy.currentRequest(B, fake.epoch), "B request is current");
        fake.selected = A;
        fake.epoch = "request-A-3";
        // Stable marker: the disposable epoch-guard mutant MUST fail here, not during compilation.
        no(fake.policy.currentRequest(A, original), "EPOCH_ABA_STALE_REQUEST_REJECTED");
        none(fake.policy.completedRequest(A, original, ID_A), "old A completion cannot survive A-B-A");
        no(fake.policy.currentRequest(B, "request-B-2"), "B request stale after return to A");
        yes(fake.policy.currentRequest(A, fake.epoch), "new A request is current");
        equal(fake.records.get(0), fake.policy.completedRequest(A, fake.epoch, ID_A), "new A completion accepted");
        equal(0, fake.requests, "request validation itself has no start side effect");
    }

    private static void epochValidation() {
        FakeBoundary fake = ready();
        no(fake.policy.currentRequest(A, null), "null epoch");
        no(fake.policy.currentRequest(A, ""), "empty epoch");
        no(fake.policy.currentRequest(A, "REQUEST-A-1"), "epoch case must be exact");
        no(fake.policy.currentRequest(A, "request-A-0"), "stale same-address epoch");
        no(fake.policy.currentRequest(B, fake.epoch), "right epoch wrong address");
        no(fake.policy.currentRequest(null, fake.epoch), "null request address");
        no(fake.policy.currentRequest("", fake.epoch), "empty request address");
        yes(fake.policy.currentRequest(A.toLowerCase(Locale.ROOT), fake.epoch), "address case does not invalidate epoch");
        fake.epoch = null;
        no(fake.policy.currentRequest(A, "request-A-1"), "cleared persisted epoch");
        fake.epoch = "";
        no(fake.policy.currentRequest(A, ""), "both epochs empty still invalid");
    }

    private static void completedRequestReadback() {
        FakeBoundary fake = ready();
        OmiCompanionPolicy.Association returned = association(ID_A, A.toLowerCase(Locale.ROOT));
        fake.records = new ArrayList<>(Arrays.asList(association(ID_B, B), returned));
        equal(returned, fake.policy.completedRequest(A, fake.epoch, ID_A), "completed request uses fresh exact association readback");
        equal(1, fake.reads, "explicit completion read once");
        none(fake.policy.completedRequest(A, fake.epoch, ID_B), "completed callback id mismatch");
        equal(returned, fake.policy.completedRequest(A, fake.epoch, -1), "legacy completion without id still requires address readback");
        int readsBeforeStale = fake.reads;
        none(fake.policy.completedRequest(B, fake.epoch, ID_B), "wrong selected address completion");
        none(fake.policy.completedRequest(A, "stale", ID_A), "stale completion epoch");
        equal(readsBeforeStale, fake.reads, "stale request rejected before association lookup");
        fake.records = new ArrayList<>(Arrays.asList(association(ID_A, B)));
        none(fake.policy.completedRequest(A, fake.epoch, ID_A), "id collision on wrong address does not complete");
        fake.records.clear();
        none(fake.policy.completedRequest(A, fake.epoch, -1), "legacy completion cannot invent absent association");
        equal(0, fake.requests, "completion only validates; never starts restore");
    }

    private static void selectedAssociationReadback() {
        FakeBoundary fake = ready();
        OmiCompanionPolicy.Association selected = association(ID_A, A.toLowerCase(Locale.ROOT));
        fake.records = new ArrayList<>(Arrays.asList(association(ID_B, B), selected));
        equal(selected, fake.policy.selectedAssociation(), "selection filters other associations");
        fake.selected = B;
        equal(fake.records.get(0), fake.policy.selectedAssociation(), "selection rereads current choice");
        fake.records.clear();
        none(fake.policy.selectedAssociation(), "selection does not retain stale association");
        equal(3, fake.reads, "each selection lookup reads boundary");
    }

    private static void legacyApisIgnored() {
        for (int api : new int[] {0, 26, 30}) {
            FakeBoundary fake = ready();
            fake.api = api;
            fake.failures.put("associations", new SecurityException("must not be reached"));
            result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "API " + api + " appearance ignored");
            equal(Arrays.asList("api"), fake.calls, "legacy appearance only checks API");
            no(fake.policy.mayObserve(fake.records.get(0)), "legacy observation ignored");
            equal(0, fake.requests, "legacy API never requests");
            equal(0, fake.reads, "legacy API never reads associations");
        }
    }

    private static void api31And32Addresses() {
        for (int api : new int[] {31, 32}) {
            FakeBoundary fake = ready();
            fake.api = api;
            result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, null, "API " + api + " requires string address");
            result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, "", "legacy empty address");
            result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, B, "legacy wrong address despite correct id");
            equal(0, fake.requests, "bad legacy addresses never request");
            result(OmiCompanionPolicy.Result.REQUESTED, fake, -1, A.toLowerCase(Locale.ROOT), "legacy MAC match with absent id");
            fake.now += 10_000;
            result(OmiCompanionPolicy.Result.REQUESTED, fake, 999, A, "legacy id not authoritative");
            equal(2, fake.acceptedRequests, "both valid legacy events accepted");
        }
    }

    private static void modernApisIds() {
        for (int api : new int[] {33, 34, 35, 36}) {
            FakeBoundary fake = ready();
            fake.api = api;
            result(OmiCompanionPolicy.Result.IGNORED, fake, -1, A, "API " + api + " requires id");
            result(OmiCompanionPolicy.Result.IGNORED, fake, ID_B, null, "modern stale id");
            result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, B, "modern id cannot override wrong supplied address");
            result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, "", "modern supplied empty address is not wildcard");
            equal(0, fake.requests, "bad modern events never request");
            result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, null, "API " + api + " id-only appearance accepted");
            fake.now += 10_000;
            result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A.toLowerCase(Locale.ROOT), "modern exact id plus case-insensitive address");
            equal(2, fake.acceptedRequests, "both modern forms accepted");
        }
    }

    private static void duplicateThrottle() {
        FakeBoundary fake = ready();
        fake.now = 0;
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "first event at clock zero");
        result(OmiCompanionPolicy.Result.THROTTLED, fake, ID_A, A.toLowerCase(Locale.ROOT), "same instant duplicate");
        fake.now = 9_999;
        result(OmiCompanionPolicy.Result.THROTTLED, fake, ID_A, null, "duplicate before exact threshold");
        equal(1, fake.requests, "duplicates do not call start boundary");
        fake.now = 10_000;
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, null, "exact threshold permits request");
        equal(2, fake.acceptedRequests, "throttle is not extended by duplicates");
        fake.enabled = false;
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, null, "disabled beats duplicate throttle");
        fake.enabled = true;
        fake.eligible = false;
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, null, "disarmed beats duplicate throttle");
    }

    private static void throttleIdentity() {
        FakeBoundary fake = ready();
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "first identity");
        fake.selected = B;
        fake.records = new ArrayList<>(Arrays.asList(association(ID_A, B)));
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, B, "same id different selected address has separate throttle");
        result(OmiCompanionPolicy.Result.THROTTLED, fake, ID_A, B, "new identity duplicate throttled");
        equal(2, fake.requests, "identity keyed by address and id");
    }

    private static void throttleClockRollback() {
        FakeBoundary fake = ready();
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "initial clock");
        fake.now--;
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "backward clock does not indefinitely throttle");
        result(OmiCompanionPolicy.Result.THROTTLED, fake, ID_A, A, "new clock baseline still throttles duplicates");
        equal(2, fake.requests, "rollback request count");
    }

    private static void restrictionReturnsFalse() {
        FakeBoundary fake = ready();
        fake.startAllowed = false;
        result(OmiCompanionPolicy.Result.UNAVAILABLE, fake, ID_A, A, "boundary reports restricted start");
        equal(1, fake.requests, "restricted attempt counted");
        equal(0, fake.acceptedRequests, "restricted attempt not accepted");
        result(OmiCompanionPolicy.Result.THROTTLED, fake, ID_A, A, "restricted attempts are throttled");
        equal(1, fake.requests, "restricted duplicate not retried");
        fake.now += 10_000;
        fake.startAllowed = true;
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "restriction can recover at threshold");
        equal(1, fake.acceptedRequests, "one successful recovery");
    }

    private static void requestExceptions() {
        for (RuntimeException failure : Arrays.asList(
                new SecurityException("permission denied"),
                new IllegalStateException("background start restricted"),
                new UnsupportedOperationException("service unavailable"))) {
            FakeBoundary fake = ready();
            fake.failures.put("request", failure);
            result(OmiCompanionPolicy.Result.UNAVAILABLE, fake, ID_A, A, "request exception: " + failure.getClass().getSimpleName());
            equal(1, fake.requests, "throwing start attempted once");
            equal(0, fake.acceptedRequests, "throwing start never accepted");
            result(OmiCompanionPolicy.Result.THROTTLED, fake, ID_A, A, "throwing attempt still throttles");
            equal(1, fake.requests, "no immediate retry after exception");
            fake.failures.clear();
            fake.now += 10_000;
            result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "request exception recovered");
        }
    }

    private static void boundaryReadExceptions() {
        for (String operation : Arrays.asList("enabled", "eligible", "selected", "clock")) {
            FakeBoundary fake = ready();
            fake.failures.put(operation, new IllegalStateException("failed " + operation));
            result(OmiCompanionPolicy.Result.UNAVAILABLE, fake, ID_A, A, "boundary read exception: " + operation);
            equal(0, fake.requests, "read exception before request");
            fake.failures.clear();
            result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "read exception does not consume throttle: " + operation);
        }
    }

    private static void disappearanceNoAction() {
        FakeBoundary fake = ready();
        equal(OmiCompanionPolicy.Result.IGNORED, fake.policy.disappeared(), "disappearance ignored");
        equal(0, fake.calls.size(), "disappearance makes no boundary calls");
        result(OmiCompanionPolicy.Result.REQUESTED, fake, ID_A, A, "appearance starts once");
        fake.calls.clear();
        equal(OmiCompanionPolicy.Result.IGNORED, fake.policy.disappeared(), "disappearance after appearance");
        equal(OmiCompanionPolicy.Result.IGNORED, fake.policy.disappeared(), "duplicate disappearance");
        equal(0, fake.calls.size(), "no stop, lookup or start boundary work");
        equal(1, fake.requests, "disappearance never requests restoration");
        result(OmiCompanionPolicy.Result.THROTTLED, fake, ID_A, A, "disappearance does not reset throttle");
    }

    private static void mayObserveGates() {
        FakeBoundary fake = ready();
        OmiCompanionPolicy.Association known = fake.records.get(0);
        yes(fake.policy.mayObserve(known), "current enabled association may observe");
        no(fake.policy.mayObserve(null), "null association");
        fake.enabled = false;
        no(fake.policy.mayObserve(known), "disabled observation");
        fake.enabled = true;
        fake.selected = B;
        no(fake.policy.mayObserve(known), "unselected association");
        fake.selected = A.toLowerCase(Locale.ROOT);
        yes(fake.policy.mayObserve(known), "observation address match is case insensitive");
        fake.eligible = false;
        yes(fake.policy.mayObserve(known), "observation does not itself require restore eligibility");
        result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "observing while disarmed still cannot restore");
        equal(0, fake.requests, "observation gates never request a start");
        for (int api : new int[] {31, 32, 33, 36}) {
            fake.api = api;
            yes(fake.policy.mayObserve(known), "API " + api + " observation allowed with consent and current record");
        }
    }

    private static void mayObserveFreshIdentity() {
        FakeBoundary fake = ready();
        OmiCompanionPolicy.Association known = fake.records.get(0);
        fake.records = new ArrayList<>(Arrays.asList(association(99, A)));
        no(fake.policy.mayObserve(known), "stale association id cannot observe same MAC");
        yes(fake.policy.mayObserve(fake.records.get(0)), "new id may observe");
        fake.records = new ArrayList<>(Arrays.asList(association(ID_A, B)));
        no(fake.policy.mayObserve(known), "same id wrong address cannot observe");
        fake.records.clear();
        no(fake.policy.mayObserve(known), "revoked association cannot observe");
        fake.records.add(association(ID_A, A.toLowerCase(Locale.ROOT)));
        yes(fake.policy.mayObserve(known), "readback restored with equivalent MAC");
        equal(5, fake.reads, "observation rereads associations on every eligible check");
        equal(0, fake.requests, "readback never starts restore");
    }

    private static void invalidSelection() {
        for (String selected : new String[] {null, "", B}) {
            FakeBoundary fake = ready();
            fake.selected = selected;
            result(OmiCompanionPolicy.Result.IGNORED, fake, ID_A, A, "missing or changed selected address");
            none(fake.policy.selectedAssociation(), "invalid selection has no matching association");
            no(fake.policy.mayObserve(fake.records.get(0)), "invalid selection cannot observe A");
            equal(0, fake.requests, "invalid selection never starts");
        }
    }

    public static void main(String[] args) {
        Map<String, Runnable> scenarios = new LinkedHashMap<>();
        scenarios.put("address_matching", OmiCompanionPolicyHostTest::addressMatching);
        scenarios.put("default_off", OmiCompanionPolicyHostTest::defaultOff);
        scenarios.put("disabled_restore", OmiCompanionPolicyHostTest::disabledRestore);
        scenarios.put("disarmed_restore", OmiCompanionPolicyHostTest::disarmedRestore);
        scenarios.put("wrong_device", OmiCompanionPolicyHostTest::wrongDevice);
        scenarios.put("stale_association_id", OmiCompanionPolicyHostTest::staleAssociationId);
        scenarios.put("missing_and_revoked", OmiCompanionPolicyHostTest::missingAndRevoked);
        scenarios.put("association_read_error", OmiCompanionPolicyHostTest::associationReadError);
        scenarios.put("epoch_aba", OmiCompanionPolicyHostTest::epochAba);
        scenarios.put("epoch_validation", OmiCompanionPolicyHostTest::epochValidation);
        scenarios.put("completed_request_readback", OmiCompanionPolicyHostTest::completedRequestReadback);
        scenarios.put("selected_association_readback", OmiCompanionPolicyHostTest::selectedAssociationReadback);
        scenarios.put("legacy_apis_ignored", OmiCompanionPolicyHostTest::legacyApisIgnored);
        scenarios.put("api31_32_addresses", OmiCompanionPolicyHostTest::api31And32Addresses);
        scenarios.put("modern_apis_ids", OmiCompanionPolicyHostTest::modernApisIds);
        scenarios.put("duplicate_throttle", OmiCompanionPolicyHostTest::duplicateThrottle);
        scenarios.put("throttle_identity", OmiCompanionPolicyHostTest::throttleIdentity);
        scenarios.put("throttle_clock_rollback", OmiCompanionPolicyHostTest::throttleClockRollback);
        scenarios.put("restriction_returns_false", OmiCompanionPolicyHostTest::restrictionReturnsFalse);
        scenarios.put("request_exceptions", OmiCompanionPolicyHostTest::requestExceptions);
        scenarios.put("boundary_read_exceptions", OmiCompanionPolicyHostTest::boundaryReadExceptions);
        scenarios.put("disappearance_no_action", OmiCompanionPolicyHostTest::disappearanceNoAction);
        scenarios.put("may_observe_gates", OmiCompanionPolicyHostTest::mayObserveGates);
        scenarios.put("may_observe_fresh_identity", OmiCompanionPolicyHostTest::mayObserveFreshIdentity);
        scenarios.put("invalid_selection", OmiCompanionPolicyHostTest::invalidSelection);
        if (args.length > 1 || (args.length == 1 && !scenarios.containsKey(args[0]))) {
            throw new IllegalArgumentException("Use no argument or one scenario: " + scenarios.keySet());
        }
        int completed = 0;
        for (Map.Entry<String, Runnable> scenario : scenarios.entrySet()) {
            if (args.length == 1 && !args[0].equals(scenario.getKey())) continue;
            int before = assertions;
            scenario.getValue().run();
            completed++;
            System.out.println("PASS " + scenario.getKey() + ": " + (assertions - before) + " assertions");
        }
        System.out.println("OmiCompanionPolicyHostTest PASS: " + completed + " scenarios; " + assertions + " assertions");
    }
}

package app.nottheomi.ai;

import java.util.List;

/** Platform-independent consent/event fences. This owns no Bluetooth connection. */
final class OmiCompanionPolicy {
    static final class Association {
        final int id;
        final String address;
        Association(int id, String address) { this.id = id; this.address = address; }
    }

    interface Boundary {
        int api();
        String selectedAddress();
        String requestEpoch();
        List<Association> associations(); // A failure must throw, never return a guessed association.
        boolean restorationEnabled();
        boolean restoreEligible();
        boolean requestControlsRestore(); // Implementations must use the persisted controls-only intent.
        long elapsedRealtime();
    }

    enum Result { IGNORED, REQUESTED, UNAVAILABLE, THROTTLED }
    private final Boundary platform;
    private long lastAttempt = -1;
    private String lastAddress = "";
    private int lastId = -1;

    OmiCompanionPolicy(Boundary platform) { this.platform = platform; }

    static boolean sameAddress(String first, String second) {
        return first != null && !first.isEmpty() && second != null && first.equalsIgnoreCase(second);
    }

    boolean currentRequest(String address, String epoch) {
        return epoch != null && !epoch.isEmpty() && epoch.equals(platform.requestEpoch())
                && sameAddress(address, platform.selectedAddress());
    }

    Association selectedAssociation() {
        String selected = platform.selectedAddress();
        for (Association association : platform.associations())
            if (sameAddress(selected, association.address)) return association;
        return null;
    }

    Association completedRequest(String address, String epoch, int expectedId) {
        if (!currentRequest(address, epoch)) return null;
        for (Association association : platform.associations()) {
            if (sameAddress(address, association.address)
                    && (expectedId < 0 || expectedId == association.id)) return association;
        }
        return null;
    }

    boolean mayObserve(Association association) {
        if (platform.api() < 31 || association == null || !platform.restorationEnabled()
                || !sameAddress(association.address, platform.selectedAddress())) return false;
        for (Association current : platform.associations())
            if (current.id == association.id && sameAddress(current.address, association.address)) return true;
        return false;
    }

    synchronized Result appeared(int id, String address) {
        if (platform.api() < 31) return Result.IGNORED;
        try {
            if (!platform.restorationEnabled() || !platform.restoreEligible()) return Result.IGNORED;
            Association match = null;
            for (Association current : platform.associations()) {
                if (!sameAddress(current.address, platform.selectedAddress())) continue;
                // API 33+ callbacks require the exact current association id; legacy 31–32 use MAC.
                if (platform.api() >= 33 ? id < 0 || id != current.id : !sameAddress(address, current.address)) continue;
                if (address != null && !sameAddress(address, current.address)) continue;
                match = current; break;
            }
            if (match == null) return Result.IGNORED;
            long now = platform.elapsedRealtime();
            if (lastAttempt >= 0 && lastId == match.id && sameAddress(lastAddress, match.address)
                    && now >= lastAttempt && now - lastAttempt < 10000) return Result.THROTTLED;
            lastAttempt = now; lastAddress = match.address; lastId = match.id;
            // Android boundary obtains a fresh epoch-bound intent here, then service checks it again.
            return platform.requestControlsRestore() ? Result.REQUESTED : Result.UNAVAILABLE;
        } catch (RuntimeException unavailable) { return Result.UNAVAILABLE; }
    }

    Result disappeared() { return Result.IGNORED; } // Never stop capture or close the BLE owner.
}

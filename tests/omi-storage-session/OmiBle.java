package app.nottheomi.ai;

/** Explicit command-recording transport double; no BLE/protocol emulation. */
public final class OmiBle {
    public static final class StorageState {
        public final boolean supported, busy, canImport;
        public final String model, firmware, hardware, message;
        public final long usedBytes, freeBytes, unreadPackets, readSequence, writeSequence, droppedPackets;
        public final Long ringId;
        public StorageState(boolean supported, boolean busy, boolean canImport, String model, String firmware,
                String hardware, String message, long usedBytes, long freeBytes, long unreadPackets,
                long readSequence, long writeSequence, long droppedPackets, Long ringId) {
            this.supported=supported; this.busy=busy; this.canImport=canImport;
            this.model=model; this.firmware=firmware; this.hardware=hardware; this.message=message;
            this.usedBytes=usedBytes; this.freeBytes=freeBytes; this.unreadPackets=unreadPackets;
            this.readSequence=readSequence; this.writeSequence=writeSequence;
            this.droppedPackets=droppedPackets; this.ringId=ringId;
        }
    }
    public static final class StorageBatch {
        public final String deviceKey;
        public final Long ringId;
        public final long startSequence;
        public final byte[] records;
        public StorageBatch(String deviceKey, Long ringId, long startSequence, byte[] records) {
            this.deviceKey=deviceKey; this.ringId=ringId; this.startSequence=startSequence; this.records=records.clone();
        }
    }
    public boolean connected, controls=true, rejectRead;
    public long generation=1, requestedSequence=-1;
    public int refreshes, reads, cancels, requestedCount;
    public boolean storageConnected() { return connected; }
    public boolean controlsConnected() { return connected && controls; }
    public long connectionGeneration() { return generation; }
    public void refreshStorage() { refreshes++; }
    public void readStoredAudio(long sequence, int count) {
        if (!OmiStorageSession.busy()) throw new AssertionError("busy published before queued transfer");
        if (count<1 || count>1024) throw new AssertionError("unbounded stored-audio request");
        reads++; requestedSequence=sequence; requestedCount=count;
        // A rejected command must emit the contract's failure callback, not vanish.
        if (rejectRead) OmiStorageSession.failed(this,"fixture read rejected");
    }
    public void cancelStorage() { cancels++; }
}

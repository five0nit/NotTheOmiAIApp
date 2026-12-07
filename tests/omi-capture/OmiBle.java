package app.nottheomi.ai;

import java.util.concurrent.*;

/** FIFO fake only. Production OmiBle is NOT replaced in the application. */
public final class OmiBle {
    public interface Listener {
        void onDevice(String address, String name); void onPcm(short[] samples);
        void onStatus(String value); void onGap(); void onButton(int event);
        default void onButton(int event, long generation) { onButton(event); }
        default void onButton(int event, long generation, long configuration) { onButton(event, generation); }
        default long buttonConfigurationGeneration() { return 0; }
        default boolean tripleEnabled() { return false; }
        default int maxButtonTaps() { return tripleEnabled() ? 3 : 2; }
        default void onBattery(int value) {} default void onLedState(LedState value) {}
        default void onHapticStatus(String value) {}
        default void onStorageState(StorageState state) {}
        default void onStorageBatch(StorageBatch batch) {}
        default void onStorageTransferFailed(String message) {}
    }
    public static final class StorageState {
        public final boolean supported, busy, canImport;
        public final String model, firmware, hardware, message;
        public final long usedBytes, freeBytes, unreadPackets, readSequence, writeSequence, droppedPackets;
        public final Long ringId;
        public StorageState(boolean supported, boolean busy, boolean canImport, String model, String firmware,
                String hardware, String message, long usedBytes, long freeBytes, long unreadPackets,
                long readSequence, long writeSequence, long droppedPackets, Long ringId) {
            this.supported = supported; this.busy = busy; this.canImport = canImport;
            this.model = model; this.firmware = firmware; this.hardware = hardware; this.message = message;
            this.usedBytes = usedBytes; this.freeBytes = freeBytes; this.unreadPackets = unreadPackets;
            this.readSequence = readSequence; this.writeSequence = writeSequence;
            this.droppedPackets = droppedPackets; this.ringId = ringId;
        }
    }
    public static final class StorageBatch {
        public final String deviceKey;
        public final Long ringId;
        public final long startSequence;
        public final byte[] records;
        public StorageBatch(String deviceKey, Long ringId, long startSequence, byte[] records) {
            this.deviceKey = deviceKey; this.ringId = ringId; this.startSequence = startSequence;
            this.records = records.clone();
        }
    }
    public static final class LedState {
        public final boolean supported, busy; public final int brightness; public final String message;
        public LedState(boolean s, boolean b, int v, String m) { supported=s; busy=b; brightness=v; message=m; }
    }
    static volatile OmiBle instance;
    static volatile int connects, stops, exited, ledReads, ledWrites;
    static volatile boolean initialFailure;
    static CountDownLatch stopGate, stopEntered = new CountDownLatch(1);
    final Listener listener;
    private final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private volatile boolean stopping, quit, controls;
    private Thread thread;
    private volatile long generation;
    public OmiBle(android.content.Context c, Listener l) {
        listener=l; instance=this;
        l.onLedState(new LedState(false,false,-1,"unknown")); l.onBattery(-1);
    }
    public void connect(String address) {
        generation++;
        if (android.app.Service.foregroundStarts == 0) throw new AssertionError("connect without foreground");
        connects++;
        thread = new Thread(() -> {
            try { while (!quit) tasks.take().run(); }
            catch (InterruptedException e) { throw new AssertionError(e); }
            finally { exited++; }
        }, "OmiBle");
        thread.start();
        tasks.add(() -> {
            if (stopping) return;
            listener.onGap(); listener.onGap();
            if (initialFailure) listener.onStatus("Bluetooth unavailable; capture disconnected, restart to retry");
            else listener.onStatus("Connecting to selected Omi · keep wearable nearby");
        });
    }
    public long connectionGeneration() { return generation; }
    public boolean controlsConnected() { return controls && thread != null && !stopping; }
    boolean callVibrationsReady() { return thread != null && !stopping; }
    public void connectControls(String address) { controls=true; connect(address); }
    public void stop() { stop(null); }
    public void stop(Runnable closed) {
        if (stopping || thread == null) return;
        generation++; stopping=true; stops++;
        tasks.add(() -> {
            stopEntered.countDown(); await(stopGate);
            listener.onBattery(-1); listener.onGap(); quit=true;
            if (closed != null) closed.run();
        });
    }
    String diagnostics() { return "transport=fixture"; }
    public void readLedBrightness() { ledReads++; }
    public void setLedBrightness(int value) { ledWrites++; }
    public void requestDoublePulse(java.util.function.BooleanSupplier allowed) {}
    static final java.util.List<java.util.function.BooleanSupplier> pulses = new java.util.concurrent.CopyOnWriteArrayList<>();
    public void requestPattern(String pattern, java.util.function.BooleanSupplier allowed) {
        if (!HapticPatterns.LONG.equals(pattern)) throw new AssertionError("call must request stock 500ms long preset");
        pulses.add(allowed);
    }
    static void reconnectForCalls() throws Exception {
        send(() -> { instance.generation++; instance.listener.onGap(); instance.listener.onStatus("Connected fixture"); });
    }
    static void send(Runnable action) throws Exception {
        OmiBle current=instance;
        CountDownLatch done = new CountDownLatch(1);
        if (current.stopping) return;
        current.tasks.add(() -> { try { if (!current.stopping) action.run(); } finally { done.countDown(); } });
        if (!done.await(3,TimeUnit.SECONDS)) throw new AssertionError("BLE callback blocked");
    }
    static void pcm(short[] samples) throws Exception { send(() -> instance.listener.onPcm(samples)); }
    static void button(int event) throws Exception { send(() -> instance.listener.onButton(event)); }
    static void gap() throws Exception { send(() -> instance.listener.onGap()); }
    private static void await(CountDownLatch gate) {
        if (gate!=null) try { gate.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
    }
}

package app.nottheomi.ai;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Production WhisperModel; JNI double explicitly controls native-owner lifetime. */
public final class TimedModelTest {
    private static int assertions;
    private static void check(boolean value, String why) { assertions++; if (!value) throw new AssertionError(why); }
    private interface Checked { void run() throws Exception; }
    private static void reject(Checked action) throws Exception {
        try { action.run(); throw new AssertionError("Expected IOException"); }
        catch (IOException expected) { assertions++; }
    }
    public static void main(String[] args) throws Exception {
        WhisperModel model = new WhisperModel("public-model");
        short[] pcm = new short[1600]; pcm[0] = 13; pcm[1] = 19;
        TimedTranscript result = model.transcribeTimed(pcm);
        check(result == WhisperNative.timedResult, "Native timing result passed without reconstruction");
        check(result.segments.get(0).startMs == 7 && result.segments.get(0).endMs == 31, "Native values unchanged");
        check(result.text().equals("café 🐈"), "Unicode kept");
        check(pcm[0] == 13 && pcm[1] == 19, "Caller retains input ownership");
        WhisperNative.timedNull = true; reject(() -> model.transcribeTimed(pcm)); WhisperNative.timedNull = false;
        WhisperNative.fail = true; reject(() -> model.transcribeTimed(pcm)); WhisperNative.fail = false;
        check(model.transcribe(pcm).contains("café 🐈"), "Ordinary API still usable on same owner");
        model.close(); model.close();
        check(WhisperNative.closes == 1, "One native close");
        reject(() -> model.transcribeTimed(pcm));

        WhisperModel blocking = new WhisperModel("public-model");
        WhisperNative.entered = new CountDownLatch(1); WhisperNative.released = new CountDownLatch(1);
        WhisperNative.block = true; WhisperNative.releaseOnCancel = false;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread inference = new Thread(() -> {
            try { blocking.transcribeTimed(pcm); failure.set(new AssertionError("Cancelled timed result published")); }
            catch (IOException expected) { }
            catch (Throwable error) { failure.set(error); }
        });
        inference.start(); check(WhisperNative.entered.await(2, TimeUnit.SECONDS), "Timed inference entered");
        Thread closer = new Thread(() -> {
            try { blocking.close(); } catch (Throwable error) { failure.set(error); }
        });
        try {
            long started = System.nanoTime(); blocking.cancel();
            check(System.nanoTime() - started < 500_000_000L, "Cancel does not wait on Java inference monitor");
            closer.start();
            long deadline = System.nanoTime() + 2_000_000_000L;
            while (closer.getState() != Thread.State.BLOCKED && closer.isAlive() && System.nanoTime() < deadline) Thread.sleep(1);
            check(closer.getState() == Thread.State.BLOCKED && WhisperNative.closes == 1 && WhisperNative.active,
                    "Close waits for native owner rather than disposing in-flight inference");
        } finally { WhisperNative.released.countDown(); }
        inference.join(2000); closer.join(2000);
        check(!inference.isAlive() && !closer.isAlive() && failure.get() == null, "Owner joined, cancelled result rejected");
        check(WhisperNative.closes == 2, "Native owner closed exactly once after inference exits");
        reject(() -> blocking.transcribeTimed(pcm)); reject(() -> blocking.transcribe(pcm));
        System.out.println("TimedWhisperModelTest PASS: " + assertions + " assertions; production model, mocked JNI");
    }
}

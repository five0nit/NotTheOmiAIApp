package android.os;
import java.util.concurrent.atomic.AtomicLong;
public final class SystemClock {
    private static final AtomicLong NOW = new AtomicLong(1000);
    public static long elapsedRealtime() { return NOW.get(); }
    public static void advance(long millis) { NOW.addAndGet(millis); }
}

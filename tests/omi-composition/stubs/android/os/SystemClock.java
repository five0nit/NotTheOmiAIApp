package android.os;

/** Composition deadlines share the threaded Handler's monotonic virtual clock. */
public final class SystemClock {
    public static long elapsedRealtime() { return 1000 + Handler.now(); }
    public static long uptimeMillis() { return 1000 + Handler.now(); }
}

package android.os;
/** Supports TranscriptEmail static initialization only. UI dispatch is not tested. */
public final class Handler {
    public Handler(Looper looper) { }
    public boolean post(Runnable action) { throw new AssertionError("UI dispatch is outside this suite"); }
}

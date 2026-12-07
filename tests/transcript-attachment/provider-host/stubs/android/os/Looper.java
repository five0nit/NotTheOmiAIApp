package android.os;
public final class Looper {
    private static final Looper MAIN = new Looper();
    private static final ThreadLocal<Boolean> IS_MAIN = ThreadLocal.withInitial(() -> false);
    public static Looper getMainLooper() { return MAIN; }
    public static Looper myLooper() { return IS_MAIN.get() ? MAIN : null; }
    public static void hostMainThread(boolean value) { IS_MAIN.set(value); }
}

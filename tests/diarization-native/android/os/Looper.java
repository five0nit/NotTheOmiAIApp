package android.os;
/** HOST TEST ONLY. Defaults to a non-UI worker; tests explicitly simulate UI state. */
public final class Looper {
    private static final Looper MAIN=new Looper();
    private static final ThreadLocal<Boolean> UI=ThreadLocal.withInitial(()->false);
    public static Looper getMainLooper() { return MAIN; }
    public static Looper myLooper() { return UI.get()?MAIN:null; }
    public static void setUiThread(boolean ui) { UI.set(ui); }
}

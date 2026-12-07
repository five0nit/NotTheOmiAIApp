package android.os;
public final class Binder {
    public static volatile int callingUid = Process.myUid();
    public static int getCallingUid() { return callingUid; }
    public static int getCallingPid() { return 4242; }
}

package android.os;
/** Listener is called outside the monitor, including late registration. */
public final class CancellationSignal {
    public interface OnCancelListener { void onCancel(); }
    private boolean canceled;
    private OnCancelListener listener;
    public synchronized void throwIfCanceled() { if (canceled) throw new OperationCanceledException(); }
    public void setOnCancelListener(OnCancelListener value) {
        boolean call;
        synchronized (this) { listener = value; call = canceled && value != null; }
        if (call) value.onCancel();
    }
    public void cancel() {
        OnCancelListener call;
        synchronized (this) { if (canceled) return; canceled = true; call = listener; }
        if (call != null) call.onCancel();
    }
    public synchronized boolean hostHasListener() { return listener != null; }
}

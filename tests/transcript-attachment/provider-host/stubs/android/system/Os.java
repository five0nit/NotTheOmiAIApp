package android.system;

import android.os.ParcelFileDescriptor;
import java.io.FileDescriptor;
import java.util.concurrent.atomic.AtomicInteger;

/** Deterministic errno and partial-write injection; never performs native syscalls. */
public final class Os {
    public static volatile boolean backpressure;
    public static volatile int maxWrite = Integer.MAX_VALUE;
    public static volatile Runnable onWrite = () -> { };
    public static final AtomicInteger nextErrno = new AtomicInteger();
    public static final AtomicInteger writes = new AtomicInteger(), polls = new AtomicInteger(), eagain = new AtomicInteger();

    public static int write(FileDescriptor fd, byte[] bytes, int offset, int length) throws ErrnoException {
        ParcelFileDescriptor pipe = ParcelFileDescriptor.hostWriter(fd);
        if (!pipe.hostNonblocking) throw new AssertionError("Blocking writer regression");
        pipe.hostCheckWritable();
        writes.incrementAndGet();
        onWrite.run();
        int error = nextErrno.getAndSet(0);
        if (error != 0) throw new ErrnoException("write", error);
        if (backpressure) { eagain.incrementAndGet(); throw new ErrnoException("write", OsConstants.EAGAIN); }
        return pipe.hostWrite(bytes, offset, Math.min(length, maxWrite));
    }
    public static int poll(StructPollfd[] fds, int timeoutMillis) throws ErrnoException {
        if (fds.length != 1 || fds[0].events != OsConstants.POLLOUT || timeoutMillis != 100) {
            throw new AssertionError("Unexpected poll contract");
        }
        polls.incrementAndGet();
        try { Thread.sleep(5); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new ErrnoException("poll", OsConstants.EINTR); }
        return 0;
    }
}

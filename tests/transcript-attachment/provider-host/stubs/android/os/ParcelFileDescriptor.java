package android.os;

import android.system.ErrnoException;
import android.system.OsConstants;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** In-memory reliable-pipe endpoints, not Linux descriptors. Host waits have deadlines.
 * Normal writes are collected in memory. Os injects backpressure explicitly instead of
 * pretending this buffer has the platform pipe's capacity or scheduling behavior.
 */
public final class ParcelFileDescriptor implements AutoCloseable {
    private static final Map<FileDescriptor, ParcelFileDescriptor> WRITERS = new ConcurrentHashMap<>();
    private static final Map<Integer, ParcelFileDescriptor> FD_WRITERS = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT_FD = new AtomicInteger(100);
    public static volatile int hostInitialFlags = OsConstants.O_WRONLY;
    public static volatile ParcelFileDescriptor[] hostLastPipe;
    public static final AtomicInteger liveReaders = new AtomicInteger(), liveWriters = new AtomicInteger();
    private static final class Pipe {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        boolean readerClosed, writerClosed;
        String error;
    }
    private final Pipe pipe;
    private final boolean writer;
    private final FileDescriptor fd = new FileDescriptor();
    private final int number = NEXT_FD.getAndIncrement();
    private boolean closed;
    public volatile boolean hostNonblocking;
    public volatile int hostFlags;
    private ParcelFileDescriptor(Pipe pipe, boolean writer) {
        this.pipe = pipe; this.writer = writer;
        if (writer) {
            hostFlags = hostInitialFlags;
            hostNonblocking = (hostFlags & OsConstants.O_NONBLOCK) != 0;
            WRITERS.put(fd, this); FD_WRITERS.put(number, this); liveWriters.incrementAndGet();
        }
        else liveReaders.incrementAndGet();
    }
    public static ParcelFileDescriptor[] createReliablePipe() throws IOException {
        Pipe pipe = new Pipe();
        hostLastPipe = new ParcelFileDescriptor[]{new ParcelFileDescriptor(pipe, false), new ParcelFileDescriptor(pipe, true)};
        return hostLastPipe;
    }
    public FileDescriptor getFileDescriptor() { return fd; }
    public int getFd() {
        synchronized (pipe) {
            if (closed) throw new IllegalStateException("closed descriptor");
            return number;
        }
    }
    public static ParcelFileDescriptor hostWriter(int fd) {
        ParcelFileDescriptor value = FD_WRITERS.get(fd);
        if (value == null) throw new AssertionError("fcntl must target an owned live writer fd");
        return value;
    }
    public static ParcelFileDescriptor hostWriter(FileDescriptor fd) throws ErrnoException {
        ParcelFileDescriptor value = WRITERS.get(fd);
        if (value == null) throw new ErrnoException("fd", OsConstants.EBADF);
        return value;
    }
    public void hostCheckWritable() throws ErrnoException {
        synchronized (pipe) {
            if (closed || pipe.readerClosed) throw new ErrnoException("write", OsConstants.EPIPE);
        }
    }
    public int hostWrite(byte[] bytes, int start, int length) throws ErrnoException {
        synchronized (pipe) {
            hostCheckWritable();
            pipe.bytes.write(bytes, start, length);
            return length;
        }
    }
    public byte[] hostReadAll(long timeoutMillis) throws IOException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000;
        synchronized (pipe) {
            while (!pipe.writerClosed) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new IOException("Host pipe completion timed out");
                try { pipe.wait(Math.max(1, remaining / 1_000_000)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
            }
            if (pipe.error != null) throw new IOException(pipe.error);
            return pipe.bytes.toByteArray();
        }
    }
    public int hostBytesWritten() { synchronized (pipe) { return pipe.bytes.size(); } }
    public String hostError() { synchronized (pipe) { return pipe.error; } }
    public void closeWithError(String error) throws IOException {
        synchronized (pipe) {
            if (writer && !closed) pipe.error = error;
            close();
        }
    }
    @Override public void close() throws IOException {
        synchronized (pipe) {
            if (closed) return;
            closed = true;
            if (writer) {
                pipe.writerClosed = true; WRITERS.remove(fd); FD_WRITERS.remove(number); liveWriters.decrementAndGet();
            }
            else { pipe.readerClosed = true; liveReaders.decrementAndGet(); }
            pipe.notifyAll();
        }
    }
}

package app.nottheomi.ai;

import android.content.Context;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Explicit bounded importer double. No encryption/decoder/durability claims. */
public final class OmiStorageImporter {
    public static final class Result {
        public final String sessionId, message;
        public final long nextSequence;
        public final boolean duplicate;
        Result(String id,String message,long nextSequence,boolean duplicate) {
            this.sessionId=id;this.message=message;this.nextSequence=nextSequence;this.duplicate=duplicate;
        }
    }
    static volatile int calls;
    static volatile Thread worker;
    static volatile Context context;
    static volatile String key;
    static volatile Long ring;
    static volatile long start;
    static volatile byte[] records;
    static volatile BooleanSupplier cancelled;
    static volatile boolean fail, linkageFailure, committedBeforeCancel;
    static volatile Result result;
    static CountDownLatch entered=new CountDownLatch(1), release=new CountDownLatch(1);
    static void configure(long next,boolean duplicate) {
        entered=new CountDownLatch(1);release=new CountDownLatch(1);
        fail=false;linkageFailure=false;committedBeforeCancel=false;
        result=new Result("synthetic-private-session",duplicate?"Fixture duplicate committed":"Fixture block committed",next,duplicate);
    }
    public static Result importBatch(Context c,String deviceKey,Long ringId,long sequence,
            byte[] bytes,BooleanSupplier stopped)throws Exception {
        if (!OmiStorageSession.busy()) throw new AssertionError("writer started without coordinator ownership");
        if (!Thread.currentThread().getName().equals("omi-storage-import"))
            throw new AssertionError("importer must not run in transport/UI callback");
        worker=Thread.currentThread();context=c;key=deviceKey;ring=ringId;start=sequence;records=bytes;cancelled=stopped;
        calls++;entered.countDown();
        if (!release.await(5,TimeUnit.SECONDS)) throw new AssertionError("controlled importer not released");
        if (linkageFailure) throw new UnsatisfiedLinkError("private fixture native path");
        if (fail) throw new IOException("private fixture store path");
        if (stopped.getAsBoolean() && !committedBeforeCancel) throw new InterruptedIOException("fixture cancelled before commit");
        return result;
    }
}

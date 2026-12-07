package app.nottheomi.ai;

import android.content.Context;
import android.os.Looper;
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;

/** Public fixture proof. Compiles the UNMODIFIED production installer and adapter against
 * AAR classes plus host JNI. Only Android Context/AssetManager/Looper are host shims. */
public final class NativeInferenceProof {
    static int assertions;
    interface Checked { void run() throws Exception; }
    static void require(boolean condition, String message) {
        assertions++;
        if (!condition) throw new AssertionError(message);
    }
    static void expect(Class<? extends Throwable> type, Checked action) throws Exception {
        try { action.run(); }
        catch (Throwable failure) {
            require(type.isInstance(failure), "Expected " + type.getName() + " got " + failure);
            return;
        }
        throw new AssertionError("Expected " + type.getName());
    }
    static short[] pcm(Path file) throws Exception {
        byte[] bytes=Files.readAllBytes(file);
        require(bytes.length % 2 == 0, "Odd PCM length");
        short[] out=new short[bytes.length/2];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out);
        Arrays.fill(bytes,(byte)0);
        return out;
    }
    static String turns(List<DiarizationModel.Turn> turns) {
        StringBuilder out=new StringBuilder("[");
        boolean first=true;
        for (DiarizationModel.Turn turn:turns) {
            if (!first) out.append(','); first=false;
            out.append("{\"startMs\":").append(turn.startMs).append(",\"endMs\":").append(turn.endMs)
                .append(",\"overlap\":").append(turn.overlap).append(",\"embedding\":")
                .append(turn.embedding==null ? "null" : Arrays.toString(turn.embedding)).append('}');
        }
        return out.append(']').toString();
    }
    static void boundaries() throws Exception {
        OfflineSpeakerDiarizationSegment[] raw={
            new OfflineSpeakerDiarizationSegment(0.25f,1.75f,0,1f),
            new OfflineSpeakerDiarizationSegment(1f,2f,1,1f),
            new OfflineSpeakerDiarizationSegment(2.5f,3f,0,1f)};
        List<DiarizationModel.Span> spans=DiarizationModel.exclusiveSpans(raw,48000);
        require(spans.size()==4,"Boundary split count");
        require(spans.get(0).start==4000 && spans.get(0).end==16000 && spans.get(0).speaker==0,"Exclusive A");
        require(spans.get(1).start==16000 && spans.get(1).end==28000 && spans.get(1).speaker==-1,"Overlap unknown");
        require(spans.get(2).start==28000 && spans.get(2).end==32000 && spans.get(2).speaker==1,"Exclusive B");
        require(spans.get(3).start==40000 && spans.get(3).end==48000 && spans.get(3).speaker==0,"Silence not merged");
        expect(IOException.class,()->DiarizationModel.exclusiveSpans(new OfflineSpeakerDiarizationSegment[]{
            new OfflineSpeakerDiarizationSegment(Float.NaN,1f,0,1f)},16000));
    }
    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]);
        Path evidence=Path.of(args[1]);
        Path scratch=Path.of(args[2]);
        boundaries();
        Context context=new Context(scratch.resolve("private").toFile(),root.resolve("app/src/main/assets").toFile());
        Looper.setUiThread(true);
        expect(IllegalStateException.class,()->DiarizationInstaller.prepare(context,()->false));
        Looper.setUiThread(false);
        expect(InterruptedIOException.class,()->DiarizationInstaller.prepare(context,()->true));
        File installed=DiarizationInstaller.prepare(context,()->false);
        Path segmentation=installed.toPath().resolve(DiarizationInstaller.SEGMENTATION_FILE);
        Files.write(segmentation,new byte[]{1,2,3});
        DiarizationInstaller.prepare(context,()->false);
        require(Files.size(segmentation)==1540506,"Corruption repaired from bundled bytes");
        Context invalid=new Context(scratch.resolve("bad-private").toFile(),scratch.resolve("bad-assets").toFile());
        Path bad=scratch.resolve("bad-assets/diarization/segmentation.int8.onnx");
        Files.createDirectories(bad.getParent());
        Files.write(bad,new byte[]{4,5,6});
        expect(IOException.class,()->DiarizationInstaller.prepare(invalid,()->false));
        require(!Files.exists(scratch.resolve("bad-private/diarization-model-v1/segmentation.int8.onnx")),"No corrupt final model");
        try (var entries=Files.list(scratch.resolve("bad-private/diarization-model-v1"))) {
            require(entries.findAny().isEmpty(),"Failed staging removed");
        }
        AtomicBoolean cancelled=new AtomicBoolean();
        DiarizationModel model=new DiarizationModel(context,cancelled::get);
        StringBuilder results=new StringBuilder("{\"engine\":\"exact-production-Java-adapter-with-real-sherpa-JNI\",\"windows\":[");
        try {
            require(model.process(new short[0]).isEmpty(),"Empty bounded input");
            expect(IllegalArgumentException.class,()->model.process(new short[480001]));
            AtomicReference<Throwable> threadError=new AtomicReference<>();
            Thread wrong=new Thread(()->{try { model.close(); } catch(Throwable failure) {threadError.set(failure);} });
            wrong.start(); wrong.join();
            require(threadError.get() instanceof IllegalStateException,"Cross-thread native free rejected");
            cancelled.set(true);
            expect(InterruptedIOException.class,()->model.process(new short[16000]));
            cancelled.set(false);
            String[] names={"A1","B","A2","ABA","silence30","short"};
            for(int i=0;i<names.length;i++) {
                short[] audio=pcm(scratch.resolve(names[i]+".pcm"));
                long started=System.nanoTime();
                List<DiarizationModel.Turn> turns=model.process(audio);
                long elapsed=(System.nanoTime()-started)/1000000;
                if(i!=0)results.append(',');
                results.append("{\"name\":\"").append(names[i]).append("\",\"samples\":").append(audio.length)
                    .append(",\"elapsedMs\":").append(elapsed).append(",\"turns\":").append(turns(turns)).append('}');
                for(DiarizationModel.Turn turn:turns) {
                    require(turn.startMs>=0 && turn.endMs<=audio.length*1000L/16000,"Bounded timestamps");
                    if(turn.embedding!=null) {
                        double norm=0;
                        for(float value:turn.embedding){require(Float.isFinite(value),"Finite embedding");norm+=value*value;}
                        require(turn.embedding.length==192 && Math.abs(norm-1)<0.0001,"Unit CAM++ 192-vector");
                    }
                    require(!turn.overlap || turn.embedding==null,"Never identify overlap");
                }
                if(names[i].equals("silence30")) require(turns.isEmpty(),"Silence must produce no turns");
                Arrays.fill(audio,(short)0);
            }
        } finally { model.close(); }
        model.close();
        expect(IllegalStateException.class,()->model.process(new short[16000]));
        // Count-based cancellation verifies the poll immediately after JNI process returned.
        AtomicInteger polls=new AtomicInteger();
        AtomicBoolean armed=new AtomicBoolean();
        try(DiarizationModel afterCall=new DiarizationModel(context,()->armed.get() && polls.incrementAndGet()>=3)) {
            armed.set(true);
            expect(InterruptedIOException.class,()->afterCall.process(new short[16000]));
            require(polls.get()==3,"Cancellation observed after bounded process call");
        }
        GlobalInferenceProof.run(context,scratch,evidence.getParent());
        results.append("],\"assertions\":").append(assertions).append('}');
        Files.writeString(evidence,results.toString()+"\n");
        System.out.println("Native inference and adapter lifecycle checks passed: "+assertions);
    }
}

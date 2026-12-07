package app.nottheomi.ai;

import android.content.Context;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

/** Real production global identities, not an oracle cluster count or text heuristic. */
final class GlobalInferenceProof {
    static void run(Context context,Path scratch,Path evidence)throws Exception{
        List<Integer> ids=new ArrayList<>();
        byte[] checkpoint=new byte[0];
        try(DiarizationModel model=new DiarizationModel(context,()->false)) {
            for(String name:new String[]{"A1","B","A2"}) {
                short[] source=NativeInferenceProof.pcm(scratch.resolve(name+".pcm"));
                short[] pcm=Arrays.copyOf(source,480000);Arrays.fill(source,(short)0);
                try(SpeakerReconciler identities=SpeakerReconciler.restore(checkpoint)) {
                    Arrays.fill(checkpoint,(byte)0);
                    SpeakerTranscript result=SpeakerTranscript.align(ids.size()*30000L,model.process(pcm),new TimedTranscript(List.of()),identities);
                    int dominant=-1;long longest=0;
                    for(SpeakerTranscript.Turn t:result.turns)if(t.endMs-t.startMs>longest){dominant=t.speaker;longest=t.endMs-t.startMs;}
                    ids.add(dominant);checkpoint=identities.checkpoint();
                }finally{Arrays.fill(pcm,(short)0);}
            }
            NativeInferenceProof.require(ids.equals(List.of(0,1,0)),"Real A-B-A persists across three independent windows and checkpoints: "+ids);
            Files.writeString(evidence.resolve("global-recurrence.json"),"{\"speakerIds\":"+ids+",\"checkpointRestoredBeforeEveryWindow\":true,\"productionReconciler\":\""+SpeakerReconciler.VERSION+"\"}\n");
            Arrays.fill(checkpoint,(byte)0);checkpoint=new byte[0];
            StringBuilder turns=new StringBuilder("[");int chunks=0;long offsetMs=0;
            try(InputStream in=Files.newInputStream(scratch.resolve("meeting120.pcm"))){
                while(true){byte[] bytes=in.readNBytes(960000);if(bytes.length==0)break;
                    short[] pcm=new short[bytes.length/2];ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);Arrays.fill(bytes,(byte)0);
                    try(SpeakerReconciler identities=SpeakerReconciler.restore(checkpoint)) {
                        Arrays.fill(checkpoint,(byte)0);
                        SpeakerTranscript result=SpeakerTranscript.align(offsetMs,model.process(pcm),new TimedTranscript(List.of()),identities);
                        for(SpeakerTranscript.Turn t:result.turns){if(turns.length()>1)turns.append(',');turns.append("{\"start\":").append(t.startMs/1000.0).append(",\"end\":").append(t.endMs/1000.0).append(",\"speaker\":\"").append(SpeakerReconciler.label(t.speaker)).append("\"}");}
                        checkpoint=identities.checkpoint();offsetMs+=pcm.length/16;chunks++;
                    }finally{Arrays.fill(pcm,(short)0);}
                }
            }
            NativeInferenceProof.require(chunks==4&&offsetMs==120000,"Four bounded public meeting windows");
            Files.writeString(evidence.resolve("meeting120-turns.json"),turns.append("]\n").toString());
        }finally{Arrays.fill(checkpoint,(byte)0);}
    }
}

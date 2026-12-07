package app.nottheomi.ai;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** Separate model phases: Whisper timing first, then sherpa. Reuses the bounded PCM scanner. */
final class SpeakerEngine {
    private SpeakerEngine() { }
    static void time(Recordings store, SpeakerStore.State entry, WhisperModel model, BooleanSupplier cancelled) throws Exception {
        RefinementEngine.runTimed(entry.totalBytes, entry.timingOffset,
                consumer -> store.forEachPcm(entry.id, consumer::accept), model::transcribeTimed,
                new RefinementEngine.TimedSink() {
                    public void commit(long before,long after,TimedTranscript text)throws Exception {
                        store.commitSpeakerTiming(entry.id,before,after,text); RefinementJobService.revision++;
                    }
                    public void complete() { }
                },cancelled);
    }
    static void run(Recordings store, SpeakerStore.State entry, DiarizationModel model, BooleanSupplier cancelled) throws Exception {
        try(SpeakerReconciler reconciler=SpeakerReconciler.restore(entry.checkpoint)) {
            Arrays.fill(entry.checkpoint,(byte)0);
            final SpeakerTranscript[] pending = new SpeakerTranscript[1];
            final long[] offset={entry.offsetBytes};
            RefinementEngine.run(entry.totalBytes,entry.offsetBytes,
                    consumer -> store.forEachPcm(entry.id,consumer::accept), samples -> {
                        TimedTranscript timing=store.speakerTiming(entry.id,offset[0]);
                        pending[0]=SpeakerTranscript.align(offset[0]/32,model.process(samples),timing,reconciler);
                        return "";
                    },new RefinementEngine.Sink(){
                        public void commit(long before,long after,String ignored)throws Exception{
                            byte[] checkpoint=reconciler.checkpoint();
                            try{store.commitSpeakers(entry.id,before,after,pending[0],checkpoint);}
                            finally{Arrays.fill(checkpoint,(byte)0);pending[0]=null;}
                            offset[0]=after;RefinementJobService.revision++;
                        }
                        public void complete()throws Exception{store.completeSpeakers(entry.id);}
                    },cancelled);
        }
    }
}

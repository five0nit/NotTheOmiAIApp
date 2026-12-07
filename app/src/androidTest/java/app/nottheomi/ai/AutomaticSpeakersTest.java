package app.nottheomi.ai;

import android.content.Context;
import android.test.InstrumentationTestCase;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;

/** PUBLIC AMI audio only, unique disposable encrypted store and key. No singleton/app library. */
@SuppressWarnings("deprecation")
public final class AutomaticSpeakersTest extends InstrumentationTestCase {
    public void testRealAudioTimedStorageGlobalRecurrenceAndRestart() throws Exception {
        ExecutorService worker=Executors.newSingleThreadExecutor();
        try {worker.submit(()->{try{exercise();return null;}catch(Exception e){throw new RuntimeException(e);}}).get(15,TimeUnit.MINUTES);}
        finally{worker.shutdownNow();}
    }
    public void testPendingBatchStaysStableAcrossTimingCheckpoints() throws Exception {
        Context context=getInstrumentation().getTargetContext();String token=UUID.randomUUID().toString();
        String database="automatic-speakers-queue-test-"+token+".db",alias="app.nottheomi.ai.test.speakers."+token;
        Recordings store=new Recordings(context,database,alias);
        try {
            for(int i=0;i<13;i++) {
                String id=store.create().id;store.appendAudio(id,new byte[]{0,0},2);
                store.appendText(id,"SYNTHETIC QUEUE FIXTURE");store.finish(id,"saved");
            }
            List<SpeakerStore.State> first=store.pendingSpeakers();assertEquals(12,first.size());
            TimedTranscript timing=new TimedTranscript(Collections.singletonList(new TimedTranscript.Segment(0,1," fixture")));
            for(SpeakerStore.State job:first)store.commitSpeakerTiming(job.id,0,2,timing);
            List<SpeakerStore.State> second=store.pendingSpeakers();assertEquals(12,second.size());
            for(int i=0;i<first.size();i++) {
                assertEquals("Checkpoint replacement must not reshuffle a bounded batch",first.get(i).id,second.get(i).id);
                assertFalse("Every selected item has timing",second.get(i).needsTiming());
            }
            store.closeForTest();store=new Recordings(context,database,alias);
            List<SpeakerStore.State> reopened=store.pendingSpeakers();assertEquals(12,reopened.size());
            for(int i=0;i<first.size();i++)assertEquals(first.get(i).id,reopened.get(i).id);
        } finally {
            store.closeForTest();context.deleteDatabase(database);
            KeyStore keys=KeyStore.getInstance("AndroidKeyStore");keys.load(null);keys.deleteEntry(alias);
        }
    }
    private void exercise()throws Exception{
        Context context=getInstrumentation().getTargetContext();String token=UUID.randomUUID().toString();
        String database="automatic-speakers-test-"+token+".db",alias="app.nottheomi.ai.test.speakers."+token;
        Recordings store=new Recordings(context,database,alias);
        String id=null;
        try{
            id=store.create().id;
            try(InputStream in=getInstrumentation().getContext().getAssets().open("automatic-aba.pcm")){
                byte[] b=new byte[32000];int n;while((n=in.read(b))!=-1)store.appendAudio(id,b,n);Arrays.fill(b,(byte)0);
            }
            store.appendText(id,"PUBLIC AMI ORIGINAL DRAFT SENTINEL");store.finish(id,"saved");
            assertEquals("pending",store.speakerState(id));
            String modelPath=ModelInstaller.prepare(context,()->false).getAbsolutePath();
            try(WhisperModel whisper=new WhisperModel(modelPath)){
                RefinementJobService.refine(store,store.refinement(id),whisper,()->false);
            }
            String plainBefore=store.find(id).text;
            assertFalse("Native timed ASR text",plainBefore.isEmpty());
            assertEquals(2880000L,store.speakerJob(id).timingOffset);
            assertTrue("Native word-level timing persisted",store.speakerTiming(id,0).segments.size()>1);
            final Recordings firstStore=store;final String savedId=id;
            java.util.function.BooleanSupplier pause=()->{try{return firstStore.speakerJob(savedId).offsetBytes>=960000;}catch(Exception e){throw new RuntimeException(e);}};
            try(DiarizationModel model=new DiarizationModel(context,pause)){
                try{SpeakerEngine.run(store,store.speakerJob(id),model,pause);fail("Expected pause after first durable window");}
                catch(RefinementEngine.Paused expected) { }
            }
            assertEquals(960000L,store.speakerJob(id).offsetBytes);
            assertEquals("pending",store.speakerState(id));
            try{store.exportAutomaticSpeakers(id,new ByteArrayOutputStream());fail("Partial labels must not be published");}catch(IllegalStateException expected){ }
            store.closeForTest();store=new Recordings(context,database,alias);
            assertEquals(960000L,store.speakerJob(id).offsetBytes);
            try(DiarizationModel model=new DiarizationModel(context,()->false)){
                SpeakerEngine.run(store,store.speakerJob(id),model,()->false);
            }
            assertEquals("complete",store.speakerState(id));
            assertEquals(0,dominant(store.speakerChunk(id,0)));
            assertEquals(1,dominant(store.speakerChunk(id,1)));
            assertEquals(0,dominant(store.speakerChunk(id,2)));
            ByteArrayOutputStream labeled=new ByteArrayOutputStream();store.exportLabeledText(id,labeled);
            String text=labeled.toString("UTF-8");assertTrue(text.contains("Speaker A:"));assertTrue(text.contains("Speaker B:"));
            assertEquals(plainBefore,store.find(id).text);
            assertEquals("PUBLIC AMI ORIGINAL DRAFT SENTINEL",store.find(id).liveText);
            assertEquals(0,store.speakerJob(id).checkpoint.length); // no retained voice vectors on completion
            assertTrue("Automatic-only labels available to email UI",store.hasLabeledText(id));
            TranscriptShareProvider provider=new TranscriptShareProvider();
            android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();
            info.authority=context.getPackageName()+".transcript-share";info.exported=false;info.grantUriPermissions=true;
            provider.attachInfo(context,info);
            android.net.Uri attachment=TranscriptShareProvider.issue(context,store,id,true,TranscriptShareProvider.LIFETIME_MILLIS);
            try {
                store.saveSpeakerText(id,"Manual person: my explicit override");
                try(android.database.Cursor cursor=provider.query(attachment,null,null,null,null)) {
                    assertTrue(cursor.moveToFirst());
                    assertEquals(text.getBytes(StandardCharsets.UTF_8).length,
                            cursor.getLong(cursor.getColumnIndexOrThrow(android.provider.OpenableColumns.SIZE)));
                }
                for(int attempt=0;attempt<2;attempt++) {
                    ByteArrayOutputStream bytesOut=new ByteArrayOutputStream();
                    try(InputStream in=new android.os.ParcelFileDescriptor.AutoCloseInputStream(provider.openFile(attachment,"r"))) {
                        byte[] buffer=new byte[4096];int n;while((n=in.read(buffer))!=-1)bytesOut.write(buffer,0,n);
                    }
                    assertEquals("Published automatic attachment stays immutable after a manual override",text,bytesOut.toString("UTF-8"));
                }
            } finally {TranscriptShareProvider.revoke(attachment);}
            store.retrySpeakers(id);labeled.reset();store.exportLabeledText(id,labeled);
            assertEquals("Manual person: my explicit override",labeled.toString("UTF-8"));
            assertTrue(store.automaticSpeakerPreview(id).contains("Speaker A:"));
            // Read every retained byte through authenticated bounded PCM chunks.
            final long[] bytes={0};store.forEachPcm(id,b->bytes[0]+=b.length);assertEquals(2880000L,bytes[0]);
            android.util.Log.i("AutomaticSpeakersTest","PASS_REAL_NATIVE_TIMED_ENCRYPTED_RESTART_ABA speakers=[0,1,0]");
        }finally{
            store.closeForTest();context.deleteDatabase(database);
            KeyStore keys=KeyStore.getInstance("AndroidKeyStore");keys.load(null);keys.deleteEntry(alias);
        }
    }
    private static int dominant(SpeakerTranscript result){Map<Integer,Long> durations=new HashMap<>();for(SpeakerTranscript.Turn t:result.turns)durations.merge(t.speaker,t.endMs-t.startMs,Long::sum);int id=-1;long maximum=0;for(Map.Entry<Integer,Long> e:durations.entrySet())if(e.getValue()>maximum){maximum=e.getValue();id=e.getKey();}return id;}
}

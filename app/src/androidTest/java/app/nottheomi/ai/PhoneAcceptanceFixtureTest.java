package app.nottheomi.ai;

import android.content.Context;
import android.test.InstrumentationTestCase;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/** Public fixture only. Exact package and empty-store gates protect the owner's library. */
@SuppressWarnings("deprecation")
public final class PhoneAcceptanceFixtureTest extends InstrumentationTestCase {
    public void testCreatePublicWhisperFixtureForEmail() throws Exception {
        Context context=getInstrumentation().getTargetContext();
        assertEquals("app.nottheomi.ai.acceptance",context.getPackageName());
        assertFalse(CaptureService.active);assertFalse(OmiCaptureService.active);
        Recordings store=Recordings.get(context);
        assertTrue("Fresh isolated acceptance library required",store.recent(1).isEmpty());
        byte[] wav;
        try(InputStream in=getInstrumentation().getContext().getAssets().open("jfk.wav");
            ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] block=new byte[8192];int count;
            while((count=in.read(block))!=-1)out.write(block,0,count);
            wav=out.toByteArray();
        }
        ByteBuffer buffer=ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);byte[] pcm=null;
        for(int at=12;at+8<=wav.length;) {
            int length=buffer.getInt(at+4);
            if(length<0||length>wav.length-at-8)break;
            if(new String(wav,at,4,StandardCharsets.US_ASCII).equals("data")) {
                pcm=Arrays.copyOfRange(wav,at+8,at+8+length);break;
            }
            at+=8+length+(length&1);
        }
        Arrays.fill(wav,(byte)0);assertNotNull("Pinned public fixture PCM required",pcm);
        Recordings.Session session=store.create();
        try {
            store.rename(session.id,"OMI ACCEPTANCE TEST - PUBLIC JFK AUDIO");
            for(int at=0;at<pcm.length;at+=3200) {
                byte[] block=Arrays.copyOfRange(pcm,at,Math.min(at+3200,pcm.length));
                store.appendAudio(session.id,block,block.length);Arrays.fill(block,(byte)0);
            }
            store.appendText(session.id,"PUBLIC FIXTURE ONLY - no microphone recording or private transcript.");
            store.finish(session.id,"saved");
            try(WhisperModel model=new WhisperModel(ModelInstaller.prepare(context).getAbsolutePath())) {
                RefinementJobService.refine(store,store.refinement(session.id),model,()->false);
            }
            Recordings.Session complete=store.find(session.id);
            assertEquals("complete",complete.transcriptState);
            assertTrue(complete.text.toLowerCase(Locale.ROOT).contains("country"));
            assertEquals(pcm.length,complete.bytes);
            ByteArrayOutputStream exported=new ByteArrayOutputStream();store.exportText(session.id,exported);
            assertEquals(complete.text,exported.toString("UTF-8"));
            ByteArrayOutputStream audio=new ByteArrayOutputStream();store.exportWav(session.id,audio);
            assertTrue(Arrays.equals(pcm,Arrays.copyOfRange(audio.toByteArray(),44,audio.size())));
            System.out.println("PHONE_PUBLIC_FIXTURE final=complete encrypted_audio_unchanged=true text_export_exact=true private_store_access=false");
            // Leave only this public fixture for the explicitly approved real email UI check.
        } finally {Arrays.fill(pcm,(byte)0);}
    }
}

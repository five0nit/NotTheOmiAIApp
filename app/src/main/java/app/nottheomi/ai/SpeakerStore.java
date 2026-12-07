package app.nottheomi.ai;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.*;
import java.util.*;

/** Encrypted additive derived store. Caller holds Recordings' lock/transaction.
 * Audio, ordinary transcripts and manual copies are never changed here. */
final class SpeakerStore {
    static final long WINDOW_BYTES=960000;
    static final String VERSION=DiarizationModel.MODEL_VERSION+":"+SpeakerReconciler.VERSION+":whisper-word-v1";
    interface Crypto {byte[] encrypt(String id,String kind,long sequence,byte[] plain)throws Exception;byte[] decrypt(String id,String kind,long sequence,byte[] envelope,int limit)throws Exception;}
    final SQLiteDatabase db;final Crypto crypto;
    SpeakerStore(SQLiteDatabase db,Crypto crypto){this.db=db;this.crypto=crypto;}
    static final class State {
        final String id;long totalBytes,timingOffset,offsetBytes;String status="pending";byte[] checkpoint=new byte[0];
        State(String id,long total){this.id=id;totalBytes=total;}
        boolean needsTiming(){return timingOffset<totalBytes;}
    }
    static void create(SQLiteDatabase db){
        db.execSQL("CREATE TABLE automatic_speakers(session_id TEXT PRIMARY KEY NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,envelope BLOB NOT NULL)");
        db.execSQL("CREATE TABLE automatic_speaker_chunks(session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,kind TEXT NOT NULL CHECK(kind IN ('timing','labels')),sequence INTEGER NOT NULL CHECK(sequence>=0),envelope BLOB NOT NULL,PRIMARY KEY(session_id,kind,sequence))");
    }
    void enqueue(String id,long total)throws Exception {State state=load(id);if(state==null)save(new State(id,total));else if("failed".equals(state.status)){state.status="pending";save(state);} }
    State load(String id)throws Exception {
        try(Cursor c=db.rawQuery("SELECT envelope FROM main.automatic_speakers WHERE session_id=?",new String[]{id})){
            if(!c.moveToFirst())return null;
            byte[] b=crypto.decrypt(id,"automatic-speakers-manifest",0,c.getBlob(0),65536);
            try(DataInputStream in=new DataInputStream(new ByteArrayInputStream(b))){
                if(!VERSION.equals(in.readUTF()))throw new IOException("Speaker model revision differs; originals retained");
                State s=new State(id,in.readLong());s.timingOffset=in.readLong();s.offsetBytes=in.readLong();s.status=in.readUTF();int n=in.readInt();
                if(s.totalBytes<=0||(s.totalBytes&1)!=0||s.timingOffset<0||s.offsetBytes<0||s.offsetBytes>s.timingOffset||s.timingOffset>s.totalBytes||!validOffset(s.offsetBytes,s.totalBytes)||!validOffset(s.timingOffset,s.totalBytes)||!Arrays.asList("pending","failed","complete").contains(s.status)||n<0||n>32000||n>in.available())throw new IOException("Invalid speaker checkpoint");
                s.checkpoint=new byte[n];in.readFully(s.checkpoint);if(in.read()!=-1||("complete".equals(s.status)&&s.offsetBytes!=s.totalBytes))throw new IOException("Invalid speaker manifest");
                verifyCount(s,"timing",s.timingOffset);verifyCount(s,"labels",s.offsetBytes);return s;
            }finally{Arrays.fill(b,(byte)0);}
        }
    }
    private static boolean validOffset(long value,long total){return value==total||value%WINDOW_BYTES==0;}
    private void verifyCount(State s,String kind,long offset)throws IOException{
        long count=(offset+WINDOW_BYTES-1)/WINDOW_BYTES;
        try(Cursor c=db.rawQuery("SELECT COUNT(*),COALESCE(MIN(sequence),0),COALESCE(MAX(sequence),-1) FROM main.automatic_speaker_chunks WHERE session_id=? AND kind=?",new String[]{s.id,kind})){
            if(!c.moveToFirst()||c.getLong(0)!=count||(count>0&&(c.getLong(1)!=0||c.getLong(2)!=count-1)))throw new IOException("Speaker chunks differ from checkpoint");}
    }
    List<State> pending()throws Exception{
        List<State> result=new ArrayList<>();try(Cursor c=db.rawQuery("SELECT session_id FROM main.automatic_speakers ORDER BY session_id",null)){
            while(c.moveToNext()&&result.size()<12){try{State s=load(c.getString(0));if("pending".equals(s.status))result.add(s);}catch(IOException corrupt){/* Originals remain usable. Explicit view reports failure. */}}}return result;
    }
    void save(State s)throws Exception{
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();try(DataOutputStream out=new DataOutputStream(bytes)){out.writeUTF(VERSION);out.writeLong(s.totalBytes);out.writeLong(s.timingOffset);out.writeLong(s.offsetBytes);out.writeUTF(s.status);out.writeInt(s.checkpoint.length);out.write(s.checkpoint);}
        byte[] plain=bytes.toByteArray();try{ContentValues v=new ContentValues();v.put("session_id",s.id);v.put("envelope",crypto.encrypt(s.id,"automatic-speakers-manifest",0,plain));if(db.insertWithOnConflict("automatic_speakers",null,v,SQLiteDatabase.CONFLICT_REPLACE)<0)throw new IOException("Speaker checkpoint save failed");}finally{Arrays.fill(plain,(byte)0);}
    }
    private void put(String id,String kind,long index,byte[] plain)throws Exception{
        try{if(plain.length>SpeakerTranscript.MAX_BYTES)throw new IOException("Speaker chunk exceeds bound");ContentValues v=new ContentValues();v.put("session_id",id);v.put("kind",kind);v.put("sequence",index);v.put("envelope",crypto.encrypt(id,"automatic-speakers-"+kind,index,plain));db.insertOrThrow("automatic_speaker_chunks",null,v);}finally{Arrays.fill(plain,(byte)0);}
    }
    byte[] get(String id,String kind,long index)throws Exception{
        try(Cursor c=db.rawQuery("SELECT envelope FROM main.automatic_speaker_chunks WHERE session_id=? AND kind=? AND sequence=?",new String[]{id,kind,Long.toString(index)})){
            if(!c.moveToFirst())throw new IOException("Missing speaker chunk");return crypto.decrypt(id,"automatic-speakers-"+kind,index,c.getBlob(0),SpeakerTranscript.MAX_BYTES);}
    }
    void timing(String id,long before,long after,TimedTranscript text)throws Exception{
        State s=load(id);requireAdvance(s,before,after,true);put(id,"timing",before/WINDOW_BYTES,SpeakerTranscript.encodeTiming(text));s.timingOffset=after;save(s);
    }
    TimedTranscript timing(String id,long before)throws Exception{byte[] b=get(id,"timing",before/WINDOW_BYTES);try{return SpeakerTranscript.decodeTiming(b);}finally{Arrays.fill(b,(byte)0);}}
    void labels(String id,long before,long after,SpeakerTranscript text,byte[] checkpoint)throws Exception{
        State s=load(id);requireAdvance(s,before,after,false);if(s.timingOffset!=s.totalBytes)throw new IOException("Timing pass incomplete");put(id,"labels",before/WINDOW_BYTES,text.encode());Arrays.fill(s.checkpoint,(byte)0);s.checkpoint=checkpoint.clone();s.offsetBytes=after;save(s);Arrays.fill(s.checkpoint,(byte)0);
    }
    private static void requireAdvance(State s,long before,long after,boolean timing)throws IOException{
        if(s==null||!"pending".equals(s.status)||(timing?s.timingOffset:s.offsetBytes)!=before||after!=Math.min(s.totalBytes,before+WINDOW_BYTES)||after<=before)throw new IOException("Speaker checkpoint is no longer current");
    }
    void finish(String id)throws Exception{State s=load(id);if(s==null||s.offsetBytes!=s.totalBytes)throw new IOException("Speaker pass incomplete");s.status="complete";Arrays.fill(s.checkpoint,(byte)0);s.checkpoint=new byte[0];save(s);}
    void fail(String id)throws Exception{State s=load(id);if(s!=null&&"pending".equals(s.status)){s.status="failed";save(s);}}
    SpeakerTranscript labels(String id,long index)throws Exception{byte[] b=get(id,"labels",index);try{return SpeakerTranscript.decode(b);}finally{Arrays.fill(b,(byte)0);}}
}

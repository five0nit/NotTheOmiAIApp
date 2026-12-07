package app.nottheomi.ai;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** One bounded window's neural speaker activity plus native-timed words. */
final class SpeakerTranscript {
    static final int MAX_BYTES=1024*1024;
    static final class Turn {
        final long startMs,endMs; final int speaker;
        Turn(long start,long end,int speaker){this.startMs=start;this.endMs=end;this.speaker=speaker;}
    }
    final List<Turn> turns;
    final String text;
    SpeakerTranscript(List<Turn> turns,String text){this.turns=Collections.unmodifiableList(new ArrayList<>(turns));this.text=text;}
    static SpeakerTranscript align(long offsetMs,List<DiarizationModel.Turn> neural,TimedTranscript timed,SpeakerReconciler identities) {
        List<Turn> turns=new ArrayList<>();
        try {
            for(DiarizationModel.Turn turn:neural)turns.add(new Turn(offsetMs+turn.startMs,offsetMs+turn.endMs,
                    turn.overlap?-2:identities.identify(turn.embedding,turn.endMs-turn.startMs)));
        } finally {for(DiarizationModel.Turn turn:neural)if(turn.embedding!=null)Arrays.fill(turn.embedding,0);}
        StringBuilder output=new StringBuilder(),phrase=new StringBuilder();
        int previous=Integer.MIN_VALUE;long phraseStart=offsetMs;
        for(TimedTranscript.Segment word:timed.segments) {
            if(word.text.trim().isEmpty())continue;
            long start=offsetMs+word.startMs,end=offsetMs+Math.max(word.startMs+1,word.endMs);
            Map<Integer,Long> overlap=new HashMap<>();
            for(Turn turn:turns) {long n=Math.min(end,turn.endMs)-Math.max(start,turn.startMs);if(n>0)overlap.merge(turn.speaker,n,Long::sum);}
            int speaker=-1;long best=0,second=0;
            for(Map.Entry<Integer,Long> item:overlap.entrySet()) {long n=item.getValue();if(n>best){second=best;best=n;speaker=item.getKey();}else second=Math.max(second,n);}
            // Under-covered and boundary-straddling words are not forced onto a voice.
            if(best*2<end-start || (second>0 && best<second*2))speaker=-1;
            if(speaker!=previous && phrase.length()>0){append(output,phraseStart,previous,phrase.toString());phrase.setLength(0);}
            if(phrase.length()==0)phraseStart=start;
            phrase.append(word.text);previous=speaker;
        }
        if(phrase.length()>0)append(output,phraseStart,previous,phrase.toString());
        return new SpeakerTranscript(turns,output.toString());
    }
    private static void append(StringBuilder out,long ms,int speaker,String text){
        if(out.length()>0)out.append('\n');
        out.append(String.format(Locale.ROOT,"[%02d:%02d] ",ms/60000,(ms/1000)%60))
                .append(SpeakerReconciler.label(speaker)).append(": ").append(text.trim());
    }
    static byte[] encodeTiming(TimedTranscript timing)throws IOException{
        ByteArrayOutputStream b=new ByteArrayOutputStream();try(DataOutputStream out=new DataOutputStream(b)){
            out.writeInt(timing.segments.size());for(TimedTranscript.Segment s:timing.segments){out.writeLong(s.startMs);out.writeLong(s.endMs);writeText(out,s.text);}}
        return b.toByteArray();
    }
    static TimedTranscript decodeTiming(byte[] b)throws IOException{
        try(DataInputStream in=new DataInputStream(new ByteArrayInputStream(b))){int count=in.readInt();if(count<0||count>TimedTranscript.MAX_SEGMENTS)throw new IOException("Invalid timing count");
            List<TimedTranscript.Segment> list=new ArrayList<>();for(int i=0;i<count;i++)list.add(new TimedTranscript.Segment(in.readLong(),in.readLong(),readText(in)));if(in.read()!=-1)throw new IOException("Trailing timing data");return new TimedTranscript(list);
        }catch(IllegalArgumentException e){throw new IOException("Invalid timing data",e);}
    }
    byte[] encode()throws IOException{
        ByteArrayOutputStream b=new ByteArrayOutputStream();try(DataOutputStream out=new DataOutputStream(b)){out.writeInt(turns.size());for(Turn t:turns){out.writeLong(t.startMs);out.writeLong(t.endMs);out.writeInt(t.speaker);}writeText(out,text);}return b.toByteArray();
    }
    static SpeakerTranscript decode(byte[] b)throws IOException{
        try(DataInputStream in=new DataInputStream(new ByteArrayInputStream(b))){int count=in.readInt();if(count<0||count>8192)throw new IOException("Invalid turn count");List<Turn> list=new ArrayList<>();long previous=-1;
            for(int i=0;i<count;i++){long start=in.readLong(),end=in.readLong();int speaker=in.readInt();if(start<previous||end<=start||speaker< -2||speaker>=SpeakerReconciler.MAX_SPEAKERS)throw new IOException("Invalid speaker activity");previous=start;list.add(new Turn(start,end,speaker));}
            String text=readText(in);if(in.read()!=-1)throw new IOException("Trailing speaker data");return new SpeakerTranscript(list,text);}
    }
    static void writeText(DataOutputStream out,String text)throws IOException {byte[] b=text.getBytes(StandardCharsets.UTF_8);try{if(b.length>MAX_BYTES)throw new IOException("Derived text too large");out.writeInt(b.length);out.write(b);}finally{Arrays.fill(b,(byte)0);}}
    static String readText(DataInputStream in)throws IOException{int n=in.readInt();if(n<0||n>MAX_BYTES||n>in.available())throw new IOException("Invalid derived text");byte[] b=new byte[n];try{in.readFully(b);return new String(b,StandardCharsets.UTF_8);}finally{Arrays.fill(b,(byte)0);}}
}

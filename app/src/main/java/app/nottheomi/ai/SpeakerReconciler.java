package app.nottheomi.ai;

import java.io.*;
import java.util.*;

/** Recording-local, bounded online reconciliation of real CAM++ neural embeddings.
 * No enrollment, names, text features or cross-recording state. Stable first-occurrence IDs
 * survive checkpoint/resume. Ambiguous speech stays unknown rather than forcing an identity.
 */
final class SpeakerReconciler implements AutoCloseable {
    static final String VERSION = "campplus-online-v1-cos065-margin008-max32";
    static final int DIM = 192, MAX_SPEAKERS = 32;
    static final double MATCH = .65, MARGIN = .08;
    private final List<float[]> centroids = new ArrayList<>();
    private final List<Long> weights = new ArrayList<>();

    int identify(float[] vector, long durationMs) {
        if (vector == null || vector.length != DIM) return -1;
        double norm = 0;
        for (float x : vector) { if (!Float.isFinite(x)) return -1; norm += x * (double)x; }
        if (norm < 1e-12) return -1;
        float[] unit = vector.clone();
        for (int i=0;i<DIM;i++) unit[i] /= Math.sqrt(norm);
        try {
            int best = -1; double score = -2, second = -2;
            for (int i=0;i<centroids.size();i++) {
                double similarity = 0; float[] c=centroids.get(i);
                for(int d=0;d<DIM;d++) similarity += unit[d]*(double)c[d];
                if(similarity > score) { second=score; score=similarity; best=i; }
                else second=Math.max(second,similarity);
            }
            long weight=Math.min(10000,Math.max(1,durationMs));
            if(score>=MATCH) {
                if(score-second<MARGIN) return -1;
                float[] c=centroids.get(best); long old=Math.min(60000,weights.get(best));
                double length=0;
                for(int d=0;d<DIM;d++) { c[d]=(c[d]*old+unit[d]*weight)/(old+weight); length+=c[d]*(double)c[d]; }
                for(int d=0;d<DIM;d++) c[d]/=Math.sqrt(length);
                weights.set(best,Math.min(60000,old+weight));
                return best;
            }
            // Grey-zone evidence is not sufficient to create another identity.
            if(score>=MATCH-MARGIN || durationMs<700 || centroids.size()==MAX_SPEAKERS) return -1;
            centroids.add(unit.clone()); weights.add(weight); return centroids.size()-1;
        } finally { Arrays.fill(unit,0); }
    }

    byte[] checkpoint() throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(bytes)) {
            out.writeUTF(VERSION); out.writeInt(centroids.size());
            for(int i=0;i<centroids.size();i++) { out.writeLong(weights.get(i)); for(float x:centroids.get(i)) out.writeFloat(x); }
        }
        return bytes.toByteArray();
    }
    static SpeakerReconciler restore(byte[] bytes) throws IOException {
        SpeakerReconciler result=new SpeakerReconciler();
        if(bytes.length==0)return result;
        try(DataInputStream in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            if(!VERSION.equals(in.readUTF()))throw new IOException("Unsupported speaker checkpoint");
            int count=in.readInt(); if(count<0||count>MAX_SPEAKERS)throw new IOException("Invalid speaker checkpoint");
            for(int i=0;i<count;i++) {
                long weight=in.readLong(); float[] c=new float[DIM]; double norm=0;
                if(weight<=0||weight>60000)throw new IOException("Invalid speaker weight");
                for(int d=0;d<DIM;d++) { c[d]=in.readFloat(); if(!Float.isFinite(c[d]))throw new IOException("Invalid embedding");norm+=c[d]*(double)c[d]; }
                if(Math.abs(norm-1)>.01)throw new IOException("Invalid speaker vector");
                result.centroids.add(c);result.weights.add(weight);
            }
            if(in.read()!=-1)throw new IOException("Trailing speaker checkpoint");
            return result;
        } catch(IOException error) {result.close();throw error;}
    }
    static String label(int speaker) {
        if(speaker==-2)return "Overlapping speakers";
        if(speaker<0)return "Speaker unknown";
        StringBuilder value=new StringBuilder();
        for(int n=speaker+1;n>0;n=(n-1)/26)value.insert(0,(char)('A'+(n-1)%26));
        return "Speaker "+value;
    }
    @Override public void close(){for(float[] c:centroids)Arrays.fill(c,0);centroids.clear();weights.clear();}
}

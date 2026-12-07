package app.nottheomi.ai;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/** Real CPU Whisper with the public upstream JFK fixture, never private recordings. */
public final class TimedRealProbe {
    public static void main(String[] args) throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of(args[1]));
        short[] pcm = new short[bytes.length / 2];
        if (pcm.length > 480000 || pcm.length < 1600 || (bytes.length & 1) != 0)
            throw new AssertionError("Invalid public fixture PCM");
        try {
            for (int i = 0; i < pcm.length; i++) pcm[i] = (short) ((bytes[i * 2] & 255) | (bytes[i * 2 + 1] << 8));
            Arrays.fill(bytes, (byte) 0);
            try (WhisperModel model = new WhisperModel(args[0])) {
                TimedTranscript timed = model.transcribeTimed(pcm);
                String text = timed.text().toLowerCase(Locale.ROOT);
                if (!text.contains("country") || !text.contains("ask") || timed.segments.size() < 10)
                    throw new AssertionError("Public JFK fixture not recognized as timed words");
                long previous = -1;
                StringBuilder ranges = new StringBuilder();
                for (TimedTranscript.Segment segment : timed.segments) {
                    if (segment.startMs < previous || segment.endMs < segment.startMs || segment.endMs > (pcm.length + 15L) / 16)
                        throw new AssertionError("Native timing outside real public fixture");
                    previous = segment.startMs;
                    if (ranges.length() > 0) ranges.append(',');
                    ranges.append('[').append(segment.startMs).append(',').append(segment.endMs).append(']');
                }
                String ordinary = model.transcribe(pcm).toLowerCase(Locale.ROOT);
                if (!ordinary.contains("country") || !ordinary.contains("ask"))
                    throw new AssertionError("Ordinary transcription regressed");
                System.out.println("{\"result\":\"PASS_REAL_TIMED_WHISPER_HOST\",\"fixture\":\"upstream public jfk.wav\",\"samples\":"
                        + pcm.length + ",\"segments\":" + timed.segments.size() + ",\"ranges_ms\":[" + ranges
                        + "],\"ordinary_api_passed\":true}");
            }
        } finally { Arrays.fill(bytes, (byte) 0); Arrays.fill(pcm, (short) 0); }
    }
}

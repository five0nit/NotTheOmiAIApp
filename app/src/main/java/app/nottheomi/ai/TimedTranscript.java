package app.nottheomi.ai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Immutable native-aligned text for one <=30-second, 16kHz PCM decode window. */
public final class TimedTranscript {
    public static final int MAX_SEGMENTS = 4096;
    public static final int MAX_TEXT_CHARS = 32768;
    public static final long MAX_DURATION_MS = 30000;

    /** Whisper fragments in decode order; times are local, not recording-absolute. */
    public final List<Segment> segments;

    public static final class Segment {
        public final long startMs, endMs;
        /** Exact fragment, including native word-leading whitespace and punctuation. */
        public final String text;

        public Segment(long startMs, long endMs, String text) {
            if (startMs < 0 || endMs < startMs || endMs > MAX_DURATION_MS || text == null)
                throw new IllegalArgumentException("Invalid timed transcript segment");
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }
    }

    public TimedTranscript(List<Segment> segments) {
        if (segments == null || segments.size() > MAX_SEGMENTS)
            throw new IllegalArgumentException("Invalid timed transcript segments");
        ArrayList<Segment> copy = new ArrayList<>(segments.size());
        int chars = 0;
        long previousStart = -1;
        for (Segment segment : segments) {
            if (segment == null || segment.startMs < previousStart
                    || segment.text.length() > MAX_TEXT_CHARS - chars)
                throw new IllegalArgumentException("Invalid timed transcript ordering or size");
            chars += segment.text.length();
            previousStart = segment.startMs;
            copy.add(segment);
        }
        this.segments = Collections.unmodifiableList(copy);
    }

    /** Join the original native fragments, without labels, timestamps or inserted spaces. */
    public String text() {
        StringBuilder result = new StringBuilder();
        for (Segment segment : segments) result.append(segment.text);
        return result.toString().trim();
    }
}

package app.nottheomi.ai;

import java.io.IOException;

/** One native context. Serial inference/close; cancellation never waits for inference. */
public final class WhisperModel implements AutoCloseable {
    private volatile long handle;
    private volatile boolean cancelled;

    public WhisperModel(String absoluteFilePath) throws IOException {
        handle = WhisperNative.openFile(absoluteFilePath);
        if (handle == 0) throw new IOException("Whisper model initialization failed");
    }

    synchronized String transcribe(short[] pcm) throws IOException {
        if (handle == 0 || cancelled) throw new IOException("Whisper model unavailable");
        String text = WhisperNative.transcribe(handle, pcm,
                Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors())));
        if (cancelled) throw new IOException("Whisper inference cancelled");
        if (text == null) throw new IOException("Whisper returned no result");
        return text.trim();
    }

    /** Native word/phrase timings in milliseconds relative to this decode window.
     * Like transcribe(), the caller owns and must wipe pcm after this call.
     */
    public synchronized TimedTranscript transcribeTimed(short[] pcm) throws IOException {
        if (handle == 0 || cancelled) throw new IOException("Whisper model unavailable");
        TimedTranscript result = WhisperNative.transcribeTimed(handle, pcm,
                Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors())));
        if (cancelled) throw new IOException("Whisper inference cancelled");
        if (result == null) throw new IOException("Whisper returned no result");
        return result;
    }

    public void cancel() {
        cancelled = true;
        long current = handle;
        if (current != 0) WhisperNative.cancel(current);
    }

    @Override public void close() {
        cancel();
        synchronized (this) {
            long current = handle;
            handle = 0;
            if (current != 0) WhisperNative.close(current);
        }
    }
}

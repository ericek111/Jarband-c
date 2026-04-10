package eu.lixko.jarband.audio;

import javax.sound.sampled.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Audio output using Java's native sound API (javax.sound.sampled).
 *
 * Features:
 * - Supports mono and stereo output
 * - Buffered playback with configurable latency
 * - Lock-free ring buffer for zero-allocation streaming
 *
 * Buffer design:
 * - Single pre-allocated ring buffer shared between producer and consumer
 * - Atomic read/write positions for lock-free operation
 * - No allocations during normal operation
 */
public class AudioOutput implements AutoCloseable {

    /** Audio format parameters */
    private final int sampleRate;
    private final int channels;
    private final int bitsPerSample = 16;

    /** Audio line for playback */
    private SourceDataLine audioLine;

    /** Audio format */
    private AudioFormat audioFormat;

    /** Whether the output is running */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** Playback thread */
    private Thread playbackThread;

    /** Target latency in milliseconds */
    private int targetLatencyMs = 50;

    /** Volume (0.0 to 1.0) */
    private volatile float volume = 1.0f;

    /** Muted state */
    private volatile boolean muted = false;

    /** Ring buffer for audio data (bytes) */
    private byte[] ringBuffer;
    private final AtomicInteger writePos = new AtomicInteger(0);
    private final AtomicInteger readPos = new AtomicInteger(0);

    /** Lock for thread-safe writes from multiple concurrent DSP workers */
    private final Object writeLock = new Object();

    /** Ring buffer size (must be power of 2 for efficient masking) */
    private int ringBufferSize;
    private int ringBufferMask;

    /** Temporary buffer for playback thread to read chunks */
    private byte[] playbackBuffer;
    private static final int PLAYBACK_CHUNK_SIZE = 2048; // bytes

    /**
     * Create an audio output.
     *
     * @param sampleRate sample rate in Hz (typically 48000)
     * @param stereo true for stereo, false for mono
     */
    public AudioOutput(int sampleRate, boolean stereo) {
        this.sampleRate = sampleRate;
        this.channels = stereo ? 2 : 1;

        // Calculate ring buffer size: enough for ~200ms of audio, power of 2
        int bytesPerSample = channels * (bitsPerSample / 8);
        int samplesFor200ms = (sampleRate * 200) / 1000;
        this.ringBufferSize = roundUpToPowerOf2(samplesFor200ms * bytesPerSample);
        this.ringBufferMask = ringBufferSize - 1;
        this.ringBuffer = new byte[ringBufferSize];
        this.playbackBuffer = new byte[PLAYBACK_CHUNK_SIZE];
    }

    /**
     * Start the audio output.
     */
    public void start() throws LineUnavailableException {
        if (running.get()) {
            return;
        }

        // Create audio format: 16-bit signed PCM, little-endian
        audioFormat = new AudioFormat(
                AudioFormat.Encoding.PCM_SIGNED,
                sampleRate,
                bitsPerSample,
                channels,
                channels * (bitsPerSample / 8), // frame size
                sampleRate,
                false // little-endian
        );

        // Find the default playback device
        Mixer.Info playbackDev = Stream.of(AudioSystem.getMixerInfo())
                .filter(mixer -> mixer.getName().endsWith("[default]"))
                .findFirst()
                .orElse(null);

        // Get a source data line from the default device
        if (playbackDev != null) {
            audioLine = AudioSystem.getSourceDataLine(audioFormat, playbackDev);
        } else {
            // Fallback to system default
            DataLine.Info info = new DataLine.Info(SourceDataLine.class, audioFormat);
            if (!AudioSystem.isLineSupported(info)) {
                throw new LineUnavailableException("Audio format not supported: " + audioFormat);
            }
            audioLine = (SourceDataLine) AudioSystem.getLine(info);
        }

        // Open with buffer size based on target latency
        int bufferSizeFrames = (sampleRate * targetLatencyMs) / 1000;
        int bufferBytes = bufferSizeFrames * channels * (bitsPerSample / 8) * 4;
        audioLine.open(audioFormat, bufferBytes);
        audioLine.start();

        running.set(true);

        // Start playback thread
        playbackThread = new Thread(this::playbackLoop, "AudioOutput-Playback");
        playbackThread.setDaemon(true);
        playbackThread.start();

        System.out.println("Audio output started: " + audioFormat);
    }

    /**
     * Stop the audio output.
     */
    public void stop() {
        running.set(false);

        if (playbackThread != null) {
            playbackThread.interrupt();
            try {
                playbackThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            playbackThread = null;
        }

        if (audioLine != null) {
            audioLine.stop();
            audioLine.flush();
            audioLine.close();
            audioLine = null;
        }

        // Reset ring buffer positions
        writePos.set(0);
        readPos.set(0);
    }

    /**
     * Write audio samples to the output.
     * This method is non-blocking; samples are written to ring buffer.
     *
     * @param samples float samples (-1.0 to 1.0), mono or interleaved stereo
     */
    public void write(float[] samples) {
        if (samples == null) return;
        write(samples, samples.length);
    }

    /**
     * Write audio samples to the output with explicit length.
     * Thread-safe: synchronized to protect the ring buffer from concurrent
     * writes issued by multiple DSP worker threads.
     *
     * @param samples float samples (-1.0 to 1.0), mono or interleaved stereo
     * @param length number of valid samples in the buffer
     */
    public void write(float[] samples, int length) {
        if (!running.get() || samples == null || length == 0) {
            return;
        }

        // Ensure frame alignment
        int frameSize = channels;
        int alignedLength = (length / frameSize) * frameSize;
        if (alignedLength == 0) {
            return;
        }

        int bytesNeeded = alignedLength * 2; // 16-bit = 2 bytes per sample

        synchronized (writeLock) {
            int currentWrite = writePos.get();
            int currentRead = readPos.get();

            // Calculate available space in ring buffer
            int available = ringBufferSize - ((currentWrite - currentRead) & ringBufferMask) - 1;

            if (bytesNeeded > available) {
                // Buffer overflow - drop oldest samples by advancing read position
                int bytesToDrop = bytesNeeded - available;
                readPos.addAndGet(bytesToDrop);
            }

            // Convert and write directly to ring buffer
            float effectiveVolume = muted ? 0.0f : volume;

            for (int i = 0; i < alignedLength; i++) {
                float sample = samples[i] * effectiveVolume;
                sample = Math.clamp(sample, -1.0f, 1.0f);
                short pcm = (short) (sample * 32767);

                int pos = (currentWrite + i * 2) & ringBufferMask;
                ringBuffer[pos] = (byte) (pcm & 0xFF);
                ringBuffer[(pos + 1) & ringBufferMask] = (byte) ((pcm >> 8) & 0xFF);
            }

            writePos.set((currentWrite + bytesNeeded) & ringBufferMask);
        }
    }

    /**
     * Playback loop running in a separate thread.
     */
    private void playbackLoop() {
        while (running.get()) {
            int currentWrite = writePos.get();
            int currentRead = readPos.get();

            // Calculate available bytes to read
            int available = (currentWrite - currentRead) & ringBufferMask;

            if (available == 0) {
                // No data available, write silence to prevent underrun
                java.util.Arrays.fill(playbackBuffer, (byte) 0);
                audioLine.write(playbackBuffer, 0, PLAYBACK_CHUNK_SIZE);
                continue;
            }

            // Read up to PLAYBACK_CHUNK_SIZE bytes
            int toRead = Math.min(available, PLAYBACK_CHUNK_SIZE);

            // Copy from ring buffer to playback buffer
            for (int i = 0; i < toRead; i++) {
                playbackBuffer[i] = ringBuffer[(currentRead + i) & ringBufferMask];
            }

            // Pad with silence if we don't have enough
            if (toRead < PLAYBACK_CHUNK_SIZE) {
                java.util.Arrays.fill(playbackBuffer, toRead, PLAYBACK_CHUNK_SIZE, (byte) 0);
            }

            // Update read position
            readPos.set((currentRead + toRead) & ringBufferMask);

            // Write to audio line (this blocks until the audio system is ready)
            audioLine.write(playbackBuffer, 0, PLAYBACK_CHUNK_SIZE);
        }
    }

    /**
     * Round up to the next power of 2.
     */
    private static int roundUpToPowerOf2(int n) {
        if (n <= 0) return 1;
        n--;
        n |= n >> 1;
        n |= n >> 2;
        n |= n >> 4;
        n |= n >> 8;
        n |= n >> 16;
        return n + 1;
    }

    /**
     * Get the sample rate.
     */
    public int getSampleRate() {
        return sampleRate;
    }

    /**
     * Get the number of channels.
     */
    public int getChannels() {
        return channels;
    }

    /**
     * Check if stereo.
     */
    public boolean isStereo() {
        return channels == 2;
    }

    /**
     * Check if running.
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Get the volume.
     */
    public float getVolume() {
        return volume;
    }

    /**
     * Set the volume (0.0 to 1.0).
     */
    public void setVolume(float volume) {
        this.volume = Math.clamp(volume, 0.0f, 1.0f);
    }

    /**
     * Check if muted.
     */
    public boolean isMuted() {
        return muted;
    }

    /**
     * Set muted state.
     */
    public void setMuted(boolean muted) {
        this.muted = muted;
    }

    /**
     * Toggle mute.
     */
    public void toggleMute() {
        this.muted = !this.muted;
    }

    /**
     * Get the target latency in milliseconds.
     */
    public int getTargetLatencyMs() {
        return targetLatencyMs;
    }

    /**
     * Set the target latency. Requires restart to take effect.
     */
    public void setTargetLatencyMs(int latencyMs) {
        this.targetLatencyMs = Math.max(10, Math.min(500, latencyMs));
    }

    /**
     * Get the current buffer fill level (0.0 to 1.0).
     */
    public float getBufferLevel() {
        int currentWrite = writePos.get();
        int currentRead = readPos.get();
        int available = (currentWrite - currentRead) & ringBufferMask;
        return (float) available / ringBufferSize;
    }

    /**
     * Flush all buffered audio.
     */
    public void flush() {
        writePos.set(0);
        readPos.set(0);
        if (audioLine != null) {
            audioLine.flush();
        }
    }

    /**
     * List available audio output devices.
     */
    public static String[] getAvailableDevices() {
        Mixer.Info[] mixers = AudioSystem.getMixerInfo();
        java.util.List<String> devices = new java.util.ArrayList<>();

        for (Mixer.Info info : mixers) {
            Mixer mixer = AudioSystem.getMixer(info);
            Line.Info[] lineInfos = mixer.getSourceLineInfo();

            for (Line.Info lineInfo : lineInfos) {
                if (lineInfo instanceof DataLine.Info) {
                    devices.add(info.getName());
                    break;
                }
            }
        }

        return devices.toArray(new String[0]);
    }

    @Override
    public void close() {
        stop();
    }
}

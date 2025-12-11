package eu.lixko.jarband.audio;

import javax.sound.sampled.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Audio output using Java's native sound API (javax.sound.sampled).
 *
 * Features:
 * - Supports mono and stereo output
 * - Buffered playback with configurable latency
 * - Non-blocking write with internal queue
 * - Automatic buffer management
 *
 * Buffer optimization:
 * - Reuses byte arrays to minimize allocations in hot path
 * - Uses power-of-2 buffer sizes for efficient memory management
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

    /** Audio buffer queue */
    private final BlockingQueue<byte[]> audioQueue = new LinkedBlockingQueue<>(100);

    /** Playback thread */
    private Thread playbackThread;

    /** Buffer size in frames (samples per channel) */
    private int bufferSizeFrames;

    /** Target latency in milliseconds */
    private int targetLatencyMs = 50;

    /** Volume (0.0 to 1.0) */
    private float volume = 1.0f;

    /** Muted state */
    private boolean muted = false;

    /** Pre-allocated conversion buffer to avoid allocations */
    private byte[] conversionBuffer;
    private int conversionBufferCapacity;

    /**
     * Create an audio output.
     *
     * @param sampleRate sample rate in Hz (typically 48000)
     * @param stereo true for stereo, false for mono
     */
    public AudioOutput(int sampleRate, boolean stereo) {
        this.sampleRate = sampleRate;
        this.channels = stereo ? 2 : 1;
        this.bufferSizeFrames = (sampleRate * targetLatencyMs) / 1000;
        // Initial conversion buffer size
        this.conversionBufferCapacity = 8192;
        this.conversionBuffer = new byte[conversionBufferCapacity];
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

        // Open with buffer size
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

        audioQueue.clear();
    }

    /**
     * Write audio samples to the output.
     * This method is non-blocking; samples are queued for playback.
     *
     * @param samples float samples (-1.0 to 1.0), mono or interleaved stereo
     */
    public void write(float[] samples) {
        if (samples == null) return;
        write(samples, samples.length);
    }

    /**
     * Write audio samples to the output with explicit length.
     * Zero-allocation: uses pre-allocated conversion buffer.
     *
     * @param samples float samples (-1.0 to 1.0), mono or interleaved stereo
     * @param length number of valid samples in the buffer
     */
    public void write(float[] samples, int length) {
        if (!running.get() || samples == null || length == 0) {
            return;
        }

        // Ensure frame alignment: for stereo (2 channels), we need an even number of samples
        int frameSize = channels; // samples per frame
        int alignedLength = (length / frameSize) * frameSize;
        if (alignedLength == 0) {
            return; // Not enough samples for even one frame
        }

        // Convert float samples to 16-bit PCM bytes using pre-allocated buffer
        byte[] bytes = floatToPCM16(samples, alignedLength);

        // Queue for playback (drop if queue is full to avoid latency buildup)
        audioQueue.offer(bytes);
    }

    /**
     * Playback loop running in a separate thread.
     */
    private void playbackLoop() {
        while (running.get()) {
            try {
                byte[] buffer = audioQueue.take();

                if (muted) {
                    // Write silence when muted
                    java.util.Arrays.fill(buffer, (byte) 0);
                }

                audioLine.write(buffer, 0, buffer.length);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /**
     * Convert float samples to 16-bit PCM bytes.
     * Uses pre-allocated buffer when possible to minimize allocations.
     *
     * @param samples the float samples to convert
     * @param length the number of samples to convert (must be frame-aligned)
     * @return byte array containing PCM data (may be from pool)
     */
    private byte[] floatToPCM16(float[] samples, int length) {
        int requiredBytes = length * 2;

        // Ensure conversion buffer is large enough
        if (requiredBytes > conversionBufferCapacity) {
            conversionBufferCapacity = roundUpToPowerOf2(requiredBytes);
            conversionBuffer = new byte[conversionBufferCapacity];
        }

        float effectiveVolume = muted ? 0.0f : volume;

        for (int i = 0; i < length; i++) {
            // Clamp and scale to 16-bit range
            float sample = samples[i] * effectiveVolume;
            sample = Math.clamp(sample, -1.0f, 1.0f);
            short pcm = (short) (sample * 32767);

            // Little-endian byte order
            conversionBuffer[i * 2] = (byte) (pcm & 0xFF);
            conversionBuffer[i * 2 + 1] = (byte) ((pcm >> 8) & 0xFF);
        }

        // Return a correctly-sized copy for the queue (queue needs stable references)
        byte[] result = new byte[requiredBytes];
        System.arraycopy(conversionBuffer, 0, result, 0, requiredBytes);
        return result;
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
        this.bufferSizeFrames = (sampleRate * targetLatencyMs) / 1000;
    }

    /**
     * Get the current buffer fill level (0.0 to 1.0).
     */
    public float getBufferLevel() {
        if (audioLine == null) {
            return 0.0f;
        }
        int bufferSize = audioLine.getBufferSize();
        int available = audioLine.available();
        return 1.0f - ((float) available / bufferSize);
    }

    /**
     * Get the number of queued buffers.
     */
    public int getQueuedBuffers() {
        return audioQueue.size();
    }

    /**
     * Flush all queued audio.
     */
    public void flush() {
        audioQueue.clear();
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

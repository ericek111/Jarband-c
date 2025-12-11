package eu.lixko.jarband.dsp;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Abstract base class for all demodulators.
 * Provides common functionality for filtering, resampling, and buffer management.
 *
 * Buffer management strategy:
 * - All intermediate buffers are managed by a BufferPool
 * - Output audio is written to a caller-provided buffer (zero-allocation demodulation)
 * - Buffers grow as needed but are never shrunk (reduces allocation churn)
 *
 * Subclasses implement the actual demodulation algorithm for specific modulation types.
 */
public abstract class Demodulator implements AutoCloseable {

    /** The type of this demodulator */
    protected final DemodulatorType type;

    /** Current input sample rate */
    protected double inputSampleRate;

    /** Target audio output sample rate (typically 48000 Hz) */
    protected double outputSampleRate;

    /** Current filter bandwidth in Hz */
    protected int bandwidth;

    /** Memory arena for native allocations */
    protected final Arena arena;

    /** Buffer pool for intermediate DSP buffers */
    protected final BufferPool bufferPool;

    /** Output buffer pool for audio samples */
    protected final FloatArrayPool outputPool;

    /** Whether the demodulator has been initialized */
    protected boolean initialized = false;

    /** Audio gain (linear scale) */
    protected float gain = 1.0f;

    /** Squelch level in dB (for FM modes) */
    protected float squelchLevel = -100.0f;

    /** Whether squelch is currently open */
    protected boolean squelchOpen = true;

    /** Buffer indices for the common buffers in BufferPool */
    protected static final int BUF_FILTERED = 0;
    protected static final int BUF_RESAMPLED = 1;
    protected static final int BUF_AUDIO_FILTERED = 2;
    protected static final int BUF_TEMP1 = 3;
    protected static final int BUF_TEMP2 = 4;
    protected static final int BUF_TEMP3 = 5;
    protected static final int BUF_TEMP4 = 6;
    protected static final int BUF_TEMP5 = 7;

    /** Output array index */
    protected static final int OUT_AUDIO = 0;

    /** Holder for number of output samples from resamplers */
    protected MemorySegment numOutputSamples;

    /**
     * Create a new demodulator.
     *
     * @param type the demodulator type
     * @param inputSampleRate the input sample rate in Hz
     * @param outputSampleRate the output audio sample rate in Hz
     */
    protected Demodulator(DemodulatorType type, double inputSampleRate, double outputSampleRate) {
        this.type = type;
        this.inputSampleRate = inputSampleRate;
        this.outputSampleRate = outputSampleRate;
        this.bandwidth = type.getDefaultBandwidth();
        this.arena = Arena.ofShared();
        this.bufferPool = new BufferPool(arena, 16);
        this.outputPool = new FloatArrayPool(4);
        this.numOutputSamples = arena.allocate(ValueLayout.JAVA_INT);
    }

    /**
     * Initialize the demodulator with current settings.
     * Must be called before processing samples.
     */
    public abstract void initialize();

    /**
     * Reset the demodulator state (filters, etc).
     */
    public abstract void reset();

    /**
     * Process IQ samples and produce audio samples.
     * This method returns a newly allocated array for compatibility,
     * but prefer using demodulateInto() for zero-allocation processing.
     *
     * @param iqSamples input IQ samples (interleaved I, Q as floats)
     * @param numSamples number of complex samples
     * @return audio samples (mono for most modes, stereo interleaved L,R for WFM)
     */
    public float[] demodulate(MemorySegment iqSamples, int numSamples) {
        int maxOutputSamples = getExpectedOutputSamples(numSamples);
        float[] output = outputPool.getArray(OUT_AUDIO, maxOutputSamples);
        int actualSamples = demodulateInto(iqSamples, numSamples, output);

        // Return a correctly-sized array (unfortunately requires copy for API compatibility)
        // TODO: Consider changing API to return ArraySlice to avoid this copy
        if (actualSamples == output.length) {
            return output;
        }
        float[] result = new float[actualSamples];
        System.arraycopy(output, 0, result, 0, actualSamples);
        return result;
    }

    /**
     * Process IQ samples and write audio to a pre-allocated buffer.
     * This is the preferred method for zero-allocation processing.
     *
     * @param iqSamples input IQ samples (interleaved I, Q as floats)
     * @param numSamples number of complex samples
     * @param output pre-allocated output buffer (must be large enough)
     * @return number of audio samples written to output
     */
    public abstract int demodulateInto(MemorySegment iqSamples, int numSamples, float[] output);

    /**
     * Convenience method to demodulate from a float array.
     */
    public float[] demodulate(float[] iqSamples) {
        MemorySegment segment = bufferPool.getComplexBuffer(BUF_TEMP1, iqSamples.length / 2);
        BufferPool.copyFromFloatArray(iqSamples, segment, iqSamples.length);
        return demodulate(segment, iqSamples.length / 2);
    }

    /**
     * Get the demodulator type.
     */
    public DemodulatorType getType() {
        return type;
    }

    /**
     * Get the current bandwidth in Hz.
     */
    public int getBandwidth() {
        return bandwidth;
    }

    /**
     * Set the filter bandwidth.
     * May require reinitialization of filters.
     *
     * @param bandwidth new bandwidth in Hz
     */
    public void setBandwidth(int bandwidth) {
        int clampedBw = Math.clamp(bandwidth, type.getMinBandwidth(), type.getMaxBandwidth());
        if (this.bandwidth != clampedBw) {
            this.bandwidth = clampedBw;
            if (initialized) {
                onBandwidthChanged();
            }
        }
    }

    /**
     * Called when bandwidth changes. Subclasses should reinitialize filters as needed.
     */
    protected abstract void onBandwidthChanged();

    /**
     * Get the input sample rate.
     */
    public double getInputSampleRate() {
        return inputSampleRate;
    }

    /**
     * Set the input sample rate.
     * Requires reinitialization.
     */
    public void setInputSampleRate(double sampleRate) {
        if (this.inputSampleRate != sampleRate) {
            this.inputSampleRate = sampleRate;
            if (initialized) {
                initialize();
            }
        }
    }

    /**
     * Get the output audio sample rate.
     */
    public double getOutputSampleRate() {
        return outputSampleRate;
    }

    /**
     * Get the audio gain.
     */
    public float getGain() {
        return gain;
    }

    /**
     * Set the audio gain (linear scale).
     */
    public void setGain(float gain) {
        this.gain = Math.max(0.0f, gain);
    }

    /**
     * Get the squelch level in dB.
     */
    public float getSquelchLevel() {
        return squelchLevel;
    }

    /**
     * Set the squelch level in dB.
     */
    public void setSquelchLevel(float level) {
        this.squelchLevel = level;
    }

    /**
     * Returns true if squelch is currently open (signal above threshold).
     */
    public boolean isSquelchOpen() {
        return squelchOpen;
    }

    /**
     * Returns true if this demodulator outputs stereo audio.
     */
    public boolean isStereo() {
        return type.isStereo();
    }

    /**
     * Get the number of output channels (1 for mono, 2 for stereo).
     */
    public int getOutputChannels() {
        return isStereo() ? 2 : 1;
    }

    /**
     * Calculate the expected number of output samples for a given number of input samples.
     */
    public int getExpectedOutputSamples(int inputSamples) {
        double ratio = outputSampleRate / inputSampleRate;
        int baseSamples = (int) Math.ceil(inputSamples * ratio) + 16;
        return isStereo() ? baseSamples * 2 : baseSamples;
    }

    /**
     * Get a complex buffer from the pool.
     */
    protected MemorySegment getComplexBuffer(int index, int numSamples) {
        return bufferPool.getComplexBuffer(index, numSamples);
    }

    /**
     * Get a real buffer from the pool.
     */
    protected MemorySegment getRealBuffer(int index, int numSamples) {
        return bufferPool.getRealBuffer(index, numSamples);
    }

    /**
     * Apply gain to audio samples in place.
     */
    protected void applyGain(float[] samples, int count) {
        if (gain != 1.0f) {
            for (int i = 0; i < count; i++) {
                samples[i] *= gain;
            }
        }
    }

    /**
     * Apply gain to audio samples in place (convenience overload).
     */
    protected void applyGain(float[] samples) {
        applyGain(samples, samples.length);
    }

    /**
     * Get the resample ratio (output rate / input rate).
     */
    protected float getResampleRatio() {
        return (float) (outputSampleRate / inputSampleRate);
    }

    /**
     * Calculate the maximum resampled buffer size for a given input size.
     */
    protected int getMaxResampledSize(int inputSamples) {
        return (int) (inputSamples * getResampleRatio()) + 64;
    }

    /**
     * Create a demodulator for the specified type.
     *
     * @param type the demodulator type
     * @param inputSampleRate input sample rate in Hz
     * @param outputSampleRate output audio sample rate in Hz
     * @return a new demodulator instance
     */
    public static Demodulator create(DemodulatorType type, double inputSampleRate, double outputSampleRate) {
        return switch (type) {
            case AM -> new AMDemodulator(inputSampleRate, outputSampleRate);
            case USB -> new SSBDemodulator(inputSampleRate, outputSampleRate, true);
            case LSB -> new SSBDemodulator(inputSampleRate, outputSampleRate, false);
            case NFM -> new NFMDemodulator(inputSampleRate, outputSampleRate);
            case WFM -> new WFMStereoDemodulator(inputSampleRate, outputSampleRate);
        };
    }

    @Override
    public void close() {
        arena.close();
        initialized = false;
    }
}

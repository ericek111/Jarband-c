package eu.lixko.jarband.dsp;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Abstract base class for all demodulators.
 * Provides common functionality for frequency translation, filtering, and resampling.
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

    /** Whether the demodulator has been initialized */
    protected boolean initialized = false;

    /** Audio gain (linear scale) */
    protected float gain = 1.0f;

    /** Squelch level in dB (for FM modes) */
    protected float squelchLevel = -100.0f;

    /** Whether squelch is currently open */
    protected boolean squelchOpen = true;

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
     *
     * @param iqSamples input IQ samples (interleaved I, Q as floats)
     * @param numSamples number of complex samples (iqSamples.length / 2)
     * @return audio samples (mono for most modes, stereo interleaved L,R for WFM)
     */
    public abstract float[] demodulate(MemorySegment iqSamples, int numSamples);

    /**
     * Convenience method to demodulate from a float array.
     */
    public float[] demodulate(float[] iqSamples) {
        MemorySegment segment = arena.allocate(iqSamples.length * Float.BYTES);
        segment.copyFrom(MemorySegment.ofArray(iqSamples));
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
        return (int) Math.ceil(inputSamples * ratio) + 16; // Add margin for resampler
    }

    /**
     * Allocate a native buffer for the given number of complex samples.
     */
    protected MemorySegment allocateComplexBuffer(int numSamples) {
        return arena.allocate((long) numSamples * Float.BYTES * 2);
    }

    /**
     * Allocate a native buffer for the given number of real samples.
     */
    protected MemorySegment allocateRealBuffer(int numSamples) {
        return arena.allocate((long) numSamples * Float.BYTES);
    }

    /**
     * Allocate a native buffer for an unsigned int.
     */
    protected MemorySegment allocateUInt() {
        return arena.allocate(ValueLayout.JAVA_INT);
    }

    /**
     * Copy float array to memory segment.
     */
    protected void copyToSegment(float[] src, MemorySegment dst) {
        for (int i = 0; i < src.length; i++) {
            dst.setAtIndex(ValueLayout.JAVA_FLOAT, i, src[i]);
        }
    }

    /**
     * Copy memory segment to float array.
     */
    protected float[] copyFromSegment(MemorySegment src, int count) {
        float[] result = new float[count];
        for (int i = 0; i < count; i++) {
            result[i] = src.getAtIndex(ValueLayout.JAVA_FLOAT, i);
        }
        return result;
    }

    /**
     * Apply gain to audio samples in place.
     */
    protected void applyGain(float[] samples) {
        if (gain != 1.0f) {
            for (int i = 0; i < samples.length; i++) {
                samples[i] *= gain;
            }
        }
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
            case VOR -> new VORDemodulator(inputSampleRate, outputSampleRate);
        };
    }

    @Override
    public void close() {
        arena.close();
        initialized = false;
    }
}

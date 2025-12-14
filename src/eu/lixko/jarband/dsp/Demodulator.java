package eu.lixko.jarband.dsp;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.dsp.stage.DspPipeline;
import eu.lixko.jarband.dsp.stage.DspStage;

/**
 * Abstract base class for all demodulators.
 *
 * Demodulators convert complex (I/Q) samples from an SDR to audio samples.
 * This class provides the common infrastructure for pipeline-based demodulation.
 *
 * The modular architecture allows demodulators to be composed from reusable
 * DSP stages (filters, resamplers, detectors, etc.) without duplicating code.
 *
 * Subclasses implement {@link #buildPipeline()} to construct their specific
 * DSP processing chain.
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

    /** The DSP processing pipeline */
    protected DspPipeline pipeline;

    /** Buffer pool for output operations */
    protected final BufferPool bufferPool;

    /** Whether the demodulator has been initialized */
    protected boolean initialized = false;

    /** Audio gain (linear scale) */
    protected float gain = 1.0f;

    /** Squelch level in dB (for FM modes) */
    protected float squelchLevel = -100.0f;

    /** Whether squelch is currently open */
    protected boolean squelchOpen = true;

    /** Holder for number of output samples */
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
        this.bufferPool = new BufferPool(arena, 4);
        this.numOutputSamples = arena.allocate(ValueLayout.JAVA_INT);
    }

    /**
     * Build the DSP pipeline for this demodulator.
     * Called during initialization and when parameters change.
     *
     * @return the configured pipeline
     */
    protected abstract DspPipeline buildPipeline();

    /**
     * Initialize the demodulator with current settings.
     * Builds the DSP pipeline.
     */
    public void initialize() {
        if (pipeline != null) {
            pipeline.close();
        }
        pipeline = buildPipeline();
        initialized = true;
    }

    /**
     * Reset the demodulator state (filters, etc).
     */
    public void reset() {
        if (pipeline != null) {
            pipeline.reset();
        }
    }

    /**
     * Process IQ samples and write audio to a pre-allocated buffer.
     * Zero-allocation: all intermediate buffers are reused.
     *
     * @param iqSamples input IQ samples (interleaved I, Q as floats)
     * @param numSamples number of complex samples
     * @param output pre-allocated output buffer (must be large enough)
     * @return number of audio samples written to output
     */
    public int demodulateInto(MemorySegment iqSamples, int numSamples, float[] output) {
        if (!initialized) {
            initialize();
        }

        // Process through the pipeline
        int outputCount = processWithPipeline(iqSamples, numSamples, output);

        // Apply gain
        applyGain(output, outputCount);

        return outputCount;
    }

    /**
     * Process samples through the pipeline.
     * Subclasses can override for custom post-processing.
     *
     * @param iqSamples input IQ samples
     * @param numSamples number of complex samples
     * @param output output buffer
     * @return number of output samples
     */
    protected int processWithPipeline(MemorySegment iqSamples, int numSamples, float[] output) {
        // Get output buffer from pool
        int estimatedOutput = pipeline.estimateOutputSize(numSamples);
        MemorySegment outputBuffer = bufferPool.getRealBuffer(0, estimatedOutput);

        // Process through pipeline
        int outputCount = pipeline.process(iqSamples, numSamples, outputBuffer);

        // Copy to output array
        BufferPool.copyToFloatArray(outputBuffer, output, outputCount);

        return outputCount;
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
     * Triggers pipeline rebuild.
     *
     * @param bandwidth new bandwidth in Hz
     */
    public void setBandwidth(int bandwidth) {
        int clampedBw = Math.clamp(bandwidth, type.getMinBandwidth(), type.getMaxBandwidth());
        if (this.bandwidth != clampedBw) {
            this.bandwidth = clampedBw;
            if (initialized) {
                initialize();
            }
        }
    }

    /**
     * Get the input sample rate.
     */
    public double getInputSampleRate() {
        return inputSampleRate;
    }

    /**
     * Set the input sample rate.
     * Triggers pipeline rebuild.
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
     * Get the resample ratio (output rate / input rate).
     */
    protected float getResampleRatio() {
        return (float) (outputSampleRate / inputSampleRate);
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
        if (pipeline != null) {
            pipeline.close();
            pipeline = null;
        }
        arena.close();
        initialized = false;
    }
}

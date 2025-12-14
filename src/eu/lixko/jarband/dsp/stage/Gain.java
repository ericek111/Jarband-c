package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.RealSampleBlock;
import eu.lixko.jarband.fft.Volk;

/**
 * Gain stage for amplifying or attenuating real signals using VOLK SIMD operations.
 */
public class Gain extends AbstractDspStage implements RealToRealStage {

    /** Linear gain factor */
    private float gain;

    /**
     * Create a gain stage.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param gain linear gain factor (1.0 = unity)
     */
    public Gain(Arena arena, double sampleRate, float gain) {
        super(arena, sampleRate);
        this.gain = gain;
        initialized = true;
    }

    /**
     * Create with unity gain.
     */
    public Gain(Arena arena, double sampleRate) {
        this(arena, sampleRate, 1.0f);
    }

    @Override
    protected void initialize() {
        initialized = true;
    }

    @Override
    protected void cleanup() {
        // Nothing to clean up
    }

    @Override
    public void process(RealSampleBlock input, RealSampleBlock output) {
        int numSamples = input.sampleCount();
        if (gain == 1.0f) {
            MemorySegment.copy(input.storage(), 0, output.storage(), 0, (long) numSamples * RealSampleBlock.BYTES_PER_SAMPLE);
        } else {
            // Use VOLK SIMD-optimized scalar multiply
            Volk.volk_32f_s32f_multiply_32f(output.storage(), input.storage(), gain, numSamples);
        }
        output.setSampleCount(numSamples);
    }

    /**
     * Set the gain factor.
     */
    public void setGain(float gain) {
        this.gain = gain;
    }

    /**
     * Get the gain factor.
     */
    public float getGain() {
        return gain;
    }

    /**
     * Set gain in decibels.
     */
    public void setGainDb(float db) {
        this.gain = (float) Math.pow(10.0, db / 20.0);
    }

    /**
     * Get gain in decibels.
     */
    public float getGainDb() {
        return (float) (20.0 * Math.log10(gain));
    }
}

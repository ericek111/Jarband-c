package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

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
    public int process(MemorySegment input, int numSamples, MemorySegment output) {
        if (gain == 1.0f) {
            // Unity gain: use VOLK optimized copy
            Volk.volk_32f_copy(output, input, numSamples);
        } else {
            // Use VOLK SIMD-optimized scalar multiply
            Volk.volk_32f_s32f_multiply_32f(output, input, gain, numSamples);
        }
        return numSamples;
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

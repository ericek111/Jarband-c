package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.RealSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Real IIR Butterworth low-pass filter.
 * Commonly used for de-emphasis filtering in FM receivers.
 */
public class IirLowpass extends AbstractDspStage implements RealToRealStage {

    /** Filter cutoff frequency in Hz */
    private double cutoffHz;

    /** Filter order */
    private int order;

    /** Native filter handle */
    private MemorySegment filter;

    /**
     * Create an IIR low-pass filter.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param cutoffHz cutoff frequency in Hz
     * @param order filter order (2 is common for de-emphasis)
     */
    public IirLowpass(Arena arena, double sampleRate, double cutoffHz, int order) {
        super(arena, sampleRate);
        this.cutoffHz = cutoffHz;
        this.order = order;
    }

    /**
     * Create with order 2 (standard for de-emphasis).
     */
    public IirLowpass(Arena arena, double sampleRate, double cutoffHz) {
        this(arena, sampleRate, cutoffHz, 2);
    }

    @Override
    protected void initialize() {
        float fc = normalizedCutoff(cutoffHz);
        filter = LiquidDsp.iirfilt_rrrf_create_lowpass(order, fc);
        initialized = true;
    }

    @Override
    protected void cleanup() {
        if (filter != null) {
            LiquidDsp.iirfilt_rrrf_destroy(filter);
            filter = null;
        }
    }

    @Override
    public void reset() {
        if (filter != null) {
            LiquidDsp.iirfilt_rrrf_reset(filter);
        }
    }

    @Override
    public void process(RealSampleBlock input, RealSampleBlock output) {
        ensureInitialized();
        int numSamples = input.sampleCount();
        LiquidDsp.iirfilt_rrrf_execute_block(filter, input.storage(), numSamples, output.storage());
        output.setSampleCount(numSamples);
    }

    /**
     * Set the cutoff frequency.
     */
    public void setCutoff(double cutoffHz) {
        if (this.cutoffHz != cutoffHz) {
            this.cutoffHz = cutoffHz;
            if (initialized) {
                reinitialize();
            }
        }
    }

    /**
     * Get the cutoff frequency in Hz.
     */
    public double getCutoff() {
        return cutoffHz;
    }
}

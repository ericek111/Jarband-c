package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.RealSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Real FIR filter using Kaiser window design.
 * Processes real (audio) samples through a low-pass filter.
 */
public class FirFilterReal extends AbstractDspStage implements RealToRealStage {

    /** Filter cutoff frequency in Hz */
    private double cutoffHz;

    /** Number of filter taps */
    private int numTaps;

    /** Stop-band attenuation in dB */
    private float stopbandDb;

    /** Native filter handle */
    private MemorySegment filter;

    /**
     * Create a real FIR filter with Kaiser window.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param cutoffHz cutoff frequency in Hz
     * @param numTaps number of filter taps (odd recommended)
     * @param stopbandDb stop-band attenuation in dB
     */
    public FirFilterReal(Arena arena, double sampleRate, double cutoffHz, int numTaps, float stopbandDb) {
        super(arena, sampleRate);
        this.cutoffHz = cutoffHz;
        this.numTaps = numTaps;
        this.stopbandDb = stopbandDb;
    }

    /**
     * Create with default parameters (33 taps, 40 dB stopband).
     */
    public FirFilterReal(Arena arena, double sampleRate, double cutoffHz) {
        this(arena, sampleRate, cutoffHz, 33, 40.0f);
    }

    @Override
    protected void initialize() {
        float fc = normalizedCutoff(cutoffHz);
        filter = LiquidDsp.firfilt_rrrf_create_kaiser(numTaps, fc, stopbandDb, 0.0f);
        initialized = true;
    }

    @Override
    protected void cleanup() {
        if (filter != null) {
            LiquidDsp.firfilt_rrrf_destroy(filter);
            filter = null;
        }
    }

    @Override
    public void reset() {
        if (filter != null) {
            LiquidDsp.firfilt_rrrf_reset(filter);
        }
    }

    @Override
    public void process(RealSampleBlock input, RealSampleBlock output) {
        ensureInitialized();
        int numSamples = input.sampleCount();
        LiquidDsp.firfilt_rrrf_execute_block(filter, input.storage(), numSamples, output.storage());
        output.setSampleCount(numSamples);
    }

    /**
     * Set the cutoff frequency.
     *
     * @param cutoffHz new cutoff in Hz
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

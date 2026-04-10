package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.ComplexSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Complex FIR filter using Kaiser window design.
 * Processes complex (I/Q) samples through a low-pass or band-pass filter.
 */
public class FirFilterComplex extends AbstractDspStage implements ComplexToComplexStage {

    /** Filter cutoff frequency in Hz */
    private double cutoffHz;

    /** Number of filter taps */
    private int numTaps;

    /** Stop-band attenuation in dB */
    private float stopbandDb;

    /** Native filter handle */
    private MemorySegment filter;

    /**
     * Create a complex FIR filter with Kaiser window.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param cutoffHz cutoff frequency in Hz
     * @param numTaps number of filter taps (odd recommended)
     * @param stopbandDb stop-band attenuation in dB
     */
    public FirFilterComplex(Arena arena, double sampleRate, double cutoffHz, int numTaps, float stopbandDb) {
        super(arena, sampleRate);
        this.cutoffHz = cutoffHz;
        this.numTaps = numTaps;
        this.stopbandDb = stopbandDb;
    }

    /**
     * Create with default parameters (33 taps, 40 dB stopband).
     */
    public FirFilterComplex(Arena arena, double sampleRate, double cutoffHz) {
        this(arena, sampleRate, cutoffHz, 33, 40.0f);
    }

    @Override
    protected void initialize() {
        float fc = normalizedCutoff(cutoffHz);
        filter = LiquidDsp.firfilt_crcf_create_kaiser(numTaps, fc, stopbandDb, 0.0f);
        initialized = true;
    }

    @Override
    protected void cleanup() {
        if (filter != null) {
            LiquidDsp.firfilt_crcf_destroy(filter);
            filter = null;
        }
    }

    @Override
    public void reset() {
        if (filter != null) {
            LiquidDsp.firfilt_crcf_reset(filter);
        }
    }

    @Override
    public void process(ComplexSampleBlock input, ComplexSampleBlock output) {
        ensureInitialized();
        int numSamples = input.sampleCount();
        LiquidDsp.firfilt_crcf_execute_block(filter, input.storage(), numSamples, output.storage());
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

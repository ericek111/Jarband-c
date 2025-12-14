package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.RealSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;

/**
 * De-emphasis filter for FM audio.
 *
 * FM broadcast and communications systems use pre-emphasis to boost high frequencies
 * before transmission. This filter applies the inverse (de-emphasis) to restore
 * flat frequency response.
 *
 * Common time constants:
 * - 750 µs: Amateur radio, some professional systems
 * - 75 µs: FM broadcast in US, Japan, Korea
 * - 50 µs: FM broadcast in Europe, Australia, etc.
 */
public class Deemphasis extends AbstractDspStage implements RealToRealStage {

    /** De-emphasis time constant in microseconds */
    private double tauMicroseconds;

    /** Native IIR filter handle */
    private MemorySegment filter;

    /**
     * Create a de-emphasis filter.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param tauMicroseconds time constant in microseconds
     */
    public Deemphasis(Arena arena, double sampleRate, double tauMicroseconds) {
        super(arena, sampleRate);
        this.tauMicroseconds = tauMicroseconds;
    }

    @Override
    protected void initialize() {
        // Calculate cutoff frequency from time constant: fc = 1/(2*pi*tau)
        double fc = 1.0 / (2.0 * Math.PI * tauMicroseconds * 1e-6);
        float normalized = normalizedCutoff(fc);
        filter = LiquidDsp.iirfilt_rrrf_create_lowpass(2, normalized);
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
     * Set the de-emphasis time constant.
     */
    public void setTau(double tauMicroseconds) {
        if (this.tauMicroseconds != tauMicroseconds) {
            this.tauMicroseconds = tauMicroseconds;
            if (initialized) {
                reinitialize();
            }
        }
    }

    /**
     * Get the de-emphasis time constant in microseconds.
     */
    public double getTau() {
        return tauMicroseconds;
    }

    // Common presets
    public static final double TAU_AMATEUR = 750.0;
    public static final double TAU_FM_US = 75.0;
    public static final double TAU_FM_EUROPE = 50.0;
}

package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * FM (Frequency Modulation) demodulator.
 * Converts complex FM signal to real audio signal.
 */
public class FmDemodulator extends AbstractDspStage implements ComplexToRealStage {

    /** Maximum frequency deviation in Hz */
    private double maxDeviation;

    /** Native demodulator handle */
    private MemorySegment freqDem;

    /**
     * Create an FM demodulator.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param maxDeviation maximum frequency deviation in Hz
     */
    public FmDemodulator(Arena arena, double sampleRate, double maxDeviation) {
        super(arena, sampleRate);
        this.maxDeviation = maxDeviation;
    }

    @Override
    protected void initialize() {
        float kf = (float) (maxDeviation / sampleRate);
        freqDem = LiquidDsp.freqdem_create(kf);
        initialized = true;
    }

    @Override
    protected void cleanup() {
        if (freqDem != null) {
            LiquidDsp.freqdem_destroy(freqDem);
            freqDem = null;
        }
    }

    @Override
    public void reset() {
        if (freqDem != null) {
            LiquidDsp.freqdem_reset(freqDem);
        }
    }

    @Override
    public int process(MemorySegment input, int numSamples, MemorySegment output) {
        ensureInitialized();
        LiquidDsp.freqdem_demodulate_block(freqDem, input, numSamples, output);
        return numSamples;
    }

    /**
     * Set the maximum frequency deviation.
     */
    public void setMaxDeviation(double maxDeviation) {
        if (this.maxDeviation != maxDeviation) {
            this.maxDeviation = maxDeviation;
            if (initialized) {
                reinitialize();
            }
        }
    }

    /**
     * Get the maximum frequency deviation in Hz.
     */
    public double getMaxDeviation() {
        return maxDeviation;
    }
}

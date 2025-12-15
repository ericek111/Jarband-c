package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.ComplexSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;

/**
 * NCO (Numerically Controlled Oscillator) mixer for frequency translation.
 * Multiplies input signal by a complex sinusoid to shift frequencies.
 */
public class NcoMixer extends AbstractDspStage implements ComplexToComplexStage {

    /** Mixer frequency in Hz */
    private double frequencyHz;

    /** Mix direction: true = down, false = up */
    private boolean mixDown;

    /** Native NCO handle */
    private MemorySegment nco;

    /**
     * Create an NCO mixer.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param frequencyHz mixing frequency in Hz
     * @param mixDown true for mix down (typical), false for mix up
     */
    public NcoMixer(Arena arena, double sampleRate, double frequencyHz, boolean mixDown) {
        super(arena, sampleRate);
        this.frequencyHz = frequencyHz;
        this.mixDown = mixDown;
    }

    /**
     * Create with mix-down (standard for demodulation).
     */
    public NcoMixer(Arena arena, double sampleRate, double frequencyHz) {
        this(arena, sampleRate, frequencyHz, true);
    }

    @Override
    protected void initialize() {
        nco = LiquidDsp.nco_crcf_create(0);
        float omega = angularFrequency(frequencyHz);
        LiquidDsp.nco_crcf_set_frequency(nco, omega);
        initialized = true;
    }

    @Override
    protected void cleanup() {
        if (nco != null) {
            LiquidDsp.nco_crcf_destroy(nco);
            nco = null;
        }
    }

    @Override
    public void reset() {
        if (nco != null) {
            LiquidDsp.nco_crcf_reset(nco);
        }
    }

    @Override
    public void process(ComplexSampleBlock input, ComplexSampleBlock output) {
        ensureInitialized();
        int numSamples = input.sampleCount();
        if (mixDown) {
            LiquidDsp.nco_crcf_mix_block_down(nco, input.storage(), output.storage(), numSamples);
        } else {
            LiquidDsp.nco_crcf_mix_block_up(nco, input.storage(), output.storage(), numSamples);
        }
        output.setSampleCount(numSamples);
    }

    /**
     * Set the mixing frequency.
     */
    public void setFrequency(double frequencyHz) {
        this.frequencyHz = frequencyHz;
        if (nco != null) {
            float omega = angularFrequency(frequencyHz);
            LiquidDsp.nco_crcf_set_frequency(nco, omega);
        }
    }

    /**
     * Get the mixing frequency in Hz.
     */
    public double getFrequency() {
        return frequencyHz;
    }
}

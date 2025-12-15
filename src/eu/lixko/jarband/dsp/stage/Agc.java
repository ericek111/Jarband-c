package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.ComplexSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Automatic Gain Control for complex (I/Q) signals.
 * Normalizes signal amplitude to a consistent level.
 */
public class Agc extends AbstractDspStage implements ComplexToComplexStage {

    /** AGC bandwidth (attack/decay rate) */
    private float bandwidth;

    /** Native AGC handle */
    private MemorySegment agc;

    /**
     * Create an AGC.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param bandwidth AGC bandwidth (0.01 is typical)
     */
    public Agc(Arena arena, double sampleRate, float bandwidth) {
        super(arena, sampleRate);
        this.bandwidth = bandwidth;
    }

    /**
     * Create with default bandwidth (0.01).
     */
    public Agc(Arena arena, double sampleRate) {
        this(arena, sampleRate, 0.01f);
    }

    @Override
    protected void initialize() {
        agc = LiquidDsp.agc_crcf_create();
        LiquidDsp.agc_crcf_set_bandwidth(agc, bandwidth);
        initialized = true;
    }

    @Override
    protected void cleanup() {
        if (agc != null) {
            LiquidDsp.agc_crcf_destroy(agc);
            agc = null;
        }
    }

    @Override
    public void reset() {
        if (agc != null) {
            LiquidDsp.agc_crcf_reset(agc);
        }
    }

    @Override
    public void process(ComplexSampleBlock input, ComplexSampleBlock output) {
        ensureInitialized();
        int numSamples = input.sampleCount();
        LiquidDsp.agc_crcf_execute_block(agc, input.storage(), numSamples, output.storage());
        output.setSampleCount(numSamples);
    }

    /**
     * Get the current AGC gain.
     */
    public float getGain() {
        if (agc != null) {
            return LiquidDsp.agc_crcf_get_gain(agc);
        }
        return 1.0f;
    }

    /**
     * Get the RSSI (received signal strength indicator).
     */
    public float getRssi() {
        if (agc != null) {
            return LiquidDsp.agc_crcf_get_rssi(agc);
        }
        return -100.0f;
    }

    /**
     * Set the AGC bandwidth.
     */
    public void setBandwidth(float bandwidth) {
        this.bandwidth = bandwidth;
        if (agc != null) {
            LiquidDsp.agc_crcf_set_bandwidth(agc, bandwidth);
        }
    }
}

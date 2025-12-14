package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.fft.Volk;

/**
 * Extracts the real part from a complex signal using VOLK SIMD operations.
 * Used in SSB demodulation after Weaver method processing.
 */
public class RealExtractor extends AbstractDspStage implements ComplexToRealStage {

    /**
     * Create a real extractor.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     */
    public RealExtractor(Arena arena, double sampleRate) {
        super(arena, sampleRate);
        initialized = true;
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
        // Use VOLK SIMD-optimized deinterleave to extract real part
        Volk.volk_32fc_deinterleave_real_32f(output, input, numSamples);
        return numSamples;
    }
}

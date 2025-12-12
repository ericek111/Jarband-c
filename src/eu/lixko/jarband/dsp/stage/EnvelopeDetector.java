package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.fft.Volk;

/**
 * Envelope detector for AM demodulation.
 * Extracts the magnitude (envelope) of a complex signal using VOLK SIMD operations.
 */
public class EnvelopeDetector extends AbstractDspStage implements ComplexToRealStage {

    /**
     * Create an envelope detector.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     */
    public EnvelopeDetector(Arena arena, double sampleRate) {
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
        // Use VOLK SIMD-optimized magnitude calculation
        Volk.volk_32fc_magnitude_32f(output, input, numSamples);
        return numSamples;
    }
}

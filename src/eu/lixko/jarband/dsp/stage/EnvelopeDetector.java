package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;

import eu.lixko.jarband.dsp.ComplexSampleBlock;
import eu.lixko.jarband.dsp.RealSampleBlock;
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
    public void process(ComplexSampleBlock input, RealSampleBlock output) {
        int numSamples = input.sampleCount();
        // Use VOLK SIMD-optimized magnitude calculation
        Volk.volk_32fc_magnitude_32f(output.storage(), input.storage(), numSamples);
        output.setSampleCount(numSamples);
    }
}

package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Extracts the real part from a complex signal.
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
        for (int i = 0; i < numSamples; i++) {
            float real = input.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2);
            output.setAtIndex(ValueLayout.JAVA_FLOAT, i, real);
        }
        return numSamples;
    }
}

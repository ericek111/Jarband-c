package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Envelope detector for AM demodulation.
 * Extracts the magnitude (envelope) of a complex signal.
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
        initialized = true; // No initialization needed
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
            float imag = input.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1);
            float magnitude = (float) Math.sqrt(real * real + imag * imag);
            output.setAtIndex(ValueLayout.JAVA_FLOAT, i, magnitude);
        }
        return numSamples;
    }
}

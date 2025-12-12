package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.MemorySegment;

/**
 * A DSP stage that processes real samples to real samples.
 * Examples: Audio filters, de-emphasis, resamplers, DC blockers.
 */
public interface RealToRealStage extends DspStage {

    @Override
    default SignalType getInputType() {
        return SignalType.REAL;
    }

    @Override
    default SignalType getOutputType() {
        return SignalType.REAL;
    }

    /**
     * Process a block of real samples.
     *
     * @param input input buffer (float samples)
     * @param numSamples number of samples to process
     * @param output output buffer (must be large enough for output)
     * @return number of samples written to output
     */
    int process(MemorySegment input, int numSamples, MemorySegment output);
}

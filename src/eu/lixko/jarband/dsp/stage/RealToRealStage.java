package eu.lixko.jarband.dsp.stage;

import eu.lixko.jarband.dsp.RealSampleBlock;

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
     * <p>The input block's sampleCount indicates how many samples to process.
     * The output block's sampleCount will be updated with the number of samples written.
     *
     * @param input input block containing real samples
     * @param output output block (must have sufficient capacity)
     */
    void process(RealSampleBlock input, RealSampleBlock output);
}

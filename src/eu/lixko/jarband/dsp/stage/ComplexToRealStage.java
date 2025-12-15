package eu.lixko.jarband.dsp.stage;

import eu.lixko.jarband.dsp.ComplexSampleBlock;
import eu.lixko.jarband.dsp.RealSampleBlock;

/**
 * A DSP stage that converts complex (I/Q) samples to real samples.
 * Examples: FM demodulators, envelope detectors, real-part extractors.
 */
public interface ComplexToRealStage extends DspStage {

    @Override
    default SignalType getInputType() {
        return SignalType.COMPLEX;
    }

    @Override
    default SignalType getOutputType() {
        return SignalType.REAL;
    }

    /**
     * Process a block of complex samples to real samples.
     *
     * <p>The input block's sampleCount indicates how many samples to process.
     * The output block's sampleCount will be updated with the number of samples written.
     *
     * @param input input block containing complex samples
     * @param output output block for real samples (must have sufficient capacity)
     */
    void process(ComplexSampleBlock input, RealSampleBlock output);
}

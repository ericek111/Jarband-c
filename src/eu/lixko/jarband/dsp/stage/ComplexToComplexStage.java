package eu.lixko.jarband.dsp.stage;

import eu.lixko.jarband.dsp.ComplexSampleBlock;

/**
 * A DSP stage that processes complex (I/Q) samples to complex samples.
 * Examples: FIR filters, AGC, NCO mixers, frequency translators.
 */
public interface ComplexToComplexStage extends DspStage {

    @Override
    default SignalType getInputType() {
        return SignalType.COMPLEX;
    }

    @Override
    default SignalType getOutputType() {
        return SignalType.COMPLEX;
    }

    /**
     * Process a block of complex samples.
     *
     * <p>The input block's sampleCount indicates how many samples to process.
     * The output block's sampleCount will be updated with the number of samples written.
     *
     * @param input input block containing complex samples
     * @param output output block (must have sufficient capacity)
     */
    void process(ComplexSampleBlock input, ComplexSampleBlock output);
}

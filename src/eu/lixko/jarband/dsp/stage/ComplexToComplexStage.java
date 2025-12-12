package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.MemorySegment;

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
     * @param input input buffer (interleaved I/Q floats)
     * @param numSamples number of complex samples to process
     * @param output output buffer (must be large enough for output)
     * @return number of complex samples written to output
     */
    int process(MemorySegment input, int numSamples, MemorySegment output);
}

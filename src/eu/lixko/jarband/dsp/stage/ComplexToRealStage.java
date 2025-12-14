package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.MemorySegment;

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
     * @param input input buffer (interleaved I/Q floats)
     * @param numSamples number of complex samples to process
     * @param output output buffer for real samples
     * @return number of real samples written to output
     */
    int process(MemorySegment input, int numSamples, MemorySegment output);
}

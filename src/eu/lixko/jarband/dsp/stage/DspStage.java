package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/**
 * Base interface for all DSP processing stages.
 *
 * A DSP stage is a modular processing unit that can be chained with other stages
 * to form a complete signal processing pipeline. Each stage handles its own
 * resource management and buffer allocation.
 *
 * Signal types:
 * - COMPLEX: Interleaved I/Q samples (2 floats per sample)
 * - REAL: Single-channel float samples
 */
public interface DspStage extends AutoCloseable {

    /** Signal type for stage input/output */
    enum SignalType {
        /** Complex (I/Q) samples - 2 floats per sample */
        COMPLEX,
        /** Real samples - 1 float per sample */
        REAL
    }

    /**
     * Get the input signal type for this stage.
     */
    SignalType getInputType();

    /**
     * Get the output signal type for this stage.
     */
    SignalType getOutputType();

    /**
     * Reset the stage's internal state (filter history, etc).
     */
    void reset();

    /**
     * Check if this stage changes the sample count (e.g., resamplers).
     * @return true if output count may differ from input count
     */
    default boolean changesSize() {
        return false;
    }

    /**
     * Estimate the output size for a given input size.
     * For stages that don't change size, returns the input size.
     *
     * @param inputSamples number of input samples
     * @return estimated number of output samples
     */
    default int estimateOutputSize(int inputSamples) {
        return inputSamples;
    }

    /**
     * Release native resources.
     */
    @Override
    void close();
}

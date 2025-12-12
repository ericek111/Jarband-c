package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

import eu.lixko.jarband.dsp.BufferPool;

/**
 * A composable DSP processing pipeline that chains multiple stages together.
 *
 * The pipeline automatically manages intermediate buffers between stages
 * and validates type compatibility (complex vs real signals).
 *
 * Usage:
 * <pre>
 * var pipeline = new DspPipeline.Builder(arena, sampleRate)
 *     .add(new FirFilterComplex(...))
 *     .add(new Agc(...))
 *     .add(new FmDemodulator(...))
 *     .add(new Deemphasis(...))
 *     .add(new Resampler(...))
 *     .build();
 *
 * int outputCount = pipeline.process(inputBuffer, numSamples, outputBuffer);
 * </pre>
 */
public class DspPipeline implements AutoCloseable {

    /** Memory arena for buffer allocations */
    private final Arena arena;

    /** List of stages in order */
    private final List<DspStage> stages;

    /** Buffer pool for intermediate results */
    private final BufferPool bufferPool;

    /** Input type of the pipeline */
    private final DspStage.SignalType inputType;

    /** Output type of the pipeline */
    private final DspStage.SignalType outputType;

    /** Output sample count holder for resamplers */
    private final MemorySegment numOutputSamples;

    private DspPipeline(Arena arena, List<DspStage> stages, DspStage.SignalType inputType,
                        DspStage.SignalType outputType) {
        this.arena = arena;
        this.stages = new ArrayList<>(stages);
        this.inputType = inputType;
        this.outputType = outputType;
        // One buffer per stage for intermediate results
        this.bufferPool = new BufferPool(arena, stages.size() + 2);
        this.numOutputSamples = arena.allocate(ValueLayout.JAVA_INT);
    }

    /**
     * Process samples through the entire pipeline.
     *
     * @param input input buffer (complex or real depending on pipeline input type)
     * @param numSamples number of samples to process
     * @param output output buffer (must be large enough)
     * @return number of samples written to output
     */
    public int process(MemorySegment input, int numSamples, MemorySegment output) {
        if (stages.isEmpty()) {
            // No stages: just copy input to output
            long bytes = (long) numSamples * Float.BYTES * (inputType == DspStage.SignalType.COMPLEX ? 2 : 1);
            MemorySegment.copy(input, 0, output, 0, bytes);
            return numSamples;
        }

        MemorySegment currentInput = input;
        int currentCount = numSamples;
        DspStage.SignalType currentType = inputType;

        for (int i = 0; i < stages.size(); i++) {
            DspStage stage = stages.get(i);
            boolean isLast = (i == stages.size() - 1);

            // Determine output buffer
            MemorySegment currentOutput;
            if (isLast) {
                currentOutput = output;
            } else {
                // Allocate intermediate buffer
                int estimatedSize = stage.estimateOutputSize(currentCount);
                if (stage.getOutputType() == DspStage.SignalType.COMPLEX) {
                    currentOutput = bufferPool.getComplexBuffer(i, estimatedSize);
                } else {
                    currentOutput = bufferPool.getRealBuffer(i, estimatedSize);
                }
            }

            // Process through the stage
            currentCount = processStage(stage, currentInput, currentCount, currentOutput);

            // Prepare for next iteration
            currentInput = currentOutput;
            currentType = stage.getOutputType();
        }

        return currentCount;
    }

    /**
     * Process through a single stage, handling the different interface types.
     */
    private int processStage(DspStage stage, MemorySegment input, int numSamples, MemorySegment output) {
        if (stage instanceof ComplexToComplexStage s) {
            return s.process(input, numSamples, output);
        } else if (stage instanceof ComplexToRealStage s) {
            return s.process(input, numSamples, output);
        } else if (stage instanceof RealToRealStage s) {
            return s.process(input, numSamples, output);
        }
        throw new IllegalStateException("Unknown stage type: " + stage.getClass());
    }

    /**
     * Reset all stages in the pipeline.
     */
    public void reset() {
        for (DspStage stage : stages) {
            stage.reset();
        }
    }

    /**
     * Get the input signal type.
     */
    public DspStage.SignalType getInputType() {
        return inputType;
    }

    /**
     * Get the output signal type.
     */
    public DspStage.SignalType getOutputType() {
        return outputType;
    }

    /**
     * Get the number of stages.
     */
    public int getStageCount() {
        return stages.size();
    }

    /**
     * Get a stage by index.
     */
    @SuppressWarnings("unchecked")
    public <T extends DspStage> T getStage(int index) {
        return (T) stages.get(index);
    }

    /**
     * Find a stage by type.
     */
    @SuppressWarnings("unchecked")
    public <T extends DspStage> T findStage(Class<T> type) {
        for (DspStage stage : stages) {
            if (type.isInstance(stage)) {
                return (T) stage;
            }
        }
        return null;
    }

    /**
     * Estimate the maximum output size for a given input size.
     */
    public int estimateOutputSize(int inputSamples) {
        int size = inputSamples;
        for (DspStage stage : stages) {
            size = stage.estimateOutputSize(size);
        }
        return size;
    }

    @Override
    public void close() {
        for (DspStage stage : stages) {
            stage.close();
        }
    }

    /**
     * Builder for constructing DSP pipelines.
     */
    public static class Builder {
        private final Arena arena;
        private final List<DspStage> stages = new ArrayList<>();
        private DspStage.SignalType currentType = null;

        /**
         * Create a new pipeline builder.
         *
         * @param arena memory arena for allocations
         */
        public Builder(Arena arena) {
            this.arena = arena;
        }

        /**
         * Add a stage to the pipeline.
         * Type compatibility is validated automatically.
         *
         * @param stage the stage to add
         * @return this builder
         * @throws IllegalArgumentException if types are incompatible
         */
        public Builder add(DspStage stage) {
            if (currentType == null) {
                // First stage determines input type
                currentType = stage.getInputType();
            } else {
                // Validate type compatibility
                if (currentType != stage.getInputType()) {
                    throw new IllegalArgumentException(
                        "Type mismatch: previous stage outputs " + currentType +
                        " but " + stage.getClass().getSimpleName() + " expects " + stage.getInputType());
                }
            }
            stages.add(stage);
            currentType = stage.getOutputType();
            return this;
        }

        /**
         * Build the pipeline.
         *
         * @return the constructed pipeline
         * @throws IllegalStateException if no stages have been added
         */
        public DspPipeline build() {
            if (stages.isEmpty()) {
                throw new IllegalStateException("Pipeline must have at least one stage");
            }
            DspStage.SignalType inputType = stages.get(0).getInputType();
            DspStage.SignalType outputType = stages.get(stages.size() - 1).getOutputType();
            return new DspPipeline(arena, stages, inputType, outputType);
        }
    }
}

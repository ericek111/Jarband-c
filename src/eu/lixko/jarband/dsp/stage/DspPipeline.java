package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

import eu.lixko.jarband.dsp.BufferPool;
import eu.lixko.jarband.dsp.ComplexSampleBlock;
import eu.lixko.jarband.dsp.RealSampleBlock;
import eu.lixko.jarband.dsp.SampleBlock;

/**
 * A composable DSP processing pipeline that chains multiple stages together.
 *
 * <p>The pipeline automatically manages intermediate buffers between stages
 * and validates type compatibility (complex vs real signals).
 *
 * <p>Usage:
 * <pre>
 * var pipeline = new DspPipeline.Builder(arena)
 *     .add(new FirFilterComplex(...))
 *     .add(new Agc(...))
 *     .add(new FmDemodulator(...))
 *     .add(new Deemphasis(...))
 *     .add(new Resampler(...))
 *     .build();
 *
 * pipeline.process(inputBlock, outputBlock);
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

    private DspPipeline(Arena arena, List<DspStage> stages, DspStage.SignalType inputType,
                        DspStage.SignalType outputType) {
        this.arena = arena;
        this.stages = new ArrayList<>(stages);
        this.inputType = inputType;
        this.outputType = outputType;
        // One buffer per stage for intermediate results
        this.bufferPool = new BufferPool(arena, stages.size() + 2);
    }

    /**
     * Process samples through the entire pipeline.
     *
     * <p>The input block's sampleCount indicates how many samples to process.
     * The output block's sampleCount will be updated with the number of samples written.
     *
     * @param input input block (complex or real depending on pipeline input type)
     * @param output output block (must have sufficient capacity)
     */
    public void process(ComplexSampleBlock input, RealSampleBlock output) {
        if (inputType != DspStage.SignalType.COMPLEX || outputType != DspStage.SignalType.REAL) {
            throw new IllegalArgumentException("Pipeline expects Complex->Real but got incompatible blocks");
        }
        processInternal(input, output);
    }

    /**
     * Process samples through the entire pipeline (complex to complex).
     *
     * @param input input block
     * @param output output block
     */
    public void process(ComplexSampleBlock input, ComplexSampleBlock output) {
        if (inputType != DspStage.SignalType.COMPLEX || outputType != DspStage.SignalType.COMPLEX) {
            throw new IllegalArgumentException("Pipeline expects Complex->Complex but got incompatible blocks");
        }
        processInternal(input, output);
    }

    /**
     * Process samples through the entire pipeline (real to real).
     *
     * @param input input block
     * @param output output block
     */
    public void process(RealSampleBlock input, RealSampleBlock output) {
        if (inputType != DspStage.SignalType.REAL || outputType != DspStage.SignalType.REAL) {
            throw new IllegalArgumentException("Pipeline expects Real->Real but got incompatible blocks");
        }
        processInternal(input, output);
    }

    /**
     * Internal processing logic using generic SampleBlocks.
     */
    private void processInternal(SampleBlock input, SampleBlock output) {
        if (stages.isEmpty()) {
            // No stages: just copy input to output
            int numSamples = input.sampleCount();
            MemorySegment.copy(input.storage(), 0, output.storage(), 0, input.byteSize());
            output.setSampleCount(numSamples);
            return;
        }

        SampleBlock currentInput = input;
        int currentCount = input.sampleCount();
        DspStage.SignalType currentType = inputType;

        for (int i = 0; i < stages.size(); i++) {
            DspStage stage = stages.get(i);
            boolean isLast = (i == stages.size() - 1);

            // Determine output buffer
            SampleBlock currentOutput;
            if (isLast) {
                currentOutput = output;
            } else {
                // Allocate intermediate buffer
                int estimatedSize = stage.estimateOutputSize(currentCount);
                if (stage.getOutputType() == DspStage.SignalType.COMPLEX) {
                    currentOutput = bufferPool.getComplexBlock(i, estimatedSize);
                } else {
                    currentOutput = bufferPool.getRealBlock(i, estimatedSize);
                }
            }

            // Process through the stage
            processStage(stage, currentInput, currentOutput);
            currentCount = currentOutput.sampleCount();

            // Prepare for next iteration
            currentInput = currentOutput;
            currentType = stage.getOutputType();
        }
    }

    /**
     * Process through a single stage, handling the different interface types.
     */
    private void processStage(DspStage stage, SampleBlock input, SampleBlock output) {
        if (stage instanceof ComplexToComplexStage s) {
            s.process((ComplexSampleBlock) input, (ComplexSampleBlock) output);
        } else if (stage instanceof ComplexToRealStage s) {
            s.process((ComplexSampleBlock) input, (RealSampleBlock) output);
        } else if (stage instanceof RealToRealStage s) {
            s.process((RealSampleBlock) input, (RealSampleBlock) output);
        } else {
            throw new IllegalStateException("Unknown stage type: " + stage.getClass());
        }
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

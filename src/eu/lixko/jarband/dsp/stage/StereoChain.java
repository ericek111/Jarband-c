package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.fft.Volk;

/**
 * Applies a mono RealToRealStage to both channels of interleaved stereo audio.
 *
 * This stage maintains single responsibility principle by delegating the actual
 * processing to the wrapped stage, while handling only the stereo de-interleaving
 * and re-interleaving.
 *
 * Input: Interleaved stereo (L, R, L, R, ...)
 * Output: Interleaved stereo (L, R, L, R, ...)
 */
public class StereoChain extends AbstractDspStage implements RealToRealStage {

    /** The mono processing stage applied to both channels */
    private final RealToRealStage leftStage;
    private final RealToRealStage rightStage;

    /** Working buffers for de-interleaved channels */
    private MemorySegment leftIn;
    private MemorySegment rightIn;
    private MemorySegment leftOut;
    private MemorySegment rightOut;

    private int currentBufferSize = 0;

    /**
     * Create a stereo chain that applies separate stage instances to each channel.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param leftStage processing stage for left channel
     * @param rightStage processing stage for right channel
     */
    public StereoChain(Arena arena, double sampleRate, RealToRealStage leftStage, RealToRealStage rightStage) {
        super(arena, sampleRate);
        this.leftStage = leftStage;
        this.rightStage = rightStage;
        initialized = true;
    }

    @Override
    protected void initialize() {
        initialized = true;
    }

    @Override
    protected void cleanup() {
        // Stages are owned externally or by the pipeline, not cleaned here
    }

    @Override
    public void reset() {
        leftStage.reset();
        rightStage.reset();
    }

    @Override
    public boolean changesSize() {
        return leftStage.changesSize();
    }

    @Override
    public int estimateOutputSize(int inputSamples) {
        // Input is interleaved stereo, mono count is half
        int monoIn = inputSamples / 2;
        int monoOut = leftStage.estimateOutputSize(monoIn);
        return monoOut * 2;
    }

    @Override
    public int process(MemorySegment input, int numSamples, MemorySegment output) {
        int monoCount = numSamples / 2;
        ensureBuffers(monoCount);

        // De-interleave stereo to separate L/R buffers using VOLK
        Volk.volk_32fc_deinterleave_32f_x2(leftIn, rightIn, input, monoCount);

        // Process each channel through its stage
        int leftOutCount = leftStage.process(leftIn, monoCount, leftOut);
        int rightOutCount = rightStage.process(rightIn, monoCount, rightOut);
        int outCount = Math.min(leftOutCount, rightOutCount);

        // Re-interleave back to stereo using VOLK
        Volk.volk_32f_x2_interleave_32fc(output, leftOut, rightOut, outCount);

        return outCount * 2;
    }

    private void ensureBuffers(int monoCount) {
        int outSize = leftStage.estimateOutputSize(monoCount);
        if (monoCount > currentBufferSize) {
            leftIn = arena.allocate((long) monoCount * Float.BYTES);
            rightIn = arena.allocate((long) monoCount * Float.BYTES);
            leftOut = arena.allocate((long) outSize * Float.BYTES);
            rightOut = arena.allocate((long) outSize * Float.BYTES);
            currentBufferSize = monoCount;
        }
    }

    /**
     * Get the left channel processing stage.
     */
    public RealToRealStage getLeftStage() {
        return leftStage;
    }

    /**
     * Get the right channel processing stage.
     */
    public RealToRealStage getRightStage() {
        return rightStage;
    }

    @Override
    public void close() {
        leftStage.close();
        rightStage.close();
        super.close();
    }
}

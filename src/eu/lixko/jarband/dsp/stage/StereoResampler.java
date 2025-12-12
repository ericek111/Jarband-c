package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.fft.LiquidDsp;
import eu.lixko.jarband.fft.Volk;

/**
 * Stereo resampler that processes interleaved L/R samples.
 * Only handles resampling - de-emphasis should be applied separately using
 * StereoChain with Deemphasis stages (single responsibility principle).
 */
public class StereoResampler extends AbstractDspStage implements RealToRealStage {

    /** Output sample rate */
    private final double outputSampleRate;

    // Separate resamplers for L and R
    private MemorySegment resamplerL;
    private MemorySegment resamplerR;

    // Working buffers
    private MemorySegment leftIn;
    private MemorySegment rightIn;
    private MemorySegment leftOut;
    private MemorySegment rightOut;
    private MemorySegment numOutputL;
    private MemorySegment numOutputR;

    private float ratio;
    private int currentBufferSize = 0;

    /**
     * Create a stereo resampler.
     *
     * @param arena memory arena
     * @param inputSampleRate input sample rate in Hz
     * @param outputSampleRate output sample rate in Hz
     */
    public StereoResampler(Arena arena, double inputSampleRate, double outputSampleRate) {
        super(arena, inputSampleRate);
        this.outputSampleRate = outputSampleRate;
        this.ratio = (float) (outputSampleRate / inputSampleRate);
    }

    @Override
    protected void initialize() {
        // Create resamplers
        resamplerL = LiquidDsp.msresamp_rrrf_create(ratio, 60.0f);
        resamplerR = LiquidDsp.msresamp_rrrf_create(ratio, 60.0f);

        numOutputL = arena.allocate(ValueLayout.JAVA_INT);
        numOutputR = arena.allocate(ValueLayout.JAVA_INT);

        initialized = true;
    }

    @Override
    protected void cleanup() {
        if (resamplerL != null) {
            LiquidDsp.msresamp_rrrf_destroy(resamplerL);
            resamplerL = null;
        }
        if (resamplerR != null) {
            LiquidDsp.msresamp_rrrf_destroy(resamplerR);
            resamplerR = null;
        }
    }

    @Override
    public void reset() {
        if (resamplerL != null) LiquidDsp.msresamp_rrrf_reset(resamplerL);
        if (resamplerR != null) LiquidDsp.msresamp_rrrf_reset(resamplerR);
    }

    @Override
    public boolean changesSize() {
        return true;
    }

    @Override
    public int estimateOutputSize(int inputSamples) {
        // Input is interleaved stereo, output is also interleaved
        int monoSamples = inputSamples / 2;
        return ((int) (monoSamples * ratio) + 64) * 2;
    }

    @Override
    public int process(MemorySegment input, int numSamples, MemorySegment output) {
        ensureInitialized();

        // numSamples is total interleaved samples, so mono count is half
        int monoCount = numSamples / 2;
        ensureBuffers(monoCount);

        // De-interleave input using VOLK
        Volk.volk_32fc_deinterleave_32f_x2(leftIn, rightIn, input, monoCount);

        // Resample both channels
        LiquidDsp.msresamp_rrrf_execute(resamplerL, leftIn, monoCount, leftOut, numOutputL);
        LiquidDsp.msresamp_rrrf_execute(resamplerR, rightIn, monoCount, rightOut, numOutputR);

        int outputCountL = numOutputL.get(ValueLayout.JAVA_INT, 0);
        int outputCountR = numOutputR.get(ValueLayout.JAVA_INT, 0);
        int outputCount = Math.min(outputCountL, outputCountR);

        // Interleave output using VOLK
        Volk.volk_32f_x2_interleave_32fc(output, leftOut, rightOut, outputCount);

        return outputCount * 2; // Total interleaved samples
    }

    private void ensureBuffers(int monoCount) {
        int outputSize = (int) (monoCount * ratio) + 64;
        if (monoCount > currentBufferSize) {
            leftIn = arena.allocate((long) monoCount * Float.BYTES);
            rightIn = arena.allocate((long) monoCount * Float.BYTES);
            leftOut = arena.allocate((long) outputSize * Float.BYTES);
            rightOut = arena.allocate((long) outputSize * Float.BYTES);
            currentBufferSize = monoCount;
        }
    }

    /**
     * Get the resample ratio.
     */
    public float getRatio() {
        return ratio;
    }
}

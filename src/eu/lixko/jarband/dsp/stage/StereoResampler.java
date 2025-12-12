package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Stereo resampler that processes interleaved L/R samples.
 * Applies de-emphasis and resampling to both channels independently.
 */
public class StereoResampler extends AbstractDspStage implements RealToRealStage {

    /** Output sample rate */
    private final double outputSampleRate;

    /** De-emphasis time constant in microseconds (0 to disable) */
    private double deemphasisTau;

    // Separate resamplers and filters for L and R
    private MemorySegment resamplerL;
    private MemorySegment resamplerR;
    private MemorySegment deemphL;
    private MemorySegment deemphR;

    // Working buffers
    private MemorySegment leftIn;
    private MemorySegment rightIn;
    private MemorySegment leftDeemph;
    private MemorySegment rightDeemph;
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
     * @param deemphasisTau de-emphasis time constant in µs (0 to disable)
     */
    public StereoResampler(Arena arena, double inputSampleRate, double outputSampleRate, double deemphasisTau) {
        super(arena, inputSampleRate);
        this.outputSampleRate = outputSampleRate;
        this.deemphasisTau = deemphasisTau;
        this.ratio = (float) (outputSampleRate / inputSampleRate);
    }

    @Override
    protected void initialize() {
        // Create resamplers
        resamplerL = LiquidDsp.msresamp_rrrf_create(ratio, 60.0f);
        resamplerR = LiquidDsp.msresamp_rrrf_create(ratio, 60.0f);

        // Create de-emphasis filters if tau > 0
        if (deemphasisTau > 0) {
            double fc = 1.0 / (2.0 * Math.PI * deemphasisTau * 1e-6);
            float normalized = normalizedCutoff(fc);
            deemphL = LiquidDsp.iirfilt_rrrf_create_lowpass(2, normalized);
            deemphR = LiquidDsp.iirfilt_rrrf_create_lowpass(2, normalized);
        }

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
        if (deemphL != null) {
            LiquidDsp.iirfilt_rrrf_destroy(deemphL);
            deemphL = null;
        }
        if (deemphR != null) {
            LiquidDsp.iirfilt_rrrf_destroy(deemphR);
            deemphR = null;
        }
    }

    @Override
    public void reset() {
        if (resamplerL != null) LiquidDsp.msresamp_rrrf_reset(resamplerL);
        if (resamplerR != null) LiquidDsp.msresamp_rrrf_reset(resamplerR);
        if (deemphL != null) LiquidDsp.iirfilt_rrrf_reset(deemphL);
        if (deemphR != null) LiquidDsp.iirfilt_rrrf_reset(deemphR);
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

        // De-interleave input
        for (int i = 0; i < monoCount; i++) {
            leftIn.setAtIndex(ValueLayout.JAVA_FLOAT, i, input.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2));
            rightIn.setAtIndex(ValueLayout.JAVA_FLOAT, i, input.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1));
        }

        // Apply de-emphasis if enabled
        MemorySegment leftToResample = leftIn;
        MemorySegment rightToResample = rightIn;
        if (deemphL != null) {
            LiquidDsp.iirfilt_rrrf_execute_block(deemphL, leftIn, monoCount, leftDeemph);
            LiquidDsp.iirfilt_rrrf_execute_block(deemphR, rightIn, monoCount, rightDeemph);
            leftToResample = leftDeemph;
            rightToResample = rightDeemph;
        }

        // Resample both channels
        LiquidDsp.msresamp_rrrf_execute(resamplerL, leftToResample, monoCount, leftOut, numOutputL);
        LiquidDsp.msresamp_rrrf_execute(resamplerR, rightToResample, monoCount, rightOut, numOutputR);

        int outputCountL = numOutputL.get(ValueLayout.JAVA_INT, 0);
        int outputCountR = numOutputR.get(ValueLayout.JAVA_INT, 0);
        int outputCount = Math.min(outputCountL, outputCountR);

        // Interleave output
        for (int i = 0; i < outputCount; i++) {
            output.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2, leftOut.getAtIndex(ValueLayout.JAVA_FLOAT, i));
            output.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1, rightOut.getAtIndex(ValueLayout.JAVA_FLOAT, i));
        }

        return outputCount * 2; // Total interleaved samples
    }

    private void ensureBuffers(int monoCount) {
        int outputSize = (int) (monoCount * ratio) + 64;
        if (monoCount > currentBufferSize) {
            leftIn = arena.allocate((long) monoCount * Float.BYTES);
            rightIn = arena.allocate((long) monoCount * Float.BYTES);
            leftDeemph = arena.allocate((long) monoCount * Float.BYTES);
            rightDeemph = arena.allocate((long) monoCount * Float.BYTES);
            leftOut = arena.allocate((long) outputSize * Float.BYTES);
            rightOut = arena.allocate((long) outputSize * Float.BYTES);
            currentBufferSize = monoCount;
        }
    }

    /**
     * Set the de-emphasis time constant.
     */
    public void setDeemphasisTau(double tau) {
        if (this.deemphasisTau != tau) {
            this.deemphasisTau = tau;
            if (initialized) {
                reinitialize();
            }
        }
    }
}

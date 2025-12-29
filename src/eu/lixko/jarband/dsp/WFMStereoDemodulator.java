package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.stage.*;
import eu.lixko.jarband.fft.Volk;

/**
 * Wideband FM Stereo (WFM) demodulator for broadcast FM radio.
 *
 * FM Stereo multiplex signal structure:
 * - L+R (mono): 30 Hz - 15 kHz
 * - Pilot tone: 19 kHz
 * - L-R (stereo difference): 23-53 kHz (38 kHz ± 15 kHz)
 * - RDS (optional): 57 kHz (not decoded)
 *
 * Optimized processing chain (L/R kept separate - no wasteful interleave/deinterleave):
 * 1. Channel filter (complex low-pass)
 * 2. FM demodulation → mono MPX
 * 3. Stereo decode → separate L, R buffers
 * 4. Resample → L, R independently (reduces sample count by ~4x)
 * 5. De-emphasis → L, R at lower rate (runs ~4x faster after resampling)
 * 6. Interleave L/R only at final output
 */
public class WFMStereoDemodulator extends Demodulator {

    /** FM deviation for broadcast FM (75 kHz) */
    private static final double MAX_DEVIATION = 75000.0;

    /** De-emphasis time constant (50 µs for Europe, 75 µs for US/Japan) */
    private double deemphasisTau = 50.0;

    // Pipeline only goes up to FM demod (outputs mono MPX)
    // Stereo processing is handled separately to avoid interleave/deinterleave waste

    /** Stereo decoder (outputs separate L/R) */
    private StereoDecoder stereoDecoder;

    /** De-emphasis filters - one per channel */
    private Deemphasis deemphL;
    private Deemphasis deemphR;

    /** Resamplers - one per channel */
    private Resampler resamplerL;
    private Resampler resamplerR;

    // Working blocks for L/R processing (kept separate throughout)
    private RealSampleBlock leftBlock1;
    private RealSampleBlock rightBlock1;
    private RealSampleBlock leftBlock2;
    private RealSampleBlock rightBlock2;
    private int stereoBufferSize = 0;

    public WFMStereoDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.WFM, inputSampleRate, outputSampleRate);
    }

    @Override
    protected DspPipeline buildPipeline() {
        // Pipeline only handles: Complex IQ → FM demod → Mono MPX
        // No stereo stages in the pipeline - those are handled separately
        return new DspPipeline.Builder(arena)
            // Channel filter: isolate FM signal
            .add(new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0))
            // FM demodulation (75 kHz deviation for broadcast FM)
            .add(new FmDemodulator(arena, inputSampleRate, MAX_DEVIATION))
            .build();
    }

    @Override
    public void initialize() {
        super.initialize();

        // Create stereo processing components (separate from pipeline)
        stereoDecoder = new StereoDecoder(arena, inputSampleRate);

        // Resamplers - one per channel (run FIRST to reduce sample count)
        resamplerL = new Resampler(arena, inputSampleRate, outputSampleRate);
        resamplerR = new Resampler(arena, inputSampleRate, outputSampleRate);

        // De-emphasis - one per channel (run AFTER resampling at lower rate for efficiency)
        deemphL = new Deemphasis(arena, outputSampleRate, deemphasisTau);
        deemphR = new Deemphasis(arena, outputSampleRate, deemphasisTau);
    }

    @Override
    protected int processWithPipeline(ComplexSampleBlock iqSamples, float[] output) {
        int numSamples = iqSamples.sampleCount();

        // Step 1: Pipeline processes Complex IQ → Mono MPX
        int mpxEstimate = pipeline.estimateOutputSize(numSamples);
        RealSampleBlock mpxBlock = bufferPool.getRealBlock(0, mpxEstimate);
        pipeline.process(iqSamples, mpxBlock);
        int mpxCount = mpxBlock.sampleCount();

        // Ensure stereo buffers are large enough
        ensureStereoBuffers(mpxCount);

        // Step 2: Stereo decode MPX → separate L, R
        // Outputs directly to leftBlock1, rightBlock1
        stereoDecoder.process(mpxBlock, leftBlock1, rightBlock1);

        // Step 3: Resample each channel separately (do this FIRST for efficiency)
        // Resampling from ~200kHz to ~48kHz reduces sample count by ~4x
        // L: leftBlock1 → leftBlock2
        // R: rightBlock1 → rightBlock2
        leftBlock1.setSampleCount(mpxCount);
        rightBlock1.setSampleCount(mpxCount);
        resamplerL.process(leftBlock1, leftBlock2);
        resamplerR.process(rightBlock1, rightBlock2);
        int outCount = Math.min(leftBlock2.sampleCount(), rightBlock2.sampleCount());

        // Step 4: De-emphasis on each channel at the lower resampled rate
        // This is ~4x more efficient than de-emphasis before resampling
        // L: leftBlock2 → leftBlock1 (reuse buffer)
        // R: rightBlock2 → rightBlock1 (reuse buffer)
        deemphL.process(leftBlock2, leftBlock1);
        deemphR.process(rightBlock2, rightBlock1);

        // Step 5: Interleave L/R ONLY at final output
        // This is the only interleave in the entire chain
        RealSampleBlock stereoOut = bufferPool.getRealBlock(1, outCount * 2);
        Volk.volk_32f_x2_interleave_32fc(stereoOut.storage(), leftBlock1.storage(), rightBlock1.storage(), outCount);

        // Copy interleaved stereo to output array
        stereoOut.copyTo(output, outCount * 2);

        return outCount * 2; // Stereo samples
    }

    /**
     * Ensure stereo working buffers are allocated.
     */
    private void ensureStereoBuffers(int monoCount) {
        int resampledSize = (int) (monoCount * getResampleRatio()) + 64;
        int requiredSize = Math.max(monoCount, resampledSize);

        if (requiredSize > stereoBufferSize) {
            MemorySegment leftStorage1 = arena.allocate((long) requiredSize * RealSampleBlock.BYTES_PER_SAMPLE);
            MemorySegment rightStorage1 = arena.allocate((long) requiredSize * RealSampleBlock.BYTES_PER_SAMPLE);
            MemorySegment leftStorage2 = arena.allocate((long) requiredSize * RealSampleBlock.BYTES_PER_SAMPLE);
            MemorySegment rightStorage2 = arena.allocate((long) requiredSize * RealSampleBlock.BYTES_PER_SAMPLE);

            leftBlock1 = new RealSampleBlock(leftStorage1, 0);
            rightBlock1 = new RealSampleBlock(rightStorage1, 0);
            leftBlock2 = new RealSampleBlock(leftStorage2, 0);
            rightBlock2 = new RealSampleBlock(rightStorage2, 0);
            stereoBufferSize = requiredSize;
        }
    }

    @Override
    public void reset() {
        super.reset();
        if (stereoDecoder != null) stereoDecoder.reset();
        if (deemphL != null) deemphL.reset();
        if (deemphR != null) deemphR.reset();
        if (resamplerL != null) resamplerL.reset();
        if (resamplerR != null) resamplerR.reset();
    }

    @Override
    public void close() {
        if (stereoDecoder != null) {
            stereoDecoder.close();
            stereoDecoder = null;
        }
        if (deemphL != null) {
            deemphL.close();
            deemphL = null;
        }
        if (deemphR != null) {
            deemphR.close();
            deemphR = null;
        }
        if (resamplerL != null) {
            resamplerL.close();
            resamplerL = null;
        }
        if (resamplerR != null) {
            resamplerR.close();
            resamplerR = null;
        }
        super.close();
    }

    /**
     * Check if stereo is currently detected.
     */
    public boolean isStereoDetected() {
        return stereoDecoder != null && stereoDecoder.isStereoDetected();
    }

    /**
     * Get the current stereo blend factor (0 = mono, 1 = full stereo).
     */
    public float getStereoBlend() {
        return stereoDecoder != null ? stereoDecoder.getStereoBlend() : 0.0f;
    }

    /**
     * Set the de-emphasis time constant in microseconds.
     * Common values: 50 µs (Europe), 75 µs (US/Japan)
     */
    public void setDeemphasisTau(double tau) {
        if (this.deemphasisTau != tau) {
            this.deemphasisTau = tau;
            if (deemphL != null) deemphL.setTau(tau);
            if (deemphR != null) deemphR.setTau(tau);
        }
    }

    /**
     * Get the de-emphasis time constant in microseconds.
     */
    public double getDeemphasisTau() {
        return deemphasisTau;
    }

    /**
     * Force mono output (disable stereo decoding).
     */
    public void setForceMono(boolean forceMono) {
        // TODO: Add forceMono flag to StereoDecoder
    }
}

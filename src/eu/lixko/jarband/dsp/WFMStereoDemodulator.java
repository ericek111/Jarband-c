package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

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
 * Processing chain (L/R kept separate - no wasteful interleave/deinterleave):
 * 1. Channel filter (complex low-pass)
 * 2. FM demodulation → mono MPX
 * 3. Stereo decode → separate L, R buffers
 * 4. De-emphasis → L, R independently
 * 5. Resample → L, R independently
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

    // Working buffers for L/R processing (kept separate throughout)
    private MemorySegment leftBuffer1;
    private MemorySegment rightBuffer1;
    private MemorySegment leftBuffer2;
    private MemorySegment rightBuffer2;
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

        // De-emphasis - one per channel
        deemphL = new Deemphasis(arena, inputSampleRate, deemphasisTau);
        deemphR = new Deemphasis(arena, inputSampleRate, deemphasisTau);

        // Resamplers - one per channel
        resamplerL = new Resampler(arena, inputSampleRate, outputSampleRate);
        resamplerR = new Resampler(arena, inputSampleRate, outputSampleRate);
    }

    @Override
    protected int processWithPipeline(MemorySegment iqSamples, int numSamples, float[] output) {
        // Step 1: Pipeline processes Complex IQ → Mono MPX
        int mpxEstimate = pipeline.estimateOutputSize(numSamples);
        MemorySegment mpxBuffer = bufferPool.getRealBuffer(0, mpxEstimate);
        int mpxCount = pipeline.process(iqSamples, numSamples, mpxBuffer);

        // Ensure stereo buffers are large enough
        ensureStereoBuffers(mpxCount);

        // Step 2: Stereo decode MPX → separate L, R
        // Outputs directly to leftBuffer1, rightBuffer1
        stereoDecoder.process(mpxBuffer, mpxCount, leftBuffer1, rightBuffer1);

        // Step 3: De-emphasis on each channel separately
        // L: leftBuffer1 → leftBuffer2
        // R: rightBuffer1 → rightBuffer2
        deemphL.process(leftBuffer1, mpxCount, leftBuffer2);
        deemphR.process(rightBuffer1, mpxCount, rightBuffer2);

        // Step 4: Resample each channel separately
        // L: leftBuffer2 → leftBuffer1 (reuse buffer)
        // R: rightBuffer2 → rightBuffer1 (reuse buffer)
        int leftOut = resamplerL.process(leftBuffer2, mpxCount, leftBuffer1);
        int rightOut = resamplerR.process(rightBuffer2, mpxCount, rightBuffer1);
        int outCount = Math.min(leftOut, rightOut);

        // Step 5: Interleave L/R ONLY at final output
        // This is the only interleave in the entire chain
        MemorySegment stereoOut = bufferPool.getRealBuffer(1, outCount * 2);
        Volk.volk_32f_x2_interleave_32fc(stereoOut, leftBuffer1, rightBuffer1, outCount);

        // Copy interleaved stereo to output array
        BufferPool.copyToFloatArray(stereoOut, output, outCount * 2);

        return outCount * 2; // Stereo samples
    }

    /**
     * Ensure stereo working buffers are allocated.
     */
    private void ensureStereoBuffers(int monoCount) {
        int resampledSize = (int) (monoCount * getResampleRatio()) + 64;
        int requiredSize = Math.max(monoCount, resampledSize);

        if (requiredSize > stereoBufferSize) {
            leftBuffer1 = arena.allocate((long) requiredSize * Float.BYTES);
            rightBuffer1 = arena.allocate((long) requiredSize * Float.BYTES);
            leftBuffer2 = arena.allocate((long) requiredSize * Float.BYTES);
            rightBuffer2 = arena.allocate((long) requiredSize * Float.BYTES);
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

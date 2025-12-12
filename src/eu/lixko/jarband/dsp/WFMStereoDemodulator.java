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
 * Processing chain (L/R kept separate throughout):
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

    /** Channel filter */
    private FirFilterComplex channelFilter;

    /** FM demodulator */
    private FmDemodulator fmDemod;

    /** Stereo decoder (outputs separate L/R) */
    private StereoDecoder stereoDecoder;

    /** De-emphasis filters - one per channel */
    private Deemphasis deemphL;
    private Deemphasis deemphR;

    /** Resamplers - one per channel */
    private Resampler resamplerL;
    private Resampler resamplerR;

    // Working buffers
    private MemorySegment filteredBuffer;
    private MemorySegment mpxBuffer;
    private MemorySegment leftBuffer1;
    private MemorySegment rightBuffer1;
    private MemorySegment leftBuffer2;
    private MemorySegment rightBuffer2;
    private MemorySegment stereoOutBuffer;
    private int bufferSize = 0;

    public WFMStereoDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.WFM, inputSampleRate, outputSampleRate);
    }

    @Override
    public void initialize() {
        super.initialize();

        // Channel filter: isolate FM signal
        channelFilter = new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0);

        // FM demodulation (75 kHz deviation for broadcast FM)
        fmDemod = new FmDemodulator(arena, inputSampleRate, MAX_DEVIATION);

        // Stereo decoder
        stereoDecoder = new StereoDecoder(arena, inputSampleRate);

        // De-emphasis - one per channel
        deemphL = new Deemphasis(arena, inputSampleRate, deemphasisTau);
        deemphR = new Deemphasis(arena, inputSampleRate, deemphasisTau);

        // Resamplers - one per channel
        resamplerL = new Resampler(arena, inputSampleRate, outputSampleRate);
        resamplerR = new Resampler(arena, inputSampleRate, outputSampleRate);
    }

    @Override
    protected int processImpl(MemorySegment iqSamples, int numSamples, float[] output) {
        ensureBuffers(numSamples);

        // Step 1: Channel filter (Complex → Complex)
        int filteredCount = channelFilter.process(iqSamples, numSamples, filteredBuffer);

        // Step 2: FM demod (Complex → Real MPX)
        int mpxCount = fmDemod.process(filteredBuffer, filteredCount, mpxBuffer);

        // Step 3: Stereo decode MPX → separate L, R
        stereoDecoder.process(mpxBuffer, mpxCount, leftBuffer1, rightBuffer1);

        // Step 4: De-emphasis on each channel
        deemphL.process(leftBuffer1, mpxCount, leftBuffer2);
        deemphR.process(rightBuffer1, mpxCount, rightBuffer2);

        // Step 5: Resample each channel
        int leftOut = resamplerL.process(leftBuffer2, mpxCount, leftBuffer1);
        int rightOut = resamplerR.process(rightBuffer2, mpxCount, rightBuffer1);
        int outCount = Math.min(leftOut, rightOut);

        // Step 6: Interleave L/R at final output
        Volk.volk_32f_x2_interleave_32fc(stereoOutBuffer, leftBuffer1, rightBuffer1, outCount);

        // Copy to output array
        BufferPool.copyToFloatArray(stereoOutBuffer, output, outCount * 2);

        return outCount * 2; // Stereo samples
    }

    private void ensureBuffers(int inputSamples) {
        int resampledSize = (int) (inputSamples * getResampleRatio()) + 64;
        int requiredSize = Math.max(inputSamples, resampledSize);

        if (requiredSize > bufferSize) {
            filteredBuffer = arena.allocate((long) requiredSize * 2 * Float.BYTES); // complex
            mpxBuffer = arena.allocate((long) requiredSize * Float.BYTES);
            leftBuffer1 = arena.allocate((long) requiredSize * Float.BYTES);
            rightBuffer1 = arena.allocate((long) requiredSize * Float.BYTES);
            leftBuffer2 = arena.allocate((long) requiredSize * Float.BYTES);
            rightBuffer2 = arena.allocate((long) requiredSize * Float.BYTES);
            stereoOutBuffer = arena.allocate((long) requiredSize * 2 * Float.BYTES);
            bufferSize = requiredSize;
        }
    }

    @Override
    public void reset() {
        super.reset();
        if (channelFilter != null) channelFilter.reset();
        if (fmDemod != null) fmDemod.reset();
        if (stereoDecoder != null) stereoDecoder.reset();
        if (deemphL != null) deemphL.reset();
        if (deemphR != null) deemphR.reset();
        if (resamplerL != null) resamplerL.reset();
        if (resamplerR != null) resamplerR.reset();
    }

    @Override
    public void close() {
        if (channelFilter != null) {
            channelFilter.close();
            channelFilter = null;
        }
        if (fmDemod != null) {
            fmDemod.close();
            fmDemod = null;
        }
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

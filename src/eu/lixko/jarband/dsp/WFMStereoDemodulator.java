package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.stage.*;

/**
 * Wideband FM Stereo (WFM) demodulator for broadcast FM radio.
 *
 * FM Stereo multiplex signal structure:
 * - L+R (mono): 30 Hz - 15 kHz
 * - Pilot tone: 19 kHz
 * - L-R (stereo difference): 23-53 kHz (38 kHz ± 15 kHz)
 * - RDS (optional): 57 kHz (not decoded)
 *
 * Processing chain (each stage follows SRP):
 * 1. Low-pass filter for channel isolation (200 kHz)
 * 2. FM demodulation (75 kHz deviation)
 * 3. Stereo multiplex decoding (outputs interleaved L/R)
 * 4. De-emphasis via StereoChain (applies mono filter to each channel)
 * 5. Resampling via StereoResampler (resampling only, no de-emphasis)
 */
public class WFMStereoDemodulator extends Demodulator {

    /** FM deviation for broadcast FM (75 kHz) */
    private static final double MAX_DEVIATION = 75000.0;

    /** De-emphasis time constant (50 µs for Europe, 75 µs for US/Japan) */
    private double deemphasisTau = 50.0;

    /** Reference to stereo decoder for status queries */
    private StereoDecoder stereoDecoder;

    public WFMStereoDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.WFM, inputSampleRate, outputSampleRate);
    }

    @Override
    protected DspPipeline buildPipeline() {
        // Create stereo decoder with reference for status queries
        stereoDecoder = new StereoDecoder(arena, inputSampleRate);

        // Create de-emphasis filters for each channel (SRP: separate from resampling)
        Deemphasis deemphL = new Deemphasis(arena, inputSampleRate, deemphasisTau);
        Deemphasis deemphR = new Deemphasis(arena, inputSampleRate, deemphasisTau);

        return new DspPipeline.Builder(arena)
            // Channel filter: isolate FM signal
            .add(new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0))
            // FM demodulation (75 kHz deviation for broadcast FM)
            .add(new FmDemodulator(arena, inputSampleRate, MAX_DEVIATION))
            // Stereo multiplex decoding (outputs interleaved L/R)
            .add(stereoDecoder)
            // De-emphasis applied to each channel (SRP: de-emphasis only)
            .add(new StereoChain(arena, inputSampleRate, deemphL, deemphR))
            // Resampling to output rate (SRP: resampling only)
            .add(new StereoResampler(arena, inputSampleRate, outputSampleRate))
            .build();
    }

    @Override
    protected int processWithPipeline(MemorySegment iqSamples, int numSamples, float[] output) {
        // Get output buffer - stereo so need 2x
        int estimatedOutput = pipeline.estimateOutputSize(numSamples);
        MemorySegment outputBuffer = bufferPool.getRealBuffer(0, estimatedOutput);

        // Process through pipeline
        int outputCount = pipeline.process(iqSamples, numSamples, outputBuffer);

        // Copy to output array
        BufferPool.copyToFloatArray(outputBuffer, output, outputCount);

        return outputCount;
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
            if (initialized) {
                initialize();
            }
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
        // When forced mono, stereo blend stays at 0
        // This is handled automatically by the StereoDecoder when no pilot is detected
        // For explicit forcing, we'd need to add a method to StereoDecoder
    }
}

package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * SSB (Single Sideband) demodulator for USB and LSB.
 *
 * Processing chain:
 * 1. Bandpass filter to isolate the sideband
 * 2. AGC to normalize signal level
 * 3. Weaver method demodulation (multiply by carrier, low-pass filter, extract real part)
 * 4. Audio filter
 * 5. Resample to output audio rate
 *
 * Buffer allocation strategy:
 * - All intermediate buffers use BufferPool from base class
 * - No allocations during normal operation after initialization
 */
public class SSBDemodulator extends Demodulator {

    // Buffer indices (starting after base class indices)
    private static final int BUF_AGC = 8;
    private static final int BUF_MIXED = 9;
    private static final int BUF_LP = 10;
    private static final int BUF_AUDIO = 11;

    /** Whether this is USB (true) or LSB (false) */
    private final boolean upperSideband;

    /** Bandpass filter for sideband isolation */
    private MemorySegment bpFilter;

    /** AGC for level normalization */
    private MemorySegment agc;

    /** NCO for Weaver method carrier */
    private MemorySegment nco;

    /** Low-pass filter after mixing */
    private MemorySegment lpFilter;

    /** Resampler from input rate to output rate */
    private MemorySegment resampler;

    /** Audio filter */
    private MemorySegment audioFilter;

    /** Resample ratio */
    private float resampleRatio;

    /** Carrier offset for Weaver method (center of audio passband) */
    private static final float AUDIO_CENTER = 1500.0f; // Hz

    public SSBDemodulator(double inputSampleRate, double outputSampleRate, boolean upperSideband) {
        super(upperSideband ? DemodulatorType.USB : DemodulatorType.LSB, inputSampleRate, outputSampleRate);
        this.upperSideband = upperSideband;
    }

    @Override
    public void initialize() {
        cleanup();

        // For SSB, we need an asymmetric filter
        float halfBw = (float) (bandwidth / 2.0 / inputSampleRate);
        halfBw = Math.min(halfBw, 0.45f);

        int filterLen = 65;
        bpFilter = LiquidDsp.firfilt_crcf_create_kaiser(filterLen, halfBw, 60.0f, 0.0f);

        // Create AGC
        agc = LiquidDsp.agc_crcf_create();
        LiquidDsp.agc_crcf_set_bandwidth(agc, 0.01f);

        // Create NCO for Weaver method
        nco = LiquidDsp.nco_crcf_create(0);
        float carrierFreq = (float) (2.0 * Math.PI * AUDIO_CENTER / inputSampleRate);
        if (!upperSideband) {
            carrierFreq = -carrierFreq;
        }
        LiquidDsp.nco_crcf_set_frequency(nco, carrierFreq);

        // Low-pass filter for audio after Weaver mixing
        float audioCutoff = (float) ((bandwidth / 2.0) / inputSampleRate);
        audioCutoff = Math.min(audioCutoff, 0.45f);
        lpFilter = LiquidDsp.firfilt_crcf_create_kaiser(filterLen, audioCutoff, 60.0f, 0.0f);

        // Calculate resample ratio
        resampleRatio = getResampleRatio();
        resampler = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);

        // Audio low-pass filter
        float audioLpCutoff = (float) (3000.0 / outputSampleRate);
        audioFilter = LiquidDsp.firfilt_rrrf_create_kaiser(33, audioLpCutoff, 40.0f, 0.0f);

        initialized = true;
    }

    @Override
    public void reset() {
        if (bpFilter != null) LiquidDsp.firfilt_crcf_reset(bpFilter);
        if (agc != null) LiquidDsp.agc_crcf_reset(agc);
        if (nco != null) LiquidDsp.nco_crcf_reset(nco);
        if (lpFilter != null) LiquidDsp.firfilt_crcf_reset(lpFilter);
        if (resampler != null) LiquidDsp.msresamp_rrrf_reset(resampler);
        if (audioFilter != null) LiquidDsp.firfilt_rrrf_reset(audioFilter);
    }

    @Override
    public int demodulateInto(MemorySegment iqSamples, int numSamples, float[] output) {
        if (!initialized) {
            initialize();
        }

        // Get buffers from pool
        MemorySegment filteredBuffer = getComplexBuffer(BUF_FILTERED, numSamples);
        MemorySegment agcBuffer = getComplexBuffer(BUF_AGC, numSamples);
        MemorySegment mixedBuffer = getComplexBuffer(BUF_MIXED, numSamples);
        MemorySegment lpBuffer = getComplexBuffer(BUF_LP, numSamples);
        MemorySegment audioBuffer = getRealBuffer(BUF_AUDIO, numSamples);

        int maxResampledSize = getMaxResampledSize(numSamples);
        MemorySegment resampledBuffer = getRealBuffer(BUF_RESAMPLED, maxResampledSize);
        MemorySegment audioFilteredBuffer = getRealBuffer(BUF_AUDIO_FILTERED, maxResampledSize);

        // Step 1: Bandpass filter
        LiquidDsp.firfilt_crcf_execute_block(bpFilter, iqSamples, numSamples, filteredBuffer);

        // Step 2: AGC
        LiquidDsp.agc_crcf_execute_block(agc, filteredBuffer, numSamples, agcBuffer);

        // Step 3: Mix with carrier (Weaver method)
        LiquidDsp.nco_crcf_mix_block_down(nco, agcBuffer, mixedBuffer, numSamples);

        // Step 4: Low-pass filter
        LiquidDsp.firfilt_crcf_execute_block(lpFilter, mixedBuffer, numSamples, lpBuffer);

        // Step 5: Extract audio (real part of complex signal)
        for (int i = 0; i < numSamples; i++) {
            float real = lpBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2);
            audioBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, real);
        }

        // Step 6: Resample to output rate
        LiquidDsp.msresamp_rrrf_execute(resampler, audioBuffer, numSamples,
                resampledBuffer, numOutputSamples);
        int outputCount = numOutputSamples.get(ValueLayout.JAVA_INT, 0);

        // Step 7: Audio low-pass filter
        LiquidDsp.firfilt_rrrf_execute_block(audioFilter, resampledBuffer, outputCount, audioFilteredBuffer);

        // Copy to output array using bulk copy
        BufferPool.copyToFloatArray(audioFilteredBuffer, output, outputCount);

        // Apply gain
        applyGain(output, outputCount);

        return outputCount;
    }

    @Override
    protected void onBandwidthChanged() {
        initialize();
    }

    /**
     * Returns true if this is USB, false if LSB.
     */
    public boolean isUpperSideband() {
        return upperSideband;
    }

    private void cleanup() {
        if (bpFilter != null) {
            LiquidDsp.firfilt_crcf_destroy(bpFilter);
            bpFilter = null;
        }
        if (agc != null) {
            LiquidDsp.agc_crcf_destroy(agc);
            agc = null;
        }
        if (nco != null) {
            LiquidDsp.nco_crcf_destroy(nco);
            nco = null;
        }
        if (lpFilter != null) {
            LiquidDsp.firfilt_crcf_destroy(lpFilter);
            lpFilter = null;
        }
        if (resampler != null) {
            LiquidDsp.msresamp_rrrf_destroy(resampler);
            resampler = null;
        }
        if (audioFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(audioFilter);
            audioFilter = null;
        }
    }

    @Override
    public void close() {
        cleanup();
        super.close();
    }
}

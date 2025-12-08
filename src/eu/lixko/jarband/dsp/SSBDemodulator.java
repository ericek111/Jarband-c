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
 */
public class SSBDemodulator extends Demodulator {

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

    /** Intermediate buffers */
    private MemorySegment filteredBuffer;
    private MemorySegment agcBuffer;
    private MemorySegment mixedBuffer;
    private MemorySegment lpBuffer;
    private MemorySegment audioBuffer;
    private MemorySegment resampledBuffer;
    private MemorySegment audioFilteredBuffer;
    private MemorySegment numOutputSamples;

    /** Current buffer size */
    private int bufferSize;

    /** Maximum resampled buffer size */
    private int maxResampledSize;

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
        // Clean up previous state
        cleanup();

        // For SSB, we need an asymmetric filter
        // USB: pass 300-2700 Hz (or based on bandwidth)
        // LSB: pass -2700 to -300 Hz (or based on bandwidth)

        // Create bandpass filter using a low-pass and frequency shift
        // Filter bandwidth / 2, then shift
        float halfBw = (float) (bandwidth / 2.0 / inputSampleRate);
        halfBw = Math.min(halfBw, 0.45f);

        int filterLen = 65;
        bpFilter = LiquidDsp.firfilt_crcf_create_kaiser(filterLen, halfBw, 60.0f, 0.0f);

        // Create AGC
        agc = LiquidDsp.agc_crcf_create();
        LiquidDsp.agc_crcf_set_bandwidth(agc, 0.01f);

        // Create NCO for Weaver method
        // For USB: shift down by audio center frequency
        // For LSB: shift up by audio center frequency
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
        resampleRatio = (float) (outputSampleRate / inputSampleRate);
        resampler = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);

        // Audio low-pass filter
        float audioLpCutoff = (float) (3000.0 / outputSampleRate);
        audioFilter = LiquidDsp.firfilt_rrrf_create_kaiser(33, audioLpCutoff, 40.0f, 0.0f);

        // Allocate buffers
        bufferSize = 8192;
        filteredBuffer = allocateComplexBuffer(bufferSize);
        agcBuffer = allocateComplexBuffer(bufferSize);
        mixedBuffer = allocateComplexBuffer(bufferSize);
        lpBuffer = allocateComplexBuffer(bufferSize);
        audioBuffer = allocateRealBuffer(bufferSize);

        maxResampledSize = (int) (bufferSize * resampleRatio) + 64;
        resampledBuffer = allocateRealBuffer(maxResampledSize);
        audioFilteredBuffer = allocateRealBuffer(maxResampledSize);
        numOutputSamples = allocateUInt();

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
    public float[] demodulate(MemorySegment iqSamples, int numSamples) {
        if (!initialized) {
            initialize();
        }

        // Ensure buffers are large enough
        if (numSamples > bufferSize) {
            bufferSize = numSamples;
            filteredBuffer = allocateComplexBuffer(bufferSize);
            agcBuffer = allocateComplexBuffer(bufferSize);
            mixedBuffer = allocateComplexBuffer(bufferSize);
            lpBuffer = allocateComplexBuffer(bufferSize);
            audioBuffer = allocateRealBuffer(bufferSize);

            maxResampledSize = (int) (bufferSize * resampleRatio) + 64;
            resampledBuffer = allocateRealBuffer(maxResampledSize);
            audioFilteredBuffer = allocateRealBuffer(maxResampledSize);
        }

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
            // For LSB, we need to flip the spectrum (negate imaginary or use negative frequency)
            // This is handled by the NCO frequency sign
            audioBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, real);
        }

        // Step 6: Resample to output rate
        LiquidDsp.msresamp_rrrf_execute(resampler, audioBuffer, numSamples,
                resampledBuffer, numOutputSamples);
        int outputCount = numOutputSamples.get(ValueLayout.JAVA_INT, 0);

        // Step 7: Audio low-pass filter
        LiquidDsp.firfilt_rrrf_execute_block(audioFilter, resampledBuffer, outputCount, audioFilteredBuffer);

        // Copy to output array
        float[] output = copyFromSegment(audioFilteredBuffer, outputCount);

        // Apply gain
        applyGain(output);

        return output;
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

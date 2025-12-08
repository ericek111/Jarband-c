package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * AM (Amplitude Modulation) demodulator using envelope detection.
 *
 * Processing chain:
 * 1. Low-pass filter to isolate the signal
 * 2. AGC to normalize signal level
 * 3. Envelope detection (magnitude of complex signal)
 * 4. DC blocking filter
 * 5. Resample to output audio rate
 */
public class AMDemodulator extends Demodulator {

    /** Low-pass filter for signal isolation */
    private MemorySegment lpFilter;

    /** AGC for level normalization */
    private MemorySegment agc;

    /** Resampler from input rate to output rate */
    private MemorySegment resampler;

    /** DC blocking IIR filter */
    private MemorySegment dcBlocker;

    /** Audio low-pass filter */
    private MemorySegment audioFilter;

    /** Intermediate buffers */
    private MemorySegment filteredBuffer;
    private MemorySegment agcBuffer;
    private MemorySegment envelopeBuffer;
    private MemorySegment dcBlockedBuffer;
    private MemorySegment resampledBuffer;
    private MemorySegment audioFilteredBuffer;
    private MemorySegment numOutputSamples;

    /** Current buffer size */
    private int bufferSize;

    /** Maximum resampled buffer size */
    private int maxResampledSize;

    /** Resample ratio */
    private float resampleRatio;

    /** DC blocker state */
    private float dcBlockerState = 0.0f;
    private static final float DC_BLOCKER_ALPHA = 0.995f;

    public AMDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.AM, inputSampleRate, outputSampleRate);
    }

    @Override
    public void initialize() {
        // Clean up previous state
        cleanup();

        // Calculate normalized cutoff frequency
        float cutoffNormalized = (float) (bandwidth / 2.0 / inputSampleRate);
        cutoffNormalized = Math.min(cutoffNormalized, 0.45f); // Keep below Nyquist

        // Create low-pass filter
        int filterLen = 65;
        lpFilter = LiquidDsp.firfilt_crcf_create_kaiser(filterLen, cutoffNormalized, 60.0f, 0.0f);

        // Create AGC
        agc = LiquidDsp.agc_crcf_create();
        LiquidDsp.agc_crcf_set_bandwidth(agc, 0.01f);

        // Calculate resample ratio
        resampleRatio = (float) (outputSampleRate / inputSampleRate);
        resampler = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);

        // Audio low-pass filter (3kHz for AM voice)
        float audioCutoff = (float) (3000.0 / outputSampleRate);
        audioFilter = LiquidDsp.firfilt_rrrf_create_kaiser(33, audioCutoff, 40.0f, 0.0f);

        // Allocate buffers
        bufferSize = 8192;
        filteredBuffer = allocateComplexBuffer(bufferSize);
        agcBuffer = allocateComplexBuffer(bufferSize);
        envelopeBuffer = allocateRealBuffer(bufferSize);
        dcBlockedBuffer = allocateRealBuffer(bufferSize);

        maxResampledSize = (int) (bufferSize * resampleRatio) + 64;
        resampledBuffer = allocateRealBuffer(maxResampledSize);
        audioFilteredBuffer = allocateRealBuffer(maxResampledSize);
        numOutputSamples = allocateUInt();

        initialized = true;
    }

    @Override
    public void reset() {
        if (lpFilter != null) LiquidDsp.firfilt_crcf_reset(lpFilter);
        if (agc != null) LiquidDsp.agc_crcf_reset(agc);
        if (resampler != null) LiquidDsp.msresamp_rrrf_reset(resampler);
        if (audioFilter != null) LiquidDsp.firfilt_rrrf_reset(audioFilter);
        dcBlockerState = 0.0f;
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
            envelopeBuffer = allocateRealBuffer(bufferSize);
            dcBlockedBuffer = allocateRealBuffer(bufferSize);

            maxResampledSize = (int) (bufferSize * resampleRatio) + 64;
            resampledBuffer = allocateRealBuffer(maxResampledSize);
            audioFilteredBuffer = allocateRealBuffer(maxResampledSize);
        }

        // Step 1: Low-pass filter
        LiquidDsp.firfilt_crcf_execute_block(lpFilter, iqSamples, numSamples, filteredBuffer);

        // Step 2: AGC
        LiquidDsp.agc_crcf_execute_block(agc, filteredBuffer, numSamples, agcBuffer);

        // Step 3: Envelope detection (magnitude of complex samples)
        for (int i = 0; i < numSamples; i++) {
            float real = agcBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2);
            float imag = agcBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1);
            float magnitude = (float) Math.sqrt(real * real + imag * imag);
            envelopeBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, magnitude);
        }

        // Step 4: DC blocking filter (simple IIR high-pass)
        for (int i = 0; i < numSamples; i++) {
            float input = envelopeBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            float output = input - dcBlockerState;
            dcBlockerState = DC_BLOCKER_ALPHA * dcBlockerState + (1.0f - DC_BLOCKER_ALPHA) * input;
            dcBlockedBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, output);
        }

        // Step 5: Resample to output rate
        LiquidDsp.msresamp_rrrf_execute(resampler, dcBlockedBuffer, numSamples,
                resampledBuffer, numOutputSamples);
        int outputCount = numOutputSamples.get(ValueLayout.JAVA_INT, 0);

        // Step 6: Audio low-pass filter
        LiquidDsp.firfilt_rrrf_execute_block(audioFilter, resampledBuffer, outputCount, audioFilteredBuffer);

        // Copy to output array
        float[] output = copyFromSegment(audioFilteredBuffer, outputCount);

        // Apply gain
        applyGain(output);

        return output;
    }

    @Override
    protected void onBandwidthChanged() {
        // Reinitialize to apply new bandwidth
        initialize();
    }

    private void cleanup() {
        if (lpFilter != null) {
            LiquidDsp.firfilt_crcf_destroy(lpFilter);
            lpFilter = null;
        }
        if (agc != null) {
            LiquidDsp.agc_crcf_destroy(agc);
            agc = null;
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

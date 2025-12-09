package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Narrow FM (NFM) demodulator for voice communications.
 *
 * Processing chain:
 * 1. Low-pass filter to isolate the channel
 * 2. FM demodulation (quadrature demodulator)
 * 3. De-emphasis filter (optional, for pre-emphasized signals)
 * 4. Audio low-pass filter
 * 5. Resample to output audio rate
 * 6. Squelch (mute when signal is weak)
 */
public class NFMDemodulator extends Demodulator {

    /** Low-pass filter for channel isolation */
    private MemorySegment lpFilter;

    /** FM demodulator */
    private MemorySegment freqDem;

    /** De-emphasis filter (IIR low-pass) */
    private MemorySegment deemphFilter;

    /** Resampler from input rate to output rate */
    private MemorySegment resampler;

    /** Audio low-pass filter */
    private MemorySegment audioFilter;

    /** Intermediate buffers */
    private MemorySegment filteredBuffer;
    private MemorySegment demodBuffer;
    private MemorySegment deemphBuffer;
    private MemorySegment resampledBuffer;
    private MemorySegment audioFilteredBuffer;
    private MemorySegment numOutputSamples;

    /** Current buffer size */
    private int bufferSize;

    /** Maximum resampled buffer size */
    private int maxResampledSize;

    /** Resample ratio */
    private float resampleRatio;

    /** FM deviation in Hz (typical values: 2.5kHz for NBFM, 5kHz for WBFM voice) */
    private float maxDeviation = 5000.0f;

    /** De-emphasis time constant in microseconds (typically 750us for amateur, 50/75us for broadcast) */
    private float deemphasisTau = 750.0f;

    /** Signal level measurement for squelch */
    private float signalLevel = -100.0f;
    private static final float SQUELCH_ATTACK = 0.1f;
    private static final float SQUELCH_DECAY = 0.01f;

    public NFMDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.NFM, inputSampleRate, outputSampleRate);
    }

    @Override
    public void initialize() {
        // Clean up previous state
        cleanup();

        // Calculate normalized cutoff frequency
        float cutoffNormalized = (float) (bandwidth / 2.0 / inputSampleRate);
        cutoffNormalized = Math.min(cutoffNormalized, 0.45f);

        // Create low-pass filter
        int filterLen = 65;
        lpFilter = LiquidDsp.firfilt_crcf_create_kaiser(filterLen, cutoffNormalized, 60.0f, 0.0f);

        // Create FM demodulator
        // kf = max_deviation / sample_rate (modulation index)
        float kf = maxDeviation / (float) inputSampleRate;
        freqDem = LiquidDsp.freqdem_create(kf);

        // Create de-emphasis filter
        // fc = 1 / (2 * pi * tau)
        float deemphFc = (float) (1.0 / (2.0 * Math.PI * deemphasisTau * 1e-6));
        float deemphNormalized = deemphFc / (float) inputSampleRate;
        deemphNormalized = Math.min(deemphNormalized, 0.45f);
        if (deemphNormalized > 0.001f) {
            deemphFilter = LiquidDsp.iirfilt_rrrf_create_lowpass(2, deemphNormalized);
        }

        // Calculate resample ratio
        resampleRatio = (float) (outputSampleRate / inputSampleRate);
        resampler = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);

        // Audio low-pass filter (audio bandwidth, typically 3-4 kHz for voice)
        float audioCutoff = (float) Math.min(4000.0, bandwidth / 4.0) / (float) outputSampleRate;
        audioFilter = LiquidDsp.firfilt_rrrf_create_kaiser(33, audioCutoff, 40.0f, 0.0f);

        // Allocate buffers
        bufferSize = 8192;
        filteredBuffer = allocateComplexBuffer(bufferSize);
        demodBuffer = allocateRealBuffer(bufferSize);
        deemphBuffer = allocateRealBuffer(bufferSize);

        maxResampledSize = (int) (bufferSize * resampleRatio) + 64;
        resampledBuffer = allocateRealBuffer(maxResampledSize);
        audioFilteredBuffer = allocateRealBuffer(maxResampledSize);
        numOutputSamples = allocateUInt();

        initialized = true;
    }

    @Override
    public void reset() {
        if (lpFilter != null) LiquidDsp.firfilt_crcf_reset(lpFilter);
        if (freqDem != null) LiquidDsp.freqdem_reset(freqDem);
        if (deemphFilter != null) LiquidDsp.iirfilt_rrrf_reset(deemphFilter);
        if (resampler != null) LiquidDsp.msresamp_rrrf_reset(resampler);
        if (audioFilter != null) LiquidDsp.firfilt_rrrf_reset(audioFilter);
        signalLevel = -100.0f;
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
            demodBuffer = allocateRealBuffer(bufferSize);
            deemphBuffer = allocateRealBuffer(bufferSize);

            maxResampledSize = (int) (bufferSize * resampleRatio) + 64;
            resampledBuffer = allocateRealBuffer(maxResampledSize);
            audioFilteredBuffer = allocateRealBuffer(maxResampledSize);
        }

        // Step 1: Low-pass filter
        LiquidDsp.firfilt_crcf_execute_block(lpFilter, iqSamples, numSamples, filteredBuffer);

        // Measure signal level for squelch
        updateSignalLevel(filteredBuffer, numSamples);

        // Step 2: FM demodulation
        LiquidDsp.freqdem_demodulate_block(freqDem, filteredBuffer, numSamples, demodBuffer);

        // Step 3: De-emphasis filter (if enabled)
        MemorySegment audioSource;
        if (deemphFilter != null) {
            LiquidDsp.iirfilt_rrrf_execute_block(deemphFilter, demodBuffer, numSamples, deemphBuffer);
            audioSource = deemphBuffer;
        } else {
            audioSource = demodBuffer;
        }

        // Step 4: Resample to output rate
        LiquidDsp.msresamp_rrrf_execute(resampler, audioSource, numSamples,
                resampledBuffer, numOutputSamples);
        int outputCount = numOutputSamples.get(ValueLayout.JAVA_INT, 0);

        // Step 5: Audio low-pass filter
        LiquidDsp.firfilt_rrrf_execute_block(audioFilter, resampledBuffer, outputCount, audioFilteredBuffer);

        // Copy to output array
        float[] output = copyFromSegment(audioFilteredBuffer, outputCount);

        // Step 6: Apply squelch
        squelchOpen = signalLevel > squelchLevel;
        if (!squelchOpen) {
            // Mute the output when squelch is closed
            java.util.Arrays.fill(output, 0.0f);
        } else {
            // Apply gain when squelch is open
            applyGain(output);
        }

        return output;
    }

    /**
     * Update the signal level measurement for squelch.
     */
    private void updateSignalLevel(MemorySegment samples, int numSamples) {
        // Calculate RMS power of the filtered signal
        double sumSquares = 0.0;
        for (int i = 0; i < numSamples; i++) {
            float real = samples.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2);
            float imag = samples.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1);
            sumSquares += real * real + imag * imag;
        }
        double rms = Math.sqrt(sumSquares / numSamples);
        float levelDb = (float) (20.0 * Math.log10(rms + 1e-10));

        // Smooth the level measurement
        float alpha = (levelDb > signalLevel) ? SQUELCH_ATTACK : SQUELCH_DECAY;
        signalLevel = alpha * levelDb + (1.0f - alpha) * signalLevel;
    }

    @Override
    protected void onBandwidthChanged() {
        initialize();
    }

    /**
     * Set the maximum FM deviation in Hz.
     */
    public void setMaxDeviation(float deviation) {
        if (this.maxDeviation != deviation) {
            this.maxDeviation = deviation;
            if (initialized) {
                initialize();
            }
        }
    }

    /**
     * Get the maximum FM deviation in Hz.
     */
    public float getMaxDeviation() {
        return maxDeviation;
    }

    /**
     * Set the de-emphasis time constant in microseconds.
     * Common values: 750us (amateur), 50us (FM broadcast EU), 75us (FM broadcast US)
     * Set to 0 to disable de-emphasis.
     */
    public void setDeemphasisTau(float tau) {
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
    public float getDeemphasisTau() {
        return deemphasisTau;
    }

    /**
     * Get the current signal level in dB.
     */
    public float getSignalLevel() {
        return signalLevel;
    }

    private void cleanup() {
        if (lpFilter != null) {
            LiquidDsp.firfilt_crcf_destroy(lpFilter);
            lpFilter = null;
        }
        if (freqDem != null) {
            LiquidDsp.freqdem_destroy(freqDem);
            freqDem = null;
        }
        if (deemphFilter != null) {
            LiquidDsp.iirfilt_rrrf_destroy(deemphFilter);
            deemphFilter = null;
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

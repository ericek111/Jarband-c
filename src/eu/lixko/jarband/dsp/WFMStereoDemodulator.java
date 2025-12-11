package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Wideband FM Stereo (WFM) demodulator for broadcast FM radio.
 *
 * FM Stereo multiplex signal structure:
 * - L+R (mono): 30 Hz - 15 kHz
 * - Pilot tone: 19 kHz
 * - L-R (stereo difference): 23-53 kHz (38 kHz +/- 15 kHz)
 * - RDS (optional): 57 kHz
 *
 * Processing chain:
 * 1. Low-pass filter for channel isolation (200 kHz)
 * 2. FM demodulation
 * 3. De-emphasis filter (50us/75us)
 * 4. Extract L+R (mono) with 15 kHz low-pass
 * 5. Pilot tone detection and PLL at 19 kHz
 * 6. Extract L-R by mixing with 38 kHz (2x pilot)
 * 7. Stereo matrix: L = (L+R) + (L-R), R = (L+R) - (L-R)
 * 8. Resample to output audio rate
 *
 * Buffer allocation strategy:
 * - All intermediate buffers use BufferPool from base class
 * - No allocations during normal operation after initialization
 */
public class WFMStereoDemodulator extends Demodulator {

    // Buffer indices for complex buffers (WFM needs many buffers for stereo processing)
    private static final int BUF_STEREO_MIXED = 8;
    private static final int BUF_STEREO_MIXED_OUT = 9;

    // Buffer indices for real buffers
    private static final int BUF_DEMOD = 8;
    private static final int BUF_MONO = 9;
    private static final int BUF_STEREO_DIFF = 10;
    private static final int BUF_STEREO_DIFF_FILTERED = 11;
    private static final int BUF_LEFT = 12;
    private static final int BUF_RIGHT = 13;
    private static final int BUF_LEFT_DEEMPH = 14;
    private static final int BUF_RIGHT_DEEMPH = 15;

    // DSP components
    private MemorySegment lpFilter;
    private MemorySegment freqDem;
    private MemorySegment deemphFilterL;
    private MemorySegment deemphFilterR;
    private MemorySegment monoFilter;
    private MemorySegment pilotBpFilter;
    private MemorySegment stereoNco;
    private MemorySegment stereoLpFilter;
    private MemorySegment resamplerL;
    private MemorySegment resamplerR;

    // Additional output sample holder for second resampler
    private MemorySegment numOutputSamplesR;

    // Processing parameters
    private float resampleRatio;
    private double intermediateRate;

    // Pilot tone detection
    private float pilotPhase = 0.0f;
    private float pilotFreq;
    private boolean stereoDetected = false;
    private float stereoBlend = 0.0f;

    // De-emphasis time constant (50us for Europe, 75us for US/Japan)
    private float deemphasisTau = 50.0f;

    // FM deviation for broadcast FM (75 kHz)
    private static final float MAX_DEVIATION = 75000.0f;
    private static final float PILOT_FREQ = 19000.0f;
    private static final float STEREO_FREQ = 38000.0f;

    public WFMStereoDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.WFM, inputSampleRate, outputSampleRate);
    }

    @Override
    public void initialize() {
        cleanup();

        intermediateRate = Math.min(inputSampleRate, 250000);

        // Calculate normalized cutoff frequency for channel filter
        float cutoffNormalized = (float) (bandwidth / 2.0 / inputSampleRate);
        cutoffNormalized = Math.min(cutoffNormalized, 0.45f);

        // Channel filter
        lpFilter = LiquidDsp.firfilt_crcf_create_kaiser(65, cutoffNormalized, 60.0f, 0.0f);

        // FM demodulator
        float kf = MAX_DEVIATION / (float) inputSampleRate;
        freqDem = LiquidDsp.freqdem_create(kf);

        // De-emphasis filters for L and R
        float deemphFc = (float) (1.0 / (2.0 * Math.PI * deemphasisTau * 1e-6));
        float deemphNormalized = deemphFc / (float) inputSampleRate;
        deemphNormalized = Math.min(Math.max(deemphNormalized, 0.001f), 0.45f);
        deemphFilterL = LiquidDsp.iirfilt_rrrf_create_lowpass(2, deemphNormalized);
        deemphFilterR = LiquidDsp.iirfilt_rrrf_create_lowpass(2, deemphNormalized);

        // Mono (L+R) extraction filter - 15 kHz low-pass
        float monoNormalized = (float) (15000.0 / inputSampleRate);
        monoNormalized = Math.min(monoNormalized, 0.45f);
        monoFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, monoNormalized, 60.0f, 0.0f);

        // Pilot tone bandpass filter
        float pilotNormalized = (float) (500.0 / inputSampleRate);
        pilotBpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(129, pilotNormalized, 60.0f, 0.0f);

        // NCO for stereo subcarrier (38 kHz)
        stereoNco = LiquidDsp.nco_crcf_create(0);
        pilotFreq = (float) (2.0 * Math.PI * STEREO_FREQ / inputSampleRate);
        LiquidDsp.nco_crcf_set_frequency(stereoNco, pilotFreq);

        // Stereo difference low-pass filter
        float stereoLpNormalized = (float) (15000.0 / inputSampleRate);
        stereoLpNormalized = Math.min(stereoLpNormalized, 0.45f);
        stereoLpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, stereoLpNormalized, 60.0f, 0.0f);

        // Resamplers to output rate
        resampleRatio = getResampleRatio();
        resamplerL = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);
        resamplerR = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);

        // Allocate second output sample holder
        numOutputSamplesR = arena.allocate(ValueLayout.JAVA_INT);

        initialized = true;
    }

    @Override
    public void reset() {
        if (lpFilter != null) LiquidDsp.firfilt_crcf_reset(lpFilter);
        if (freqDem != null) LiquidDsp.freqdem_reset(freqDem);
        if (deemphFilterL != null) LiquidDsp.iirfilt_rrrf_reset(deemphFilterL);
        if (deemphFilterR != null) LiquidDsp.iirfilt_rrrf_reset(deemphFilterR);
        if (monoFilter != null) LiquidDsp.firfilt_rrrf_reset(monoFilter);
        if (pilotBpFilter != null) LiquidDsp.firfilt_rrrf_reset(pilotBpFilter);
        if (stereoNco != null) LiquidDsp.nco_crcf_reset(stereoNco);
        if (stereoLpFilter != null) LiquidDsp.firfilt_rrrf_reset(stereoLpFilter);
        if (resamplerL != null) LiquidDsp.msresamp_rrrf_reset(resamplerL);
        if (resamplerR != null) LiquidDsp.msresamp_rrrf_reset(resamplerR);
        pilotPhase = 0.0f;
        stereoDetected = false;
        stereoBlend = 0.0f;
    }

    @Override
    public int demodulateInto(MemorySegment iqSamples, int numSamples, float[] output) {
        if (!initialized) {
            initialize();
        }

        // Get complex buffers from pool
        MemorySegment filteredBuffer = getComplexBuffer(BUF_FILTERED, numSamples);
        MemorySegment stereoMixedBuffer = getComplexBuffer(BUF_STEREO_MIXED, numSamples);
        MemorySegment stereoMixedOutput = getComplexBuffer(BUF_STEREO_MIXED_OUT, numSamples);

        // Get real buffers from pool
        MemorySegment demodBuffer = getRealBuffer(BUF_DEMOD, numSamples);
        MemorySegment monoBuffer = getRealBuffer(BUF_MONO, numSamples);
        MemorySegment stereoDiffBuffer = getRealBuffer(BUF_STEREO_DIFF, numSamples);
        MemorySegment stereoDiffFiltered = getRealBuffer(BUF_STEREO_DIFF_FILTERED, numSamples);
        MemorySegment leftBuffer = getRealBuffer(BUF_LEFT, numSamples);
        MemorySegment rightBuffer = getRealBuffer(BUF_RIGHT, numSamples);
        MemorySegment leftDeemph = getRealBuffer(BUF_LEFT_DEEMPH, numSamples);
        MemorySegment rightDeemph = getRealBuffer(BUF_RIGHT_DEEMPH, numSamples);

        int maxResampledSize = getMaxResampledSize(numSamples);
        MemorySegment leftResampledBuffer = getRealBuffer(BUF_RESAMPLED, maxResampledSize);
        MemorySegment rightResampledBuffer = getRealBuffer(BUF_AUDIO_FILTERED, maxResampledSize);

        // Step 1: Low-pass filter
        LiquidDsp.firfilt_crcf_execute_block(lpFilter, iqSamples, numSamples, filteredBuffer);

        // Step 2: FM demodulation
        LiquidDsp.freqdem_demodulate_block(freqDem, filteredBuffer, numSamples, demodBuffer);

        // Step 3: Extract mono (L+R) signal
        LiquidDsp.firfilt_rrrf_execute_block(monoFilter, demodBuffer, numSamples, monoBuffer);

        // Step 4: Detect pilot
        detectPilot(demodBuffer, numSamples);

        // Step 5: Extract L-R by mixing with 38 kHz and low-pass filtering
        for (int i = 0; i < numSamples; i++) {
            float sample = demodBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            stereoMixedBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2, sample);
            stereoMixedBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1, 0.0f);
        }

        LiquidDsp.nco_crcf_mix_block_down(stereoNco, stereoMixedBuffer, stereoMixedOutput, numSamples);

        for (int i = 0; i < numSamples; i++) {
            float real = stereoMixedOutput.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2);
            stereoDiffBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, real * 2.0f);
        }

        LiquidDsp.firfilt_rrrf_execute_block(stereoLpFilter, stereoDiffBuffer, numSamples, stereoDiffFiltered);

        // Step 6: Stereo matrix
        for (int i = 0; i < numSamples; i++) {
            float mono = monoBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            float diff = stereoDiffFiltered.getAtIndex(ValueLayout.JAVA_FLOAT, i);

            float left = mono + stereoBlend * diff;
            float right = mono - stereoBlend * diff;

            leftBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, left);
            rightBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, right);
        }

        // Step 7: De-emphasis
        LiquidDsp.iirfilt_rrrf_execute_block(deemphFilterL, leftBuffer, numSamples, leftDeemph);
        LiquidDsp.iirfilt_rrrf_execute_block(deemphFilterR, rightBuffer, numSamples, rightDeemph);

        // Step 8: Resample to output rate
        LiquidDsp.msresamp_rrrf_execute(resamplerL, leftDeemph, numSamples,
                leftResampledBuffer, numOutputSamples);
        LiquidDsp.msresamp_rrrf_execute(resamplerR, rightDeemph, numSamples,
                rightResampledBuffer, numOutputSamplesR);

        int outputCountL = numOutputSamples.get(ValueLayout.JAVA_INT, 0);
        int outputCountR = numOutputSamplesR.get(ValueLayout.JAVA_INT, 0);
        int outputCount = Math.min(outputCountL, outputCountR);

        // Interleave L and R for stereo output
        for (int i = 0; i < outputCount; i++) {
            output[i * 2] = leftResampledBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            output[i * 2 + 1] = rightResampledBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
        }

        // Apply gain
        applyGain(output, outputCount * 2);

        return outputCount * 2; // Return total samples (stereo interleaved)
    }

    /**
     * Detect pilot tone and update stereo blend factor.
     */
    private void detectPilot(MemorySegment demodSamples, int numSamples) {
        double pilotEnergy = 0.0;
        double totalEnergy = 0.0;

        float omega = (float) (2.0 * Math.PI * PILOT_FREQ / inputSampleRate);

        for (int i = 0; i < numSamples; i++) {
            float sample = demodSamples.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            totalEnergy += sample * sample;

            float sinVal = (float) Math.sin(pilotPhase);
            pilotEnergy += sample * sinVal;

            pilotPhase += omega;
            if (pilotPhase > 2.0 * Math.PI) {
                pilotPhase -= 2.0 * Math.PI;
            }
        }

        double pilotStrength = Math.abs(pilotEnergy) / Math.sqrt(totalEnergy + 1e-10);

        if (pilotStrength > 0.02) {
            stereoDetected = true;
            stereoBlend = 0.99f * stereoBlend + 0.01f * 1.0f;
        } else if (pilotStrength < 0.01) {
            stereoDetected = false;
            stereoBlend = 0.99f * stereoBlend;
        }

        stereoBlend = Math.clamp(stereoBlend, 0.0f, 1.0f);
    }

    @Override
    protected void onBandwidthChanged() {
        initialize();
    }

    public boolean isStereoDetected() {
        return stereoDetected;
    }

    public float getStereoBlend() {
        return stereoBlend;
    }

    public void setDeemphasisTau(float tau) {
        if (this.deemphasisTau != tau) {
            this.deemphasisTau = tau;
            if (initialized) {
                initialize();
            }
        }
    }

    public float getDeemphasisTau() {
        return deemphasisTau;
    }

    public void setForceMono(boolean forceMono) {
        if (forceMono) {
            stereoBlend = 0.0f;
        }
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
        if (deemphFilterL != null) {
            LiquidDsp.iirfilt_rrrf_destroy(deemphFilterL);
            deemphFilterL = null;
        }
        if (deemphFilterR != null) {
            LiquidDsp.iirfilt_rrrf_destroy(deemphFilterR);
            deemphFilterR = null;
        }
        if (monoFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(monoFilter);
            monoFilter = null;
        }
        if (pilotBpFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(pilotBpFilter);
            pilotBpFilter = null;
        }
        if (stereoNco != null) {
            LiquidDsp.nco_crcf_destroy(stereoNco);
            stereoNco = null;
        }
        if (stereoLpFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(stereoLpFilter);
            stereoLpFilter = null;
        }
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
    public void close() {
        cleanup();
        super.close();
    }
}

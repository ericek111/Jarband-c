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
 */
public class WFMStereoDemodulator extends Demodulator {

    // FM demodulation
    private MemorySegment lpFilter;
    private MemorySegment freqDem;
    private MemorySegment deemphFilterL;
    private MemorySegment deemphFilterR;

    // Stereo processing
    private MemorySegment monoFilter;        // L+R extraction (15 kHz LPF)
    private MemorySegment pilotBpFilter;     // 19 kHz pilot bandpass (real-valued FIR)
    private MemorySegment stereoNco;         // NCO at 38 kHz for L-R extraction
    private MemorySegment stereoLpFilter;    // L-R low-pass after mixing

    // Resamplers
    private MemorySegment resamplerL;
    private MemorySegment resamplerR;

    // Intermediate buffers
    private MemorySegment filteredBuffer;
    private MemorySegment demodBuffer;
    private MemorySegment monoBuffer;
    private MemorySegment pilotBuffer;
    private MemorySegment stereoMixedBuffer;
    private MemorySegment stereoDiffBuffer;
    private MemorySegment stereoMixedOutput;
    private MemorySegment stereoDiffFiltered;
    private MemorySegment leftBuffer;
    private MemorySegment rightBuffer;
    private MemorySegment leftDeemph;
    private MemorySegment rightDeemph;
    private MemorySegment leftResampledBuffer;
    private MemorySegment rightResampledBuffer;
    private MemorySegment numOutputSamplesL;
    private MemorySegment numOutputSamplesR;

    // Processing parameters
    private int bufferSize;
    private float resampleRatio;

    // Intermediate sample rate (after initial decimation)
    private double intermediateRate;

    // Pilot tone detection
    private float pilotPhase = 0.0f;
    private float pilotFreq;
    private boolean stereoDetected = false;
    private float stereoBlend = 0.0f; // 0 = mono, 1 = full stereo

    // De-emphasis time constant (50us for Europe, 75us for US/Japan)
    private float deemphasisTau = 50.0f;

    // FM deviation for broadcast FM (75 kHz)
    private static final float MAX_DEVIATION = 75000.0f;

    // Pilot and stereo frequencies
    private static final float PILOT_FREQ = 19000.0f;
    private static final float STEREO_FREQ = 38000.0f;

    public WFMStereoDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.WFM, inputSampleRate, outputSampleRate);
    }

    @Override
    public void initialize() {
        cleanup();

        // For WFM, we typically work at an intermediate rate of ~200 kHz
        // to preserve the stereo subcarrier while reducing processing load
        intermediateRate = Math.min(inputSampleRate, 250000);

        // Calculate normalized cutoff frequency for channel filter
        float cutoffNormalized = (float) (bandwidth / 2.0 / inputSampleRate);
        cutoffNormalized = Math.min(cutoffNormalized, 0.45f);

        // Channel filter
        int filterLen = 65;
        lpFilter = LiquidDsp.firfilt_crcf_create_kaiser(filterLen, cutoffNormalized, 60.0f, 0.0f);

        // FM demodulator
        float kf = MAX_DEVIATION / (float) inputSampleRate;
        freqDem = LiquidDsp.freqdem_create(kf);

        // De-emphasis filters for L and R (applied after stereo decoding)
        float deemphFc = (float) (1.0 / (2.0 * Math.PI * deemphasisTau * 1e-6));
        float deemphNormalized = deemphFc / (float) inputSampleRate;
        deemphNormalized = Math.min(Math.max(deemphNormalized, 0.001f), 0.45f);
        deemphFilterL = LiquidDsp.iirfilt_rrrf_create_lowpass(2, deemphNormalized);
        deemphFilterR = LiquidDsp.iirfilt_rrrf_create_lowpass(2, deemphNormalized);

        // Mono (L+R) extraction filter - 15 kHz low-pass
        float monoNormalized = (float) (15000.0 / inputSampleRate);
        monoNormalized = Math.min(monoNormalized, 0.45f);
        monoFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, monoNormalized, 60.0f, 0.0f);

        // Pilot tone bandpass filter (narrow around 19 kHz)
        // We'll use a FIR filter centered at 19 kHz with narrow bandwidth
        float pilotNormalized = (float) (500.0 / inputSampleRate); // ~1 kHz bandwidth
        pilotBpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(129, pilotNormalized, 60.0f, 0.0f);

        // NCO for stereo subcarrier (38 kHz)
        stereoNco = LiquidDsp.nco_crcf_create(0);
        pilotFreq = (float) (2.0 * Math.PI * STEREO_FREQ / inputSampleRate);
        LiquidDsp.nco_crcf_set_frequency(stereoNco, pilotFreq);

        // Stereo difference (L-R) low-pass filter after mixing
        float stereoLpNormalized = (float) (15000.0 / inputSampleRate);
        stereoLpNormalized = Math.min(stereoLpNormalized, 0.45f);
        stereoLpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, stereoLpNormalized, 60.0f, 0.0f);

        // Resamplers to output rate
        resampleRatio = (float) (outputSampleRate / inputSampleRate);
        resamplerL = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);
        resamplerR = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);

        // Allocate buffers
        bufferSize = 8192;
        allocateBuffers();

        initialized = true;
    }

    private void allocateBuffers() {
        filteredBuffer = allocateComplexBuffer(bufferSize);
        demodBuffer = allocateRealBuffer(bufferSize);
        monoBuffer = allocateRealBuffer(bufferSize);
        pilotBuffer = allocateRealBuffer(bufferSize);
        stereoMixedBuffer = allocateComplexBuffer(bufferSize);
        stereoDiffBuffer = allocateRealBuffer(bufferSize);
        stereoMixedOutput = allocateComplexBuffer(bufferSize);
        stereoDiffFiltered = allocateRealBuffer(bufferSize);
        leftBuffer = allocateRealBuffer(bufferSize);
        rightBuffer = allocateRealBuffer(bufferSize);
        leftDeemph = allocateRealBuffer(bufferSize);
        rightDeemph = allocateRealBuffer(bufferSize);

        int maxResampledSize = (int) (bufferSize * resampleRatio) + 64;
        leftResampledBuffer = allocateRealBuffer(maxResampledSize);
        rightResampledBuffer = allocateRealBuffer(maxResampledSize);
        numOutputSamplesL = allocateUInt();
        numOutputSamplesR = allocateUInt();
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
    public float[] demodulate(MemorySegment iqSamples, int numSamples) {
        if (!initialized) {
            initialize();
        }

        // Ensure buffers are large enough
        if (numSamples > bufferSize) {
            bufferSize = numSamples;
            allocateBuffers();
        }

        // Step 1: Low-pass filter
        LiquidDsp.firfilt_crcf_execute_block(lpFilter, iqSamples, numSamples, filteredBuffer);

        // Step 2: FM demodulation
        LiquidDsp.freqdem_demodulate_block(freqDem, filteredBuffer, numSamples, demodBuffer);

        // Step 3: Extract mono (L+R) signal
        LiquidDsp.firfilt_rrrf_execute_block(monoFilter, demodBuffer, numSamples, monoBuffer);

        // Step 4: Detect pilot tone and extract stereo
        // For simplicity, we'll do a basic stereo extraction without full PLL
        // A proper implementation would use a PLL to lock onto the pilot tone

        // Detect pilot by looking at energy around 19 kHz
        detectPilot(demodBuffer, numSamples);

        // Step 5: Extract L-R by mixing with 38 kHz and low-pass filtering
        // Convert demod signal to complex for NCO mixing
        for (int i = 0; i < numSamples; i++) {
            float sample = demodBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            stereoMixedBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2, sample);
            stereoMixedBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1, 0.0f);
        }

        // Mix with 38 kHz to bring stereo difference to baseband
        LiquidDsp.nco_crcf_mix_block_down(stereoNco, stereoMixedBuffer, stereoMixedOutput, numSamples);

        // Extract real part and low-pass filter
        for (int i = 0; i < numSamples; i++) {
            float real = stereoMixedOutput.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2);
            stereoDiffBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, real * 2.0f); // Scale factor
        }

        LiquidDsp.firfilt_rrrf_execute_block(stereoLpFilter, stereoDiffBuffer, numSamples, stereoDiffFiltered);

        // Step 6: Stereo matrix with smooth blend
        // L = (L+R) + blend * (L-R)
        // R = (L+R) - blend * (L-R)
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
                leftResampledBuffer, numOutputSamplesL);
        LiquidDsp.msresamp_rrrf_execute(resamplerR, rightDeemph, numSamples,
                rightResampledBuffer, numOutputSamplesR);

        int outputCountL = numOutputSamplesL.get(ValueLayout.JAVA_INT, 0);
        int outputCountR = numOutputSamplesR.get(ValueLayout.JAVA_INT, 0);
        int outputCount = Math.min(outputCountL, outputCountR);

        // Interleave L and R for stereo output
        float[] output = new float[outputCount * 2];
        for (int i = 0; i < outputCount; i++) {
            output[i * 2] = leftResampledBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            output[i * 2 + 1] = rightResampledBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
        }

        // Apply gain
        applyGain(output);

        return output;
    }

    /**
     * Detect pilot tone and update stereo blend factor.
     */
    private void detectPilot(MemorySegment demodSamples, int numSamples) {
        // Simple pilot detection: compute energy at 19 kHz using a correlator
        double pilotEnergy = 0.0;
        double totalEnergy = 0.0;

        float omega = (float) (2.0 * Math.PI * PILOT_FREQ / inputSampleRate);

        for (int i = 0; i < numSamples; i++) {
            float sample = demodSamples.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            totalEnergy += sample * sample;

            // Correlate with pilot frequency
            float sinVal = (float) Math.sin(pilotPhase);
            float cosVal = (float) Math.cos(pilotPhase);
            pilotEnergy += sample * sinVal;

            pilotPhase += omega;
            if (pilotPhase > 2.0 * Math.PI) {
                pilotPhase -= 2.0 * Math.PI;
            }
        }

        // Compute pilot strength relative to total signal
        double pilotStrength = Math.abs(pilotEnergy) / Math.sqrt(totalEnergy + 1e-10);

        // Update stereo detection with hysteresis
        if (pilotStrength > 0.02) {
            stereoDetected = true;
            // Smoothly blend towards stereo
            stereoBlend = 0.99f * stereoBlend + 0.01f * 1.0f;
        } else if (pilotStrength < 0.01) {
            stereoDetected = false;
            // Smoothly blend towards mono
            stereoBlend = 0.99f * stereoBlend;
        }

        stereoBlend = Math.clamp(stereoBlend, 0.0f, 1.0f);
    }

    @Override
    protected void onBandwidthChanged() {
        initialize();
    }

    /**
     * Returns true if stereo pilot is detected.
     */
    public boolean isStereoDetected() {
        return stereoDetected;
    }

    /**
     * Get the current stereo blend factor (0 = mono, 1 = full stereo).
     */
    public float getStereoBlend() {
        return stereoBlend;
    }

    /**
     * Set the de-emphasis time constant in microseconds.
     * 50us for Europe/Australia, 75us for Americas/Japan.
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
     * Force mono mode (disable stereo decoding).
     */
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

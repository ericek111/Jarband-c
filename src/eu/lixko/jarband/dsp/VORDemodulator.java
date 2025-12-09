package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * VOR (VHF Omnidirectional Range) demodulator for navigation beacons.
 *
 * VOR Signal Structure:
 * - Frequency range: 108.0-117.95 MHz
 * - Reference signal: 30 Hz AM modulated on a 9960 Hz subcarrier (FM modulated with ±480 Hz deviation)
 * - Variable signal: 30 Hz FM modulated directly on carrier (±480 Hz deviation)
 * - Station identification: 1020 Hz Morse code tone (AM)
 *
 * The phase difference between the reference and variable 30 Hz signals
 * indicates the magnetic bearing FROM the station (radial).
 *
 * Processing chain:
 * 1. FM demodulate the carrier to get composite baseband
 * 2. Extract 30 Hz variable signal (low-pass filter)
 * 3. Bandpass around 9960 Hz to isolate reference subcarrier
 * 4. FM demodulate the 9960 Hz subcarrier to get 30 Hz reference
 * 5. Calculate phase difference between variable and reference
 */
public class VORDemodulator extends Demodulator {

    // VOR signal constants
    private static final float VOR_DEVIATION = 480.0f;         // Hz, FM deviation for both signals
    private static final float SUBCARRIER_FREQ = 9960.0f;      // Hz, reference subcarrier
    private static final float MODULATION_FREQ = 30.0f;        // Hz, both ref and var modulation
    private static final float IDENT_FREQ = 1020.0f;           // Hz, station identification tone

    // FM demodulator for carrier
    private MemorySegment lpFilter;
    private MemorySegment freqDem;

    // Variable phase extraction (30 Hz from baseband)
    private MemorySegment varLpFilter;         // Low-pass to extract 30 Hz variable

    // Reference subcarrier extraction
    private MemorySegment refBpFilterReal;     // Bandpass around 9960 Hz (real filter)
    private MemorySegment refNco;              // NCO at 9960 Hz to mix down
    private MemorySegment refMixedLpFilter;    // Low-pass after mixing
    private MemorySegment refFreqDem;          // FM demodulator for subcarrier

    // Audio extraction (station ident)
    private MemorySegment audioFilter;
    private MemorySegment resampler;

    // Intermediate buffers
    private MemorySegment filteredBuffer;
    private MemorySegment demodBuffer;
    private MemorySegment varFilteredBuffer;
    private MemorySegment refBpBuffer;
    private MemorySegment refComplexBuffer;
    private MemorySegment refMixedBuffer;
    private MemorySegment refMixedLpBuffer;
    private MemorySegment refDemodBuffer;
    private MemorySegment audioBuffer;
    private MemorySegment resampledBuffer;
    private MemorySegment numOutputSamples;

    // Processing parameters
    private int bufferSize;
    private float resampleRatio;
    private int maxResampledSize;

    // Phase measurement state
    private float varPhase = 0.0f;
    private float refPhase = 0.0f;
    private float varOmega;
    private float refOmega;

    // Bearing calculation
    private float currentBearing = 0.0f;
    private float bearingSmoothed = 0.0f;
    private static final float BEARING_SMOOTHING = 0.05f;

    // Signal quality measurement
    private float signalLevel = -100.0f;
    private float varAmplitude = 0.0f;
    private float refAmplitude = 0.0f;
    private static final float LEVEL_SMOOTHING = 0.1f;

    // Listeners for bearing updates
    private final List<Consumer<VORData>> listeners = new CopyOnWriteArrayList<>();

    /**
     * Data class containing VOR measurement results.
     */
    public static class VORData {
        public final float bearing;          // Magnetic bearing FROM station (0-360)
        public final float signalStrength;   // Signal level in dB
        public final float varAmplitude;     // Variable signal amplitude
        public final float refAmplitude;     // Reference signal amplitude
        public final boolean valid;          // True if bearing is reliable

        public VORData(float bearing, float signalStrength, float varAmplitude, float refAmplitude, boolean valid) {
            this.bearing = bearing;
            this.signalStrength = signalStrength;
            this.varAmplitude = varAmplitude;
            this.refAmplitude = refAmplitude;
            this.valid = valid;
        }
    }

    public VORDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.VOR, inputSampleRate, outputSampleRate);
    }

    @Override
    public void initialize() {
        cleanup();

        // Calculate normalized frequencies
        float cutoffNormalized = (float) (bandwidth / 2.0 / inputSampleRate);
        cutoffNormalized = Math.min(cutoffNormalized, 0.45f);

        // Channel filter
        int filterLen = 65;
        lpFilter = LiquidDsp.firfilt_crcf_create_kaiser(filterLen, cutoffNormalized, 60.0f, 0.0f);

        // FM demodulator for carrier
        // VOR uses ±480 Hz deviation for 30 Hz, but wider for composite including 9960 Hz subcarrier
        float kf = 16000.0f / (float) inputSampleRate;  // Allow for full composite signal
        freqDem = LiquidDsp.freqdem_create(kf);

        // Variable phase extraction: narrow low-pass around 30 Hz
        float varCutoff = 60.0f / (float) inputSampleRate;  // 60 Hz to capture 30 Hz with margin
        varCutoff = Math.max(varCutoff, 0.001f);
        varLpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(129, varCutoff, 60.0f, 0.0f);

        // Reference subcarrier extraction: bandpass around 9960 Hz
        // We'll use a low-pass after mixing with 9960 Hz NCO
        float refBpCutoff = 1000.0f / (float) inputSampleRate;  // ±1000 Hz around 9960 Hz
        refBpCutoff = Math.min(Math.max(refBpCutoff, 0.001f), 0.45f);
        refBpFilterReal = LiquidDsp.firfilt_rrrf_create_kaiser(129, refBpCutoff, 60.0f, 0.0f);

        // NCO at 9960 Hz for mixing down the reference subcarrier
        refNco = LiquidDsp.nco_crcf_create(0);
        float refNcoFreq = (float) (2.0 * Math.PI * SUBCARRIER_FREQ / inputSampleRate);
        LiquidDsp.nco_crcf_set_frequency(refNco, refNcoFreq);

        // Low-pass filter after mixing (to get baseband subcarrier)
        float refLpCutoff = 1000.0f / (float) inputSampleRate;
        refLpCutoff = Math.min(Math.max(refLpCutoff, 0.001f), 0.45f);
        refMixedLpFilter = LiquidDsp.firfilt_crcf_create_kaiser(65, refLpCutoff, 60.0f, 0.0f);

        // FM demodulator for the 9960 Hz subcarrier
        float refKf = VOR_DEVIATION / (float) inputSampleRate;
        refFreqDem = LiquidDsp.freqdem_create(refKf);

        // Audio filter for station identification (bandpass around 1020 Hz)
        float audioCutoff = 3000.0f / (float) outputSampleRate;
        audioCutoff = Math.min(audioCutoff, 0.45f);
        audioFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, audioCutoff, 40.0f, 0.0f);

        // Resampler to output rate
        resampleRatio = (float) (outputSampleRate / inputSampleRate);
        resampler = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);

        // Phase tracking
        varOmega = (float) (2.0 * Math.PI * MODULATION_FREQ / inputSampleRate);
        refOmega = (float) (2.0 * Math.PI * MODULATION_FREQ / inputSampleRate);

        // Allocate buffers
        bufferSize = 8192;
        allocateBuffers();

        initialized = true;
    }

    private void allocateBuffers() {
        filteredBuffer = allocateComplexBuffer(bufferSize);
        demodBuffer = allocateRealBuffer(bufferSize);
        varFilteredBuffer = allocateRealBuffer(bufferSize);
        refBpBuffer = allocateRealBuffer(bufferSize);
        refComplexBuffer = allocateComplexBuffer(bufferSize);
        refMixedBuffer = allocateComplexBuffer(bufferSize);
        refMixedLpBuffer = allocateComplexBuffer(bufferSize);
        refDemodBuffer = allocateRealBuffer(bufferSize);
        audioBuffer = allocateRealBuffer(bufferSize);

        maxResampledSize = (int) (bufferSize * resampleRatio) + 64;
        resampledBuffer = allocateRealBuffer(maxResampledSize);
        numOutputSamples = allocateUInt();
    }

    @Override
    public void reset() {
        if (lpFilter != null) LiquidDsp.firfilt_crcf_reset(lpFilter);
        if (freqDem != null) LiquidDsp.freqdem_reset(freqDem);
        if (varLpFilter != null) LiquidDsp.firfilt_rrrf_reset(varLpFilter);
        if (refBpFilterReal != null) LiquidDsp.firfilt_rrrf_reset(refBpFilterReal);
        if (refNco != null) LiquidDsp.nco_crcf_reset(refNco);
        if (refMixedLpFilter != null) LiquidDsp.firfilt_crcf_reset(refMixedLpFilter);
        if (refFreqDem != null) LiquidDsp.freqdem_reset(refFreqDem);
        if (audioFilter != null) LiquidDsp.firfilt_rrrf_reset(audioFilter);
        if (resampler != null) LiquidDsp.msresamp_rrrf_reset(resampler);

        varPhase = 0.0f;
        refPhase = 0.0f;
        currentBearing = 0.0f;
        bearingSmoothed = 0.0f;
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
            allocateBuffers();
        }

        // Step 1: Channel filter
        LiquidDsp.firfilt_crcf_execute_block(lpFilter, iqSamples, numSamples, filteredBuffer);

        // Measure signal level
        updateSignalLevel(filteredBuffer, numSamples);

        // Step 2: FM demodulate to get composite baseband
        LiquidDsp.freqdem_demodulate_block(freqDem, filteredBuffer, numSamples, demodBuffer);

        // Step 3: Extract 30 Hz variable signal
        LiquidDsp.firfilt_rrrf_execute_block(varLpFilter, demodBuffer, numSamples, varFilteredBuffer);

        // Step 4: Extract reference subcarrier (mix with 9960 Hz NCO)
        // Convert demod signal to complex for mixing
        for (int i = 0; i < numSamples; i++) {
            float sample = demodBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            refComplexBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2, sample);
            refComplexBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1, 0.0f);
        }

        // Mix down with 9960 Hz NCO
        LiquidDsp.nco_crcf_mix_block_down(refNco, refComplexBuffer, refMixedBuffer, numSamples);

        // Low-pass filter to isolate baseband subcarrier
        LiquidDsp.firfilt_crcf_execute_block(refMixedLpFilter, refMixedBuffer, numSamples, refMixedLpBuffer);

        // Step 5: FM demodulate the subcarrier to get 30 Hz reference
        LiquidDsp.freqdem_demodulate_block(refFreqDem, refMixedLpBuffer, numSamples, refDemodBuffer);

        // Step 6: Calculate phase difference (bearing)
        calculateBearing(varFilteredBuffer, refDemodBuffer, numSamples);

        // Step 7: Extract audio for station identification
        LiquidDsp.firfilt_rrrf_execute_block(audioFilter, demodBuffer, numSamples, audioBuffer);

        // Step 8: Resample to output rate
        LiquidDsp.msresamp_rrrf_execute(resampler, audioBuffer, numSamples,
                resampledBuffer, numOutputSamples);
        int outputCount = numOutputSamples.get(ValueLayout.JAVA_INT, 0);

        // Copy to output
        float[] output = copyFromSegment(resampledBuffer, outputCount);

        // Apply gain
        applyGain(output);

        // Notify listeners
        notifyListeners();

        return output;
    }

    /**
     * Calculate the bearing from phase difference between variable and reference signals.
     */
    private void calculateBearing(MemorySegment varSamples, MemorySegment refSamples, int numSamples) {
        // Use correlation to find phase difference
        // Both signals are 30 Hz, we compute the phase of each using a simple correlator

        double varSin = 0, varCos = 0;
        double refSin = 0, refCos = 0;
        double varEnergy = 0, refEnergy = 0;

        for (int i = 0; i < numSamples; i++) {
            float varSample = varSamples.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            float refSample = refSamples.getAtIndex(ValueLayout.JAVA_FLOAT, i);

            float sinVal = (float) Math.sin(varPhase);
            float cosVal = (float) Math.cos(varPhase);

            // Correlate variable signal with 30 Hz reference
            varSin += varSample * sinVal;
            varCos += varSample * cosVal;
            varEnergy += varSample * varSample;

            // Correlate reference signal with 30 Hz reference
            refSin += refSample * sinVal;
            refCos += refSample * cosVal;
            refEnergy += refSample * refSample;

            varPhase += varOmega;
            if (varPhase > 2.0 * Math.PI) {
                varPhase -= 2.0 * Math.PI;
            }
        }

        // Calculate amplitudes (for signal quality)
        varAmplitude = LEVEL_SMOOTHING * (float) Math.sqrt(varEnergy / numSamples) +
                       (1.0f - LEVEL_SMOOTHING) * varAmplitude;
        refAmplitude = LEVEL_SMOOTHING * (float) Math.sqrt(refEnergy / numSamples) +
                       (1.0f - LEVEL_SMOOTHING) * refAmplitude;

        // Calculate phase of each signal
        double varPhaseAngle = Math.atan2(varSin, varCos);
        double refPhaseAngle = Math.atan2(refSin, refCos);

        // Phase difference gives bearing
        double phaseDiff = varPhaseAngle - refPhaseAngle;

        // Normalize to 0-360 degrees
        double bearingDeg = Math.toDegrees(phaseDiff);
        if (bearingDeg < 0) bearingDeg += 360.0;
        if (bearingDeg >= 360.0) bearingDeg -= 360.0;

        currentBearing = (float) bearingDeg;

        // Smooth the bearing (handle wraparound)
        float diff = currentBearing - bearingSmoothed;
        if (diff > 180.0f) diff -= 360.0f;
        if (diff < -180.0f) diff += 360.0f;
        bearingSmoothed += BEARING_SMOOTHING * diff;
        if (bearingSmoothed < 0) bearingSmoothed += 360.0f;
        if (bearingSmoothed >= 360.0f) bearingSmoothed -= 360.0f;
    }

    /**
     * Update signal level measurement.
     */
    private void updateSignalLevel(MemorySegment samples, int numSamples) {
        double sumSquares = 0.0;
        for (int i = 0; i < numSamples; i++) {
            float real = samples.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2);
            float imag = samples.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1);
            sumSquares += real * real + imag * imag;
        }
        double rms = Math.sqrt(sumSquares / numSamples);
        float levelDb = (float) (20.0 * Math.log10(rms + 1e-10));

        signalLevel = LEVEL_SMOOTHING * levelDb + (1.0f - LEVEL_SMOOTHING) * signalLevel;
    }

    /**
     * Notify listeners of bearing update.
     */
    private void notifyListeners() {
        if (!listeners.isEmpty()) {
            boolean valid = signalLevel > -60.0f && varAmplitude > 0.001f && refAmplitude > 0.001f;
            VORData data = new VORData(bearingSmoothed, signalLevel, varAmplitude, refAmplitude, valid);
            for (Consumer<VORData> listener : listeners) {
                listener.accept(data);
            }
        }
    }

    /**
     * Add a listener for bearing updates.
     */
    public void addVORListener(Consumer<VORData> listener) {
        listeners.add(listener);
    }

    /**
     * Remove a bearing update listener.
     */
    public void removeVORListener(Consumer<VORData> listener) {
        listeners.remove(listener);
    }

    /**
     * Get the current bearing in degrees (0-360).
     */
    public float getBearing() {
        return bearingSmoothed;
    }

    /**
     * Get the raw (unsmoothed) bearing.
     */
    public float getRawBearing() {
        return currentBearing;
    }

    /**
     * Get the current signal level in dB.
     */
    public float getSignalLevel() {
        return signalLevel;
    }

    /**
     * Get the variable signal amplitude.
     */
    public float getVarAmplitude() {
        return varAmplitude;
    }

    /**
     * Get the reference signal amplitude.
     */
    public float getRefAmplitude() {
        return refAmplitude;
    }

    /**
     * Returns true if the bearing measurement appears valid.
     */
    public boolean isValid() {
        return signalLevel > -60.0f && varAmplitude > 0.001f && refAmplitude > 0.001f;
    }

    @Override
    protected void onBandwidthChanged() {
        initialize();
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
        if (varLpFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(varLpFilter);
            varLpFilter = null;
        }
        if (refBpFilterReal != null) {
            LiquidDsp.firfilt_rrrf_destroy(refBpFilterReal);
            refBpFilterReal = null;
        }
        if (refNco != null) {
            LiquidDsp.nco_crcf_destroy(refNco);
            refNco = null;
        }
        if (refMixedLpFilter != null) {
            LiquidDsp.firfilt_crcf_destroy(refMixedLpFilter);
            refMixedLpFilter = null;
        }
        if (refFreqDem != null) {
            LiquidDsp.freqdem_destroy(refFreqDem);
            refFreqDem = null;
        }
        if (audioFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(audioFilter);
            audioFilter = null;
        }
        if (resampler != null) {
            LiquidDsp.msresamp_rrrf_destroy(resampler);
            resampler = null;
        }
    }

    @Override
    public void close() {
        cleanup();
        listeners.clear();
        super.close();
    }
}

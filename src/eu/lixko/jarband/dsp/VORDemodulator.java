package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import eu.lixko.jarband.fft.LiquidDsp;
import eu.lixko.jarband.fft.Volk;

/**
 * VOR (VHF Omnidirectional Range) demodulator for navigation beacons.
 *
 * VOR Signal Structure (CVOR - Conventional VOR):
 * - Frequency range: 108.0-117.95 MHz
 * - Carrier: AM modulated with composite audio
 * - Composite contains:
 *   - 30 Hz "variable" signal (from rotating antenna pattern)
 *   - 9960 Hz subcarrier, FM modulated ±480 Hz with 30 Hz "reference"
 *   - 1020 Hz station identification tone (Morse code)
 *
 * The phase difference between the reference and variable 30 Hz signals
 * indicates the magnetic bearing FROM the station (radial).
 *
 * Processing chain:
 * 1. AM demodulate (envelope detection) using SIMD magnitude
 * 2. Extract 30 Hz variable signal (low-pass filter)
 * 3. Mix 9960 Hz subcarrier to baseband using SIMD rotator
 * 4. FM demodulate the baseband subcarrier to get 30 Hz reference
 * 5. Goertzel algorithm for efficient 30 Hz phase detection
 */
public class VORDemodulator extends Demodulator {

    // VOR signal constants
    private static final float SUBCARRIER_FREQ = 9960.0f;      // Hz, reference subcarrier
    private static final float SUBCARRIER_DEVIATION = 480.0f;  // Hz, FM deviation of subcarrier
    private static final float MODULATION_FREQ = 30.0f;        // Hz, both ref and var modulation

    // Channel filter (before AM demod)
    private MemorySegment channelFilter;

    // Variable phase extraction (30 Hz from AM baseband)
    private MemorySegment varLpFilter;

    // Reference subcarrier extraction
    private MemorySegment refBpFilter;         // Bandpass around 9960 Hz
    private MemorySegment refSubcarrierFilter; // Low-pass after mixing to baseband
    private MemorySegment refFreqDem;          // FM demodulator for subcarrier

    // Audio processing
    private MemorySegment audioFilter;
    private MemorySegment resampler;

    // Intermediate buffers (native memory for SIMD)
    private MemorySegment filteredBuffer;      // Complex, after channel filter
    private MemorySegment envelopeBuffer;      // Real, AM envelope
    private MemorySegment varFilteredBuffer;   // Real, 30 Hz variable
    private MemorySegment refBpBuffer;         // Real, 9960 Hz isolated
    private MemorySegment refComplexBuffer;    // Complex, for mixing
    private MemorySegment refMixedBuffer;      // Complex, after mixing to baseband
    private MemorySegment refBasebandBuffer;   // Complex, filtered baseband
    private MemorySegment refDemodBuffer;      // Real, FM demodulated reference
    private MemorySegment audioBuffer;         // Real, audio output
    private MemorySegment resampledBuffer;     // Real, resampled audio
    private MemorySegment numOutputSamples;

    // SIMD NCO state for 9960 Hz mixing
    private MemorySegment ncoPhase;            // Current phase (complex)
    private MemorySegment ncoPhaseInc;         // Phase increment (complex)

    // SIMD helper buffers
    private MemorySegment zerosBuffer;         // Buffer of zeros for real→complex conversion
    private MemorySegment magSquaredBuffer;    // For signal level calculation
    private MemorySegment scalarResult;        // Single float for accumulator results

    // Processing parameters
    private int bufferSize;
    private float resampleRatio;
    private int maxResampledSize;

    // Goertzel state for 30 Hz detection
    private GoertzelDetector varGoertzel;
    private GoertzelDetector refGoertzel;

    // Bearing calculation
    private float currentBearing = 0.0f;
    private float bearingSmoothed = 0.0f;
    private static final float BEARING_SMOOTHING = 0.02f;

    // Signal quality
    private float signalLevel = -100.0f;
    private float varAmplitude = 0.0f;
    private float refAmplitude = 0.0f;
    private static final float LEVEL_SMOOTHING = 0.1f;

    // Listeners for bearing updates
    private final List<Consumer<VORData>> listeners = new CopyOnWriteArrayList<>();

    /**
     * Goertzel algorithm for efficient single-frequency detection.
     * Much more efficient than DFT when detecting only one frequency.
     */
    private static class GoertzelDetector {
        private final float coeff;
        private final float omega;
        private float s0, s1, s2;
        private int sampleCount;
        private final int blockSize;

        // Results from last complete block
        private float lastMagnitude;
        private float lastPhase;

        public GoertzelDetector(float targetFreq, float sampleRate, int blockSize) {
            this.blockSize = blockSize;
            this.omega = (float) (2.0 * Math.PI * targetFreq / sampleRate);
            this.coeff = 2.0f * (float) Math.cos(omega);
            reset();
        }

        public void reset() {
            s0 = s1 = s2 = 0;
            sampleCount = 0;
            lastMagnitude = 0;
            lastPhase = 0;
        }

        /**
         * Process samples and return true if a block was completed.
         */
        public boolean process(MemorySegment samples, int numSamples) {
            boolean completed = false;

            for (int i = 0; i < numSamples; i++) {
                float sample = samples.getAtIndex(ValueLayout.JAVA_FLOAT, i);

                s0 = sample + coeff * s1 - s2;
                s2 = s1;
                s1 = s0;
                sampleCount++;

                if (sampleCount >= blockSize) {
                    // Compute result
                    float real = s1 - s2 * (float) Math.cos(omega);
                    float imag = s2 * (float) Math.sin(omega);

                    lastMagnitude = (float) Math.sqrt(real * real + imag * imag) / blockSize;
                    lastPhase = (float) Math.atan2(imag, real);

                    // Reset for next block
                    s0 = s1 = s2 = 0;
                    sampleCount = 0;
                    completed = true;
                }
            }

            return completed;
        }

        public float getMagnitude() { return lastMagnitude; }
        public float getPhase() { return lastPhase; }
    }

    /**
     * Data class containing VOR measurement results.
     */
    public static class VORData {
        public final float bearing;
        public final float signalStrength;
        public final float varAmplitude;
        public final float refAmplitude;
        public final boolean valid;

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

        // Channel filter - isolate VOR signal
        float cutoffNormalized = (float) (bandwidth / 2.0 / inputSampleRate);
        cutoffNormalized = Math.min(cutoffNormalized, 0.45f);
        channelFilter = LiquidDsp.firfilt_crcf_create_kaiser(65, cutoffNormalized, 60.0f, 0.0f);

        // Variable phase extraction: narrow low-pass for 30 Hz
        // Need to pass up to ~35 Hz to capture 30 Hz with some margin
        float varCutoff = 50.0f / (float) inputSampleRate;
        varCutoff = Math.max(varCutoff, 0.0001f);
        varLpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(257, varCutoff, 60.0f, 0.0f);

        // Reference subcarrier: bandpass around 9960 Hz
        // We need ~1 kHz bandwidth to capture the FM sidebands (±480 Hz deviation)
        float refBpCutoff = 1500.0f / (float) inputSampleRate;
        refBpCutoff = Math.min(Math.max(refBpCutoff, 0.001f), 0.45f);
        refBpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(129, refBpCutoff, 60.0f, 0.0f);

        // Low-pass filter for subcarrier baseband (after mixing)
        float refLpCutoff = 1000.0f / (float) inputSampleRate;
        refLpCutoff = Math.min(Math.max(refLpCutoff, 0.001f), 0.45f);
        refSubcarrierFilter = LiquidDsp.firfilt_crcf_create_kaiser(65, refLpCutoff, 60.0f, 0.0f);

        // FM demodulator for reference subcarrier
        float refKf = SUBCARRIER_DEVIATION / (float) inputSampleRate;
        refFreqDem = LiquidDsp.freqdem_create(refKf);

        // Audio filter
        float audioCutoff = 3500.0f / (float) outputSampleRate;
        audioCutoff = Math.min(audioCutoff, 0.45f);
        audioFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, audioCutoff, 40.0f, 0.0f);

        // Resampler
        resampleRatio = (float) (outputSampleRate / inputSampleRate);
        resampler = LiquidDsp.msresamp_rrrf_create(resampleRatio, 60.0f);

        // Initialize SIMD NCO for 9960 Hz
        // Phase increment: e^(j * 2π * f / fs)
        double ncoOmega = 2.0 * Math.PI * SUBCARRIER_FREQ / inputSampleRate;
        ncoPhase = arena.allocate(Float.BYTES * 2);
        ncoPhaseInc = arena.allocate(Float.BYTES * 2);
        ncoPhase.setAtIndex(ValueLayout.JAVA_FLOAT, 0, 1.0f);  // cos(0) = 1
        ncoPhase.setAtIndex(ValueLayout.JAVA_FLOAT, 1, 0.0f);  // sin(0) = 0
        ncoPhaseInc.setAtIndex(ValueLayout.JAVA_FLOAT, 0, (float) Math.cos(ncoOmega));
        ncoPhaseInc.setAtIndex(ValueLayout.JAVA_FLOAT, 1, (float) -Math.sin(ncoOmega)); // Negative for mix-down

        // Goertzel detectors for 30 Hz
        // Block size should be ~1 period of 30 Hz for good resolution
        int goertzelBlockSize = (int) (inputSampleRate / MODULATION_FREQ);
        varGoertzel = new GoertzelDetector(MODULATION_FREQ, (float) inputSampleRate, goertzelBlockSize);
        refGoertzel = new GoertzelDetector(MODULATION_FREQ, (float) inputSampleRate, goertzelBlockSize);

        // Allocate buffers
        bufferSize = 8192;
        allocateBuffers();

        initialized = true;
    }

    private void allocateBuffers() {
        filteredBuffer = allocateComplexBuffer(bufferSize);
        envelopeBuffer = allocateRealBuffer(bufferSize);
        varFilteredBuffer = allocateRealBuffer(bufferSize);
        refBpBuffer = allocateRealBuffer(bufferSize);
        refComplexBuffer = allocateComplexBuffer(bufferSize);
        refMixedBuffer = allocateComplexBuffer(bufferSize);
        refBasebandBuffer = allocateComplexBuffer(bufferSize);
        refDemodBuffer = allocateRealBuffer(bufferSize);
        audioBuffer = allocateRealBuffer(bufferSize);

        // SIMD helper buffers
        zerosBuffer = allocateRealBuffer(bufferSize);
        // Zero-fill the zeros buffer
        for (int i = 0; i < bufferSize; i++) {
            zerosBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, 0.0f);
        }
        magSquaredBuffer = allocateRealBuffer(bufferSize);
        scalarResult = allocateRealBuffer(1);

        maxResampledSize = (int) (bufferSize * resampleRatio) + 64;
        resampledBuffer = allocateRealBuffer(maxResampledSize);
        numOutputSamples = allocateUInt();
    }

    @Override
    public void reset() {
        if (channelFilter != null) LiquidDsp.firfilt_crcf_reset(channelFilter);
        if (varLpFilter != null) LiquidDsp.firfilt_rrrf_reset(varLpFilter);
        if (refBpFilter != null) LiquidDsp.firfilt_rrrf_reset(refBpFilter);
        if (refSubcarrierFilter != null) LiquidDsp.firfilt_crcf_reset(refSubcarrierFilter);
        if (refFreqDem != null) LiquidDsp.freqdem_reset(refFreqDem);
        if (audioFilter != null) LiquidDsp.firfilt_rrrf_reset(audioFilter);
        if (resampler != null) LiquidDsp.msresamp_rrrf_reset(resampler);

        if (varGoertzel != null) varGoertzel.reset();
        if (refGoertzel != null) refGoertzel.reset();

        // Reset NCO phase
        if (ncoPhase != null) {
            ncoPhase.setAtIndex(ValueLayout.JAVA_FLOAT, 0, 1.0f);
            ncoPhase.setAtIndex(ValueLayout.JAVA_FLOAT, 1, 0.0f);
        }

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
        LiquidDsp.firfilt_crcf_execute_block(channelFilter, iqSamples, numSamples, filteredBuffer);

        // Measure signal level using SIMD magnitude squared
        updateSignalLevel(filteredBuffer, numSamples);

        // Step 2: AM demodulation using SIMD magnitude (envelope detection)
        Volk.volk_32fc_magnitude_32f(envelopeBuffer, filteredBuffer, numSamples);

        // Remove DC from envelope (high-pass by subtracting mean)
        removeDC(envelopeBuffer, numSamples);

        // Step 3: Extract 30 Hz variable signal
        LiquidDsp.firfilt_rrrf_execute_block(varLpFilter, envelopeBuffer, numSamples, varFilteredBuffer);

        // Step 4: Extract 9960 Hz subcarrier using bandpass
        // First, we need to shift the spectrum: mix envelope with 9960 Hz to bring subcarrier to baseband
        // Convert envelope to complex using SIMD interleave (real + j*0)
        Volk.volk_32f_x2_interleave_32fc(refComplexBuffer, envelopeBuffer, zerosBuffer, numSamples);

        // Mix with 9960 Hz using SIMD rotator
        Volk.volk_32fc_s32fc_x2_rotator2_32fc(refMixedBuffer, refComplexBuffer, ncoPhaseInc, ncoPhase, numSamples);

        // Low-pass filter the mixed signal to get baseband subcarrier
        LiquidDsp.firfilt_crcf_execute_block(refSubcarrierFilter, refMixedBuffer, numSamples, refBasebandBuffer);

        // Step 5: FM demodulate the subcarrier to get 30 Hz reference
        LiquidDsp.freqdem_demodulate_block(refFreqDem, refBasebandBuffer, numSamples, refDemodBuffer);

        // Step 6: Detect 30 Hz phase using Goertzel
        boolean varComplete = varGoertzel.process(varFilteredBuffer, numSamples);
        boolean refComplete = refGoertzel.process(refDemodBuffer, numSamples);

        if (varComplete && refComplete) {
            calculateBearing();
        }

        // Step 7: Prepare audio output (the AM envelope contains the ident tones)
        LiquidDsp.firfilt_rrrf_execute_block(audioFilter, envelopeBuffer, numSamples, audioBuffer);

        // Resample to output rate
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
     * Remove DC component from signal (in-place) using SIMD.
     */
    private void removeDC(MemorySegment samples, int numSamples) {
        // Calculate sum using SIMD accumulator
        Volk.volk_32f_accumulator_s32f(scalarResult, samples, numSamples);
        float sum = scalarResult.getAtIndex(ValueLayout.JAVA_FLOAT, 0);
        float mean = sum / numSamples;

        // Subtract mean using SIMD (add negative value, in-place)
        Volk.volk_32f_s32f_add_32f(samples, samples, -mean, numSamples);
    }

    /**
     * Calculate bearing from Goertzel phase measurements.
     */
    private void calculateBearing() {
        float varPhase = varGoertzel.getPhase();
        float refPhase = refGoertzel.getPhase();

        varAmplitude = LEVEL_SMOOTHING * varGoertzel.getMagnitude() +
                       (1.0f - LEVEL_SMOOTHING) * varAmplitude;
        refAmplitude = LEVEL_SMOOTHING * refGoertzel.getMagnitude() +
                       (1.0f - LEVEL_SMOOTHING) * refAmplitude;

        // Phase difference gives bearing
        // In VOR, the reference is the "master" and variable phase is relative to it
        float phaseDiff = varPhase - refPhase;

        // Normalize to 0-360 degrees
        float bearingDeg = (float) Math.toDegrees(phaseDiff);
        while (bearingDeg < 0) bearingDeg += 360.0f;
        while (bearingDeg >= 360.0f) bearingDeg -= 360.0f;

        currentBearing = bearingDeg;

        // Smooth bearing with wraparound handling
        float diff = currentBearing - bearingSmoothed;
        if (diff > 180.0f) diff -= 360.0f;
        if (diff < -180.0f) diff += 360.0f;
        bearingSmoothed += BEARING_SMOOTHING * diff;
        if (bearingSmoothed < 0) bearingSmoothed += 360.0f;
        if (bearingSmoothed >= 360.0f) bearingSmoothed -= 360.0f;
    }

    /**
     * Update signal level using SIMD magnitude squared and accumulator.
     */
    private void updateSignalLevel(MemorySegment samples, int numSamples) {
        // Compute magnitude squared using SIMD
        Volk.volk_32fc_magnitude_squared_32f(magSquaredBuffer, samples, numSamples);

        // Sum all magnitude squared values using SIMD
        Volk.volk_32f_accumulator_s32f(scalarResult, magSquaredBuffer, numSamples);
        float sumSquares = scalarResult.getAtIndex(ValueLayout.JAVA_FLOAT, 0);

        // RMS = sqrt(sum_squares / N)
        double rms = Math.sqrt(sumSquares / numSamples);
        float levelDb = (float) (20.0 * Math.log10(rms + 1e-10));

        signalLevel = LEVEL_SMOOTHING * levelDb + (1.0f - LEVEL_SMOOTHING) * signalLevel;
    }

    private void notifyListeners() {
        if (!listeners.isEmpty()) {
            boolean valid = signalLevel > -50.0f && varAmplitude > 0.001f && refAmplitude > 0.001f;
            VORData data = new VORData(bearingSmoothed, signalLevel, varAmplitude, refAmplitude, valid);
            for (Consumer<VORData> listener : listeners) {
                listener.accept(data);
            }
        }
    }

    public void addVORListener(Consumer<VORData> listener) {
        listeners.add(listener);
    }

    public void removeVORListener(Consumer<VORData> listener) {
        listeners.remove(listener);
    }

    public float getBearing() {
        return bearingSmoothed;
    }

    public float getRawBearing() {
        return currentBearing;
    }

    public float getSignalLevel() {
        return signalLevel;
    }

    public float getVarAmplitude() {
        return varAmplitude;
    }

    public float getRefAmplitude() {
        return refAmplitude;
    }

    public boolean isValid() {
        return signalLevel > -50.0f && varAmplitude > 0.001f && refAmplitude > 0.001f;
    }

    @Override
    protected void onBandwidthChanged() {
        initialize();
    }

    private void cleanup() {
        if (channelFilter != null) {
            LiquidDsp.firfilt_crcf_destroy(channelFilter);
            channelFilter = null;
        }
        if (varLpFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(varLpFilter);
            varLpFilter = null;
        }
        if (refBpFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(refBpFilter);
            refBpFilter = null;
        }
        if (refSubcarrierFilter != null) {
            LiquidDsp.firfilt_crcf_destroy(refSubcarrierFilter);
            refSubcarrierFilter = null;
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

        varGoertzel = null;
        refGoertzel = null;
    }

    @Override
    public void close() {
        cleanup();
        listeners.clear();
        super.close();
    }
}

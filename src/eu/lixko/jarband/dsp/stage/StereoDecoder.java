package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.fft.LiquidDsp;
import eu.lixko.jarband.fft.Volk;

/**
 * FM Stereo Multiplex decoder using PLL-based pilot tracking.
 * Based on CubicSDR's approach for better stereo separation and lock.
 *
 * Decodes FM stereo multiplex signal structure:
 * - L+R (mono): 30 Hz - 15 kHz
 * - Pilot tone: 19 kHz
 * - L-R (stereo difference): 23-53 kHz (38 kHz ± 15 kHz)
 *
 * Processing:
 * 1. Hilbert transform (real → analytic signal)
 * 2. IIR lowpass filter for pilot PLL input
 * 3. PLL locks onto 19 kHz pilot for coherent demodulation
 * 4. Double mix-down (2×19 kHz = 38 kHz) extracts L-R
 * 5. Hilbert transform back to real
 * 6. Stereo matrix: L = mono + diff, R = mono - diff
 */
public class StereoDecoder implements AutoCloseable {

    /** Pilot tone frequency */
    private static final double PILOT_FREQ = 19000.0;

    /** Audio bandwidth */
    private static final double AUDIO_BANDWIDTH = 15000.0;

    /** Output gain to normalize levels (FM MPX signal is typically hot) */
    private static final float OUTPUT_GAIN = 0.3f;

    private final Arena arena;
    private final double sampleRate;

    // DSP components
    private MemorySegment monoFilter;        // L+R low-pass
    private MemorySegment hilbertR2C;        // Real to complex Hilbert
    private MemorySegment hilbertC2R;        // Complex to real Hilbert
    private MemorySegment pilotFilter;       // 19 kHz pilot lowpass (IIR)
    private MemorySegment pilotPll;          // PLL NCO locked to pilot
    private MemorySegment stereoLpFilter;    // L-R low-pass after demod

    // Working buffers - single complex samples for per-sample processing
    private MemorySegment x;     // Complex sample from Hilbert
    private MemorySegment v;     // Filtered pilot
    private MemorySegment w;     // NCO output
    private MemorySegment y;     // Mix result
    private MemorySegment realOut;  // Single real sample output

    // Bulk working buffers
    private MemorySegment monoBuffer;
    private MemorySegment stereoDiffBuffer;
    private MemorySegment scaledDiffBuffer;

    // State
    private boolean stereoDetected = false;
    private float stereoBlend = 0.0f;
    private float pilotLevel = 0.0f;

    // Buffer size tracking
    private int currentBufferSize = 0;
    private boolean initialized = false;

    /**
     * Create a stereo decoder.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     */
    public StereoDecoder(Arena arena, double sampleRate) {
        this.arena = arena;
        this.sampleRate = sampleRate;
    }

    /**
     * Initialize the decoder.
     */
    public void initialize() {
        if (initialized) return;

        // Allocate single-sample buffers for per-sample processing
        x = arena.allocate(2 * Float.BYTES);
        v = arena.allocate(2 * Float.BYTES);
        w = arena.allocate(2 * Float.BYTES);
        y = arena.allocate(2 * Float.BYTES);
        realOut = arena.allocate(Float.BYTES);

        // Mono (L+R) low-pass filter - 15 kHz, steep to reject 19 kHz pilot
        float monoNormalized = (float) (AUDIO_BANDWIDTH / sampleRate);
        monoFilter = LiquidDsp.firfilt_rrrf_create_kaiser(255, monoNormalized, 80.0f, 0.0f);

        // Hilbert transforms for real ↔ complex conversion
        hilbertR2C = LiquidDsp.firhilbf_create(5, 60.0f);
        hilbertC2R = LiquidDsp.firhilbf_create(5, 60.0f);

        // Pilot filter (IIR lowpass) - exactly like CubicSDR
        // iirfilt_crcf_create_lowpass(order, fc)
        float pilotFc = (float) (PILOT_FREQ / sampleRate);
        pilotFilter = LiquidDsp.iirfilt_crcf_create_lowpass(4, pilotFc);

        // PLL NCO for pilot tracking - starts at 19 kHz
        pilotPll = LiquidDsp.nco_crcf_create(0);
        float pilotOmega = (float) (2.0 * Math.PI * PILOT_FREQ / sampleRate);
        LiquidDsp.nco_crcf_set_frequency(pilotPll, pilotOmega);
        LiquidDsp.nco_crcf_pll_set_bandwidth(pilotPll, 0.001f);

        // Stereo difference low-pass filter - 15 kHz, steep
        float stereoNormalized = (float) (AUDIO_BANDWIDTH / sampleRate);
        stereoLpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(255, stereoNormalized, 80.0f, 0.0f);

        initialized = true;
    }

    /**
     * Process MPX input and output to separate left and right buffers.
     *
     * @param mpxInput demodulated FM multiplex signal
     * @param numSamples number of input samples
     * @param leftOut output buffer for left channel
     * @param rightOut output buffer for right channel
     * @return number of samples written to each output buffer
     */
    public int process(MemorySegment mpxInput, int numSamples, MemorySegment leftOut, MemorySegment rightOut) {
        if (!initialized) initialize();
        ensureBuffers(numSamples);

        // Extract mono (L+R) with low-pass filter
        LiquidDsp.firfilt_rrrf_execute_block(monoFilter, mpxInput, numSamples, monoBuffer);

        // Process stereo difference with PLL-based pilot tracking (CubicSDR approach)
        float pilotEnergySum = 0.0f;

        for (int i = 0; i < numSamples; i++) {
            float sample = mpxInput.getAtIndex(ValueLayout.JAVA_FLOAT, i);

            // real -> complex (Hilbert transform)
            LiquidDsp.firhilbf_r2c_execute(hilbertR2C, sample, x);

            // 19kHz pilot band-pass (actually lowpass in CubicSDR)
            LiquidDsp.iirfilt_crcf_execute(pilotFilter, x, v);

            // Get NCO output
            LiquidDsp.nco_crcf_cexpf(pilotPll, w);

            // conjf(w)
            float wr = w.getAtIndex(ValueLayout.JAVA_FLOAT, 0);
            float wi = -w.getAtIndex(ValueLayout.JAVA_FLOAT, 1);  // conjugate

            // v * conjf(w)
            float vr = v.getAtIndex(ValueLayout.JAVA_FLOAT, 0);
            float vi = v.getAtIndex(ValueLayout.JAVA_FLOAT, 1);

            float ur = vr * wr - vi * wi;
            float ui = vr * wi + vi * wr;

            // Track pilot energy for stereo detection
            pilotEnergySum += vr * vr + vi * vi;

            // phase_error = cargf(u) = atan2f(u.imag, u.real)
            float phaseError = (float) Math.atan2(ui, ur);

            // step pll
            LiquidDsp.nco_crcf_pll_step(pilotPll, phaseError);
            LiquidDsp.nco_crcf_step(pilotPll);

            // 38khz down-mix (double mix_down like CubicSDR)
            LiquidDsp.nco_crcf_mix_down(pilotPll, x, y);
            LiquidDsp.nco_crcf_mix_down(pilotPll, y, x);

            // complex -> real (Hilbert transform)
            LiquidDsp.firhilbf_c2r_execute(hilbertC2R, x, realOut);

            // Store stereo diff sample
            stereoDiffBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i,
                realOut.getAtIndex(ValueLayout.JAVA_FLOAT, 0));
        }

        // Update pilot detection state
        pilotLevel = pilotEnergySum / numSamples;
        updateStereoBlend();

        // Low-pass filter the stereo difference
        LiquidDsp.firfilt_rrrf_execute_block(stereoLpFilter, stereoDiffBuffer, numSamples, scaledDiffBuffer);

        // Scale mono and diff by output gain to normalize levels
        Volk.volk_32f_s32f_multiply_32f(monoBuffer, monoBuffer, OUTPUT_GAIN, numSamples);
        Volk.volk_32f_s32f_multiply_32f(scaledDiffBuffer, scaledDiffBuffer, OUTPUT_GAIN * stereoBlend, numSamples);

        // Stereo matrix:
        // L = mono + diff
        // R = mono - diff
        Volk.volk_32f_x2_add_32f(leftOut, monoBuffer, scaledDiffBuffer, numSamples);
        Volk.volk_32f_x2_subtract_32f(rightOut, monoBuffer, scaledDiffBuffer, numSamples);

        return numSamples;
    }

    /**
     * Update stereo blend based on pilot detection.
     */
    private void updateStereoBlend() {
        // Threshold for pilot detection
        if (pilotLevel > 0.0001f) {
            stereoDetected = true;
            stereoBlend = Math.min(1.0f, stereoBlend + 0.02f);
        } else {
            stereoDetected = false;
            stereoBlend = Math.max(0.0f, stereoBlend - 0.02f);
        }
    }

    /**
     * Ensure working buffers are allocated.
     */
    private void ensureBuffers(int numSamples) {
        if (numSamples > currentBufferSize) {
            monoBuffer = arena.allocate((long) numSamples * Float.BYTES);
            stereoDiffBuffer = arena.allocate((long) numSamples * Float.BYTES);
            scaledDiffBuffer = arena.allocate((long) numSamples * Float.BYTES);
            currentBufferSize = numSamples;
        }
    }

    /**
     * Reset the decoder state.
     */
    public void reset() {
        if (monoFilter != null) LiquidDsp.firfilt_rrrf_reset(monoFilter);
        if (hilbertR2C != null) LiquidDsp.firhilbf_reset(hilbertR2C);
        if (hilbertC2R != null) LiquidDsp.firhilbf_reset(hilbertC2R);
        if (pilotFilter != null) LiquidDsp.iirfilt_crcf_reset(pilotFilter);
        if (pilotPll != null) LiquidDsp.nco_crcf_reset(pilotPll);
        if (stereoLpFilter != null) LiquidDsp.firfilt_rrrf_reset(stereoLpFilter);
        stereoDetected = false;
        stereoBlend = 0.0f;
        pilotLevel = 0.0f;
    }

    /**
     * Check if stereo is currently detected.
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

    @Override
    public void close() {
        if (monoFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(monoFilter);
            monoFilter = null;
        }
        if (hilbertR2C != null) {
            LiquidDsp.firhilbf_destroy(hilbertR2C);
            hilbertR2C = null;
        }
        if (hilbertC2R != null) {
            LiquidDsp.firhilbf_destroy(hilbertC2R);
            hilbertC2R = null;
        }
        if (pilotFilter != null) {
            LiquidDsp.iirfilt_crcf_destroy(pilotFilter);
            pilotFilter = null;
        }
        if (pilotPll != null) {
            LiquidDsp.nco_crcf_destroy(pilotPll);
            pilotPll = null;
        }
        if (stereoLpFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(stereoLpFilter);
            stereoLpFilter = null;
        }
        initialized = false;
    }
}

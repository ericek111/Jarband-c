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
 * 2. Bandpass filter to extract 19 kHz pilot
 * 3. PLL locks onto pilot for coherent demodulation
 * 4. Double mix-down (2×19 kHz = 38 kHz) extracts L-R
 * 5. Hilbert transform back to real
 * 6. Stereo matrix: L = mono + diff, R = mono - diff
 */
public class StereoDecoder implements AutoCloseable {

    /** Pilot tone frequency */
    private static final double PILOT_FREQ = 19000.0;

    /** Audio bandwidth */
    private static final double AUDIO_BANDWIDTH = 15000.0;

    private final Arena arena;
    private final double sampleRate;

    // DSP components
    private MemorySegment monoFilter;        // L+R low-pass
    private MemorySegment hilbertR2C;        // Real to complex Hilbert
    private MemorySegment hilbertC2R;        // Complex to real Hilbert
    private MemorySegment pilotBpf;          // 19 kHz pilot bandpass (IIR)
    private MemorySegment pilotPll;          // PLL NCO locked to pilot
    private MemorySegment stereoLpFilter;    // L-R low-pass after demod

    // Working buffers - single complex samples for per-sample processing
    private MemorySegment complexSample;     // Complex sample (2 floats)
    private MemorySegment complexSample2;    // Second complex sample
    private MemorySegment complexSample3;    // Third complex sample
    private MemorySegment realSample;        // Single real sample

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
        complexSample = arena.allocate(2 * Float.BYTES);
        complexSample2 = arena.allocate(2 * Float.BYTES);
        complexSample3 = arena.allocate(2 * Float.BYTES);
        realSample = arena.allocate(Float.BYTES);

        // Mono (L+R) low-pass filter - 15 kHz
        float monoNormalized = (float) (AUDIO_BANDWIDTH / sampleRate);
        monoFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, monoNormalized, 60.0f, 0.0f);

        // Hilbert transforms for real ↔ complex conversion
        hilbertR2C = LiquidDsp.firhilbf_create(5, 60.0f);
        hilbertC2R = LiquidDsp.firhilbf_create(5, 60.0f);

        // Pilot bandpass filter (IIR) - narrow band around 19 kHz
        // Using Butterworth bandpass: order 4, centered at 19kHz, bandwidth ~200Hz
        float pilotNormalized = (float) (PILOT_FREQ / sampleRate);
        float pilotBw = (float) (200.0 / sampleRate); // Narrow bandwidth
        pilotBpf = LiquidDsp.iirfilt_crcf_create_prototype(
            0,  // Butterworth
            2,  // Bandpass
            0,  // Second-order sections
            4,  // Order
            pilotBw,           // Bandwidth (fc)
            pilotNormalized,   // Center frequency (f0)
            1.0f,              // Passband ripple (not used for Butterworth)
            40.0f              // Stopband attenuation
        );

        // PLL NCO for pilot tracking - starts at 19 kHz
        pilotPll = LiquidDsp.nco_crcf_create(0);
        float pilotOmega = (float) (2.0 * Math.PI * PILOT_FREQ / sampleRate);
        LiquidDsp.nco_crcf_set_frequency(pilotPll, pilotOmega);
        LiquidDsp.nco_crcf_pll_set_bandwidth(pilotPll, 0.001f); // Tight PLL bandwidth

        // Stereo difference low-pass filter - 15 kHz
        float stereoNormalized = (float) (AUDIO_BANDWIDTH / sampleRate);
        stereoLpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, stereoNormalized, 60.0f, 0.0f);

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

        // Process stereo difference with PLL-based pilot tracking
        float pilotEnergySum = 0.0f;

        for (int i = 0; i < numSamples; i++) {
            float sample = mpxInput.getAtIndex(ValueLayout.JAVA_FLOAT, i);

            // Real → Complex via Hilbert transform
            LiquidDsp.firhilbf_r2c_execute(hilbertR2C, sample, complexSample);

            // Bandpass filter to extract 19 kHz pilot
            LiquidDsp.iirfilt_crcf_execute(pilotBpf, complexSample, complexSample2);

            // Get current PLL output (19 kHz)
            LiquidDsp.nco_crcf_cexpf(pilotPll, complexSample3);

            // Conjugate multiply: u = v * conj(w) for phase error
            float vr = complexSample2.getAtIndex(ValueLayout.JAVA_FLOAT, 0);
            float vi = complexSample2.getAtIndex(ValueLayout.JAVA_FLOAT, 1);
            float wr = complexSample3.getAtIndex(ValueLayout.JAVA_FLOAT, 0);
            float wi = complexSample3.getAtIndex(ValueLayout.JAVA_FLOAT, 1);

            // u = v * conj(w)
            float ur = vr * wr + vi * wi;  // real: vr*wr - vi*(-wi)
            float ui = vi * wr - vr * wi;  // imag: vi*wr + vr*(-wi)

            // Track pilot energy for stereo detection
            pilotEnergySum += vr * vr + vi * vi;

            // Phase error = atan2(ui, ur)
            float phaseError = (float) Math.atan2(ui, ur);

            // Step PLL (updates frequency based on phase error)
            LiquidDsp.nco_crcf_pll_step(pilotPll, phaseError);
            LiquidDsp.nco_crcf_step(pilotPll);

            // For 38 kHz mixing, square the 19 kHz NCO output:
            // e^(i*2*theta) = (e^(i*theta))^2 = (wr + i*wi)^2
            // = (wr^2 - wi^2) + i*(2*wr*wi)
            float w38r = wr * wr - wi * wi;
            float w38i = 2.0f * wr * wi;

            // Mix analytic signal down by 38 kHz: x * conj(w38)
            float xr = complexSample.getAtIndex(ValueLayout.JAVA_FLOAT, 0);
            float xi = complexSample.getAtIndex(ValueLayout.JAVA_FLOAT, 1);
            float yr = xr * w38r + xi * w38i;  // real part of x * conj(w38)
            float yi = xi * w38r - xr * w38i;  // imag part of x * conj(w38)

            // Complex → Real via Hilbert transform
            complexSample2.setAtIndex(ValueLayout.JAVA_FLOAT, 0, yr);
            complexSample2.setAtIndex(ValueLayout.JAVA_FLOAT, 1, yi);
            LiquidDsp.firhilbf_c2r_execute(hilbertC2R, complexSample2, realSample);

            // Store stereo diff sample
            stereoDiffBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i,
                realSample.getAtIndex(ValueLayout.JAVA_FLOAT, 0));
        }

        // Update pilot detection state
        pilotLevel = pilotEnergySum / numSamples;
        updateStereoBlend();

        // Low-pass filter the stereo difference
        LiquidDsp.firfilt_rrrf_execute_block(stereoLpFilter, stereoDiffBuffer, numSamples, scaledDiffBuffer);

        // Scale by stereo blend and factor of 2 (stereo encoding gain)
        Volk.volk_32f_s32f_multiply_32f(scaledDiffBuffer, scaledDiffBuffer, 2.0f * stereoBlend, numSamples);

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
        if (pilotBpf != null) LiquidDsp.iirfilt_crcf_reset(pilotBpf);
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
        if (pilotBpf != null) {
            LiquidDsp.iirfilt_crcf_destroy(pilotBpf);
            pilotBpf = null;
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

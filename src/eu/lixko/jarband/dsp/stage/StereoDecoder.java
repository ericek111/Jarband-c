package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.fft.LiquidDsp;
import eu.lixko.jarband.fft.Volk;

/**
 * FM Stereo Multiplex decoder using VOLK SIMD operations.
 *
 * Decodes FM stereo multiplex signal structure:
 * - L+R (mono): 30 Hz - 15 kHz
 * - Pilot tone: 19 kHz
 * - L-R (stereo difference): 23-53 kHz (38 kHz ± 15 kHz)
 *
 * Outputs to SEPARATE left and right buffers (not interleaved).
 * This allows downstream processing (de-emphasis, resampling) to work
 * on each channel independently without wasteful interleave/deinterleave cycles.
 */
public class StereoDecoder implements AutoCloseable {

    /** Pilot tone frequency */
    private static final double PILOT_FREQ = 19000.0;

    /** Stereo subcarrier frequency (2x pilot) */
    private static final double STEREO_FREQ = 38000.0;

    /** Audio bandwidth */
    private static final double AUDIO_BANDWIDTH = 15000.0;

    private final Arena arena;
    private final double sampleRate;

    // DSP components
    private MemorySegment monoFilter;       // L+R extraction
    private MemorySegment stereoNco;        // 38 kHz oscillator
    private MemorySegment stereoLpFilter;   // L-R extraction

    // Working buffers
    private MemorySegment monoBuffer;
    private MemorySegment stereoDiffBuffer;
    private MemorySegment scaledDiffBuffer;
    private MemorySegment mixedBuffer;      // Complex buffer for NCO mixing

    // Pilot detection state
    private float pilotPhase = 0.0f;
    private boolean stereoDetected = false;
    private float stereoBlend = 0.0f;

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
     * Initialize the decoder. Called automatically on first process.
     */
    public void initialize() {
        if (initialized) return;

        // Mono (L+R) filter - 15 kHz low-pass
        float monoNormalized = (float) (AUDIO_BANDWIDTH / sampleRate);
        monoFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, monoNormalized, 60.0f, 0.0f);

        // NCO for stereo subcarrier
        stereoNco = LiquidDsp.nco_crcf_create(0);
        float stereoFreq = (float) (2.0 * Math.PI * STEREO_FREQ / sampleRate);
        LiquidDsp.nco_crcf_set_frequency(stereoNco, stereoFreq);

        // Stereo difference low-pass filter
        float stereoNormalized = (float) (AUDIO_BANDWIDTH / sampleRate);
        stereoLpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, stereoNormalized, 60.0f, 0.0f);

        initialized = true;
    }

    /**
     * Process MPX input and output to SEPARATE left and right buffers.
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

        // Extract mono (L+R)
        LiquidDsp.firfilt_rrrf_execute_block(monoFilter, mpxInput, numSamples, monoBuffer);

        // Detect pilot tone
        detectPilot(mpxInput, numSamples);

        // Extract stereo difference (L-R) via 38 kHz mixing
        extractStereoDiff(mpxInput, numSamples);

        // Stereo matrix using VOLK SIMD operations:
        // L = mono + blend * diff
        // R = mono - blend * diff

        // Scale diff by stereo blend factor
        Volk.volk_32f_s32f_multiply_32f(scaledDiffBuffer, stereoDiffBuffer, stereoBlend, numSamples);

        // L = mono + scaledDiff (output directly to leftOut)
        Volk.volk_32f_x2_add_32f(leftOut, monoBuffer, scaledDiffBuffer, numSamples);

        // R = mono - scaledDiff (output directly to rightOut)
        Volk.volk_32f_x2_subtract_32f(rightOut, monoBuffer, scaledDiffBuffer, numSamples);

        return numSamples;
    }

    /**
     * Detect pilot tone and update stereo blend.
     */
    private void detectPilot(MemorySegment demodSamples, int numSamples) {
        double pilotEnergy = 0.0;
        double totalEnergy = 0.0;

        float omega = (float) (2.0 * Math.PI * PILOT_FREQ / sampleRate);

        for (int i = 0; i < numSamples; i++) {
            float sample = demodSamples.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            totalEnergy += sample * sample;

            float sinVal = (float) Math.sin(pilotPhase);
            pilotEnergy += sample * sinVal;

            pilotPhase += omega;
            if (pilotPhase > 2.0 * Math.PI) {
                pilotPhase -= (float) (2.0 * Math.PI);
            }
        }

        double pilotStrength = Math.abs(pilotEnergy) / Math.sqrt(totalEnergy + 1e-10);

        // Smooth stereo blend based on pilot detection
        if (pilotStrength > 0.02) {
            stereoDetected = true;
            stereoBlend = 0.99f * stereoBlend + 0.01f;
        } else if (pilotStrength < 0.01) {
            stereoDetected = false;
            stereoBlend = 0.99f * stereoBlend;
        }

        stereoBlend = Math.clamp(stereoBlend, 0.0f, 1.0f);
    }

    /**
     * Extract stereo difference signal by mixing with 38 kHz.
     */
    private void extractStereoDiff(MemorySegment input, int numSamples) {
        // Convert real input to complex (real, 0) - reuse scaledDiffBuffer as zero buffer
        Volk.volk_32f_s32f_multiply_32f(scaledDiffBuffer, scaledDiffBuffer, 0.0f, numSamples);
        Volk.volk_32f_x2_interleave_32fc(mixedBuffer, input, scaledDiffBuffer, numSamples);

        // Mix down with NCO
        LiquidDsp.nco_crcf_mix_block_down(stereoNco, mixedBuffer, mixedBuffer, numSamples);

        // Extract real part using VOLK
        Volk.volk_32fc_deinterleave_real_32f(stereoDiffBuffer, mixedBuffer, numSamples);

        // Scale by 2 (stereo encoding factor) using VOLK
        Volk.volk_32f_s32f_multiply_32f(stereoDiffBuffer, stereoDiffBuffer, 2.0f, numSamples);

        // Low-pass filter the stereo difference
        LiquidDsp.firfilt_rrrf_execute_block(stereoLpFilter, stereoDiffBuffer, numSamples, stereoDiffBuffer);
    }

    /**
     * Ensure working buffers are allocated.
     */
    private void ensureBuffers(int numSamples) {
        if (numSamples > currentBufferSize) {
            monoBuffer = arena.allocate((long) numSamples * Float.BYTES);
            stereoDiffBuffer = arena.allocate((long) numSamples * Float.BYTES);
            scaledDiffBuffer = arena.allocate((long) numSamples * Float.BYTES);
            mixedBuffer = arena.allocate((long) numSamples * Float.BYTES * 2); // Complex
            currentBufferSize = numSamples;
        }
    }

    /**
     * Reset the decoder state.
     */
    public void reset() {
        if (monoFilter != null) LiquidDsp.firfilt_rrrf_reset(monoFilter);
        if (stereoNco != null) LiquidDsp.nco_crcf_reset(stereoNco);
        if (stereoLpFilter != null) LiquidDsp.firfilt_rrrf_reset(stereoLpFilter);
        pilotPhase = 0.0f;
        stereoDetected = false;
        stereoBlend = 0.0f;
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
        if (stereoNco != null) {
            LiquidDsp.nco_crcf_destroy(stereoNco);
            stereoNco = null;
        }
        if (stereoLpFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(stereoLpFilter);
            stereoLpFilter = null;
        }
        initialized = false;
    }
}

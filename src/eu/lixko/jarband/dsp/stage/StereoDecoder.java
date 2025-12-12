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
 * Outputs interleaved stereo samples (L, R, L, R, ...).
 * When no pilot is detected, outputs mono duplicated to both channels.
 */
public class StereoDecoder extends AbstractDspStage implements RealToRealStage {

    /** Pilot tone frequency */
    private static final double PILOT_FREQ = 19000.0;

    /** Stereo subcarrier frequency (2x pilot) */
    private static final double STEREO_FREQ = 38000.0;

    /** Audio bandwidth */
    private static final double AUDIO_BANDWIDTH = 15000.0;

    // DSP components
    private MemorySegment monoFilter;       // L+R extraction
    private MemorySegment stereoNco;        // 38 kHz oscillator
    private MemorySegment stereoLpFilter;   // L-R extraction

    // Working buffers
    private MemorySegment monoBuffer;
    private MemorySegment stereoDiffBuffer;
    private MemorySegment scaledDiffBuffer; // diff * blend for VOLK operations
    private MemorySegment leftBuffer;
    private MemorySegment rightBuffer;
    private MemorySegment mixedBuffer;

    // Pilot detection state
    private float pilotPhase = 0.0f;
    private boolean stereoDetected = false;
    private float stereoBlend = 0.0f;

    // Buffer size tracking
    private int currentBufferSize = 0;

    /**
     * Create a stereo decoder.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     */
    public StereoDecoder(Arena arena, double sampleRate) {
        super(arena, sampleRate);
    }

    @Override
    protected void initialize() {
        // Mono (L+R) filter - 15 kHz low-pass
        float monoNormalized = normalizedCutoff(AUDIO_BANDWIDTH);
        monoFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, monoNormalized, 60.0f, 0.0f);

        // NCO for stereo subcarrier
        stereoNco = LiquidDsp.nco_crcf_create(0);
        float stereoFreq = angularFrequency(STEREO_FREQ);
        LiquidDsp.nco_crcf_set_frequency(stereoNco, stereoFreq);

        // Stereo difference low-pass filter
        float stereoNormalized = normalizedCutoff(AUDIO_BANDWIDTH);
        stereoLpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, stereoNormalized, 60.0f, 0.0f);

        initialized = true;
    }

    @Override
    protected void cleanup() {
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
    }

    @Override
    public void reset() {
        if (monoFilter != null) LiquidDsp.firfilt_rrrf_reset(monoFilter);
        if (stereoNco != null) LiquidDsp.nco_crcf_reset(stereoNco);
        if (stereoLpFilter != null) LiquidDsp.firfilt_rrrf_reset(stereoLpFilter);
        pilotPhase = 0.0f;
        stereoDetected = false;
        stereoBlend = 0.0f;
    }

    @Override
    public boolean changesSize() {
        return true; // Output is 2x input (stereo)
    }

    @Override
    public int estimateOutputSize(int inputSamples) {
        return inputSamples * 2; // Stereo output
    }

    @Override
    public int process(MemorySegment input, int numSamples, MemorySegment output) {
        ensureInitialized();
        ensureBuffers(numSamples);

        // Extract mono (L+R)
        LiquidDsp.firfilt_rrrf_execute_block(monoFilter, input, numSamples, monoBuffer);

        // Detect pilot tone
        detectPilot(input, numSamples);

        // Extract stereo difference (L-R) via 38 kHz mixing
        extractStereoDiff(input, numSamples);

        // Stereo matrix using VOLK SIMD operations:
        // L = mono + blend * diff
        // R = mono - blend * diff

        // Scale diff by stereo blend factor
        Volk.volk_32f_s32f_multiply_32f(scaledDiffBuffer, stereoDiffBuffer, stereoBlend, numSamples);

        // L = mono + scaledDiff
        Volk.volk_32f_x2_add_32f(leftBuffer, monoBuffer, scaledDiffBuffer, numSamples);

        // R = mono - scaledDiff
        Volk.volk_32f_x2_subtract_32f(rightBuffer, monoBuffer, scaledDiffBuffer, numSamples);

        // Interleave L and R to stereo output using VOLK
        Volk.volk_32f_x2_interleave_32fc(output, leftBuffer, rightBuffer, numSamples);

        return numSamples * 2; // Stereo samples
    }

    /**
     * Detect pilot tone and update stereo blend.
     */
    private void detectPilot(MemorySegment demodSamples, int numSamples) {
        double pilotEnergy = 0.0;
        double totalEnergy = 0.0;

        float omega = angularFrequency(PILOT_FREQ);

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
        // Convert real input to complex (real, 0) using VOLK interleave with zeros
        // We reuse rightBuffer temporarily as a zero buffer
        // First fill rightBuffer with zeros, then interleave input with it
        Volk.volk_32f_s32f_multiply_32f(rightBuffer, rightBuffer, 0.0f, numSamples);
        Volk.volk_32f_x2_interleave_32fc(mixedBuffer, input, rightBuffer, numSamples);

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
            leftBuffer = arena.allocate((long) numSamples * Float.BYTES);
            rightBuffer = arena.allocate((long) numSamples * Float.BYTES);
            mixedBuffer = arena.allocate((long) numSamples * Float.BYTES * 2); // Complex
            currentBufferSize = numSamples;
        }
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
}

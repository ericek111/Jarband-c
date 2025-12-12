package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * FM Stereo Multiplex decoder.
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

        // Stereo matrix and interleave output
        for (int i = 0; i < numSamples; i++) {
            float mono = monoBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            float diff = stereoDiffBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i);

            float left = mono + stereoBlend * diff;
            float right = mono - stereoBlend * diff;

            output.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2, left);
            output.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1, right);
        }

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
        // Mix with 38 kHz - convert real to complex, mix down, take real
        for (int i = 0; i < numSamples; i++) {
            float sample = input.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            // Store as complex (real, 0)
            mixedBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2, sample);
            mixedBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1, 0.0f);
        }

        // Mix down with NCO
        LiquidDsp.nco_crcf_mix_block_down(stereoNco, mixedBuffer, mixedBuffer, numSamples);

        // Extract real part and scale by 2 (stereo encoding factor)
        for (int i = 0; i < numSamples; i++) {
            float real = mixedBuffer.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2);
            stereoDiffBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, real * 2.0f);
        }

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

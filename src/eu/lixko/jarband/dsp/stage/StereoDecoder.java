package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.dsp.RealSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;
import eu.lixko.jarband.fft.Volk;

/**
 * FM Stereo Multiplex decoder using block-based SIMD operations.
 *
 * Decodes FM stereo multiplex signal structure:
 * - L+R (mono): 30 Hz - 15 kHz
 * - Pilot tone: 19 kHz
 * - L-R (stereo difference): 23-53 kHz (38 kHz ± 15 kHz)
 *
 * Processing (all block-based for performance):
 * 1. Low-pass filter to extract mono (L+R)
 * 2. NCO block mix at 38 kHz to shift stereo subcarrier to baseband
 * 3. Low-pass filter to extract stereo diff (L-R)
 * 4. Stereo matrix: L = mono + diff, R = mono - diff
 */
public class StereoDecoder implements AutoCloseable {

    /** Pilot tone frequency */
    private static final double PILOT_FREQ = 19000.0;

    /** Stereo subcarrier frequency */
    private static final double STEREO_FREQ = 38000.0;

    /** Audio bandwidth */
    private static final double AUDIO_BANDWIDTH = 15000.0;

    /** Output gain to normalize levels */
    private static final float OUTPUT_GAIN = 0.3f;

    private final Arena arena;
    private final double sampleRate;

    // DSP components
    private MemorySegment monoFilter;        // L+R low-pass (real)
    private MemorySegment stereoNco;         // 38 kHz NCO for mixing
    private MemorySegment stereoLpFilter;    // L-R low-pass (real)

    // Working buffers
    private MemorySegment monoBuffer;
    private MemorySegment complexBuffer;     // For NCO mixing (interleaved I/Q)
    private MemorySegment zeroBuffer;        // Zeros for real->complex conversion
    private MemorySegment mixedBuffer;       // After NCO mix
    private MemorySegment stereoDiffBuffer;
    private MemorySegment scaledDiffBuffer;

    // Pilot detection
    private MemorySegment pilotFilter;       // Bandpass around 19 kHz
    private MemorySegment pilotBuffer;
    private MemorySegment energyResult;
    private boolean stereoDetected = false;
    private float stereoBlend = 0.0f;

    // Buffer size tracking
    private int currentBufferSize = 0;
    private boolean initialized = false;

    public StereoDecoder(Arena arena, double sampleRate) {
        this.arena = arena;
        this.sampleRate = sampleRate;
    }

    public void initialize() {
        if (initialized) return;

        // Mono (L+R) low-pass filter - 15 kHz
        float monoNormalized = (float) (AUDIO_BANDWIDTH / sampleRate);
        monoFilter = LiquidDsp.firfilt_rrrf_create_kaiser(127, monoNormalized, 60.0f, 0.0f);

        // NCO for 38 kHz stereo subcarrier
        stereoNco = LiquidDsp.nco_crcf_create(0);
        float stereoOmega = (float) (2.0 * Math.PI * STEREO_FREQ / sampleRate);
        LiquidDsp.nco_crcf_set_frequency(stereoNco, stereoOmega);

        // Stereo difference low-pass filter - 15 kHz
        float stereoNormalized = (float) (AUDIO_BANDWIDTH / sampleRate);
        stereoLpFilter = LiquidDsp.firfilt_rrrf_create_kaiser(127, stereoNormalized, 60.0f, 0.0f);

        // Pilot detection filter - bandpass around 19 kHz
        float pilotNormalized = (float) (PILOT_FREQ / sampleRate);
        pilotFilter = LiquidDsp.firfilt_rrrf_create_kaiser(65, pilotNormalized, 40.0f, 0.0f);

        initialized = true;
    }

    /**
     * Process MPX input to separate left and right audio channels.
     *
     * @param mpxInput the multiplex input block
     * @param leftOut output block for left channel (sampleCount will be set)
     * @param rightOut output block for right channel (sampleCount will be set)
     */
    public void process(RealSampleBlock mpxInput, RealSampleBlock leftOut, RealSampleBlock rightOut) {
        if (!initialized) initialize();
        int numSamples = mpxInput.sampleCount();
        ensureBuffers(numSamples);

        MemorySegment mpxStorage = mpxInput.storage();

        // Step 1: Extract mono (L+R) with low-pass filter
        LiquidDsp.firfilt_rrrf_execute_block(monoFilter, mpxStorage, numSamples, monoBuffer);

        // Step 2: Detect pilot for stereo blend
        detectPilot(mpxStorage, numSamples);

        // Step 3: Convert real MPX to complex for NCO mixing (real, 0)
        Volk.volk_32f_x2_interleave_32fc(complexBuffer, mpxStorage, zeroBuffer, numSamples);

        // Step 4: Mix down by 38 kHz using block NCO operation
        LiquidDsp.nco_crcf_mix_block_down(stereoNco, complexBuffer, mixedBuffer, numSamples);

        // Step 5: Extract real part (the L-R signal is now at baseband)
        Volk.volk_32fc_deinterleave_real_32f(stereoDiffBuffer, mixedBuffer, numSamples);

        // Step 6: Low-pass filter the stereo difference
        LiquidDsp.firfilt_rrrf_execute_block(stereoLpFilter, stereoDiffBuffer, numSamples, scaledDiffBuffer);

        // Step 7: Scale by 2 (DSB-SC demod) and output gain
        float diffGain = 2.0f * OUTPUT_GAIN * stereoBlend;
        Volk.volk_32f_s32f_multiply_32f(scaledDiffBuffer, scaledDiffBuffer, diffGain, numSamples);
        Volk.volk_32f_s32f_multiply_32f(monoBuffer, monoBuffer, OUTPUT_GAIN, numSamples);

        // Step 8: Stereo matrix
        // L = mono + diff
        // R = mono - diff
        Volk.volk_32f_x2_add_32f(leftOut.storage(), monoBuffer, scaledDiffBuffer, numSamples);
        Volk.volk_32f_x2_subtract_32f(rightOut.storage(), monoBuffer, scaledDiffBuffer, numSamples);

        leftOut.setSampleCount(numSamples);
        rightOut.setSampleCount(numSamples);
    }

    private void detectPilot(MemorySegment mpxInput, int numSamples) {
        // Filter around 19 kHz
        LiquidDsp.firfilt_rrrf_execute_block(pilotFilter, mpxInput, numSamples, pilotBuffer);

        // Compute pilot energy using dot product (sum of squares)
        Volk.volk_32f_x2_dot_prod_32f(energyResult, pilotBuffer, pilotBuffer, numSamples);
        float pilotEnergy = energyResult.get(ValueLayout.JAVA_FLOAT, 0) / numSamples;

        // Update stereo blend based on pilot presence
        if (pilotEnergy > 0.00001f) {
            stereoDetected = true;
            stereoBlend = Math.min(1.0f, stereoBlend + 0.05f);
        } else {
            stereoDetected = false;
            stereoBlend = Math.max(0.0f, stereoBlend - 0.05f);
        }
    }

    private void ensureBuffers(int numSamples) {
        if (numSamples > currentBufferSize) {
            monoBuffer = arena.allocate((long) numSamples * Float.BYTES);
            complexBuffer = arena.allocate((long) numSamples * 2 * Float.BYTES);
            zeroBuffer = arena.allocate((long) numSamples * Float.BYTES);
            mixedBuffer = arena.allocate((long) numSamples * 2 * Float.BYTES);
            stereoDiffBuffer = arena.allocate((long) numSamples * Float.BYTES);
            scaledDiffBuffer = arena.allocate((long) numSamples * Float.BYTES);
            pilotBuffer = arena.allocate((long) numSamples * Float.BYTES);
            energyResult = arena.allocate(Float.BYTES);

            // Zero out the zero buffer
            for (int i = 0; i < numSamples; i++) {
                zeroBuffer.setAtIndex(ValueLayout.JAVA_FLOAT, i, 0.0f);
            }
            currentBufferSize = numSamples;
        }
    }

    public void reset() {
        if (monoFilter != null) LiquidDsp.firfilt_rrrf_reset(monoFilter);
        if (stereoNco != null) LiquidDsp.nco_crcf_reset(stereoNco);
        if (stereoLpFilter != null) LiquidDsp.firfilt_rrrf_reset(stereoLpFilter);
        if (pilotFilter != null) LiquidDsp.firfilt_rrrf_reset(pilotFilter);
        stereoDetected = false;
        stereoBlend = 0.0f;
    }

    public boolean isStereoDetected() {
        return stereoDetected;
    }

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
        if (pilotFilter != null) {
            LiquidDsp.firfilt_rrrf_destroy(pilotFilter);
            pilotFilter = null;
        }
        initialized = false;
    }
}

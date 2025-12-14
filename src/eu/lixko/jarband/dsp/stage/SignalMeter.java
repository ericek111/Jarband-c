package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.dsp.ComplexSampleBlock;
import eu.lixko.jarband.fft.Volk;

/**
 * Signal level meter for complex (I/Q) signals using VOLK SIMD operations.
 * Measures RMS power and reports level in dB.
 * This is a pass-through stage that doesn't modify the signal.
 */
public class SignalMeter extends AbstractDspStage implements ComplexToComplexStage {

    /** Current signal level in dB */
    private float levelDb = -100.0f;

    /** Smoothing attack coefficient */
    private float attack;

    /** Smoothing decay coefficient */
    private float decay;

    /** Working buffer for magnitude squared values */
    private MemorySegment magSquaredBuffer;

    /** Buffer for accumulator result */
    private MemorySegment sumResult;

    private int currentBufferSize = 0;

    /**
     * Create a signal meter.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param attack attack coefficient (0.0-1.0, higher = faster)
     * @param decay decay coefficient (0.0-1.0, higher = faster)
     */
    public SignalMeter(Arena arena, double sampleRate, float attack, float decay) {
        super(arena, sampleRate);
        this.attack = attack;
        this.decay = decay;
        this.sumResult = arena.allocate(ValueLayout.JAVA_FLOAT);
        initialized = true;
    }

    /**
     * Create with default smoothing (attack=0.1, decay=0.01).
     */
    public SignalMeter(Arena arena, double sampleRate) {
        this(arena, sampleRate, 0.1f, 0.01f);
    }

    @Override
    protected void initialize() {
        initialized = true;
    }

    @Override
    protected void cleanup() {
        // Nothing to clean up - arena manages memory
    }

    @Override
    public void reset() {
        levelDb = -100.0f;
    }

    @Override
    public void process(ComplexSampleBlock input, ComplexSampleBlock output) {
        int numSamples = input.sampleCount();
        ensureBuffers(numSamples);

        // Use VOLK to compute magnitude squared for all samples
        Volk.volk_32fc_magnitude_squared_32f(magSquaredBuffer, input.storage(), numSamples);

        // Use VOLK to sum all magnitude squared values
        Volk.volk_32f_accumulator_s32f(sumResult, magSquaredBuffer, numSamples);
        float sumSquares = sumResult.get(ValueLayout.JAVA_FLOAT, 0);

        // Compute RMS and dB level
        double rms = Math.sqrt(sumSquares / numSamples);
        float newLevelDb = (float) (20.0 * Math.log10(rms + 1e-10));

        // Smooth the measurement
        float alpha = (newLevelDb > levelDb) ? attack : decay;
        levelDb = alpha * newLevelDb + (1.0f - alpha) * levelDb;

        // Pass-through: copy input to output
        MemorySegment.copy(input.storage(), 0, output.storage(), 0, (long) numSamples * ComplexSampleBlock.BYTES_PER_SAMPLE);

        output.setSampleCount(numSamples);
    }

    private void ensureBuffers(int numSamples) {
        if (numSamples > currentBufferSize) {
            magSquaredBuffer = arena.allocate((long) numSamples * Float.BYTES);
            currentBufferSize = numSamples;
        }
    }

    /**
     * Get the current signal level in dB.
     */
    public float getLevelDb() {
        return levelDb;
    }

    /**
     * Set the smoothing coefficients.
     */
    public void setSmoothing(float attack, float decay) {
        this.attack = attack;
        this.decay = decay;
    }
}

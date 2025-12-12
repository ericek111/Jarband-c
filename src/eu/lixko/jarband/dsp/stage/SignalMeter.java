package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Signal level meter for complex (I/Q) signals.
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
        // Nothing to clean up
    }

    @Override
    public void reset() {
        levelDb = -100.0f;
    }

    @Override
    public int process(MemorySegment input, int numSamples, MemorySegment output) {
        // Measure RMS power
        double sumSquares = 0.0;
        for (int i = 0; i < numSamples; i++) {
            float real = input.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2);
            float imag = input.getAtIndex(ValueLayout.JAVA_FLOAT, i * 2 + 1);
            sumSquares += real * real + imag * imag;
        }
        double rms = Math.sqrt(sumSquares / numSamples);
        float newLevelDb = (float) (20.0 * Math.log10(rms + 1e-10));

        // Smooth the measurement
        float alpha = (newLevelDb > levelDb) ? attack : decay;
        levelDb = alpha * newLevelDb + (1.0f - alpha) * levelDb;

        // Pass-through: copy input to output
        MemorySegment.copy(input, 0, output, 0, (long) numSamples * Float.BYTES * 2);

        return numSamples;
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

package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Abstract base class for DSP stages providing common functionality.
 *
 * Features:
 * - Shared arena for native memory allocations
 * - Helper methods for buffer management
 * - Common normalized frequency calculations
 */
public abstract class AbstractDspStage implements DspStage {

    /** Memory arena for native allocations (shared, managed by pipeline) */
    protected final Arena arena;

    /** Current sample rate in Hz */
    protected double sampleRate;

    /** Whether the stage has been initialized */
    protected boolean initialized = false;

    /**
     * Create a new stage with the given arena and sample rate.
     *
     * @param arena memory arena for native allocations
     * @param sampleRate sample rate in Hz
     */
    protected AbstractDspStage(Arena arena, double sampleRate) {
        this.arena = arena;
        this.sampleRate = sampleRate;
    }

    /**
     * Get the current sample rate.
     */
    public double getSampleRate() {
        return sampleRate;
    }

    /**
     * Set the sample rate. May require reinitialization.
     *
     * @param sampleRate new sample rate in Hz
     */
    public void setSampleRate(double sampleRate) {
        if (this.sampleRate != sampleRate) {
            this.sampleRate = sampleRate;
            if (initialized) {
                reinitialize();
            }
        }
    }

    /**
     * Initialize or reinitialize the stage with current parameters.
     * Called automatically on first process() if not already initialized.
     */
    protected abstract void initialize();

    /**
     * Reinitialize the stage after a parameter change.
     * Default implementation calls cleanup() then initialize().
     */
    protected void reinitialize() {
        cleanup();
        initialize();
    }

    /**
     * Clean up native resources before reinitialization or close.
     */
    protected abstract void cleanup();

    /**
     * Calculate normalized cutoff frequency, clamped to valid range.
     *
     * @param frequencyHz cutoff frequency in Hz
     * @return normalized frequency (0 to 0.45)
     */
    protected float normalizedCutoff(double frequencyHz) {
        float normalized = (float) (frequencyHz / sampleRate);
        return Math.min(Math.max(normalized, 0.001f), 0.45f);
    }

    /**
     * Calculate angular frequency in radians per sample.
     *
     * @param frequencyHz frequency in Hz
     * @return radians per sample
     */
    protected float angularFrequency(double frequencyHz) {
        return (float) (2.0 * Math.PI * frequencyHz / sampleRate);
    }

    /**
     * Ensure the stage is initialized before processing.
     */
    protected void ensureInitialized() {
        if (!initialized) {
            initialize();
        }
    }

    @Override
    public void reset() {
        // Default: do nothing. Subclasses override as needed.
    }

    @Override
    public void close() {
        cleanup();
        initialized = false;
    }
}

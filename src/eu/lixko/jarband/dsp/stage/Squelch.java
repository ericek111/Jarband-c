package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.dsp.RealSampleBlock;

/**
 * Squelch gate for muting audio when signal is weak.
 * Works on real (audio) signals and uses a signal level from an external source.
 */
public class Squelch extends AbstractDspStage implements RealToRealStage {

    /** Squelch threshold in dB */
    private float thresholdDb;

    /** Current signal level (set externally) */
    private float signalLevelDb = -100.0f;

    /** Whether squelch is currently open */
    private boolean open = false;

    /** Hysteresis in dB to prevent chattering */
    private float hysteresis;

    /**
     * Create a squelch gate.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param thresholdDb squelch threshold in dB
     * @param hysteresis hysteresis in dB (typically 2-5 dB)
     */
    public Squelch(Arena arena, double sampleRate, float thresholdDb, float hysteresis) {
        super(arena, sampleRate);
        this.thresholdDb = thresholdDb;
        this.hysteresis = hysteresis;
        initialized = true;
    }

    /**
     * Create with default settings (-100 dB threshold, 3 dB hysteresis).
     */
    public Squelch(Arena arena, double sampleRate) {
        this(arena, sampleRate, -100.0f, 3.0f);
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
        signalLevelDb = -100.0f;
        open = false;
    }

    @Override
    public void process(RealSampleBlock input, RealSampleBlock output) {
        int numSamples = input.sampleCount();

        // Update squelch state with hysteresis
        if (open) {
            // Close only when signal drops below threshold - hysteresis
            if (signalLevelDb < thresholdDb - hysteresis) {
                open = false;
            }
        } else {
            // Open when signal rises above threshold
            if (signalLevelDb > thresholdDb) {
                open = true;
            }
        }

        MemorySegment outStorage = output.storage();
        if (open) {
            // Pass through
            MemorySegment.copy(input.storage(), 0, outStorage, 0, (long) numSamples * RealSampleBlock.BYTES_PER_SAMPLE);
        } else {
            // Mute
            for (int i = 0; i < numSamples; i++) {
                outStorage.setAtIndex(ValueLayout.JAVA_FLOAT, i, 0.0f);
            }
        }

        output.setSampleCount(numSamples);
    }

    /**
     * Update the signal level. Call this before process() with the measured level.
     */
    public void setSignalLevel(float levelDb) {
        this.signalLevelDb = levelDb;
    }

    /**
     * Get the current signal level.
     */
    public float getSignalLevel() {
        return signalLevelDb;
    }

    /**
     * Set the squelch threshold.
     */
    public void setThreshold(float thresholdDb) {
        this.thresholdDb = thresholdDb;
    }

    /**
     * Get the squelch threshold in dB.
     */
    public float getThreshold() {
        return thresholdDb;
    }

    /**
     * Check if squelch is currently open.
     */
    public boolean isOpen() {
        return open;
    }

    /**
     * Force the squelch state.
     */
    public void setOpen(boolean open) {
        this.open = open;
    }
}

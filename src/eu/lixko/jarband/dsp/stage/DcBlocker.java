package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * DC blocking filter for removing DC offset from audio signals.
 * Uses a simple single-pole IIR high-pass filter.
 */
public class DcBlocker extends AbstractDspStage implements RealToRealStage {

    /** Filter coefficient (higher = more aggressive DC removal, slower response) */
    private float alpha;

    /** Filter state */
    private float state = 0.0f;

    /**
     * Create a DC blocker.
     *
     * @param arena memory arena
     * @param sampleRate sample rate in Hz
     * @param alpha filter coefficient (0.99-0.999 typical)
     */
    public DcBlocker(Arena arena, double sampleRate, float alpha) {
        super(arena, sampleRate);
        this.alpha = alpha;
        initialized = true;
    }

    /**
     * Create with default alpha (0.995).
     */
    public DcBlocker(Arena arena, double sampleRate) {
        this(arena, sampleRate, 0.995f);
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
        state = 0.0f;
    }

    @Override
    public int process(MemorySegment input, int numSamples, MemorySegment output) {
        for (int i = 0; i < numSamples; i++) {
            float in = input.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            float out = in - state;
            state = alpha * state + (1.0f - alpha) * in;
            output.setAtIndex(ValueLayout.JAVA_FLOAT, i, out);
        }
        return numSamples;
    }

    /**
     * Set the filter coefficient.
     */
    public void setAlpha(float alpha) {
        this.alpha = alpha;
    }
}

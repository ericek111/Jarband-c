package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.dsp.RealSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Multi-stage arbitrary rate resampler for real (audio) signals.
 * Converts sample rate by an arbitrary ratio.
 */
public class Resampler extends AbstractDspStage implements RealToRealStage {

    /** Resample ratio (output/input) */
    private float ratio;

    /** Stop-band attenuation in dB */
    private float stopbandDb;

    /** Native resampler handle */
    private MemorySegment resampler;

    /** Output sample count holder */
    private MemorySegment numOutputSamples;

    /**
     * Create a resampler.
     *
     * @param arena memory arena
     * @param inputSampleRate input sample rate in Hz
     * @param outputSampleRate output sample rate in Hz
     * @param stopbandDb stop-band attenuation in dB
     */
    public Resampler(Arena arena, double inputSampleRate, double outputSampleRate, float stopbandDb) {
        super(arena, inputSampleRate);
        this.ratio = (float) (outputSampleRate / inputSampleRate);
        this.stopbandDb = stopbandDb;
    }

    /**
     * Create with default stop-band (40 dB).
     */
    public Resampler(Arena arena, double inputSampleRate, double outputSampleRate) {
        this(arena, inputSampleRate, outputSampleRate, 40.0f);
    }

    @Override
    protected void initialize() {
        resampler = LiquidDsp.msresamp_rrrf_create(ratio, stopbandDb);
        numOutputSamples = arena.allocate(ValueLayout.JAVA_INT);
        initialized = true;
    }

    @Override
    protected void cleanup() {
        if (resampler != null) {
            LiquidDsp.msresamp_rrrf_destroy(resampler);
            resampler = null;
        }
    }

    @Override
    public void reset() {
        if (resampler != null) {
            LiquidDsp.msresamp_rrrf_reset(resampler);
        }
    }

    @Override
    public boolean changesSize() {
        return true;
    }

    @Override
    public int estimateOutputSize(int inputSamples) {
        return (int) (inputSamples * ratio) + 64;
    }

    @Override
    public void process(RealSampleBlock input, RealSampleBlock output) {
        ensureInitialized();
        int numSamples = input.sampleCount();
        LiquidDsp.msresamp_rrrf_execute(resampler, input.storage(), numSamples, output.storage(), numOutputSamples);
        output.setSampleCount(numOutputSamples.get(ValueLayout.JAVA_INT, 0));
    }

    /**
     * Get the resample ratio.
     */
    public float getRatio() {
        return ratio;
    }

    /**
     * Set new sample rates.
     */
    public void setRates(double inputSampleRate, double outputSampleRate) {
        float newRatio = (float) (outputSampleRate / inputSampleRate);
        if (this.ratio != newRatio) {
            this.sampleRate = inputSampleRate;
            this.ratio = newRatio;
            if (initialized) {
                reinitialize();
            }
        }
    }
}

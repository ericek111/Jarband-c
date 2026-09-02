package eu.lixko.jarband.dsp.vdl2;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jarband.capture.NativeSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;

/**
 * One {@code msresamp} of the whole SDR stream down to a narrow window, with an NCO ahead of it.
 *
 * <p>This was the receiver's front end for both VDL2 and ACARS until the 25 kHz raster bank
 * replaced it: the bank produces every channel of both modes in one pass, for less than this
 * resample alone costs. Nothing in the running receiver decodes from a window any more.
 *
 * <p>What still needs one is anything defined on a span of spectrum rather than on a channel: the
 * raw-I/Q TCP stream that feeds stock dumpvdl2 the same air Jarband hears, and the offline replay
 * harnesses, which reconstruct the old window arms from a full-band capture so that a front-end
 * change can still be measured against what it replaced. The class is mode-neutral despite its
 * name.
 */
public final class Vdl2WidebandResampler implements AutoCloseable {
    private static final float RESAMPLER_STOPBAND_ATTENUATION = 80.0f;

    /** Midpoint of the default VDL2 channel list, so the window's NCO offsets stay small. */
    public static final int DEFAULT_CENTER_HZ = 136_825_000;
    /** The VDL2 channels span 300 kHz, so 420 kHz (4 x the 105 kHz demod rate) covers them. */
    public static final int DEFAULT_SAMPLE_RATE_HZ = 420_000;

    private final double inputRateHz;
    private final int outputRateHz;
    private final double inputCenterFrequencyHz;
    private final double outputCenterFrequencyHz;
    private final boolean offsetTuning;
    private final Arena arena = Arena.ofShared();
    private final MemorySegment nco;
    private final MemorySegment resampler;
    private final MemorySegment outputCount;
    private MemorySegment nativeInput;
    private MemorySegment input;
    private MemorySegment output;
    private int inputCapacity;
    private int outputCapacity;

    public Vdl2WidebandResampler(double inputRateHz, int outputRateHz,
                                 double inputCenterFrequencyHz, double outputCenterFrequencyHz) {
        this.inputRateHz = inputRateHz;
        this.outputRateHz = outputRateHz;
        this.inputCenterFrequencyHz = inputCenterFrequencyHz;
        this.outputCenterFrequencyHz = outputCenterFrequencyHz;
        this.offsetTuning = Math.round(inputCenterFrequencyHz) != Math.round(outputCenterFrequencyHz);
        this.nco = LiquidDsp.nco_crcf_create(0);
        LiquidDsp.nco_crcf_set_frequency(nco,
                (float) (2.0 * Math.PI * (inputCenterFrequencyHz - outputCenterFrequencyHz) / inputRateHz));
        this.resampler = LiquidDsp.msresamp_crcf_create(
                (float) (outputRateHz / inputRateHz),
                RESAMPLER_STOPBAND_ATTENUATION);
        this.outputCount = arena.allocate(ValueLayout.JAVA_INT);
    }

    public Result process(NativeSampleBlock block) {
        int inputSamples = block.availableSampleCount();
        ensureCapacity(inputSamples);
        if (offsetTuning) {
            nativeInput.asSlice(0, (long) inputSamples * 2L * Float.BYTES)
                    .copyFrom(block.samples().asSlice(0, (long) inputSamples * 2L * Float.BYTES));
            int mixRc = LiquidDsp.nco_crcf_mix_block_up(nco, nativeInput, input, inputSamples);
            if (mixRc != 0) {
                throw new IllegalStateException("nco_crcf_mix_block_up failed: " + mixRc);
            }
        } else {
            input.asSlice(0, (long) inputSamples * 2L * Float.BYTES)
                    .copyFrom(block.samples().asSlice(0, (long) inputSamples * 2L * Float.BYTES));
        }
        int rc = LiquidDsp.msresamp_crcf_execute(
                resampler, input, inputSamples, output, outputCount);
        if (rc != 0) {
            throw new IllegalStateException("msresamp_crcf_execute failed: " + rc);
        }
        int produced = outputCount.get(ValueLayout.JAVA_INT, 0);
        long blockStartNanos = block.capturedNanos()
                - Math.round(inputSamples / inputRateHz * 1_000_000_000.0);
        return new Result(output, produced, blockStartNanos);
    }

    public double inputCenterFrequencyHz() {
        return inputCenterFrequencyHz;
    }

    public double outputCenterFrequencyHz() {
        return outputCenterFrequencyHz;
    }

    public int outputRateHz() {
        return outputRateHz;
    }

    private void ensureCapacity(int inputSamples) {
        if (inputSamples > inputCapacity) {
            nativeInput = arena.allocate((long) inputSamples * 2L * Float.BYTES, ValueLayout.JAVA_FLOAT.byteAlignment());
            input = arena.allocate((long) inputSamples * 2L * Float.BYTES, ValueLayout.JAVA_FLOAT.byteAlignment());
            inputCapacity = inputSamples;
        }
        int needed = (int) Math.ceil(inputSamples * (outputRateHz / inputRateHz)) + 512;
        if (needed > outputCapacity) {
            output = arena.allocate((long) needed * 2L * Float.BYTES, ValueLayout.JAVA_FLOAT.byteAlignment());
            outputCapacity = needed;
        }
    }

    @Override
    public void close() {
        LiquidDsp.msresamp_crcf_destroy(resampler);
        LiquidDsp.nco_crcf_destroy(nco);
        arena.close();
    }

    public record Result(MemorySegment samples, int sampleCount, long blockStartNanos) {
    }
}

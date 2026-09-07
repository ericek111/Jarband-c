package eu.lixko.jarband.dsp.channelizer;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

import eu.lixko.jarband.capture.NativeSampleBlock;
import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Axis A1 of the 25 kHz raster plan: one full-band polyphase channelizer on a 25 kHz raster,
 * replacing the mode-specific {@code msresamp} window each decoder has today.
 *
 * <p>Every ACARS and VDL2 channel is an exact multiple of 25 kHz, so with the SDR at 133.500005 MHz
 * each lands within 5 Hz of a bin centre and needs no tuning of its own -- which is the point. A
 * window front end pays an NCO over the full 8 Msps to shift its window off the SDR centre and then
 * a rational resample; this pays neither, because the bins are already at absolute frequencies and
 * 8 MHz is an exact 320 x 25 kHz. It also serves every 25 kHz channel in the band at once rather
 * than the handful inside one window.
 *
 * <p>What it does pay is one small rational resample per channel, because 25 kHz is not a multiple
 * of either decoder's rate: VDL2's demodulator wants 42 kHz (x42/25) and ACARS's chain wants 48 kHz
 * ahead of its final decimation (x48/25). Both are cheap -- they run at 25 kHz, not at 8 MHz.
 *
 * <p>The output is per channel, unlike a window, which all channels share. Callers read each
 * channel's stream back with {@link #samples}/{@link #count} after every {@link #process}.
 */
public final class RasterChannelizer implements AutoCloseable {

    /** The raster the whole plan is built on. 8 MHz is an exact 320 of these. */
    public static final int RASTER_HZ = 25_000;
    private static final float STOPBAND_DB = 80.0f;
    /** How far off a bin centre a channel may sit, in bins, before it is a configuration error. */
    private static final double RASTER_TOLERANCE_BINS = 0.02;

    private final int branches;
    private final int[] binIndex;
    private final Arena arena = Arena.ofShared();
    private final MemorySegment analyzer;
    private final MemorySegment frameIn;
    private final MemorySegment frameOut;
    private final MemorySegment[] binBuffer;
    private final MemorySegment[] resampled;
    private final MemorySegment[] resamplers;
    private final MemorySegment resampledCount;
    private final int[] produced;
    private final MemorySegment carry;
    private int carrySamples;
    private final int binCapacity;
    /**
     * liquid's analyzer sums {@code branches} polyphase arms, so a bin comes out {@code branches}
     * times hotter than the same signal does out of a window resample -- 50 dB at 320 branches.
     * Undoing that keeps both front ends on one level scale, which matters because the decoders
     * behind them report absolute signal and noise-floor levels and squelch on them.
     */
    private final float binGain;
    private long blockStartNanos;
    private final long frameBytes;

    /**
     * @param sourceRateHz     SDR sample rate; must be a whole number of {@link #RASTER_HZ} bins
     * @param centerHz         SDR centre frequency
     * @param channelHz        wanted channels, each within a fifth of a bin of a bin centre
     * @param semiLength       prototype half-length {@code m}; axis B of the plan
     * @param outputRateHz     rate each channel is delivered at, {@code 0} for the bare 25 kHz bin
     * @param maxInputSamples  largest block {@link #process} will be given
     */
    public RasterChannelizer(double sourceRateHz, double centerHz, int[] channelHz, int semiLength,
                             int outputRateHz, int maxInputSamples) {
        this(sourceRateHz, centerHz, channelHz, semiLength, uniform(outputRateHz, channelHz.length),
                maxInputSamples);
    }

    /**
     * As above, but with a rate per channel, because one bank serves consumers that want different
     * ones: VDL2 wants 42 kHz (x42/25), ACARS 48 kHz (x48/25), and a 25 kHz voice channel wants the
     * bin itself. The bank is the expensive part and is shared; only the small per-channel resample
     * differs, so there is no reason to run two banks over the same spectrum.
     *
     * @param outputRateHz one rate per channel, {@code 0} for the bare bin
     */
    public RasterChannelizer(double sourceRateHz, double centerHz, int[] channelHz, int semiLength,
                             int[] outputRateHz, int maxInputSamples) {
        if (outputRateHz.length != channelHz.length) {
            throw new IllegalArgumentException("need one output rate per channel");
        }
        double bins = sourceRateHz / RASTER_HZ;
        if (Math.abs(bins - Math.round(bins)) > 1e-9) {
            throw new IllegalArgumentException("sourceRateHz must be a whole number of "
                    + RASTER_HZ + " Hz bins, got " + sourceRateHz);
        }
        this.branches = (int) Math.round(bins);
        this.binIndex = new int[channelHz.length];
        for (int c = 0; c < channelHz.length; c++) {
            double offsetBins = (channelHz[c] - centerHz) / RASTER_HZ;
            long nearest = Math.round(offsetBins);
            if (Math.abs(offsetBins - nearest) > RASTER_TOLERANCE_BINS) {
                throw new IllegalArgumentException(channelHz[c] + " Hz is "
                        + String.format("%.3f", offsetBins - nearest) + " bins off the raster");
            }
            binIndex[c] = Math.floorMod((int) nearest, branches);
        }
        this.binGain = 1.0f / branches;
        boolean anyResampled = false;
        for (int r : outputRateHz) {
            anyResampled |= r > 0;
        }
        this.analyzer = LiquidDsp.firpfbch_crcf_create_kaiser(
                LiquidDsp.LIQUID_ANALYZER, branches, semiLength, STOPBAND_DB);
        this.frameBytes = (long) branches * 2L * Float.BYTES;
        this.frameIn = arena.allocate(frameBytes, ValueLayout.JAVA_FLOAT.byteAlignment());
        this.frameOut = arena.allocate(frameBytes, ValueLayout.JAVA_FLOAT.byteAlignment());
        this.carry = arena.allocate(frameBytes, ValueLayout.JAVA_FLOAT.byteAlignment());
        this.binCapacity = maxInputSamples / branches + 2;
        this.binBuffer = new MemorySegment[channelHz.length];
        this.resampled = new MemorySegment[channelHz.length];
        this.resamplers = anyResampled ? new MemorySegment[channelHz.length] : null;
        this.produced = new int[channelHz.length];
        for (int c = 0; c < channelHz.length; c++) {
            binBuffer[c] = arena.allocate((long) binCapacity * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            if (resamplers == null || outputRateHz[c] <= 0) {
                // The bare bin: the buffer the bank wrote is the output, no copy and no resampler.
                resampled[c] = binBuffer[c];
                continue;
            }
            int outCapacity = (int) ((long) binCapacity * outputRateHz[c] / RASTER_HZ) + 512;
            resampled[c] = arena.allocate((long) outCapacity * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            resamplers[c] = LiquidDsp.msresamp_crcf_create(
                    (float) outputRateHz[c] / RASTER_HZ, STOPBAND_DB);
        }
        this.resampledCount = arena.allocate(ValueLayout.JAVA_INT);
    }

    private static int[] uniform(int rateHz, int channels) {
        int[] rates = new int[channels];
        Arrays.fill(rates, rateHz);
        return rates;
    }

    /** Channelizes one input block. Results are read back with {@link #samples}/{@link #count}. */
    public void process(NativeSampleBlock block) {
        process(block.samples(), block.availableSampleCount(), block.capturedNanos());
    }

    public void process(MemorySegment in, int inputSamples, long capturedNanos) {
        this.blockStartNanos = capturedNanos
                - Math.round(inputSamples / (double) (branches * RASTER_HZ) * 1_000_000_000.0);
        int binCount = 0;
        int consumed = 0;

        // A block that does not divide into whole frames leaves a tail for the next one: the bank
        // has no notion of a partial frame, and dropping the tail would slip the stream.
        if (carrySamples > 0) {
            int need = branches - carrySamples;
            if (inputSamples < need) {
                copy(in, 0, carry, carrySamples, inputSamples);
                carrySamples += inputSamples;
                Arrays.fill(produced, 0);
                return;
            }
            copy(in, 0, carry, carrySamples, need);
            consumed = need;
            carrySamples = 0;
            binCount = analyzeFrame(carry, binCount);
        }
        while (inputSamples - consumed >= branches) {
            MemorySegment frame = in.asSlice((long) consumed * 2L * Float.BYTES, frameBytes);
            if (!frame.isNative()) {
                frameIn.copyFrom(frame);
                frame = frameIn;
            }
            binCount = analyzeFrame(frame, binCount);
            consumed += branches;
        }
        int tail = inputSamples - consumed;
        if (tail > 0) {
            copy(in, consumed, carry, 0, tail);
            carrySamples = tail;
        }

        if (resamplers == null) {
            Arrays.fill(produced, binCount);
            return;
        }
        for (int c = 0; c < binIndex.length; c++) {
            if (resamplers[c] == null) {
                produced[c] = binCount;
                continue;
            }
            int rc = LiquidDsp.msresamp_crcf_execute(resamplers[c], binBuffer[c], binCount,
                    resampled[c], resampledCount);
            if (rc != 0) {
                throw new IllegalStateException("msresamp_crcf_execute failed: " + rc);
            }
            produced[c] = resampledCount.get(ValueLayout.JAVA_INT, 0);
        }
    }

    /** Channel {@code c}'s baseband stream from the last {@link #process}. */
    public MemorySegment samples(int c) {
        return resampled[c];
    }

    public int count(int c) {
        return produced[c];
    }

    public long blockStartNanos() {
        return blockStartNanos;
    }

    public int branches() {
        return branches;
    }

    private int analyzeFrame(MemorySegment frame, int binCount) {
        if (binCount >= binCapacity) {
            throw new IllegalStateException("bin buffer overflow at " + binCount
                    + "; raise maxInputSamples");
        }
        int rc = LiquidDsp.firpfbch_crcf_analyzer_execute(analyzer, frame, frameOut);
        if (rc != 0) {
            throw new IllegalStateException("firpfbch_crcf_analyzer_execute failed: " + rc);
        }
        for (int c = 0; c < binIndex.length; c++) {
            long src = binIndex[c] * 2L;
            binBuffer[c].setAtIndex(ValueLayout.JAVA_FLOAT, binCount * 2L,
                    frameOut.getAtIndex(ValueLayout.JAVA_FLOAT, src) * binGain);
            binBuffer[c].setAtIndex(ValueLayout.JAVA_FLOAT, binCount * 2L + 1,
                    frameOut.getAtIndex(ValueLayout.JAVA_FLOAT, src + 1) * binGain);
        }
        return binCount + 1;
    }

    private static void copy(MemorySegment src, int srcSample, MemorySegment dst, int dstSample,
                             int samples) {
        dst.asSlice((long) dstSample * 2L * Float.BYTES, (long) samples * 2L * Float.BYTES)
                .copyFrom(src.asSlice((long) srcSample * 2L * Float.BYTES,
                        (long) samples * 2L * Float.BYTES));
    }

    @Override
    public void close() {
        LiquidDsp.firpfbch_crcf_destroy(analyzer);
        if (resamplers != null) {
            for (MemorySegment r : resamplers) {
                if (r != null) {
                    LiquidDsp.msresamp_crcf_destroy(r);
                }
            }
        }
        arena.close();
    }
}

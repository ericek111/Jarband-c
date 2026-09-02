package eu.lixko.jarband.dsp.channelizer;

import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Locale;

import eu.lixko.jarband.capture.NativeSampleBlock;

/**
 * The one 25 kHz-raster bank, and everything that reads from it.
 *
 * <p>Axis A1 of the raster plan, wired up. Before this, each mode paid its own {@code msresamp}
 * over the full SDR rate to reach its own window -- VDL2 to 420 kHz, ACARS to 480 kHz -- which is
 * the most expensive stage in the receiver and was being run twice over the same spectrum. Every
 * ACARS and VDL2 channel is an exact multiple of 25 kHz, so one polyphase bank on that raster
 * produces all of them at once, with no wideband NCO at all, and it costs less than one of the
 * windows it replaces.
 *
 * <p>Consumers want different rates and the bank does not care: the expensive part is the bank, and
 * what follows is one small resample per channel running at 25 kHz rather than at 8 MSps. VDL2 asks
 * for 105 kHz (x21/5), ACARS for 48 kHz ahead of its own final decimation (x48/25), and a 25 kHz
 * voice channel asks for the bin itself and pays nothing at all.
 *
 * <p>Channels are laid out VDL2, then ACARS, then voice, so each consumer reads a contiguous run
 * and none of them needs to know the others exist.
 */
public final class RasterFrontEnd implements AutoCloseable {

    /** Prototype half-length. m=8 is the measured pick: it carries VDL2's +/-8.4 kHz flat, and
     *  m=16 costs more while measuring very slightly worse on ACARS. */
    public static final int DEFAULT_SEMI_LENGTH = 8;
    /** What ACARS wants out of the bank, ahead of its own /4 down to acarsdec's 12 kHz. */
    public static final int ACARS_RATE_HZ = 48_000;

    private final RasterChannelizer channelizer;
    private final int vdl2Count;
    private final int acarsCount;
    private final int voiceCount;

    /**
     * @param vdl2Hz   VDL2 channel centres, delivered at {@code vdl2RateHz}
     * @param acarsHz  ACARS channel centres, delivered at {@link #ACARS_RATE_HZ}
     * @param voiceHz  25 kHz voice channel centres, delivered as the bare bin
     */
    public RasterFrontEnd(double sourceRateHz, double centerHz, List<Integer> vdl2Hz,
                          List<Integer> acarsHz, List<Integer> voiceHz, int vdl2RateHz,
                          int semiLength, int maxInputSamples) {
        this.vdl2Count = vdl2Hz.size();
        this.acarsCount = acarsHz.size();
        this.voiceCount = voiceHz.size();
        int[] channelHz = new int[vdl2Count + acarsCount + voiceCount];
        int[] rates = new int[channelHz.length];
        int at = 0;
        for (int i = 0; i < vdl2Count; i++, at++) {
            channelHz[at] = vdl2Hz.get(i);
            rates[at] = vdl2RateHz;
        }
        for (int i = 0; i < acarsCount; i++, at++) {
            channelHz[at] = acarsHz.get(i);
            rates[at] = ACARS_RATE_HZ;
        }
        for (int i = 0; i < voiceCount; i++, at++) {
            channelHz[at] = voiceHz.get(i);
            rates[at] = 0;             // the bare bin is already the channel
        }
        this.channelizer = new RasterChannelizer(sourceRateHz, centerHz, channelHz, semiLength,
                rates, maxInputSamples);
    }

    public void process(NativeSampleBlock block) {
        channelizer.process(block);
    }

    /** For harnesses that synthesise input rather than capturing it. */
    public void process(MemorySegment samples, int sampleCount, long capturedNanos) {
        channelizer.process(samples, sampleCount, capturedNanos);
    }

    public MemorySegment vdl2Samples(int index) {
        return channelizer.samples(index);
    }

    public int vdl2SampleCount(int index) {
        return channelizer.count(index);
    }

    /** An ACARS channel's baseband, at {@link #ACARS_RATE_HZ}. */
    public MemorySegment acarsSamples(int index) {
        return channelizer.samples(vdl2Count + index);
    }

    public int acarsSampleCount(int index) {
        return channelizer.count(vdl2Count + index);
    }

    /** A 25 kHz voice channel's baseband, at {@link RasterChannelizer#RASTER_HZ}. */
    public MemorySegment voiceSamples(int index) {
        return channelizer.samples(vdl2Count + acarsCount + index);
    }

    public int voiceSampleCount(int index) {
        return channelizer.count(vdl2Count + acarsCount + index);
    }

    public long blockStartNanos() {
        return channelizer.blockStartNanos();
    }

    public String describe() {
        return String.format(Locale.ROOT,
                "25 kHz raster front end: %d branches, m=%d, %d VDL2 + %d ACARS + %d voice channels%n",
                channelizer.branches(), DEFAULT_SEMI_LENGTH, vdl2Count, acarsCount, voiceCount);
    }

    @Override
    public void close() {
        channelizer.close();
    }
}

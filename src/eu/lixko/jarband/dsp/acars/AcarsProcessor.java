package eu.lixko.jarband.dsp.acars;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import eu.lixko.jarband.capture.NativeSampleBlock;
import eu.lixko.jarband.dsp.vdl2.Vdl2WidebandResampler;

/**
 * The ACARS half of the receiver: one shared wideband resample of the SDR stream down to a window
 * covering the configured channels, then per-channel tune / filter / decimate / envelope, and out
 * to acarsdec as interleaved 12 kHz audio.
 *
 * <p>Structurally this is the VDL2 pipeline with a different back end, and for the same reason: the
 * SDR rate cannot be decimated to the decoder's rate by an integer factor, so a rational resample
 * has to happen somewhere, and doing it once for a group of channels is far cheaper than once per
 * channel. (8 MHz factors as 2^9 * 5^6 and 12 kHz carries a factor 3, so no integer path exists at
 * all -- running the SDR at 8.4 MHz would make both this chain and VDL2's exact integer decimations.)
 *
 * <p>It reuses {@link Vdl2WidebandResampler} verbatim; the class is mode-neutral despite its name.
 *
 * <p>That window is now the fallback rather than the default. Every ACARS channel is an exact
 * multiple of 25 kHz, so the shared raster bank produces all of them in the same pass it already
 * runs for VDL2, and this chain takes them at 48 kHz with no window, no wideband NCO and no
 * per-channel downmix. The window survives only for the tuning dump, which is defined on a window
 * and has no meaning behind a bank.
 */
public final class AcarsProcessor implements AutoCloseable {

    /** Midpoint of the default channel list, so channel NCO offsets stay small and symmetric. */
    public static final int DEFAULT_WINDOW_CENTER_HZ = 131_687_500;
    /**
     * Window width. Must be a multiple of 48 kHz (4 x acarsdec's 12 kHz) for the two-stage
     * decimator, and wide enough to hold the channels away from the resampler's own band edge.
     * The default channels span 325 kHz, so 480 kHz leaves ~78 kHz of margin either side.
     */
    public static final int DEFAULT_WINDOW_SAMPLE_RATE_HZ = 480_000;
    private static final double CHANNEL_GUARD_HZ = 15_000.0;

    private final Vdl2WidebandResampler wideband;   // null in raster mode
    private final List<AcarsChannelProcessor> channels;
    private final AcarsAudioSink sink;
    private final AcarsWindowDump windowDump;
    private final float[][] scratch;
    private int scratchCapacity;

    public AcarsProcessor(double inputSampleRateHz, double centerFrequencyHz, List<Integer> frequenciesHz,
                          int windowCenterHz, int windowSampleRateHz, AcarsChannelFilter filter,
                          AcarsAudioSink sink) {
        this(inputSampleRateHz, centerFrequencyHz, frequenciesHz, windowCenterHz, windowSampleRateHz,
                filter, sink, null);
    }

    /** @param windowDump optional tuning capture of the resampled window; null for normal operation */
    public AcarsProcessor(double inputSampleRateHz, double centerFrequencyHz, List<Integer> frequenciesHz,
                          int windowCenterHz, int windowSampleRateHz, AcarsChannelFilter filter,
                          AcarsAudioSink sink, AcarsWindowDump windowDump) {
        if (frequenciesHz.isEmpty()) {
            throw new IllegalArgumentException("ACARS needs at least one channel frequency");
        }
        this.wideband = new Vdl2WidebandResampler(inputSampleRateHz, windowSampleRateHz,
                centerFrequencyHz, windowCenterHz);
        this.channels = new ArrayList<>(frequenciesHz.size());
        for (int frequencyHz : frequenciesHz) {
            channels.add(new AcarsChannelProcessor(frequencyHz, windowCenterHz, windowSampleRateHz, filter));
        }
        this.sink = sink;
        this.windowDump = windowDump;
        this.scratch = new float[channels.size()][];
        System.out.print(describeWindow(centerFrequencyHz, inputSampleRateHz, frequenciesHz,
                windowCenterHz, windowSampleRateHz, filter));
    }

    /**
     * Raster mode: channels arrive from the shared bank at {@code sourceRateHz}, already on
     * channel, so each {@link AcarsChannelProcessor} is built with its centre equal to its
     * frequency -- no downmix -- and its first decimation stage falls away.
     */
    public AcarsProcessor(List<Integer> frequenciesHz, int sourceRateHz, AcarsChannelFilter filter,
                          AcarsAudioSink sink) {
        if (frequenciesHz.isEmpty()) {
            throw new IllegalArgumentException("ACARS needs at least one channel frequency");
        }
        this.wideband = null;
        this.windowDump = null;
        this.sink = sink;
        this.channels = new ArrayList<>(frequenciesHz.size());
        for (int frequencyHz : frequenciesHz) {
            channels.add(new AcarsChannelProcessor(frequencyHz, frequencyHz, sourceRateHz, filter));
        }
        this.scratch = new float[channels.size()][];
        System.out.printf(Locale.ROOT,
                "ACARS: %d channels off the 25 kHz raster at %,d Hz, channel filter %s%n",
                channels.size(), sourceRateHz, filter.describe());
    }

    /** Envelope-detects one block's worth of already-channelized ACARS streams. */
    public synchronized void processChannels(float[][] iq, int[] counts, int maxSamples) {
        ensureScratch(channels.get(0).maxOutputSamples(maxSamples));
        int produced = Integer.MAX_VALUE;
        for (int c = 0; c < channels.size(); c++) {
            produced = Math.min(produced, channels.get(c)
                    .process(MemorySegment.ofArray(iq[c]), counts[c], scratch[c]));
        }
        sink.accept(scratch, produced);
    }

    public synchronized void process(NativeSampleBlock block) {
        Vdl2WidebandResampler.Result window = wideband.process(block);
        int sampleCount = window.sampleCount();
        if (sampleCount == 0) {
            return;
        }
        if (windowDump != null) {
            windowDump.write(window.samples(), sampleCount);
        }
        ensureScratch(channels.get(0).maxOutputSamples(sampleCount));
        // Every channel decimates the same block by the same factor from the same phase, so the
        // counts agree; the minimum is taken anyway so a mismatch could only ever cost samples,
        // never slip the interleave.
        int produced = Integer.MAX_VALUE;
        for (int c = 0; c < channels.size(); c++) {
            produced = Math.min(produced, channels.get(c).process(window.samples(), sampleCount, scratch[c]));
        }
        sink.accept(scratch, produced);
    }

    public synchronized String statusAndReset() {
        StringBuilder status = new StringBuilder(160);
        status.append("ACARS out:");
        if (sink instanceof AcarsFifoSink fifo) {
            AcarsFifoSink.Counters counters = fifo.countersAndReset();
            status.append(String.format(Locale.ROOT,
                    " %,d blocks, %,d samples/ch, dropped %,d, reopens %,d, failures %,d, %s",
                    counters.blocksWritten(), counters.samplesWritten(), counters.blocksDropped(),
                    counters.reopens(), counters.writeFailures(),
                    counters.connected() ? "connected" : "no reader"));
        }
        if (windowDump != null) {
            status.append(windowDump.status());
        }
        for (AcarsChannelProcessor channel : channels) {
            AcarsChannelProcessor.Levels levels = channel.levelsAndReset();
            status.append(String.format(Locale.ROOT, "%n  %.3f: envelope RMS %.1f dBFS, peak %.1f dBFS",
                    levels.frequencyHz() / 1_000_000.0, levels.rmsDbfs(), levels.peakDbfs()));
        }
        return status.toString();
    }

    @Override
    public synchronized void close() throws Exception {
        Exception failure = null;
        try {
            if (wideband != null) {
                wideband.close();
            }
        } catch (Exception e) {
            failure = e;
        }
        try {
            sink.close();
        } catch (Exception e) {
            failure = e;
        }
        if (windowDump != null) {
            windowDump.close();
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void ensureScratch(int samples) {
        if (samples <= scratchCapacity) {
            return;
        }
        for (int c = 0; c < scratch.length; c++) {
            scratch[c] = new float[samples];
        }
        scratchCapacity = samples;
    }

    private static String describeWindow(double sdrCenterHz, double sdrSampleRateHz,
                                         List<Integer> frequenciesHz, int windowCenterHz,
                                         int windowSampleRateHz, AcarsChannelFilter filter) {
        if (windowSampleRateHz % (AcarsChannelProcessor.AUDIO_RATE_HZ * 4) != 0) {
            throw new IllegalArgumentException("acars.window_sample_rate_hz must be a multiple of 48000");
        }
        double sdrLow = sdrCenterHz - sdrSampleRateHz / 2.0;
        double sdrHigh = sdrCenterHz + sdrSampleRateHz / 2.0;
        double halfWindow = windowSampleRateHz / 2.0;
        List<Integer> cutOff = new ArrayList<>();
        for (int frequencyHz : frequenciesHz) {
            boolean fits = frequencyHz - CHANNEL_GUARD_HZ >= sdrLow
                    && frequencyHz + CHANNEL_GUARD_HZ <= sdrHigh
                    && Math.abs(frequencyHz - windowCenterHz) + CHANNEL_GUARD_HZ <= halfWindow;
            if (!fits) {
                cutOff.add(frequencyHz);
            }
        }
        StringBuilder message = new StringBuilder();
        message.append(String.format(Locale.ROOT,
                "ACARS resampler window: center %.6f MHz, span %.6f-%.6f MHz, rate %.0f ksps, "
                        + "channel decim %,d -> %d Hz, filter %s, covers %,d/%,d configured channels%n",
                windowCenterHz / 1_000_000.0,
                (windowCenterHz - halfWindow) / 1_000_000.0,
                (windowCenterHz + halfWindow) / 1_000_000.0,
                windowSampleRateHz / 1_000.0,
                windowSampleRateHz / AcarsChannelProcessor.AUDIO_RATE_HZ,
                AcarsChannelProcessor.AUDIO_RATE_HZ,
                filter.describe(),
                frequenciesHz.size() - cutOff.size(),
                frequenciesHz.size()));
        if (!cutOff.isEmpty()) {
            message.append("WARNING: ACARS channels outside the usable resampled/SDR bandwidth:");
            for (int frequencyHz : cutOff) {
                message.append(String.format(Locale.ROOT, " %.3f", frequencyHz / 1_000_000.0));
            }
            message.append(" MHz\n");
        }
        return message.toString();
    }
}

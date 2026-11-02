package eu.lixko.jarband.dsp.acars;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The ACARS half of the receiver: takes each channel from the shared 25 kHz raster bank, filters
 * and envelope-detects it, and writes interleaved 12 kHz audio to acarsdec over a FIFO. The MSK
 * demodulator, bit clock, framing, CRC and protocol decoding all live in acarsdec.
 *
 * <p>Every ACARS channel is an exact multiple of 25 kHz, so the bank lands each one on a bin and
 * hands it over at 48 kHz -- four times acarsdec's rate, leaving this chain one integer /4 and no
 * wideband work of its own. The bank replaced a 480 kHz window of this chain's own, which was a
 * second full-rate pass over spectrum the VDL2 front end was already resampling.
 */
public final class AcarsProcessor implements AutoCloseable {

    private final List<AcarsChannelProcessor> channels;
    private final AcarsAudioSink sink;
    private final AcarsChannelBuffer pending;
    private final float[][] scratch;
    private int scratchCapacity;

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
        this.sink = sink;
        this.channels = new ArrayList<>(frequenciesHz.size());
        for (int frequencyHz : frequenciesHz) {
            channels.add(new AcarsChannelProcessor(frequencyHz, frequencyHz, sourceRateHz, filter));
        }
        this.pending = new AcarsChannelBuffer(channels.size());
        this.scratch = new float[channels.size()][];
        System.out.printf(Locale.ROOT,
                "ACARS: %d channels off the 25 kHz raster at %,d Hz, channel filter %s%n",
                channels.size(), sourceRateHz, filter.describe());
    }

    /**
     * Envelope-detects one block's worth of already-channelized ACARS streams. Channels decimate
     * independently, so what one block leaves over on a channel is carried into the next rather
     * than dropped: the sink interleaves, and a dropped sample would offset that channel against
     * the others permanently.
     */
    public synchronized void processChannels(float[][] iq, int[] counts, int maxSamples) {
        ensureScratch(channels.get(0).maxOutputSamples(maxSamples));
        for (int c = 0; c < channels.size(); c++) {
            int produced = channels.get(c)
                    .process(MemorySegment.ofArray(iq[c]), counts[c], scratch[c]);
            pending.append(c, scratch[c], produced);
        }
        int ready = pending.ready();
        if (ready > 0) {
            sink.accept(pending.buffers(), ready);
            pending.consume(ready);
        }
    }

    public synchronized String statusAndReset() {
        StringBuilder status = new StringBuilder(160);
        status.append("ACARS out:");
        if (sink instanceof AcarsFifoSink fifo) {
            AcarsFifoSink.Counters counters = fifo.countersAndReset();
            status.append(String.format(Locale.ROOT,
                    " %,d blocks, %,d samples/ch, dropped %,d, opens %,d, failures %,d, %s",
                    counters.blocksWritten(), counters.samplesWritten(), counters.blocksDropped(),
                    counters.opens(), counters.writeFailures(),
                    counters.connected() ? "connected" : "no reader"));
        }
        // Per-channel envelope levels, off to keep the console short.
        // for (AcarsChannelProcessor channel : channels) {
        //     AcarsChannelProcessor.Levels levels = channel.levelsAndReset();
        //     status.append(String.format(Locale.ROOT, "%n  %.3f: envelope RMS %.1f dBFS, peak %.1f dBFS",
        //             levels.frequencyHz() / 1_000_000.0, levels.rmsDbfs(), levels.peakDbfs()));
        // }
        return status.toString();
    }

    @Override
    public synchronized void close() throws Exception {
        sink.close();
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
}

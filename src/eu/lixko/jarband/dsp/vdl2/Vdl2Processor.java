package eu.lixko.jarband.dsp.vdl2;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The VDL2 half of the receiver: demodulates D8PSK symbols on every configured channel and ships
 * them to dumpvdl2, which keeps burst length, FEC, framing and protocol decoding.
 *
 * <p>The channels arrive already baseband and already at the demod rate, from the shared 25 kHz
 * raster bank -- every VDL2 channel is an exact multiple of 25 kHz, so the bank lands each one on
 * a bin. There is no window, no wideband NCO and no per-channel downmix left in this path; the
 * bank replaced all three, and serves ACARS and the 25 kHz voice channels from the same pass.
 */
public final class Vdl2Processor implements AutoCloseable {
    private static final boolean LOG_PER_CHANNEL_STATS = false;

    private final Vdl2SymbolSocket sink;
    private final List<Vdl2ChannelBackend> channels;

    /**
     * @param demodRateHz the rate the bank delivers each channel at, which must be the demod rate
     */
    public Vdl2Processor(List<Integer> frequenciesHz, InetSocketAddress output,
                         int demodRateHz, float syncThreshold, float maxPpm,
                         Vdl2MatchedFilter.Config matchedFilter, int symbolMaxBatchSymbols,
                         int symbolBurstStartFlushSymbols, int symbolMaxBatchMillis)
            throws IOException {
        this.sink = new Vdl2SymbolSocket(output, symbolMaxBatchSymbols,
                symbolBurstStartFlushSymbols, symbolMaxBatchMillis);
        this.channels = new ArrayList<>(frequenciesHz.size());
        for (int frequencyHz : frequenciesHz) {
            // Already on channel and at the demod rate, so the processor's own downmix and
            // decimation are left idle by a centre equal to the frequency and an oversample of 1.
            channels.add(new DumpVdl2ChannelProcessor(frequencyHz, frequencyHz, demodRateHz, 1,
                    syncThreshold, maxPpm, matchedFilter,
                    DumpVdl2ChannelProcessor.Detector.defaults(), sink));
        }
        System.out.printf(Locale.ROOT, "VDL2 receive channel filter: %s (25 kHz raster front end)%n",
                matchedFilter.describe());
    }

    /**
     * Demodulates one block's worth of already-channelized VDL2 streams.
     *
     * <p>Takes arrays rather than the bank itself because the bank runs on the channelizer thread,
     * where it is locked to the airband frame clock that the 25 kHz voice channels need, while the
     * demodulation stays on this one. The handoff is a copy of seven channels at the demod rate --
     * a few MB/s, against a bank that would otherwise have to run twice.
     */
    public synchronized void processChannels(float[][] iq, int[] counts, long blockStartNanos) {
        for (int c = 0; c < channels.size(); c++) {
            channels.get(c).process(MemorySegment.ofArray(iq[c]), counts[c], blockStartNanos);
        }
    }

    public synchronized String statusAndReset() {
        Vdl2SymbolSocket.Counters counters = sink.countersAndReset();
        StringBuilder status = new StringBuilder(256);
        status.append(String.format(Locale.ROOT,
                "VDL2 out: %,d batches, %,d symbols, dropped %,d/%,d, idle-feedback %,d, reconnects %,d, failures %,d, %s",
                counters.batches(), counters.symbols(),
                counters.droppedBatches(), counters.droppedSymbols(),
                counters.decoderIdleFeedbacks(),
                counters.reconnects(), counters.connectionFailures(),
                counters.connected() ? "connected" : "offline"));
        long totalSyncs = 0;
        long totalDemodSymbols = 0;
        float bestSyncError = Float.POSITIVE_INFINITY;
        for (Vdl2ChannelBackend channel : channels) {
            Vdl2DemodStats stats = channel.statusAndReset();
            totalSyncs += stats.syncs();
            totalDemodSymbols += stats.symbols();
            if (Float.isFinite(stats.bestSyncError())) {
                bestSyncError = Math.min(bestSyncError, stats.bestSyncError());
            }
            if (LOG_PER_CHANNEL_STATS) {
                if (stats.syncs() == 0 && stats.symbols() == 0
                        && !Float.isFinite(stats.bestSyncError())) {
                    continue;
                }
                status.append(String.format(Locale.ROOT,
                        "%n  %.3f: sync %,d, sym %,d, SNR %.1f dB, searchSNR %.1f dB, ppm %.1f, "
                                + "syncErr last %.2f best %.2f, hdr %s",
                        channel.frequencyHz() / 1_000_000.0,
                        stats.syncs(),
                        stats.symbols(),
                        stats.snrDb(),
                        stats.searchSnrDb(),
                        stats.ppmError(),
                        stats.lastSyncError(),
                        stats.bestSyncError(),
                        stats.headerSymbols().isEmpty() ? "-" : stats.headerSymbols()));
            }
        }
        status.append(String.format(Locale.ROOT,
                "%n  VDL2 demod: sync %,d, symbols %,d, best sync error %.2f",
                totalSyncs, totalDemodSymbols, Float.isFinite(bestSyncError) ? bestSyncError : Float.NaN));
        return status.toString();
    }

    @Override
    public synchronized void close() throws Exception {
        Exception failure = null;
        for (Vdl2ChannelBackend channel : channels) {
            try {
                channel.close();
            } catch (Exception e) {
                failure = e;
            }
        }
        try {
            sink.close();
        } catch (Exception e) {
            failure = e;
        }
        if (failure != null) {
            throw failure;
        }
    }
}

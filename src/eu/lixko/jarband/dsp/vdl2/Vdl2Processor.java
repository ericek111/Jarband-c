package eu.lixko.jarband.dsp.vdl2;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import eu.lixko.jarband.capture.NativeSampleBlock;

public final class Vdl2Processor implements AutoCloseable {
    private static final double VDL2_CHANNEL_GUARD_HZ = 15_000.0;
    private static final boolean LOG_PER_CHANNEL_STATS = false;
    // Midpoint of the default channel list. Centring the window on the channels (rather than
    // offset from them) keeps every channel in the flat part of the resampler passband and
    // minimises the per-channel NCO offset.
    public static final int DUMPVDL2_DEFAULT_CENTER_HZ = 136_825_000;
    // The channels span only 300 kHz, so 420 kHz (4 x 105 kHz) covers them with margin.
    // A wider window costs per-channel CPU without buying anything -- the wideband resample
    // itself is bound by the SDR input rate, not by the output width.
    public static final int DUMPVDL2_DEFAULT_SAMPLE_RATE_HZ = 420_000;
    public static final int DUMPVDL2_DEFAULT_OVERSAMPLE = 4;

    public interface IqSink {
        void accept(MemorySegment samples, int sampleCount);
    }

    /**
     * The shared-window front end, or null when the channels are fed from the 25 kHz raster bank
     * instead. The raster is the default: it costs less than this resampler and serves ACARS and
     * the 25 kHz voice channels from the same pass. The window survives only because the VDL2
     * waterfall and the raw-I/Q TCP stream are defined on it -- a bank hands out channels, not a
     * window, so those two debug features keep the old path when they are switched on.
     */
    private final Vdl2WidebandResampler wideband;
    private final Vdl2SymbolSocket sink;
    private final List<Vdl2ChannelBackend> channels;
    private final IqSink iqSink;
    private final RawIqTcpSink rawIqSink;
    private final WindowPlan windowPlan;   // null in raster mode

    public Vdl2Processor(double inputSampleRateHz, double centerFrequencyHz, List<Integer> frequenciesHz,
                         InetSocketAddress output, IqSink iqSink) throws IOException {
        this(inputSampleRateHz, centerFrequencyHz, frequenciesHz, output, iqSink,
                DUMPVDL2_DEFAULT_CENTER_HZ, DUMPVDL2_DEFAULT_SAMPLE_RATE_HZ,
                DUMPVDL2_DEFAULT_OVERSAMPLE,
                DumpVdl2ChannelProcessor.DEFAULT_SYNC_THRESHOLD,
                DumpVdl2ChannelProcessor.DEFAULT_MAX_PPM,
                DumpVdl2ChannelProcessor.DEFAULT_MATCHED_FILTER,
                Vdl2SymbolSocket.DEFAULT_MAX_SYMBOLS_PER_BATCH,
                Vdl2SymbolSocket.DEFAULT_BURST_START_FLUSH_SYMBOLS,
                Vdl2SymbolSocket.DEFAULT_MAX_BATCH_MILLIS, null);
    }

    public Vdl2Processor(double inputSampleRateHz, double centerFrequencyHz, List<Integer> frequenciesHz,
                         InetSocketAddress output, IqSink iqSink,
                         int dumpvdl2CenterHz, int dumpvdl2SampleRateHz, int dumpvdl2Oversample,
                         float dumpvdl2SyncThreshold, float dumpvdl2MaxPpm,
                         Vdl2MatchedFilter.Config dumpvdl2MatchedFilter, int symbolMaxBatchSymbols,
                         int symbolBurstStartFlushSymbols, int symbolMaxBatchMillis,
                         InetSocketAddress rawIqOutput) throws IOException {
        this.windowPlan = WindowPlan.fixed(centerFrequencyHz, inputSampleRateHz, frequenciesHz,
                dumpvdl2CenterHz, dumpvdl2SampleRateHz, dumpvdl2Oversample);
        this.wideband = new Vdl2WidebandResampler(inputSampleRateHz, windowPlan.outputRateHz(),
                centerFrequencyHz, windowPlan.centerHz());
        this.sink = new Vdl2SymbolSocket(output, symbolMaxBatchSymbols,
                symbolBurstStartFlushSymbols, symbolMaxBatchMillis);
        this.channels = new ArrayList<>(frequenciesHz.size());
        this.iqSink = iqSink;
        this.rawIqSink = rawIqOutput == null ? null : new RawIqTcpSink(rawIqOutput);
        for (int frequencyHz : frequenciesHz) {
            channels.add(new DumpVdl2ChannelProcessor(frequencyHz,
                    (int) Math.round(windowPlan.centerHz()), windowPlan.outputRateHz(),
                    dumpvdl2Oversample, dumpvdl2SyncThreshold, dumpvdl2MaxPpm,
                    dumpvdl2MatchedFilter, sink));
        }
        System.out.printf(Locale.ROOT, "VDL2 receive channel filter: %s%n",
                dumpvdl2MatchedFilter.describe());
        System.out.print(windowPlan.describe());
    }

    /**
     * Raster mode: the channels are fed from {@link RasterFrontEnd}, which has already delivered
     * each one as a finished baseband stream, so there is no window, no wideband NCO and no
     * per-channel downmix. Rejects the two window-only debug sinks rather than silently dropping
     * them.
     */
    public Vdl2Processor(List<Integer> frequenciesHz, InetSocketAddress output,
                         int demodRateHz, float syncThreshold, float maxPpm,
                         Vdl2MatchedFilter.Config matchedFilter, int symbolMaxBatchSymbols,
                         int symbolBurstStartFlushSymbols, int symbolMaxBatchMillis)
            throws IOException {
        this.windowPlan = null;
        this.wideband = null;
        this.iqSink = null;
        this.rawIqSink = null;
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
     * demodulation stays on this one. The handoff is a copy of seven channels at 105 kHz -- a few
     * MB/s, against a bank that would otherwise have to run twice.
     */
    public synchronized void processChannels(float[][] iq, int[] counts, long blockStartNanos) {
        for (int c = 0; c < channels.size(); c++) {
            channels.get(c).process(MemorySegment.ofArray(iq[c]), counts[c], blockStartNanos);
        }
    }

    public synchronized void process(NativeSampleBlock block) {
        Vdl2WidebandResampler.Result widebandBlock = wideband.process(block);
        if (iqSink != null) {
            iqSink.accept(widebandBlock.samples(), widebandBlock.sampleCount());
        }
        if (rawIqSink != null) {
            rawIqSink.accept(widebandBlock.samples(), widebandBlock.sampleCount());
        }
        for (Vdl2ChannelBackend channel : channels) {
            channel.process(widebandBlock.samples(), widebandBlock.sampleCount(), widebandBlock.blockStartNanos());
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
        if (rawIqSink != null) {
            RawIqTcpSink.Counters iq = rawIqSink.countersAndReset();
            status.append(String.format(Locale.ROOT,
                    "%n  VDL2 raw I/Q: %,d blocks, %,d samples, dropped %,d, reconnects %,d, failures %,d, %s",
                    iq.blocksSent(), iq.samplesSent(), iq.blocksDropped(),
                    iq.reconnects(), iq.connectionFailures(),
                    iq.connected() ? "connected" : "offline"));
        }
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
        try {
            if (rawIqSink != null) {
                rawIqSink.close();
            }
        } catch (Exception e) {
            failure = e;
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static final class RawIqTcpSink implements AutoCloseable {
        private static final long RECONNECT_INTERVAL_NANOS = 2_000_000_000L;
        private static final float INT16_SCALE = 32767.0f;

        private final InetSocketAddress address;
        private Socket socket;
        private OutputStream output;
        private byte[] outputBytes;
        private long nextConnectAttemptNanos;
        private long blocksSent;
        private long blocksDropped;
        private long samplesSent;
        private long reconnects;
        private long connectionFailures;
        private boolean connectedLogged;

        RawIqTcpSink(InetSocketAddress address) {
            this.address = address;
        }

        void accept(MemorySegment samples, int sampleCount) {
            long now = System.nanoTime();
            if (!ensureConnected(now)) {
                blocksDropped++;
                return;
            }
            ensureOutputCapacity(sampleCount);
            for (int n = 0; n < sampleCount; n++) {
                short i = floatToInt16(samples.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L));
                short q = floatToInt16(samples.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L + 1L));
                int offset = n * 4;
                outputBytes[offset] = (byte) i;
                outputBytes[offset + 1] = (byte) (i >>> 8);
                outputBytes[offset + 2] = (byte) q;
                outputBytes[offset + 3] = (byte) (q >>> 8);
            }
            try {
                output.write(outputBytes, 0, sampleCount * 4);
                blocksSent++;
                samplesSent += sampleCount;
            } catch (IOException e) {
                disconnect(e);
                blocksDropped++;
            }
        }

        synchronized Counters countersAndReset() {
            Counters counters = new Counters(blocksSent, blocksDropped, samplesSent,
                    reconnects, connectionFailures,
                    socket != null && socket.isConnected() && !socket.isClosed());
            blocksSent = 0;
            blocksDropped = 0;
            samplesSent = 0;
            reconnects = 0;
            connectionFailures = 0;
            return counters;
        }

        private boolean ensureConnected(long now) {
            if (socket != null && socket.isConnected() && !socket.isClosed()) {
                return true;
            }
            if (now < nextConnectAttemptNanos) {
                return false;
            }
            return tryConnect(now);
        }

        private boolean tryConnect(long now) {
            closeSocket();
            try {
                Socket candidate = new Socket();
                candidate.setTcpNoDelay(true);
                candidate.connect(address, 1000);
                socket = candidate;
                output = candidate.getOutputStream();
                reconnects++;
                if (!connectedLogged) {
                    System.out.printf("VDL2 shared I/Q S16_LE stream connected to %s:%d%n",
                            address.getHostString(), address.getPort());
                    connectedLogged = true;
                }
                return true;
            } catch (IOException e) {
                connectionFailures++;
                nextConnectAttemptNanos = now + RECONNECT_INTERVAL_NANOS;
                return false;
            }
        }

        private void disconnect(IOException e) {
            System.out.printf("VDL2 shared I/Q S16_LE stream disconnected: %s%n", e.getMessage());
            closeSocket();
            nextConnectAttemptNanos = System.nanoTime() + RECONNECT_INTERVAL_NANOS;
            connectedLogged = false;
        }

        private void closeSocket() {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
            socket = null;
            output = null;
        }

        private void ensureOutputCapacity(int samples) {
            int bytes = samples * 4;
            if (outputBytes == null || outputBytes.length < bytes) {
                outputBytes = new byte[bytes];
            }
        }

        private static short floatToInt16(float value) {
            float clamped = Math.max(-1.0f, Math.min(1.0f, value));
            return (short) Math.round(clamped * INT16_SCALE);
        }

        @Override
        public void close() {
            closeSocket();
        }

        record Counters(long blocksSent, long blocksDropped, long samplesSent,
                        long reconnects, long connectionFailures, boolean connected) {
        }
    }

    private record WindowPlan(double centerHz, double sdrLowHz, double sdrHighHz,
                              double outputLowHz, double outputHighHz,
                              int outputRateHz, int channelDecimationFactor,
                              int configuredChannels, int coveredChannels,
                              List<Integer> cutOffFrequenciesHz) {
        static WindowPlan fixed(double sdrCenterHz, double sdrSampleRateHz, List<Integer> frequenciesHz,
                                int outputCenterHz, int outputRateHz, int oversample) {
            if (oversample <= 0 || outputRateHz % oversample != 0
                    || outputRateHz / oversample != DumpVdl2ChannelProcessor.DEMOD_SAMPLE_RATE) {
                throw new IllegalArgumentException("dumpvdl2 VDL2 sample_rate_hz / oversample must be 105000");
            }
            double sdrLow = sdrCenterHz - sdrSampleRateHz / 2.0;
            double sdrHigh = sdrCenterHz + sdrSampleRateHz / 2.0;
            double halfOutput = outputRateHz / 2.0;
            double outputLow = outputCenterHz - halfOutput;
            double outputHigh = outputCenterHz + halfOutput;
            List<Integer> cutOff = new ArrayList<>();
            int covered = 0;
            for (int frequencyHz : frequenciesHz) {
                if (fitsWithGuard(frequencyHz, outputCenterHz, sdrLow, sdrHigh, halfOutput)) {
                    covered++;
                } else {
                    cutOff.add(frequencyHz);
                }
            }
            return new WindowPlan(outputCenterHz, sdrLow, sdrHigh, outputLow, outputHigh,
                    outputRateHz, oversample, frequenciesHz.size(), covered, List.copyOf(cutOff));
        }

        private static boolean fitsWithGuard(int frequencyHz, double centerHz, double sdrLowHz,
                                             double sdrHighHz, double halfOutputHz) {
            return frequencyHz - VDL2_CHANNEL_GUARD_HZ >= sdrLowHz
                    && frequencyHz + VDL2_CHANNEL_GUARD_HZ <= sdrHighHz
                    && Math.abs(frequencyHz - centerHz) + VDL2_CHANNEL_GUARD_HZ <= halfOutputHz;
        }

        String describe() {
            StringBuilder message = new StringBuilder();
            message.append(String.format(Locale.ROOT,
                    "VDL2 resampler window: center %.6f MHz, span %.6f-%.6f MHz, rate %.0f ksps, channel decim %,d, SDR span %.6f-%.6f MHz, covers %,d/%,d configured channels%n",
                    centerHz / 1_000_000.0,
                    outputLowHz / 1_000_000.0,
                    outputHighHz / 1_000_000.0,
                    outputRateHz / 1_000.0,
                    channelDecimationFactor,
                    sdrLowHz / 1_000_000.0,
                    sdrHighHz / 1_000_000.0,
                    coveredChannels,
                    configuredChannels));
            if (!cutOffFrequenciesHz.isEmpty()) {
                message.append("WARNING: VDL2 channels outside the usable resampled/SDR bandwidth and likely cut off:");
                for (int frequencyHz : cutOffFrequenciesHz) {
                    message.append(String.format(Locale.ROOT, " %.3f", frequencyHz / 1_000_000.0));
                }
                message.append(" MHz\n");
            }
            return message.toString();
        }
    }
}

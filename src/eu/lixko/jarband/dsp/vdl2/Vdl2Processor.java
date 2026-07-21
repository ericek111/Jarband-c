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
    public static final int DUMPVDL2_DEFAULT_CENTER_HZ = 136_990_000;
    public static final int DUMPVDL2_DEFAULT_SAMPLE_RATE_HZ = 1_050_000;
    public static final int DUMPVDL2_DEFAULT_OVERSAMPLE = 10;

    public enum Backend {
        CURRENT,
        DUMPVDL2
    }

    public interface IqSink {
        void accept(MemorySegment samples, int sampleCount);
    }

    private final Vdl2WidebandResampler wideband;
    private final Vdl2SymbolSocket sink;
    private final List<Vdl2ChannelBackend> channels;
    private final IqSink iqSink;
    private final RawIqTcpSink rawIqSink;
    private final WindowPlan windowPlan;

    public Vdl2Processor(double inputSampleRateHz, double centerFrequencyHz, List<Integer> frequenciesHz,
                         InetSocketAddress output, IqSink iqSink) throws IOException {
        this(inputSampleRateHz, centerFrequencyHz, frequenciesHz, output, iqSink,
                Backend.CURRENT, DUMPVDL2_DEFAULT_CENTER_HZ, DUMPVDL2_DEFAULT_SAMPLE_RATE_HZ,
                DUMPVDL2_DEFAULT_OVERSAMPLE, true,
                DumpVdl2ChannelProcessor.DEFAULT_INPUT_LPF_CUTOFF_HZ,
                DumpVdl2ChannelProcessor.DEFAULT_SYNC_THRESHOLD,
                DumpVdl2ChannelProcessor.DEFAULT_MAX_PPM,
                DumpVdl2ChannelProcessor.DEFAULT_CARRIER_TRACKING_GAIN,
                DumpVdl2ChannelProcessor.DEFAULT_CARRIER_TRACKING_MAX_PPM,
                DumpVdl2ChannelProcessor.DEFAULT_DECISION_TIMING_SEARCH,
                DumpVdl2ChannelProcessor.DEFAULT_MATCHED_FILTER,
                Vdl2SymbolSocket.DEFAULT_MAX_SYMBOLS_PER_BATCH,
                Vdl2SymbolSocket.DEFAULT_BURST_START_FLUSH_SYMBOLS,
                Vdl2SymbolSocket.DEFAULT_MAX_BATCH_MILLIS, null);
    }

    public Vdl2Processor(double inputSampleRateHz, double centerFrequencyHz, List<Integer> frequenciesHz,
                         InetSocketAddress output, IqSink iqSink, Backend backend,
                         int dumpvdl2CenterHz, int dumpvdl2SampleRateHz, int dumpvdl2Oversample,
                         boolean dumpvdl2QuantizeS16, float dumpvdl2InputLpfCutoffHz,
                         float dumpvdl2SyncThreshold, float dumpvdl2MaxPpm,
                         float dumpvdl2CarrierTrackingGain, float dumpvdl2CarrierTrackingMaxPpm,
                         boolean dumpvdl2DecisionTimingSearch,
                         Vdl2MatchedFilter.Config dumpvdl2MatchedFilter, int symbolMaxBatchSymbols,
                         int symbolBurstStartFlushSymbols, int symbolMaxBatchMillis,
                         InetSocketAddress rawIqOutput) throws IOException {
        this.windowPlan = backend == Backend.DUMPVDL2
                ? WindowPlan.fixed(centerFrequencyHz, inputSampleRateHz, frequenciesHz,
                        dumpvdl2CenterHz, dumpvdl2SampleRateHz, dumpvdl2Oversample)
                : WindowPlan.select(centerFrequencyHz, inputSampleRateHz, frequenciesHz);
        this.wideband = new Vdl2WidebandResampler(inputSampleRateHz, windowPlan.outputRateHz(),
                centerFrequencyHz, windowPlan.centerHz());
        this.sink = new Vdl2SymbolSocket(output, symbolMaxBatchSymbols,
                symbolBurstStartFlushSymbols, symbolMaxBatchMillis);
        this.channels = new ArrayList<>(frequenciesHz.size());
        this.iqSink = iqSink;
        this.rawIqSink = rawIqOutput == null ? null : new RawIqTcpSink(rawIqOutput);
        for (int frequencyHz : frequenciesHz) {
            if (backend == Backend.DUMPVDL2) {
                DumpVdl2ChannelProcessor channel = new DumpVdl2ChannelProcessor(frequencyHz,
                        (int) Math.round(windowPlan.centerHz()), windowPlan.outputRateHz(),
                        dumpvdl2Oversample, dumpvdl2QuantizeS16, dumpvdl2InputLpfCutoffHz,
                        dumpvdl2SyncThreshold, dumpvdl2MaxPpm,
                        dumpvdl2CarrierTrackingGain, dumpvdl2CarrierTrackingMaxPpm,
                        dumpvdl2DecisionTimingSearch, dumpvdl2MatchedFilter, sink);
                channels.add(channel);
            } else {
                channels.add(new Vdl2ChannelProcessor(frequencyHz, windowPlan.centerHz(),
                        windowPlan.outputRateHz(), sink));
            }
        }
        System.out.printf(Locale.ROOT, "VDL2 demod backend: %s%n",
                backend == Backend.DUMPVDL2 ? "dumpvdl2-style" : "current-java");
        if (backend == Backend.DUMPVDL2) {
            System.out.printf(Locale.ROOT, "VDL2 receive matched filter: %s%n",
                    dumpvdl2MatchedFilter.describe());
        }
        System.out.print(windowPlan.describe());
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
            Vdl2Demodulator.Stats stats = channel.statusAndReset();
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
            wideband.close();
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
        static WindowPlan select(double sdrCenterHz, double sdrSampleRateHz, List<Integer> frequenciesHz) {
            double sdrLow = sdrCenterHz - sdrSampleRateHz / 2.0;
            double sdrHigh = sdrCenterHz + sdrSampleRateHz / 2.0;
            int channelDecimationFactor = channelDecimationFactor(sdrSampleRateHz, frequenciesHz);
            int outputRateHz = channelDecimationFactor * Vdl2Demodulator.SAMPLE_RATE;
            double halfOutput = outputRateHz / 2.0;
            double allowedLow = sdrLow + halfOutput;
            double allowedHigh = sdrHigh - halfOutput;
            if (allowedLow > allowedHigh) {
                allowedLow = allowedHigh = sdrCenterHz;
            }

            List<Double> candidates = new ArrayList<>();
            candidates.add((allowedLow + allowedHigh) / 2.0);
            if (!frequenciesHz.isEmpty()) {
                double min = frequenciesHz.stream().mapToDouble(Integer::doubleValue).min().orElse(sdrCenterHz);
                double max = frequenciesHz.stream().mapToDouble(Integer::doubleValue).max().orElse(sdrCenterHz);
                candidates.add(clamp((min + max) / 2.0, allowedLow, allowedHigh));
            }
            for (int frequencyHz : frequenciesHz) {
                candidates.add(clamp(frequencyHz, allowedLow, allowedHigh));
                candidates.add(clamp(frequencyHz - halfOutput, allowedLow, allowedHigh));
                candidates.add(clamp(frequencyHz + halfOutput, allowedLow, allowedHigh));
            }

            double bestCenter = candidates.getFirst();
            int bestCount = -1;
            double bestMaxOffset = Double.POSITIVE_INFINITY;
            for (double candidate : candidates) {
                int count = 0;
                double maxOffset = 0.0;
                for (int frequencyHz : frequenciesHz) {
                    if (fits(frequencyHz, candidate, sdrLow, sdrHigh, halfOutput)) {
                        count++;
                        maxOffset = Math.max(maxOffset, Math.abs(frequencyHz - candidate));
                    }
                }
                if (count > bestCount || (count == bestCount && maxOffset < bestMaxOffset)) {
                    bestCenter = candidate;
                    bestCount = count;
                    bestMaxOffset = maxOffset;
                }
            }

            double outputLow = bestCenter - halfOutput;
            double outputHigh = bestCenter + halfOutput;
            List<Integer> cutOff = new ArrayList<>();
            for (int frequencyHz : frequenciesHz) {
                if (!fitsWithGuard(frequencyHz, bestCenter, sdrLow, sdrHigh, halfOutput)) {
                    cutOff.add(frequencyHz);
                }
            }
            return new WindowPlan(bestCenter, sdrLow, sdrHigh, outputLow, outputHigh,
                    outputRateHz, channelDecimationFactor,
                    frequenciesHz.size(), bestCount, List.copyOf(cutOff));
        }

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

        private static int channelDecimationFactor(double sdrSampleRateHz, List<Integer> frequenciesHz) {
            double requiredSpan = Vdl2Demodulator.SAMPLE_RATE * 2.0;
            if (!frequenciesHz.isEmpty()) {
                double min = frequenciesHz.stream().mapToDouble(Integer::doubleValue).min().orElse(0.0);
                double max = frequenciesHz.stream().mapToDouble(Integer::doubleValue).max().orElse(0.0);
                requiredSpan = Math.max(requiredSpan, max - min + 2.0 * VDL2_CHANNEL_GUARD_HZ);
            }
            int factor = Math.max(2, (int) Math.ceil(requiredSpan / Vdl2Demodulator.SAMPLE_RATE));
            int maxFactor = Math.max(2, (int) Math.floor(sdrSampleRateHz / Vdl2Demodulator.SAMPLE_RATE));
            return Math.min(factor, maxFactor);
        }

        private static boolean fits(int frequencyHz, double centerHz, double sdrLowHz,
                                    double sdrHighHz, double halfOutputHz) {
            return frequencyHz >= sdrLowHz
                    && frequencyHz <= sdrHighHz
                    && Math.abs(frequencyHz - centerHz) <= halfOutputHz;
        }

        private static boolean fitsWithGuard(int frequencyHz, double centerHz, double sdrLowHz,
                                             double sdrHighHz, double halfOutputHz) {
            return frequencyHz - VDL2_CHANNEL_GUARD_HZ >= sdrLowHz
                    && frequencyHz + VDL2_CHANNEL_GUARD_HZ <= sdrHighHz
                    && Math.abs(frequencyHz - centerHz) + VDL2_CHANNEL_GUARD_HZ <= halfOutputHz;
        }

        private static double clamp(double value, double low, double high) {
            return Math.max(low, Math.min(high, value));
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

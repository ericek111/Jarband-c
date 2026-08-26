package eu.lixko.jarband.app;

import java.awt.BorderLayout;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;

import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;

import eu.lixko.jarband.FFT;
import eu.lixko.jarband.capture.NativeSampleBlock;
import eu.lixko.jarband.capture.SoapyCaptureReader;
import eu.lixko.jarband.dsp.airband.AirbandFrameProcessor;
import eu.lixko.jarband.dsp.airband.AirbandFrameProcessor.ChannelStatus;
import eu.lixko.jarband.dsp.airband.ChannelMerger;
import eu.lixko.jarband.dsp.channelizer.ChannelPlan;
import eu.lixko.jarband.dsp.channelizer.ChannelizedFrameRing;
import eu.lixko.jarband.dsp.channelizer.ChannelizedFrame;
import eu.lixko.jarband.dsp.channelizer.LiquidPfbAnalyzer;
import eu.lixko.jarband.dsp.channelizer.LogicalChannel;
import eu.lixko.jarband.dsp.channelizer.PfbConfig;
import eu.lixko.jarband.dsp.vdl2.IqTcpStreamer;
import eu.lixko.jarband.dsp.vdl2.Vdl2Processor;
import eu.lixko.jarband.gui.ChannelActivityPanel;
import eu.lixko.jarband.gui.WaterfallPanel;
import eu.lixko.jarband.recording.RecorderBank;
import eu.lixko.jarband.web.AirbandWebServer;
import eu.lixko.jarband.web.LiveAudioHub;
import eu.lixko.jsoapy.util.NativeUtils;

public final class AirbandRecorder {
    private static final int WATERFALL_FFT_SIZE = 262_144;
    private static final int VDL2_WATERFALL_FFT_SIZE = 32_768;
    private static final int CHANNELIZED_QUEUE_CAPACITY = 64;
    private static final int VDL2_QUEUE_CAPACITY = 512;
    private static final int IQ_TCP_STREAM_QUEUE_CAPACITY = 4;

    private AirbandRecorder() {}

    public static void main(String[] args) throws Exception {
        NativeUtils.loadLibrary();

        Path configPath = args.length == 0 ? AirbandConfig.DEFAULT_PATH : Path.of(args[0]);
        AirbandConfig config = AirbandConfig.load(configPath);

        List<SdrConfig> sdrConfigs = config.sdrs();
        int sdrCount = sdrConfigs.size();

        // One channel plan per SDR, then a merged plan with a single recording slot per frequency.
        List<PfbConfig> pfbs = new ArrayList<>(sdrCount);
        List<ChannelPlan> plans = new ArrayList<>(sdrCount);
        for (SdrConfig sdr : sdrConfigs) {
            PfbConfig pfb = PfbConfig.forAirband(sdr.sampleRateHz(), sdr.centerFrequencyHz());
            pfbs.add(pfb);
            plans.add(ChannelPlan.visibleAirband(pfb, config.merge25kHzFrequencies(), config.skipChannels()));
        }
        ChannelMerger.Merged merged = ChannelMerger.merge(plans);
        ChannelPlan mergedPlan = merged.plan();

        System.out.printf("Jarband airband recorder: %,d SDR(s), %,d merged channels%n",
                sdrCount, mergedPlan.size());
        for (int s = 0; s < sdrCount; s++) {
            PfbConfig pfb = pfbs.get(s);
            System.out.printf("  SDR %d: center %.6f MHz, bandwidth %.3f MHz, %,d channels%n",
                    s, pfb.centerFrequency() / 1_000_000.0, pfb.sampleRate() / 1_000_000.0, plans.get(s).size());
        }
        printChannelMap(pfbs.get(0), plans.get(0));

        // Size each SDR's replay ring (windows are in channel frames) and check total heap first.
        int[] ringFramesBySdr = new int[sdrCount];
        long totalRingBytes = 0;
        for (int s = 0; s < sdrCount; s++) {
            PfbConfig pfb = pfbs.get(s);
            int prerollFrames = Math.max(1,
                    (int) Math.ceil(pfb.channelOutputRateHz() * config.squelchPrerollMillis() / 1000.0));
            int closeLookaheadFrames = Math.max(1,
                    (int) Math.ceil(pfb.channelOutputRateHz() * config.squelchCloseLookaheadMillis() / 1000.0));
            ringFramesBySdr[s] = prerollFrames + closeLookaheadFrames + CHANNELIZED_QUEUE_CAPACITY + 16;
            totalRingBytes += (long) ringFramesBySdr[s] * pfb.branches() * 2L * Float.BYTES;
        }
        long maxHeap = Runtime.getRuntime().maxMemory();
        if (totalRingBytes > maxHeap / 2) {
            throw new IllegalStateException(String.format(java.util.Locale.ROOT,
                    "Channelized replay rings would need %.1f MiB across %,d SDR(s), more than half of the %.1f MiB max heap. "
                            + "Reduce sample rate/PFB branches or increase -Xmx.",
                    totalRingBytes / 1024.0 / 1024.0, sdrCount, maxHeap / 1024.0 / 1024.0));
        }
        System.out.printf("Channelized replay rings: %.1f MiB total across %,d SDR(s)%n",
                totalRingBytes / 1024.0 / 1024.0, sdrCount);

        // Each SDR runs an independent capture -> channelize -> squelch pipeline. The primary
        // SDR (index 0) additionally drives VDL2, the I/Q stream and the debug waterfall.
        List<SdrPipeline> pipelines = new ArrayList<>(sdrCount);
        for (int s = 0; s < sdrCount; s++) {
            pipelines.add(new SdrPipeline(s, sdrConfigs.get(s), config, plans.get(s), pfbs.get(s),
                    ringFramesBySdr[s]));
        }

        ChannelStatus primaryStatus = pipelines.get(0).status;
        DebugWindow debug = DebugWindow.open(plans.get(0), pfbs.get(0), primaryStatus, config.waterfall(),
                config.channelWaterfall(), config.vdl2Waterfall(), config.vdl2FrequenciesHz());
        StationDirectory stations = StationDirectory.watching(StationDirectory.DEFAULT_PATH);
        if (!stations.stations().isEmpty()) {
            System.out.printf("Station labels: %,d channels from %s%n",
                    stations.stations().size(), StationDirectory.DEFAULT_PATH);
        }
        LiveAudioHub liveAudio = new LiveAudioHub(mergedPlan, stations);
        AirbandWebServer web = config.webEnabled()
                ? new AirbandWebServer(config.webHost(), config.webPort(), config.webRecentChannelLimit(),
                        config.outputDirectory(), liveAudio, config.opusSampleRateHz(), config.opusFrameMillis())
                : null;
        if (web != null) {
            System.out.printf("Airband web dashboard: http://%s:%d/airband/%n", config.webHost(), config.webPort());
        }

        Vdl2Processor vdl2 = config.vdl2Enabled()
                ? new Vdl2Processor(config.sampleRateHz(), config.centerFrequencyHz(),
                        config.vdl2FrequenciesHz(), config.vdl2Output(), debug.vdl2IqSink(),
                        config.vdl2WindowCenterHz(),
                        config.vdl2WindowSampleRateHz(), config.vdl2Oversample(),
                        config.vdl2SyncThreshold(), config.vdl2MaxPpm(),
                        config.vdl2MatchedFilter(),
                        config.vdl2SymbolMaxBatchSymbols(),
                        config.vdl2SymbolBurstStartFlushSymbols(),
                        config.vdl2SymbolMaxBatchMillis(),
                        config.vdl2IqStreamEnabled() ? config.vdl2IqStreamOutput() : null)
                : null;
        Vdl2Worker vdl2Worker = vdl2 == null ? null : new Vdl2Worker(vdl2);
        if (vdl2 != null) {
            System.out.printf("VDL2 demod enabled (primary SDR): %,d channels, window %.6f MHz @ %.3f MSps, "
                            + "sync threshold %.2f, max ppm %.1f, first flush %,d sym, "
                            + "batch %,d sym/%,d ms, symbols -> %s:%d%n",
                    config.vdl2FrequenciesHz().size(),
                    config.vdl2WindowCenterHz() / 1_000_000.0,
                    config.vdl2WindowSampleRateHz() / 1_000_000.0,
                    config.vdl2SyncThreshold(),
                    config.vdl2MaxPpm(),
                    config.vdl2SymbolBurstStartFlushSymbols(),
                    config.vdl2SymbolMaxBatchSymbols(),
                    config.vdl2SymbolMaxBatchMillis(),
                    config.vdl2Output().getHostString(),
                    config.vdl2Output().getPort());
        }
        IqTcpStreamWorker iqStreamWorker = config.vdl2IqStreamEnabled() && vdl2 == null
                ? new IqTcpStreamWorker(new IqTcpStreamer(config.sampleRateHz(), config.centerFrequencyHz(),
                        config.vdl2WindowCenterHz(), config.vdl2WindowSampleRateHz(),
                        config.vdl2IqStreamOutput()))
                : null;
        if (config.vdl2IqStreamEnabled()) {
            System.out.printf("I/Q S16_LE stream enabled: center %.6f MHz, %.3f MSps -> %s:%d%n",
                    config.vdl2WindowCenterHz() / 1_000_000.0,
                    config.vdl2WindowSampleRateHz() / 1_000_000.0,
                    config.vdl2IqStreamOutput().getHostString(),
                    config.vdl2IqStreamOutput().getPort());
        }

        RecorderBank recorders = new RecorderBank(config.outputDirectory(), mergedPlan, true,
                config.opusSampleRateHz(), config.opusBitrateBps(),
                config.opusFrameMillis(), config.opusComplexity(), liveAudio);
        ChannelMerger merger = new ChannelMerger(mergedPlan.size(), sdrCount, recorders);
        Thread vdl2Thread = null;
        Thread iqStreamThread = null;
        try {
            if (web != null) {
                web.start();
            }
            if (vdl2Worker != null) {
                vdl2Thread = Thread.ofPlatform().name("jarband-vdl2").start(vdl2Worker);
            }
            if (iqStreamWorker != null) {
                iqStreamThread = Thread.ofPlatform().name("jarband-iq-stream").start(iqStreamWorker);
            }
            for (int s = 0; s < sdrCount; s++) {
                AirbandFrameProcessor.AudioSink sink = merger.sinkFor(s, merged.localToGlobal()[s]);
                DebugWindow pipelineDebug = s == 0 ? debug : new DebugWindow(null, null, null, null);
                Vdl2Worker pipelineVdl2 = s == 0 ? vdl2Worker : null;
                IqTcpStreamWorker pipelineIq = s == 0 ? iqStreamWorker : null;
                pipelines.get(s).start(sink, pipelineDebug, pipelineVdl2, pipelineIq);
            }

            long lastStatusNanos = System.nanoTime();
            long lastRepaintNanos = 0L;
            while (!Thread.currentThread().isInterrupted()) {
                boolean anyDone = false;
                for (SdrPipeline pipeline : pipelines) {
                    pipeline.throwIfFailed();
                    anyDone |= pipeline.isDone();
                }
                if (vdl2Worker != null) {
                    vdl2Worker.throwIfFailed();
                }
                if (iqStreamWorker != null) {
                    iqStreamWorker.throwIfFailed();
                }
                if (anyDone) {
                    break;
                }
                long now = System.nanoTime();
                if (now - lastRepaintNanos > 100_000_000L) {
                    lastRepaintNanos = now;
                    debug.repaintActivity();
                }
                if (now - lastStatusNanos > 1_000_000_000L) {
                    lastStatusNanos = now;
                    for (SdrPipeline pipeline : pipelines) {
                        System.out.printf("SDR %d: %s; squelch open %,d / %,d channels, above threshold %,d, "
                                        + "max margin %.1f dB%n",
                                pipeline.index, pipeline.captureStats.statusAndReset(),
                                countOpen(pipeline.status), pipeline.plan.size(),
                                countAboveMargin(pipeline.status, config.squelchOpenDb()),
                                maxMargin(pipeline.status));
                    }
                    if (vdl2Worker != null) {
                        System.out.println(vdl2Worker.statusAndReset());
                    }
                    if (iqStreamWorker != null) {
                        System.out.println(iqStreamWorker.statusAndReset());
                    }
                }
                Thread.sleep(20);
            }
        } finally {
            // Stop the sources first so no pipeline forwards audio to a closing recorder.
            for (SdrPipeline pipeline : pipelines) {
                pipeline.stop();
            }
            if (vdl2Worker != null) {
                vdl2Worker.stop();
            }
            if (iqStreamWorker != null) {
                iqStreamWorker.stop();
            }
            for (SdrPipeline pipeline : pipelines) {
                pipeline.shutdown();
            }
            if (vdl2Thread != null) {
                vdl2Thread.interrupt();
                vdl2Thread.join(1000);
            }
            if (iqStreamThread != null) {
                iqStreamThread.interrupt();
                iqStreamThread.join(1000);
            }
            closeQuietly(debug);
            closeQuietly(web);
            closeQuietly(recorders);
            for (SdrPipeline pipeline : pipelines) {
                pipeline.close();
            }
        }
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception ignored) {
            // Best-effort shutdown; the primary failure (if any) has already propagated.
        }
    }

    /**
     * One SDR's independent pipeline: capture -> channelize -> squelch. Its squelch output is
     * forwarded to the shared {@link ChannelMerger} sink, which arbitrates overlapping channels.
     */
    private static final class SdrPipeline {
        final int index;
        final PfbConfig pfb;
        final ChannelPlan plan;
        final ChannelStatus status;
        final CaptureStats captureStats = new CaptureStats();
        private final SoapyCaptureReader capture;
        private final ArrayBlockingQueue<NativeSampleBlock> captureQueue = new ArrayBlockingQueue<>(8);
        private final ArrayBlockingQueue<ChannelizedFrame> channelizedQueue =
                new ArrayBlockingQueue<>(CHANNELIZED_QUEUE_CAPACITY);
        private final ChannelizedFrameRing preroll;
        private final AirbandFrameProcessor frameProcessor;
        private ChannelizerWorker channelizer;
        private Thread captureThread;
        private Thread channelizerThread;
        private Thread processorThread;
        private volatile Throwable failure;
        private volatile boolean done;

        SdrPipeline(int index, SdrConfig sdr, AirbandConfig config, ChannelPlan plan, PfbConfig pfb,
                    int ringFrames) {
            this.index = index;
            this.pfb = pfb;
            this.plan = plan;
            this.preroll = new ChannelizedFrameRing(ringFrames, pfb.branches());
            int prerollFrames = Math.max(1,
                    (int) Math.ceil(pfb.channelOutputRateHz() * config.squelchPrerollMillis() / 1000.0));
            this.frameProcessor = new AirbandFrameProcessor(plan, preroll, prerollFrames,
                    pfb.channelOutputRateHz(), config.opusSampleRateHz(),
                    config.squelchOpenDb(), config.squelchCloseDb(),
                    config.squelchOpenConfirmMillis(), config.squelchCloseLookaheadMillis());
            this.status = frameProcessor.status();
            this.capture = new SoapyCaptureReader(new SoapyCaptureReader.Settings(
                    sdr.args(), sdr.sampleRateHz(), sdr.centerFrequencyHz(), sdr.gains(),
                    sdr.streamArgs(), sdr.deviceSettings()), captureQueue);
        }

        void start(AirbandFrameProcessor.AudioSink sink, DebugWindow debug,
                   Vdl2Worker vdl2Worker, IqTcpStreamWorker iqStreamWorker) {
            this.channelizer = new ChannelizerWorker(captureQueue, channelizedQueue, pfb, preroll, debug,
                    captureStats, vdl2Worker, iqStreamWorker);
            captureThread = Thread.ofPlatform().name("jarband-capture-" + index).start(capture);
            channelizerThread = Thread.ofPlatform().name("jarband-channelizer-" + index).start(channelizer);
            processorThread = Thread.ofPlatform().name("jarband-process-" + index)
                    .start(() -> runProcessLoop(sink));
        }

        private void runProcessLoop(AirbandFrameProcessor.AudioSink sink) {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    ChannelizedFrame frame = channelizedQueue.take();
                    if (frame.isPoison()) {
                        channelizer.throwIfFailed();
                        break;
                    }
                    frameProcessor.process(frame, sink);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                failure = t;
            } finally {
                done = true;
            }
        }

        void throwIfFailed() {
            if (failure != null) {
                throw new IllegalStateException("SDR " + index + " pipeline failed", failure);
            }
            if (channelizer != null) {
                channelizer.throwIfFailed();
            }
        }

        boolean isDone() {
            return done;
        }

        void stop() {
            capture.stop();
        }

        void shutdown() {
            interruptAndJoin(captureThread);
            interruptAndJoin(channelizerThread);
            interruptAndJoin(processorThread);
        }

        void close() {
            frameProcessor.close();
        }

        private static void interruptAndJoin(Thread thread) {
            if (thread == null) {
                return;
            }
            thread.interrupt();
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static int updateWaterfall(NativeSampleBlock block, FFT fft, WaterfallPanel waterfall, int fill) {
        int consumed = 0;
        int availableSamples = block.availableSampleCount();
        int fftSize = (int) fft.getSize();
        while (consumed < availableSamples) {
            int copied = Math.min(fftSize - fill, availableSamples - consumed);
            MemorySegment source = block.samples().asSlice((long) consumed * 2L * Float.BYTES,
                    (long) copied * 2L * Float.BYTES);
            MemorySegment target = fft.fft_in.asSlice((long) fill * 2L * Float.BYTES,
                    (long) copied * 2L * Float.BYTES);
            target.copyFrom(source);
            fill += copied;
            consumed += copied;

            if (fill == fftSize) {
                fft.execute();
                waterfall.addLine(fft);
                fill = 0;
            }
        }
        return fill;
    }

    private static void printChannelMap(PfbConfig pfb, ChannelPlan plan) {
        if (plan.channels().isEmpty()) {
            return;
        }
        printChannelMapLine("first", pfb, plan.channels().getFirst());
        printChannelMapLine("middle", pfb, plan.channels().get(plan.channels().size() / 2));
        printChannelMapLine("last", pfb, plan.channels().getLast());
    }

    private static void printChannelMapLine(String label, PfbConfig pfb, eu.lixko.jarband.dsp.channelizer.LogicalChannel channel) {
        int bin = channel.pfbBins()[channel.pfbBins().length / 2];
        System.out.printf("Channel map %s: %.6f MHz -> bin %,d (%.6f MHz)%n",
                label,
                channel.frequencyHz() / 1_000_000.0,
                bin,
                ChannelPlan.frequencyForBin(pfb, bin) / 1_000_000.0);
    }

    private static int countOpen(ChannelStatus status) {
        int open = 0;
        for (byte squelch : status.squelchState) {
            if (squelch == ChannelStatus.OPEN) {
                open++;
            }
        }
        return open;
    }

    private static float maxMargin(ChannelStatus status) {
        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < status.power.length; i++) {
            if (Float.isFinite(status.power[i]) && Float.isFinite(status.noiseFloor[i])) {
                max = Math.max(max, status.power[i] - status.noiseFloor[i]);
            }
        }
        return Float.isFinite(max) ? max : Float.NaN;
    }

    private static int countAboveMargin(ChannelStatus status, float marginDb) {
        int count = 0;
        for (int i = 0; i < status.power.length; i++) {
            if (Float.isFinite(status.power[i]) && Float.isFinite(status.noiseFloor[i])
                    && status.power[i] - status.noiseFloor[i] >= marginDb) {
                count++;
            }
        }
        return count;
    }

    private record DebugWindow(WaterfallPanel waterfall, ChannelActivityPanel activity,
                               ChannelSpectrumWaterfall channelSpectrum,
                               Vdl2IqWaterfall vdl2Waterfall) implements AutoCloseable {
        static DebugWindow open(ChannelPlan plan, PfbConfig pfb, ChannelStatus status,
                                boolean waterfallEnabled, boolean channelWaterfallEnabled,
                                boolean vdl2WaterfallEnabled, List<Integer> vdl2FrequenciesHz) throws Exception {
            WaterfallPanel waterfall = null;
            ChannelActivityPanel activity = null;
            ChannelSpectrumWaterfall channelSpectrum = null;
            Vdl2IqWaterfall vdl2Waterfall = vdl2WaterfallEnabled
                    ? new Vdl2IqWaterfall(vdl2FrequenciesHz)
                    : null;
            JLabel statusLabel = new JLabel("Click a channel activity segment");

            if (waterfallEnabled) {
                waterfall = new WaterfallPanel(1800, 720);
                waterfall.enableMouse();
                waterfall.setMinValue(-110.0f);
                waterfall.setMaxValue(-45.0f);
                waterfall.setZoomLevel(1.0);

                activity = new ChannelActivityPanel(plan, pfb, status, waterfall, statusLabel);
                channelSpectrum = channelWaterfallEnabled
                        ? new ChannelSpectrumWaterfall(activity)
                        : null;
            }

            if (!waterfallEnabled && vdl2Waterfall == null) {
                return new DebugWindow(null, null, null, null);
            }

            WaterfallPanel airbandWaterfall = waterfall;
            ChannelActivityPanel airbandActivity = activity;
            ChannelSpectrumWaterfall airbandChannelSpectrum = channelSpectrum;
            JLabel airbandStatusLabel = statusLabel;
            SwingUtilities.invokeAndWait(() -> {
                if (airbandWaterfall != null) {
                    JFrame frame = new JFrame("Jarband Airband Debug");
                    frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
                    JPanel bottom = new JPanel(new BorderLayout());
                    bottom.add(airbandActivity, BorderLayout.CENTER);
                    bottom.add(airbandStatusLabel, BorderLayout.SOUTH);
                    frame.add(airbandWaterfall, BorderLayout.CENTER);
                    frame.add(bottom, BorderLayout.SOUTH);
                    frame.pack();
                    frame.setVisible(true);
                }

                if (airbandChannelSpectrum != null) {
                    JFrame channelFrame = new JFrame("Jarband Selected Channel Spectrum");
                    channelFrame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
                    channelFrame.add(airbandChannelSpectrum.waterfall(), BorderLayout.CENTER);
                    channelFrame.pack();
                    channelFrame.setVisible(true);
                }

                if (vdl2Waterfall != null) {
                    vdl2Waterfall.open();
                }
            });
            return new DebugWindow(waterfall, activity, channelSpectrum, vdl2Waterfall);
        }

        Vdl2Processor.IqSink vdl2IqSink() {
            return vdl2Waterfall == null ? null : vdl2Waterfall::accept;
        }

        void repaintActivity() {
            if (activity != null) {
                SwingUtilities.invokeLater(activity::repaint);
            }
        }

        @Override
        public void close() throws Exception {
            if (channelSpectrum != null) {
                channelSpectrum.close();
            }
            if (vdl2Waterfall != null) {
                vdl2Waterfall.close();
            }
        }
    }

    private static final class ChannelizerWorker implements Runnable {
        private final ArrayBlockingQueue<NativeSampleBlock> input;
        private final ArrayBlockingQueue<ChannelizedFrame> output;
        private final PfbConfig pfb;
        private final ChannelizedFrameRing preroll;
        private final DebugWindow debug;
        private final CaptureStats captureStats;
        private final Vdl2Worker vdl2Worker;
        private final IqTcpStreamWorker iqStreamWorker;
        private volatile Throwable failure;

        ChannelizerWorker(ArrayBlockingQueue<NativeSampleBlock> input,
                          ArrayBlockingQueue<ChannelizedFrame> output,
                          PfbConfig pfb,
                          ChannelizedFrameRing preroll,
                          DebugWindow debug,
                          CaptureStats captureStats,
                          Vdl2Worker vdl2Worker,
                          IqTcpStreamWorker iqStreamWorker) {
            this.input = input;
            this.output = output;
            this.pfb = pfb;
            this.preroll = preroll;
            this.debug = debug;
            this.captureStats = captureStats;
            this.vdl2Worker = vdl2Worker;
            this.iqStreamWorker = iqStreamWorker;
        }

        @Override
        public void run() {
            try (LiquidPfbAnalyzer analyzer = new LiquidPfbAnalyzer(pfb)) {
                FFT waterfallFft = debug.waterfall() == null ? null : new FFT(WATERFALL_FFT_SIZE);
                int waterfallFill = 0;
                while (!Thread.currentThread().isInterrupted()) {
                    NativeSampleBlock block = input.take();
                    if (block.isPoison()) {
                        break;
                    }
                    captureStats.accept(block);
                    if (waterfallFft != null) {
                        waterfallFill = updateWaterfall(block, waterfallFft, debug.waterfall(), waterfallFill);
                    }
                    if (vdl2Worker != null) {
                        vdl2Worker.submit(block);
                    }
                    if (iqStreamWorker != null) {
                        iqStreamWorker.submit(block);
                    }
                    int frames = analyzer.framesIn(block);
                    for (int i = 0; i < frames; i++) {
                        ChannelizedFrame channelized = analyzer.execute(block, i, preroll);
                        if (debug.channelSpectrum() != null) {
                            debug.channelSpectrum().accept(channelized);
                        }
                        output.put(channelized);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                failure = t;
            } finally {
                if (vdl2Worker != null) {
                    vdl2Worker.stop();
                }
                if (iqStreamWorker != null) {
                    iqStreamWorker.stop();
                }
                signalDone();
            }
        }

        void throwIfFailed() {
            if (failure != null) {
                throw new IllegalStateException("Channelizer thread failed", failure);
            }
        }

        private void signalDone() {
            while (!output.offer(ChannelizedFrame.poison())) {
                output.poll();
            }
        }
    }

    private static final class IqTcpStreamWorker implements Runnable {
        private final IqTcpStreamer streamer;
        private final ArrayBlockingQueue<NativeSampleBlock> queue =
                new ArrayBlockingQueue<>(IQ_TCP_STREAM_QUEUE_CAPACITY);
        private volatile Throwable failure;
        private long droppedBlocks;

        IqTcpStreamWorker(IqTcpStreamer streamer) {
            this.streamer = streamer;
        }

        void submit(NativeSampleBlock block) {
            if (failure != null) {
                return;
            }
            if (!queue.offer(block)) {
                do {
                    queue.poll();
                    droppedBlocks++;
                } while (!queue.offer(block));
                if ((droppedBlocks & 0x3f) == 0) {
                    System.out.printf("I/Q stream dropped %,d stale blocks because streaming is behind%n",
                            droppedBlocks);
                }
            }
        }

        void stop() {
            while (!queue.offer(NativeSampleBlock.POISON)) {
                queue.poll();
            }
        }

        String statusAndReset() {
            long queueDropped = droppedBlocks;
            droppedBlocks = 0;
            IqTcpStreamer.Counters counters = streamer.countersAndReset();
            return String.format(java.util.Locale.ROOT,
                    "I/Q stream: %,d blocks, %,d samples, dropped %,d/%,d blocks, reconnects %,d, failures %,d, %s",
                    counters.blocksSent(),
                    counters.samplesSent(),
                    counters.blocksDropped(),
                    queueDropped,
                    counters.reconnects(),
                    counters.connectionFailures(),
                    counters.connected() ? "connected" : "offline");
        }

        void throwIfFailed() {
            if (failure != null) {
                throw new IllegalStateException("I/Q stream thread failed", failure);
            }
        }

        @Override
        public void run() {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    NativeSampleBlock block = queue.take();
                    if (block.isPoison()) {
                        break;
                    }
                    streamer.process(block);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                failure = t;
            } finally {
                streamer.close();
            }
        }
    }

    private static final class Vdl2Worker implements Runnable {
        private final Vdl2Processor processor;
        private final ArrayBlockingQueue<NativeSampleBlock> queue = new ArrayBlockingQueue<>(VDL2_QUEUE_CAPACITY);
        private volatile Throwable failure;
        private long droppedBlocks;

        Vdl2Worker(Vdl2Processor processor) {
            this.processor = processor;
        }

        void submit(NativeSampleBlock block) {
            if (failure != null) {
                return;
            }
            try {
                queue.put(block);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        void stop() {
            while (!queue.offer(NativeSampleBlock.POISON)) {
                queue.poll();
            }
        }

        String statusAndReset() {
            long dropped = droppedBlocks;
            droppedBlocks = 0;
            String status = processor.statusAndReset();
            if (dropped > 0) {
                status += String.format(java.util.Locale.ROOT, "%n  VDL2 worker dropped %,d stale blocks", dropped);
            }
            return status;
        }

        void throwIfFailed() {
            if (failure != null) {
                throw new IllegalStateException("VDL2 thread failed", failure);
            }
        }

        @Override
        public void run() {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    NativeSampleBlock block = queue.take();
                    if (block.isPoison()) {
                        break;
                    }
                    processor.process(block);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                failure = t;
            } finally {
                try {
                    processor.close();
                } catch (Exception e) {
                    if (failure == null) {
                        failure = e;
                    }
                }
            }
        }
    }

    private static final class ChannelSpectrumWaterfall implements AutoCloseable {
        private static final int NEIGHBOR_BINS = 129;

        private final ChannelActivityPanel activity;
        private final WaterfallPanel waterfall = new WaterfallPanel(900, 360);
        private final float[] line = new float[NEIGHBOR_BINS];
        private int channelId = -1;

        ChannelSpectrumWaterfall(ChannelActivityPanel activity) {
            this.activity = activity;
            waterfall.setMinValue(-80.0f);
            waterfall.setMaxValue(20.0f);
            waterfall.setZoomLevel(1.0);
        }

        WaterfallPanel waterfall() {
            return waterfall;
        }

        void accept(ChannelizedFrame frame) {
            LogicalChannel channel = activity.selectedChannel();
            if (channel == null) {
                return;
            }
            if (channel.id() != channelId) {
                channelId = channel.id();
            }

            int centerBin = channel.pfbBins()[channel.pfbBins().length / 2];
            int half = NEIGHBOR_BINS / 2;
            for (int x = 0; x < line.length; x++) {
                int relativeBin = x - half;
                int bin = Math.floorMod(centerBin + relativeBin, frame.branchCount());
                float i = frame.i(bin);
                float q = frame.q(bin);
                line[x] = 10.0f * (float) Math.log10(i * i + q * q + 1.0e-20f);
            }
            waterfall.addLine(line);
        }

        @Override
        public void close() {
        }
    }

    private static final class Vdl2IqWaterfall implements AutoCloseable {
        private final List<Integer> frequenciesHz;
        private final WaterfallPanel waterfall = new WaterfallPanel(900, 360);
        private volatile JFrame frame;
        private volatile boolean closed;
        private FFT fft;
        private int fill;

        Vdl2IqWaterfall(List<Integer> frequenciesHz) {
            this.frequenciesHz = List.copyOf(frequenciesHz);
            waterfall.setMinValue(-115.0f);
            waterfall.setMaxValue(-35.0f);
            waterfall.setZoomLevel(1.0);
        }

        void open() {
            frame = new JFrame("Jarband VDL2 Resampled I/Q Spectrum");
            frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
            frame.add(waterfall, BorderLayout.CENTER);
            frame.add(new JLabel(labelText()), BorderLayout.SOUTH);
            frame.pack();
            frame.setVisible(true);
        }

        public void accept(MemorySegment samples, int sampleCount) {
            if (closed || sampleCount == 0) {
                return;
            }
            if (fft == null) {
                fft = new FFT(VDL2_WATERFALL_FFT_SIZE);
            }
            int consumed = 0;
            while (consumed < sampleCount) {
                int copied = Math.min(VDL2_WATERFALL_FFT_SIZE - fill, sampleCount - consumed);
                MemorySegment source = samples.asSlice((long) consumed * 2L * Float.BYTES,
                        (long) copied * 2L * Float.BYTES);
                MemorySegment target = fft.fft_in.asSlice((long) fill * 2L * Float.BYTES,
                        (long) copied * 2L * Float.BYTES);
                target.copyFrom(source);
                fill += copied;
                consumed += copied;

                if (fill == VDL2_WATERFALL_FFT_SIZE) {
                    fft.execute();
                    waterfall.addLine(fft);
                    fill = 0;
                }
            }
        }

        @Override
        public void close() {
            closed = true;
            if (fft != null) {
                try {
                    fft.close();
                } catch (Exception e) {
                    // Debug display cleanup should not take down recorder shutdown.
                }
            }
            JFrame currentFrame = frame;
            if (currentFrame != null) {
                SwingUtilities.invokeLater(currentFrame::dispose);
            }
        }

        private String labelText() {
            if (frequenciesHz.isEmpty()) {
                return "Resampled VDL2 I/Q FFT; no VDL2 channels configured";
            }
            StringBuilder label = new StringBuilder("Resampled VDL2 I/Q FFT; VDL2 channels: ");
            for (int i = 0; i < frequenciesHz.size(); i++) {
                if (i > 0) {
                    label.append("  ");
                }
                label.append(String.format(java.util.Locale.ROOT, "%.3f",
                        frequenciesHz.get(i) / 1_000_000.0));
            }
            return label.toString();
        }
    }

    private static final class CaptureStats {
        private static final int SAMPLE_STRIDE = 16;
        private static final float NEAR_FULL_SCALE_SQUARED = 0.98f * 0.98f;

        private long samples;
        private long nearFullScale;
        private double sumSquares;
        private float peak;

        synchronized void accept(NativeSampleBlock block) {
            MemorySegment samplesSegment = block.samples();
            int availableSamples = block.availableSampleCount();
            for (int n = 0; n < availableSamples; n += SAMPLE_STRIDE) {
                float i = samplesSegment.getAtIndex(java.lang.foreign.ValueLayout.JAVA_FLOAT, n * 2L);
                float q = samplesSegment.getAtIndex(java.lang.foreign.ValueLayout.JAVA_FLOAT, n * 2L + 1L);
                float magnitudeSquared = i * i + q * q;
                samples++;
                sumSquares += magnitudeSquared;
                peak = Math.max(peak, Math.max(Math.abs(i), Math.abs(q)));
                if (Math.abs(i) >= 0.98f || Math.abs(q) >= 0.98f
                        || magnitudeSquared >= NEAR_FULL_SCALE_SQUARED) {
                    nearFullScale++;
                }
            }
        }

        synchronized String statusAndReset() {
            double rms = samples == 0 ? 0.0 : Math.sqrt(sumSquares / samples);
            double clippedPercent = samples == 0 ? 0.0 : nearFullScale * 100.0 / samples;
            String status = String.format(java.util.Locale.ROOT,
                    "RF input sampled-rms %.4f peak %.4f full-scale %.3f%%",
                    rms, peak, clippedPercent);
            samples = 0;
            nearFullScale = 0;
            sumSquares = 0.0;
            peak = 0.0f;
            return status;
        }
    }
}

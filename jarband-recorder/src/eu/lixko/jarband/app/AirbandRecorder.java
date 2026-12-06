package eu.lixko.jarband.app;

import java.awt.BorderLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;

import eu.lixko.jarband.fft.FFT;
import eu.lixko.jarband.capture.CaptureStats;
import eu.lixko.jarband.capture.NativeBlockPool;
import eu.lixko.jarband.capture.NativeSampleBlock;
import eu.lixko.jarband.capture.SdrConfig;
import eu.lixko.jarband.capture.SoapyCaptureReader;
import eu.lixko.jarband.dsp.airband.AirbandFrameProcessor;
import eu.lixko.jarband.dsp.airband.AirbandFrameProcessor.ChannelStatus;
import eu.lixko.jarband.dsp.airband.ChannelMerger;
import eu.lixko.jarband.dsp.channelizer.ChannelPlan;
import eu.lixko.jarband.dsp.channelizer.ChannelizedFrameRing;
import eu.lixko.jarband.dsp.channelizer.ChannelizedFrame;
import eu.lixko.jarband.dsp.channelizer.LiquidPfbAnalyzer;
import eu.lixko.jarband.dsp.channelizer.RasterChannelizer;
import eu.lixko.jarband.dsp.channelizer.RasterFrontEnd;
import eu.lixko.jarband.dsp.channelizer.RasterVoiceRing;
import eu.lixko.jarband.dsp.channelizer.LogicalChannel;
import eu.lixko.jarband.dsp.channelizer.PfbConfig;
import eu.lixko.jarband.dsp.acars.AcarsChannelProcessor;
import eu.lixko.jarband.dsp.acars.AcarsFifoSink;
import eu.lixko.jarband.dsp.acars.AcarsProcessor;
import eu.lixko.jarband.dsp.vdl2.IqTcpStreamer;
import eu.lixko.jarband.dsp.vdl2.DumpVdl2ChannelProcessor;
import eu.lixko.jarband.dsp.vdl2.Vdl2Processor;
import eu.lixko.jarband.gui.ChannelActivityPanel;
import eu.lixko.jarband.swing.WaterfallPanel;
import eu.lixko.jarband.recording.RecorderBank;
import eu.lixko.jarband.web.AirbandWebServer;
import eu.lixko.jarband.web.LiveAudioHub;
import eu.lixko.jarband.web.LiveSpectrum;
import eu.lixko.jarband.web.auth.WebAuth;
import eu.lixko.jsoapy.util.NativeUtils;

public final class AirbandRecorder {
    private static final int WATERFALL_FFT_SIZE = 262_144;
    private static final int VDL2_WATERFALL_FFT_SIZE = 32_768;
    private static final int CHANNELIZED_QUEUE_CAPACITY = 64;
    private static final int VDL2_QUEUE_CAPACITY = 512;
    private static final int ACARS_QUEUE_CAPACITY = 512;
    private static final int IQ_TCP_STREAM_QUEUE_CAPACITY = 4;

    private AirbandRecorder() {}

    public static void main(String[] args) throws Exception {
        NativeUtils.loadLibrary();

        Path configPath = args.length == 0 ? AirbandConfig.DEFAULT_PATH : Path.of(args[0]);
        AirbandConfig config = AirbandConfig.load(configPath);

        List<SdrConfig> sdrConfigs = config.sdrs();
        int sdrCount = sdrConfigs.size();

        // One channel plan per SDR, then a merged plan with a single recording slot per frequency.
        // Only the primary SDR has a raster front end, so only its 25 kHz channels come off the
        // bank; the same frequency seen by a secondary SDR stays on the three-bin fallback and the
        // merger arbitrates between them as it always has.
        boolean rasterVoice = !config.merge25kHzFrequencies().isEmpty();

        List<PfbConfig> pfbs = new ArrayList<>(sdrCount);
        List<ChannelPlan> plans = new ArrayList<>(sdrCount);
        for (int s = 0; s < sdrCount; s++) {
            SdrConfig sdr = sdrConfigs.get(s);
            PfbConfig pfb = PfbConfig.forAirband(sdr.sampleRateHz(), sdr.centerFrequencyHz());
            pfbs.add(pfb);
            plans.add(ChannelPlan.visibleAirband(pfb, config.merge25kHzFrequencies(),
                    config.skipChannels(), rasterVoice && s == 0));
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

        List<Integer> voiceFrequenciesHz = plans.get(0).rasterVoiceFrequenciesHz();
        RasterVoiceRing voiceRing = voiceFrequenciesHz.isEmpty() ? null
                : new RasterVoiceRing(voiceFrequenciesHz.size(), ringFramesBySdr[0],
                        RasterChannelizer.RASTER_HZ);
        RasterFrontEnd rasterFrontEnd = config.vdl2Enabled() || config.acarsEnabled() || voiceRing != null
                ? new RasterFrontEnd(config.sampleRateHz(), config.centerFrequencyHz(),
                        config.vdl2Enabled() ? config.vdl2FrequenciesHz() : List.of(),
                        config.acarsEnabled() ? config.acarsFrequenciesHz() : List.of(),
                        voiceFrequenciesHz, DumpVdl2ChannelProcessor.DEMOD_SAMPLE_RATE,
                        RasterFrontEnd.DEFAULT_SEMI_LENGTH, SoapyCaptureReader.OUTPUT_BLOCK_SAMPLES)
                : null;
        if (rasterFrontEnd != null) {
            System.out.print(rasterFrontEnd.describe());
        }

        // Each SDR runs an independent capture -> channelize -> squelch pipeline. The primary
        // SDR (index 0) additionally drives VDL2, the I/Q stream and the debug waterfall.
        List<SdrPipeline> pipelines = new ArrayList<>(sdrCount);
        for (int s = 0; s < sdrCount; s++) {
            pipelines.add(new SdrPipeline(s, sdrConfigs.get(s), config, plans.get(s), pfbs.get(s),
                    ringFramesBySdr[s], s == 0 ? rasterFrontEnd : null,
                    s == 0 ? voiceRing : null));
        }

        ChannelStatus primaryStatus = pipelines.get(0).status;
        DebugWindow debug = DebugWindow.open(plans.get(0), pfbs.get(0), primaryStatus,
                config.waterfall(), config.channelWaterfall());
        StationDirectory stations = StationDirectory.watching(StationDirectory.DEFAULT_PATH);
        if (!stations.stations().isEmpty()) {
            System.out.printf("Station labels: %,d channels from %s%n",
                    stations.stations().size(), StationDirectory.DEFAULT_PATH);
        }
        LiveAudioHub liveAudio = new LiveAudioHub(mergedPlan, stations);
        // One per SDR, indexed like the pipelines. Built here on the main thread because they plan
        // their FFTs as they are built.
        var spectra = new ArrayList<LiveSpectrum>(sdrCount);
        if (config.webEnabled() && config.webSpectrum()) {
            for (int s = 0; s < sdrCount; s++) {
                SdrConfig sdr = sdrConfigs.get(s);
                spectra.add(new LiveSpectrum(s, sdr.centerFrequencyHz(), sdr.sampleRateHz(),
                        config.webSpectrumFftSize(), config.webSpectrumLinesPerSecond()));
            }
        }
        AirbandWebServer web = config.webEnabled()
                ? new AirbandWebServer(config.webHost(), config.webPort(), config.webRecentChannelLimit(),
                        config.outputDirectory(), liveAudio, config.opusSampleRateHz(), config.opusFrameMillis(),
                        spectra, WebAuth.open(config.webAuth(), config.webAuthFile(), config.webPublicOrigin(),
                                config.webTrustedProxies(), config.webHost()))
                : null;
        if (web != null) {
            System.out.printf("Airband web dashboard: http://%s:%d/airband/%n", config.webHost(), config.webPort());
        }
        if (!spectra.isEmpty()) {
            System.out.printf(java.util.Locale.ROOT, "Airband web waterfall: http://%s:%d/airband/spectrum.html "
                            + "(%,d-point FFT, %.1f lines/s)%n", config.webHost(), config.webPort(),
                    config.webSpectrumFftSize(), spectra.get(0).linesPerSecond());
        }

        Vdl2Processor vdl2 = !config.vdl2Enabled() ? null
                : new Vdl2Processor(config.vdl2FrequenciesHz(), config.vdl2Output(),
                        DumpVdl2ChannelProcessor.DEMOD_SAMPLE_RATE,
                        config.vdl2SyncThreshold(), config.vdl2MaxPpm(), config.vdl2MatchedFilter(),
                        config.vdl2SymbolMaxBatchSymbols(),
                        config.vdl2SymbolBurstStartFlushSymbols(),
                        config.vdl2SymbolMaxBatchMillis());
        Vdl2Worker vdl2Worker = vdl2 == null ? null
                : new Vdl2Worker(vdl2, config.vdl2FrequenciesHz().size());
        if (vdl2 != null) {
            System.out.printf("VDL2 demod enabled (primary SDR), 25 kHz raster front end%n"
                            + "  %,d channels, sync threshold %.2f, max ppm %.1f, first flush %,d sym, "
                            + "batch %,d sym/%,d ms, symbols -> %s:%d%n",
                    config.vdl2FrequenciesHz().size(),
                    config.vdl2SyncThreshold(),
                    config.vdl2MaxPpm(),
                    config.vdl2SymbolBurstStartFlushSymbols(),
                    config.vdl2SymbolMaxBatchSymbols(),
                    config.vdl2SymbolMaxBatchMillis(),
                    config.vdl2Output().getHostString(),
                    config.vdl2Output().getPort());
        }
        IqTcpStreamWorker iqStreamWorker = !config.vdl2IqStreamEnabled() ? null
                : new IqTcpStreamWorker(new IqTcpStreamer(config.sampleRateHz(),
                        config.centerFrequencyHz(), config.vdl2IqStreamCenterHz(),
                        config.vdl2IqStreamSampleRateHz(), config.vdl2IqStreamOutput()));
        AcarsProcessor acars = null;
        if (config.acarsEnabled()) {
            AcarsFifoSink acarsSink = new AcarsFifoSink(config.acarsFifoPath(), config.acarsFormat(),
                    config.acarsGain(), config.acarsFrequenciesHz().size());
            acars = new AcarsProcessor(config.acarsFrequenciesHz(),
                    RasterFrontEnd.ACARS_RATE_HZ, config.acarsChannelFilter(), acarsSink);
            System.out.printf("ACARS audio enabled (primary SDR), 25 kHz raster front end%n"
                            + "  %,d channels at %d Hz -> %s%n"
                            + "  decode with: acarsdec %s ...%n",
                    config.acarsFrequenciesHz().size(),
                    AcarsChannelProcessor.AUDIO_RATE_HZ,
                    config.acarsFifoPath(), acarsSink.acarsdecInput());
        }
        AcarsWorker acarsWorker = acars == null ? null
                : new AcarsWorker(acars, config.acarsFrequenciesHz().size());
        if (config.vdl2IqStreamEnabled()) {
            System.out.printf("I/Q S16_LE stream enabled: center %.6f MHz, %.3f MSps -> %s:%d%n",
                    config.vdl2IqStreamCenterHz() / 1_000_000.0,
                    config.vdl2IqStreamSampleRateHz() / 1_000_000.0,
                    config.vdl2IqStreamOutput().getHostString(),
                    config.vdl2IqStreamOutput().getPort());
        }

        RecorderBank recorders = new RecorderBank(config.outputDirectory(), mergedPlan, true,
                config.opusSampleRateHz(), config.opusBitrateBps(),
                config.opusFrameMillis(), config.opusComplexity(), liveAudio);
        ChannelMerger merger = new ChannelMerger(mergedPlan.size(), sdrCount, recorders);
        Thread vdl2Thread = null;
        Thread acarsThread = null;
        Thread iqStreamThread = null;
        var spectrumThreads = new ArrayList<Thread>(spectra.size());
        try {
            if (web != null) {
                web.start();
            }
            if (vdl2Worker != null) {
                vdl2Thread = Thread.ofPlatform().name("jarband-vdl2").start(vdl2Worker);
            }
            if (acarsWorker != null) {
                acarsThread = Thread.ofPlatform().name("jarband-acars").start(acarsWorker);
            }
            if (iqStreamWorker != null) {
                iqStreamThread = Thread.ofPlatform().name("jarband-iq-stream").start(iqStreamWorker);
            }
            for (LiveSpectrum spectrum : spectra) {
                spectrumThreads.add(Thread.ofPlatform().name("jarband-spectrum-" + spectrum.index())
                        .daemon(true).start(spectrum));
            }
            for (int s = 0; s < sdrCount; s++) {
                AirbandFrameProcessor.AudioSink sink = merger.sinkFor(s, merged.localToGlobal()[s]);
                DebugWindow pipelineDebug = s == 0 ? debug : new DebugWindow(null, null, null);
                Vdl2Worker pipelineVdl2 = s == 0 ? vdl2Worker : null;
                AcarsWorker pipelineAcars = s == 0 ? acarsWorker : null;
                IqTcpStreamWorker pipelineIq = s == 0 ? iqStreamWorker : null;
                pipelines.get(s).start(sink, pipelineDebug, pipelineVdl2, pipelineAcars, pipelineIq,
                        spectra.isEmpty() ? null : spectra.get(s));
            }

            long lastStatusNanos = System.nanoTime();
            long statsIntervalNanos = config.statsIntervalSeconds() * 1_000_000_000L;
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
                if (acarsWorker != null) {
                    acarsWorker.throwIfFailed();
                }
                if (iqStreamWorker != null) {
                    iqStreamWorker.throwIfFailed();
                }
                for (LiveSpectrum spectrum : spectra) {
                    spectrum.throwIfFailed();
                }
                if (anyDone) {
                    break;
                }
                long now = System.nanoTime();
                if (now - lastRepaintNanos > 100_000_000L) {
                    lastRepaintNanos = now;
                    debug.repaintActivity();
                }
                if (statsIntervalNanos > 0 && now - lastStatusNanos > statsIntervalNanos) {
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
                    if (acarsWorker != null) {
                        System.out.println(acarsWorker.statusAndReset());
                    }
                    if (iqStreamWorker != null) {
                        System.out.println(iqStreamWorker.statusAndReset());
                    }
                    for (LiveSpectrum spectrum : spectra) {
                        String spectrumStatus = spectrum.statusAndReset();
                        if (spectrumStatus != null) {
                            System.out.println(spectrumStatus);
                        }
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
            if (acarsWorker != null) {
                acarsWorker.stop();
            }
            if (iqStreamWorker != null) {
                iqStreamWorker.stop();
            }
            for (LiveSpectrum spectrum : spectra) {
                spectrum.stop();
            }
            for (SdrPipeline pipeline : pipelines) {
                pipeline.shutdown();
            }
            if (vdl2Thread != null) {
                vdl2Thread.interrupt();
                vdl2Thread.join(1000);
            }
            if (acarsThread != null) {
                acarsThread.interrupt();
                acarsThread.join(1000);
            }
            if (iqStreamThread != null) {
                iqStreamThread.interrupt();
                iqStreamThread.join(1000);
            }
            for (Thread thread : spectrumThreads) {
                thread.interrupt();
                thread.join(1000);
            }
            for (LiveSpectrum spectrum : spectra) {
                closeQuietly(spectrum);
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
        /** Primary SDR only: the shared 25 kHz bank, and the voice channels taken off it. */
        private final RasterFrontEnd rasterFrontEnd;
        private final RasterVoiceRing voiceRing;
        private final AirbandFrameProcessor frameProcessor;
        private final NativeBlockPool captureBlocks =
                new NativeBlockPool(SoapyCaptureReader.DEFAULT_POOL_BLOCKS,
                        SoapyCaptureReader.OUTPUT_BLOCK_SAMPLES);
        private ChannelizerWorker channelizer;
        private Thread captureThread;
        private Thread channelizerThread;
        private Thread processorThread;
        private volatile Throwable failure;
        private volatile boolean done;

        SdrPipeline(int index, SdrConfig sdr, AirbandConfig config, ChannelPlan plan, PfbConfig pfb,
                    int ringFrames, RasterFrontEnd rasterFrontEnd, RasterVoiceRing voiceRing) {
            this.index = index;
            this.pfb = pfb;
            this.plan = plan;
            this.rasterFrontEnd = rasterFrontEnd;
            this.voiceRing = voiceRing;
            this.preroll = new ChannelizedFrameRing(ringFrames, pfb.branches());
            int prerollFrames = Math.max(1,
                    (int) Math.ceil(pfb.channelOutputRateHz() * config.squelchPrerollMillis() / 1000.0));
            this.frameProcessor = new AirbandFrameProcessor(plan, preroll, voiceRing, prerollFrames,
                    pfb.channelOutputRateHz(), config.opusSampleRateHz(),
                    config.squelchOpenDb(), config.squelchCloseDb(),
                    config.squelchOpenConfirmMillis(), config.squelchCloseLookaheadMillis());
            this.status = frameProcessor.status();
            this.capture = new SoapyCaptureReader(sdr.captureSettings(), captureQueue, captureBlocks);
        }

        void start(AirbandFrameProcessor.AudioSink sink, DebugWindow debug,
                   Vdl2Worker vdl2Worker, AcarsWorker acarsWorker, IqTcpStreamWorker iqStreamWorker,
                   LiveSpectrum spectrum) {
            this.channelizer = new ChannelizerWorker(captureQueue, channelizedQueue, pfb, preroll, debug,
                    captureStats, vdl2Worker, acarsWorker, iqStreamWorker, spectrum, rasterFrontEnd, voiceRing);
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
            capture.throwIfFailed();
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
            if (rasterFrontEnd != null) {
                rasterFrontEnd.close();
            }
            frameProcessor.close();
            captureBlocks.close();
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
                               ChannelSpectrumWaterfall channelSpectrum) implements AutoCloseable {
        static DebugWindow open(ChannelPlan plan, PfbConfig pfb, ChannelStatus status,
                                boolean waterfallEnabled, boolean channelWaterfallEnabled)
                throws Exception {
            WaterfallPanel waterfall = null;
            ChannelActivityPanel activity = null;
            ChannelSpectrumWaterfall channelSpectrum = null;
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

            if (!waterfallEnabled) {
                return new DebugWindow(null, null, null);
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
            });
            return new DebugWindow(waterfall, activity, channelSpectrum);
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
        private final AcarsWorker acarsWorker;
        private final IqTcpStreamWorker iqStreamWorker;
        /** Null when the browser waterfall is off. */
        private final LiveSpectrum spectrum;
        private final RasterFrontEnd rasterFrontEnd;
        private final RasterVoiceRing voiceRing;
        /** One thread, so the bank's buffers stay single-owner and blocks keep their order. */
        private final ExecutorService rasterExecutor = Executors.newSingleThreadExecutor(
                r -> Thread.ofPlatform().name("jarband-raster").daemon(true).unstarted(r));
        private final ChannelizedFrame[] pending;
        private volatile Throwable failure;

        ChannelizerWorker(ArrayBlockingQueue<NativeSampleBlock> input,
                          ArrayBlockingQueue<ChannelizedFrame> output,
                          PfbConfig pfb,
                          ChannelizedFrameRing preroll,
                          DebugWindow debug,
                          CaptureStats captureStats,
                          Vdl2Worker vdl2Worker,
                          AcarsWorker acarsWorker,
                          IqTcpStreamWorker iqStreamWorker,
                          LiveSpectrum spectrum,
                          RasterFrontEnd rasterFrontEnd,
                          RasterVoiceRing voiceRing) {
            this.rasterFrontEnd = rasterFrontEnd;
            this.voiceRing = voiceRing;
            this.input = input;
            this.output = output;
            this.pfb = pfb;
            this.preroll = preroll;
            this.debug = debug;
            this.captureStats = captureStats;
            this.vdl2Worker = vdl2Worker;
            this.acarsWorker = acarsWorker;
            this.iqStreamWorker = iqStreamWorker;
            this.spectrum = spectrum;
            this.pending = new ChannelizedFrame[
                    SoapyCaptureReader.OUTPUT_BLOCK_SAMPLES / pfb.branches() + 1];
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
                    try {
                        captureStats.accept(block);
                        if (waterfallFft != null) {
                            waterfallFill = updateWaterfall(block, waterfallFft, debug.waterfall(), waterfallFill);
                        }
                        // The 25 kHz bank runs on its own thread, in parallel with the airband bank
                        // below rather than in front of it: the two are independent banks over the same
                        // block, and running both here put a second full-band polyphase filter on the
                        // one thread that has to keep the airband frame clock.
                        int frames = analyzer.framesIn(block);
                        Future<?> raster = submitRaster(block, frames);
                        if (iqStreamWorker != null) {
                            iqStreamWorker.submit(block.retain());
                        }
                        if (spectrum != null && spectrum.wanted()) {
                            spectrum.submit(block.retain());
                        }
                        for (int i = 0; i < frames; i++) {
                            pending[i] = analyzer.execute(block, i, preroll);
                        }
                        // The voice ring is written by the raster thread and read by the audio thread
                        // off these frames, so the frames go out only once that block's samples are in.
                        await(raster);
                        for (int i = 0; i < frames; i++) {
                            if (debug.channelSpectrum() != null) {
                                debug.channelSpectrum().accept(pending[i]);
                            }
                            output.put(pending[i]);
                            pending[i] = null;
                        }
                    } finally {
                        block.release();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                failure = t;
            } finally {
                rasterExecutor.shutdownNow();
                if (vdl2Worker != null) {
                    vdl2Worker.stop();
                }
                if (acarsWorker != null) {
                    acarsWorker.stop();
                }
                if (iqStreamWorker != null) {
                    iqStreamWorker.stop();
                }
                signalDone();
            }
        }

        /**
         * Runs the 25 kHz bank over one block on the raster thread, files its voice samples, and
         * hands the mode workers their channels. Everything that reads the bank's output for a
         * block happens in here, so the bank's buffers are only ever touched by one thread.
         *
         * <p>The frame sequences this block will occupy are known before the airband bank runs --
         * frames are appended to the preroll ring in order, one per execute -- so the voice ring
         * can be filled from here without waiting for the frames themselves.
         */
        private Future<?> submitRaster(NativeSampleBlock block, int frames) {
            if (rasterFrontEnd == null) {
                return null;
            }
            long baseSequence = preroll.nextSequence();
            return rasterExecutor.submit(() -> {
                rasterFrontEnd.process(block);
                if (voiceRing != null) {
                    // Exactly SAMPLES_PER_FRAME raster samples per airband frame: both banks
                    // divide the same input rate, 960 branches against 320.
                    for (int i = 0; i < frames; i++) {
                        voiceRing.append(baseSequence + i, rasterFrontEnd,
                                i * RasterVoiceRing.SAMPLES_PER_FRAME, block.capturedNanos());
                    }
                }
                if (vdl2Worker != null) {
                    vdl2Worker.submitChannels(rasterFrontEnd);
                }
                if (acarsWorker != null) {
                    acarsWorker.submitChannels(rasterFrontEnd);
                }
            });
        }

        private void await(Future<?> raster) throws InterruptedException {
            if (raster == null) {
                return;
            }
            try {
                raster.get();
            } catch (ExecutionException e) {
                throw new IllegalStateException("Raster thread failed", e.getCause());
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
        private volatile boolean stopped;
        private long droppedBlocks;

        IqTcpStreamWorker(IqTcpStreamer streamer) {
            this.streamer = streamer;
        }

        void submit(NativeSampleBlock block) {
            if (failure != null || stopped) {
                block.release();
                return;
            }
            if (!queue.offer(block)) {
                do {
                    NativeSampleBlock stale = queue.poll();
                    if (stale != null) {
                        stale.release();
                    }
                    droppedBlocks++;
                } while (!queue.offer(block));
                if ((droppedBlocks & 0x3f) == 0) {
                    System.out.printf("I/Q stream dropped %,d stale blocks because streaming is behind%n",
                            droppedBlocks);
                }
            }
        }

        void stop() {
            stopped = true;
            while (!queue.offer(NativeSampleBlock.POISON)) {
                NativeSampleBlock stale = queue.poll();
                if (stale != null) {
                    stale.release();
                }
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
                    try {
                        streamer.process(block);
                    } finally {
                        block.release();
                    }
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

    /**
     * One block of already-channelized baseband, handed from the channelizer thread -- which owns
     * the bank -- to the thread that consumes it. Used by both the VDL2 and the ACARS workers;
     * carriers are pooled and returned after use, so the steady state allocates nothing.
     */
    private static final class ChannelBlock {
        static final ChannelBlock POISON = new ChannelBlock();
        final float[][] iq;
        final int[] counts;
        long blockStartNanos;

        ChannelBlock(int channels, int capacitySamples) {
            this.iq = new float[channels][capacitySamples * 2];
            this.counts = new int[channels];
        }

        private ChannelBlock() {
            this.iq = null;
            this.counts = null;
        }

        /**
         * Copies one channel in, widening the carrier if the block is larger than the pool was
         * sized for. Truncating instead would put a hole in a stream both decoders read as
         * continuous, and a carrier that has grown once is pooled at its new size.
         */
        void copyIn(int channel, MemorySegment source, int samples) {
            if (iq[channel].length < samples * 2) {
                iq[channel] = new float[samples * 2];
            }
            counts[channel] = samples;
            MemorySegment.copy(source, ValueLayout.JAVA_FLOAT, 0, iq[channel], 0, samples * 2);
        }

        boolean isPoison() {
            return counts == null;
        }
    }

    private static final class Vdl2Worker implements Runnable {
        /** Initial carrier size: headroom over the per-channel samples a capture block produces. */
        private static final int RASTER_BLOCK_CAPACITY = 2_048;

        private final Vdl2Processor processor;
        private final int channels;
        private final ArrayBlockingQueue<ChannelBlock> channelQueue =
                new ArrayBlockingQueue<>(VDL2_QUEUE_CAPACITY);
        private final ArrayBlockingQueue<ChannelBlock> freeBlocks =
                new ArrayBlockingQueue<>(VDL2_QUEUE_CAPACITY + 2);
        private volatile Throwable failure;
        private long droppedBlocks;

        Vdl2Worker(Vdl2Processor processor, int channels) {
            this.processor = processor;
            this.channels = channels;
            for (int i = 0; i < VDL2_QUEUE_CAPACITY + 2; i++) {
                freeBlocks.add(new ChannelBlock(channels, RASTER_BLOCK_CAPACITY));
            }
        }

        /**
         * Copies this block's VDL2 channels out of the shared bank. Never blocks: the bank is on
         * the channelizer thread, and stalling that to wait for the demodulator would back up the
         * airband path, which is the one with a hard real-time requirement.
         */
        void submitChannels(RasterFrontEnd front) {
            if (failure != null) {
                return;
            }
            ChannelBlock carrier = freeBlocks.poll();
            if (carrier == null) {
                droppedBlocks++;
                return;
            }
            carrier.blockStartNanos = front.blockStartNanos();
            for (int c = 0; c < channels; c++) {
                carrier.copyIn(c, front.vdl2Samples(c), front.vdl2SampleCount(c));
            }
            if (!channelQueue.offer(carrier)) {
                freeBlocks.offer(carrier);
                droppedBlocks++;
            }
        }

        void stop() {
            while (!channelQueue.offer(ChannelBlock.POISON)) {
                channelQueue.poll();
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
                    ChannelBlock carrier = channelQueue.take();
                    if (carrier.isPoison()) {
                        break;
                    }
                    try {
                        processor.processChannels(carrier.iq, carrier.counts,
                                carrier.blockStartNanos);
                    } finally {
                        freeBlocks.offer(carrier);
                    }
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

    /**
     * Feeds the ACARS chain from the primary SDR on its own thread, mirroring {@link Vdl2Worker}.
     * The queue is bounded and {@code put} blocks, so a stalled ACARS chain slows the channelizer
     * rather than silently skipping blocks -- the envelope stream has to stay continuous for
     * acarsdec's bit clock and noise-floor tracking.
     */
    private static final class AcarsWorker implements Runnable {
        /** Initial carrier size: headroom over the samples per channel a capture block gives at 48 kHz. */
        private static final int RASTER_BLOCK_CAPACITY = 1_024;

        private final AcarsProcessor processor;
        private final int channels;
        private final ArrayBlockingQueue<ChannelBlock> channelQueue =
                new ArrayBlockingQueue<>(ACARS_QUEUE_CAPACITY);
        private final ArrayBlockingQueue<ChannelBlock> freeBlocks =
                new ArrayBlockingQueue<>(ACARS_QUEUE_CAPACITY + 2);
        private volatile Throwable failure;

        AcarsWorker(AcarsProcessor processor, int channels) {
            this.processor = processor;
            this.channels = channels;
            for (int i = 0; i < ACARS_QUEUE_CAPACITY + 2; i++) {
                freeBlocks.add(new ChannelBlock(channels, RASTER_BLOCK_CAPACITY));
            }
        }

        /**
         * Copies this block's ACARS channels out of the shared bank. Unlike the VDL2 handoff this
         * one blocks rather than dropping: acarsdec derives its bit clock and noise floor from a
         * continuous envelope stream, so a gap is worse than back-pressure on the channelizer.
         */
        void submitChannels(RasterFrontEnd front) {
            if (failure != null) {
                return;
            }
            try {
                ChannelBlock carrier = freeBlocks.take();
                carrier.blockStartNanos = front.blockStartNanos();
                for (int c = 0; c < channels; c++) {
                    carrier.copyIn(c, front.acarsSamples(c), front.acarsSampleCount(c));
                }
                channelQueue.put(carrier);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        void stop() {
            while (!channelQueue.offer(ChannelBlock.POISON)) {
                channelQueue.poll();
            }
        }

        String statusAndReset() {
            return processor.statusAndReset();
        }

        void throwIfFailed() {
            if (failure != null) {
                throw new IllegalStateException("ACARS thread failed", failure);
            }
        }

        @Override
        public void run() {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    ChannelBlock carrier = channelQueue.take();
                    if (carrier.isPoison()) {
                        break;
                    }
                    try {
                        int max = 0;
                        for (int count : carrier.counts) {
                            max = Math.max(max, count);
                        }
                        processor.processChannels(carrier.iq, carrier.counts, max);
                    } finally {
                        freeBlocks.put(carrier);
                    }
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
}

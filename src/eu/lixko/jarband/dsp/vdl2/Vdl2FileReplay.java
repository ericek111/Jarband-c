package eu.lixko.jarband.dsp.vdl2;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import eu.lixko.jarband.capture.NativeSampleBlock;
import eu.lixko.jarband.dsp.channelizer.RasterChannelizer;

/**
 * Replays a raw CS16 I/Q capture through the VDL2 chain so demodulator settings can be A/B-tested
 * deterministically on identical samples -- live signal varies far too much to resolve sub-1%
 * decode-rate differences.
 *
 * <p>The capture is read once and fanned over a grid of {@link Window} x {@link Cfg}: each window
 * owns a wideband resampler, each cell an independent set of channel processors streaming to its
 * own {@link Vdl2SymbolSocket} / dumpvdl2. Every cell sees the same samples, so decoded-frame
 * counts are comparable across the whole grid.
 *
 * <p>Each batch runs two parallel phases, resample per window then demodulate per cell.
 * Granularity stops at the cell: its seven channels share one symbol socket, so running them
 * concurrently would interleave the stream and cost the reproducibility this harness exists for.
 * Sweeps can be as wide as the machine has cores at no extra wall time.
 *
 * <p>Usage:
 * {@code java ... Vdl2FileReplay file=capture.cs16 rate=8000000 center=133500005 [seconds=60] [baseport=45510] [recovery=on|off|compare]}
 */
public final class Vdl2FileReplay {

    private static final int BLOCK_SAMPLES = 65_280;   // matches SoapyCaptureReader
    // Input samples per dispatch. The fan-out costs two barriers per batch, so batches are made
    // large enough that the barriers vanish next to the work: ~4.6k batches over a 10 minute
    // capture rather than the ~73k a single reader block would give.
    private static final int BATCH_BLOCKS = 16;
    private static final float S16_SCALE = 1.0f / 32768.0f;

    /**
     * One front end.
     *
     * <p>Two shapes. A0, what shipped before the raster, is an {@code msresamp} down to a window
     * that all channels share, each pulling its own channel out with its own downmix and
     * decimation: {@code rateHz / oversample} must be a whole number of samples per symbol and
     * {@code rasterM} is 0. A1, which the recorder runs now, is the 25 kHz raster bank, which hands
     * each channel a finished stream at the demodulator's own rate: {@code rasterM} is the
     * prototype half-length and the other two fields are unused.
     */
    record Window(String name, int rateHz, int oversample, int rasterM, int samplesPerSymbol) {
        Window(String name, int rateHz, int oversample) {
            this(name, rateHz, oversample, 0,
                    rateHz / oversample / DumpVdl2ChannelProcessor.SYMBOL_RATE);
        }

        /** A raster window; the argument is the prototype half-length. */
        Window(String name, int rasterM) {
            this(name, 0, 0, rasterM, DumpVdl2ChannelProcessor.SAMPLES_PER_SYMBOL);
        }

        /** A raster window delivering its channels at a chosen samples-per-symbol. */
        static Window raster(String name, int rasterM, int samplesPerSymbol) {
            return new Window(name, 0, 0, rasterM, samplesPerSymbol);
        }

        int demodRateHz() {
            return DumpVdl2ChannelProcessor.SYMBOL_RATE * samplesPerSymbol;
        }

        boolean raster() {
            return rasterM > 0;
        }

        /** Windows sharing this share a front end, so an arm never pays for a second bank. */
        String frontEndKey() {
            return raster() ? "raster:" + rasterM + ":" + samplesPerSymbol
                    : "window:" + rateHz + ":" + oversample;
        }
    }

    record Cfg(String name, Vdl2MatchedFilter.Config filter, float syncThreshold,
               DumpVdl2ChannelProcessor.Detector detector, int syncSearchStride) {
        /** With the default preamble-search stride for the window's rate. */
        Cfg(String name, Vdl2MatchedFilter.Config filter, float syncThreshold,
            DumpVdl2ChannelProcessor.Detector detector) {
            this(name, filter, syncThreshold, detector, 0);
        }
    }

    /** One grid cell: a set of channel processors on one window, feeding one decoder. */
    private record Cell(String name, List<DumpVdl2ChannelProcessor> channels, Vdl2SymbolSocket sink,
                        int windowIndex) {}

    public static void main(String[] args) throws Exception {
        String recovery = argStr(args, "recovery", "on");
        List<Cfg> selectedConfigs = configs(recovery);
        // Cell names, one per line, in port order. The A/B script needs them before the replay
        // starts -- it has a decoder to launch per cell -- and asking for them beats keeping a copy
        // of the grid in the shell.
        if (argStr(args, "list", "0").equals("1")) {
            for (Window w : windows()) {
                for (Cfg c : selectedConfigs) {
                    System.out.println(w.name() + "_" + c.name());
                }
            }
            return;
        }
        String file = argStr(args, "file", null);
        if (file == null) {
            System.err.println("file=<capture.cs16> required");
            return;
        }
        double inputRate = Double.parseDouble(argStr(args, "rate", "8000000"));
        double inputCenter = Double.parseDouble(argStr(args, "center", "133500005"));
        int windowCenter = Integer.parseInt(argStr(args, "windowcenter",
                String.valueOf(Vdl2WidebandResampler.DEFAULT_CENTER_HZ)));
        double maxSeconds = Double.parseDouble(argStr(args, "seconds", "0"));   // 0 = whole file
        double skipSeconds = Double.parseDouble(argStr(args, "skip", "0"));
        int basePort = Integer.parseInt(argStr(args, "baseport", "45510"));

        List<Integer> freqs = List.of(136_675_000, 136_725_000, 136_775_000, 136_825_000,
                136_875_000, 136_900_000, 136_975_000);

        boolean noChan = argStr(args, "nochan", "0").equals("1");
        boolean noWide = argStr(args, "nowide", "0").equals("1");
        List<Window> windows = windows();
        List<Cfg> configs = noChan ? List.of() : selectedConfigs;

        int[] channelHz = freqs.stream().mapToInt(Integer::intValue).toArray();
        int maxBatchSamples = BLOCK_SAMPLES * BATCH_BLOCKS;
        List<Vdl2WidebandResampler> resamplers = new ArrayList<>();
        List<RasterChannelizer> rasters = new ArrayList<>();
        // Windows that differ only behind the front end share one. Half the D-axis grid is the same
        // 25 kHz bin read by different demodulators, and a channelizer bank costs far more than the
        // demodulators reading it.
        Map<String, Integer> frontEndOf = new LinkedHashMap<>();
        int[] windowFrontEnd = new int[windows.size()];
        for (int wi = 0; wi < windows.size(); wi++) {
            Window w = windows.get(wi);
            Integer existing = frontEndOf.get(w.frontEndKey());
            if (existing != null) {
                windowFrontEnd[wi] = existing;
                continue;
            }
            if (!w.raster() && (w.rateHz() % w.oversample() != 0
                    || w.rateHz() / w.oversample() != w.demodRateHz())) {
                throw new IllegalArgumentException(w.name() + ": rateHz / oversample must be "
                        + w.demodRateHz());
            }
            windowFrontEnd[wi] = resamplers.size();
            frontEndOf.put(w.frontEndKey(), windowFrontEnd[wi]);
            resamplers.add(w.raster() ? null
                    : new Vdl2WidebandResampler(inputRate, w.rateHz(), inputCenter, windowCenter));
            rasters.add(w.raster() ? new RasterChannelizer(inputRate, inputCenter, channelHz,
                    w.rasterM(), w.demodRateHz(), maxBatchSamples) : null);
        }

        List<Cell> cells = new ArrayList<>();
        for (int wi = 0; wi < windows.size(); wi++) {
            Window w = windows.get(wi);
            for (Cfg c : configs) {
                int port = basePort + cells.size();
                Vdl2SymbolSocket sink = new Vdl2SymbolSocket(new InetSocketAddress("127.0.0.1", port),
                        Vdl2SymbolSocket.DEFAULT_MAX_SYMBOLS_PER_BATCH, 9, 25);
                List<DumpVdl2ChannelProcessor> channels = new ArrayList<>();
                for (int f : freqs) {
                    // Behind the raster the stream arrives on channel at the demod rate already, so
                    // the processor's own downmix and decimation are left idle by giving it a
                    // centre equal to its frequency and an oversample of 1.
                    int center = w.raster() ? f : windowCenter;
                    int rateHz = w.raster() ? w.demodRateHz() : w.rateHz();
                    int os = w.raster() ? 1 : w.oversample();
                    channels.add(new DumpVdl2ChannelProcessor(f, center, rateHz, os,
                            c.syncThreshold(), DumpVdl2ChannelProcessor.DEFAULT_MAX_PPM,
                            c.filter(), c.detector(), w.samplesPerSymbol(), c.syncSearchStride(),
                            sink));
                }
                cells.add(new Cell(w.name() + "_" + c.name(), channels, sink, windowFrontEnd[wi]));
            }
        }

        System.out.printf(Locale.ROOT, "Replay %s  rate=%.0f center=%.0f -> window centre %d, %d channels%n",
                file, inputRate, inputCenter, windowCenter, freqs.size());
        for (Window w : windows) {
            if (w.raster()) {
                System.out.printf(Locale.ROOT, "  window %-10s 25 kHz raster, m=%d%n",
                        w.name(), w.rasterM());
            } else {
                System.out.printf(Locale.ROOT, "  window %-10s %7d Hz, oversample %d%n",
                        w.name(), w.rateHz(), w.oversample());
            }
        }
        for (int i = 0; i < cells.size(); i++) {
            System.out.printf(Locale.ROOT, "  port %d = %s%n", basePort + i, cells.get(i).name());
        }

        int threads = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(),
                Math.max(resamplers.size(), cells.size())));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        System.out.printf(Locale.ROOT, "  %d cells over %d threads%n", cells.size(), threads);

        long nanosBase = System.nanoTime();
        long firstSampleIndex = 0;
        long totalSamples = 0;
        long limitSamples = maxSeconds > 0 ? (long) (maxSeconds * inputRate) : Long.MAX_VALUE;
        long skipBytes = (long) (skipSeconds * inputRate) * 4L;

        int batchSamples = BLOCK_SAMPLES * BATCH_BLOCKS;
        ByteBuffer raw = ByteBuffer.allocateDirect(batchSamples * 4).order(ByteOrder.LITTLE_ENDIAN);
        short[] shorts = new short[batchSamples * 2];
        float[] floats = new float[batchSamples * 2];
        long startWall = System.nanoTime();
        List<Future<?>> pending = new ArrayList<>(Math.max(resamplers.size(), cells.size()));
        Vdl2WidebandResampler.Result[] windowed = new Vdl2WidebandResampler.Result[resamplers.size()];

        try (FileChannel ch = FileChannel.open(Path.of(file), StandardOpenOption.READ)) {
            if (skipBytes > 0) {
                ch.position(skipBytes);
            }
            while (totalSamples < limitSamples) {
                raw.clear();
                int read = readFully(ch, raw);
                if (read <= 0) {
                    break;
                }
                int complex = read / 4;
                raw.flip();
                ShortBuffer sb = raw.asShortBuffer();
                sb.get(shorts, 0, complex * 2);
                for (int k = 0; k < complex * 2; k++) {
                    floats[k] = shorts[k] * S16_SCALE;
                }
                long capturedNanos = nanosBase
                        + Math.round((firstSampleIndex + complex) / inputRate * 1_000_000_000.0);
                NativeSampleBlock block = new NativeSampleBlock(
                        MemorySegment.ofArray(floats), complex, firstSampleIndex, capturedNanos);

                if (!noWide) {
                    // Phase 1: one front end per window. Independent state, so fully parallel; the
                    // input segment is read-only and shared.
                    pending.clear();
                    for (int fe = 0; fe < resamplers.size(); fe++) {
                        int index = fe;
                        RasterChannelizer raster = rasters.get(index);
                        pending.add(pool.submit(() -> {
                            if (raster != null) {
                                raster.process(block);
                            } else {
                                windowed[index] = resamplers.get(index).process(block);
                            }
                            return null;
                        }));
                    }
                    for (Future<?> f : pending) {
                        f.get();
                    }

                    // Phase 2: one task per grid cell. A window cell reads one shared buffer for
                    // all its channels; a raster cell reads a different buffer per channel.
                    pending.clear();
                    for (Cell cell : cells) {
                        pending.add(pool.submit(() -> {
                            RasterChannelizer raster = rasters.get(cell.windowIndex());
                            if (raster != null) {
                                List<DumpVdl2ChannelProcessor> chans = cell.channels();
                                for (int ci = 0; ci < chans.size(); ci++) {
                                    chans.get(ci).process(raster.samples(ci), raster.count(ci),
                                            raster.blockStartNanos());
                                }
                            } else {
                                Vdl2WidebandResampler.Result r = windowed[cell.windowIndex()];
                                for (DumpVdl2ChannelProcessor p : cell.channels()) {
                                    p.process(r.samples(), r.sampleCount(), r.blockStartNanos());
                                }
                            }
                        }));
                    }
                    for (Future<?> f : pending) {
                        f.get();
                    }
                }

                firstSampleIndex += complex;
                totalSamples += complex;
                if ((firstSampleIndex / batchSamples) % 125 == 0) {
                    double sig = totalSamples / inputRate;
                    double wall = (System.nanoTime() - startWall) / 1e9;
                    System.out.printf(Locale.ROOT, "  %.1f s signal in %.1f s wall (%.1fx realtime)%n",
                            sig, wall, wall > 0 ? sig / wall : 0.0);
                }
            }
        }

        pool.shutdown();
        // Preamble acquisitions per cell. Decoded frames alone cannot say whether a change won by
        // hearing more bursts or by decoding the ones it already heard; this splits the two.
        for (Cell cell : cells) {
            long syncs = 0;
            for (DumpVdl2ChannelProcessor p : cell.channels()) {
                syncs += p.statusAndReset().syncs();
            }
            System.out.printf(Locale.ROOT, "SYNCS %-28s %d%n", cell.name(), syncs);
        }
        for (Cell cell : cells) {
            cell.sink().close();
            for (DumpVdl2ChannelProcessor p : cell.channels()) {
                p.close();
            }
        }
        for (Vdl2WidebandResampler r : resamplers) {
            if (r != null) {
                r.close();
            }
        }
        for (RasterChannelizer r : rasters) {
            if (r != null) {
                r.close();
            }
        }
        double sig = totalSamples / inputRate;
        System.out.printf(Locale.ROOT, "Done: %.1f s of signal (%,d samples) in %.1f s wall%n",
                sig, totalSamples, (System.nanoTime() - startWall) / 1e9);
    }

    /**
     * Wideband geometries under test. Normally just the shipped one -- add rows to re-open the
     * grid, at one wideband resample each.
     *
     * <p>A raster window also carries the demodulator's own rate, as samples per symbol; use
     * {@code Window.raster} to re-open that axis.
     *
     * <p>Oversampling is decode-neutral: the spread across geometries is inside run-to-run noise
     * and the channel-filter ranking is identical in every window, so the default is the cheapest
     * one that works.
     */
    static List<Window> windows() {
        return List.of(
                // The two shipped shapes: os4 is the legacy per-mode msresamp window, a1m8 the
                // 25 kHz raster bank the recorder runs.
                new Window("os4", 420_000, 4),
                new Window("a1m8", 8));
    }

    static List<Cfg> configs() {
        return configs("on");
    }

    static List<Cfg> configs(String recovery) {
        if (!recovery.equals("on") && !recovery.equals("off") && !recovery.equals("compare")) {
            throw new IllegalArgumentException("recovery must be on, off, or compare");
        }
        Vdl2MatchedFilter.Config filter = Vdl2MatchedFilter.Config.defaults();
        float thr = DumpVdl2ChannelProcessor.DEFAULT_SYNC_THRESHOLD;
        List<Cfg> c = new ArrayList<>();
        // Edit freely -- this list is the experiment, not an interface. One cell runs per thread,
        // so a sweep can be as wide as the machine has cores before it costs extra wall time.
        if (!recovery.equals("on")) {
            c.add(new Cfg("no_recovery", filter, thr, def().withRecovery(false)));
        }
        if (!recovery.equals("off")) {
            c.add(new Cfg("default", filter, thr, def()));
        }
        return c;
    }

    private static DumpVdl2ChannelProcessor.Detector def() {
        return DumpVdl2ChannelProcessor.Detector.defaults();
    }

    static int readFully(FileChannel ch, ByteBuffer buf) throws IOException {
        int total = 0;
        while (buf.hasRemaining()) {
            int n = ch.read(buf);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total - (total % 4);
    }

    static String argStr(String[] a, String k, String def) {
        for (String s : a) {
            if (s.startsWith(k + "=")) {
                return s.substring(k.length() + 1);
            }
        }
        return def;
    }

    private Vdl2FileReplay() {
    }
}

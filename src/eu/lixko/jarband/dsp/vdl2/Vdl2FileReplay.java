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
import java.util.List;
import java.util.Locale;

import eu.lixko.jarband.capture.NativeSampleBlock;

/**
 * Replays a raw CS16 I/Q capture through the VDL2 chain so demodulator settings can be
 * A/B-tested deterministically on identical samples (live signal varies far too much to
 * resolve sub-1% decode-rate differences).
 *
 * <p>The wideband resample runs <em>once</em> and its 1.05 MHz output is fanned out to
 * several independent channel-processor sets, one per configuration under test. Each set
 * streams its symbols to its own {@link Vdl2SymbolSocket} / dumpvdl2 instance, so the
 * decoded-frame counts can be compared directly.
 *
 * <p>Usage:
 * {@code java ... Vdl2FileReplay file=capture.cs16 rate=8000000 center=133500005 [seconds=60] [baseport=45510]}
 */
public final class Vdl2FileReplay {

    private static final int BLOCK_SAMPLES = 65_280;   // matches SoapyCaptureReader
    private static final float S16_SCALE = 1.0f / 32768.0f;

    record Cfg(String name, Vdl2MatchedFilter.Config filter, float carrierGain, boolean timingSearch,
               int decimTaps, float syncThreshold, int syncStride) {}

    public static void main(String[] args) throws Exception {
        String file = argStr(args, "file", null);
        if (file == null) {
            System.err.println("file=<capture.cs16> required");
            return;
        }
        double inputRate = Double.parseDouble(argStr(args, "rate", "8000000"));
        double inputCenter = Double.parseDouble(argStr(args, "center", "133500005"));
        int windowCenter = Integer.parseInt(argStr(args, "windowcenter", "136990000"));
        int windowRate = Integer.parseInt(argStr(args, "windowrate", "1050000"));
        int oversample = Integer.parseInt(argStr(args, "oversample", "10"));
        double maxSeconds = Double.parseDouble(argStr(args, "seconds", "0"));   // 0 = whole file
        double skipSeconds = Double.parseDouble(argStr(args, "skip", "0"));
        int basePort = Integer.parseInt(argStr(args, "baseport", "45510"));

        List<Integer> freqs = List.of(136_675_000, 136_725_000, 136_775_000, 136_825_000,
                136_875_000, 136_900_000, 136_975_000);

        List<Cfg> configs = configs();

        System.out.printf(Locale.ROOT, "Replay %s  rate=%.0f center=%.0f -> window %d @ %d, %d channels%n",
                file, inputRate, inputCenter, windowCenter, windowRate, freqs.size());
        for (int i = 0; i < configs.size(); i++) {
            System.out.printf(Locale.ROOT, "  port %d = %s%n", basePort + i, configs.get(i).name());
        }

        Vdl2WidebandResampler wideband = new Vdl2WidebandResampler(inputRate, windowRate, inputCenter, windowCenter);

        List<Vdl2SymbolSocket> sinks = new ArrayList<>();
        List<List<DumpVdl2ChannelProcessor>> sets = new ArrayList<>();
        for (int i = 0; i < configs.size(); i++) {
            Cfg c = configs.get(i);
            Vdl2SymbolSocket sink = new Vdl2SymbolSocket(new InetSocketAddress("127.0.0.1", basePort + i),
                    Vdl2SymbolSocket.DEFAULT_MAX_SYMBOLS_PER_BATCH, 9, 25);
            sinks.add(sink);
            List<DumpVdl2ChannelProcessor> set = new ArrayList<>();
            for (int f : freqs) {
                set.add(new DumpVdl2ChannelProcessor(f, windowCenter, windowRate, oversample,
                        false, 8_000.0f, c.syncThreshold(), 0.0f, c.carrierGain(), 3.0f, c.timingSearch(),
                        c.filter(), c.decimTaps(),
                        DumpVdl2ChannelProcessor.DEFAULT_DECIMATION_FIR_STOPBAND_DB,
                        c.syncStride(), sink));
            }
            sets.add(set);
        }

        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(configs.size());

        long nanosBase = System.nanoTime();
        long firstSampleIndex = 0;
        long totalSamples = 0;
        long limitSamples = maxSeconds > 0 ? (long) (maxSeconds * inputRate) : Long.MAX_VALUE;
        long skipBytes = (long) (skipSeconds * inputRate) * 4L;

        ByteBuffer raw = ByteBuffer.allocateDirect(BLOCK_SAMPLES * 4).order(ByteOrder.LITTLE_ENDIAN);
        short[] shorts = new short[BLOCK_SAMPLES * 2];
        float[] floats = new float[BLOCK_SAMPLES * 2];
        long startWall = System.nanoTime();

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

                Vdl2WidebandResampler.Result r = wideband.process(block);
                // Config sets are fully independent (own channel state, own symbol socket),
                // so fan them out across cores; the shared wideband result is read-only here.
                MemorySegment ws = r.samples();
                int wn = r.sampleCount();
                long wt = r.blockStartNanos();
                List<java.util.concurrent.Future<?>> pending = new ArrayList<>(sets.size());
                for (List<DumpVdl2ChannelProcessor> set : sets) {
                    pending.add(pool.submit(() -> {
                        for (DumpVdl2ChannelProcessor p : set) {
                            p.process(ws, wn, wt);
                        }
                    }));
                }
                for (java.util.concurrent.Future<?> f : pending) {
                    f.get();
                }

                firstSampleIndex += complex;
                totalSamples += complex;
                if ((firstSampleIndex / BLOCK_SAMPLES) % 2000 == 0) {
                    double sig = totalSamples / inputRate;
                    double wall = (System.nanoTime() - startWall) / 1e9;
                    System.out.printf(Locale.ROOT, "  %.1f s signal in %.1f s wall (%.1fx realtime)%n",
                            sig, wall, wall > 0 ? sig / wall : 0.0);
                }
            }
        }

        pool.shutdown();
        for (Vdl2SymbolSocket s : sinks) {
            s.close();
        }
        for (List<DumpVdl2ChannelProcessor> set : sets) {
            for (DumpVdl2ChannelProcessor p : set) {
                p.close();
            }
        }
        wideband.close();
        double sig = totalSamples / inputRate;
        System.out.printf(Locale.ROOT, "Done: %.1f s of signal (%,d samples) in %.1f s wall%n",
                sig, totalSamples, (System.nanoTime() - startWall) / 1e9);
    }

    static List<Cfg> configs() {
        List<Cfg> c = new ArrayList<>();
        Vdl2MatchedFilter.Config best = lpf(9500f, 47);
        Vdl2MatchedFilter.Config off = Vdl2MatchedFilter.Config.off();
        c.add(new Cfg("A dumpvdl2 baseline", off, 0.0f, false, 0, 4.0f, 3));
        c.add(new Cfg("B best thr4 stride3", best, 0.0f, true, 63, 4.0f, 3));
        c.add(new Cfg("C thr 3.5", best, 0.0f, true, 63, 3.5f, 3));
        c.add(new Cfg("D thr 3.0", best, 0.0f, true, 63, 3.0f, 3));
        c.add(new Cfg("E thr 2.5", best, 0.0f, true, 63, 2.5f, 3));
        c.add(new Cfg("F thr 2.0", best, 0.0f, true, 63, 2.0f, 3));
        c.add(new Cfg("G thr 3.0 stride 4", best, 0.0f, true, 63, 3.0f, 4));
        c.add(new Cfg("H thr 4.0 stride 5", best, 0.0f, true, 63, 4.0f, 5));
        return c;
    }

    static Vdl2MatchedFilter.Config lpf(float cutoffHz, int taps) {
        return new Vdl2MatchedFilter.Config(Vdl2MatchedFilter.Mode.LPF, cutoffHz, taps,
                Vdl2MatchedFilter.DEFAULT_RRC_ALPHA, Vdl2MatchedFilter.DEFAULT_RRC_SPAN_SYMBOLS);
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

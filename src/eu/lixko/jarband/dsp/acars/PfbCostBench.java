package eu.lixko.jarband.dsp.acars;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import eu.lixko.jarband.capture.NativeSampleBlock;
import eu.lixko.jarband.dsp.channelizer.ChannelizedFrameRing;
import eu.lixko.jarband.dsp.channelizer.LiquidPfbAnalyzer;
import eu.lixko.jarband.dsp.channelizer.PfbConfig;
import eu.lixko.jarband.fft.LiquidDsp;
import eu.lixko.jarband.dsp.vdl2.Vdl2WidebandResampler;

/**
 * What a second wideband channelizer would actually cost, next to the front end it would replace.
 *
 * <p>The ACARS chain currently spends its wideband budget on one {@code msresamp} of the whole SDR
 * stream down to a 480 kHz window. A 25 kHz-raster polyphase channelizer is the alternative front
 * end -- it lands every ACARS channel exactly on a bin -- but it is a second full-rate pass over
 * the same 8 Msps, so the question is whether the per-channel work it saves pays for the wideband
 * work it adds. Both sides are measured here on the same synthetic stream, in core-seconds per
 * second of signal, which is the only unit in which they compare.
 *
 * <p>Content does not affect throughput for any of these, so the input is noise.
 */
public final class PfbCostBench {

    private static final int BLOCK_SAMPLES = 65_280;
    /** The live capture geometry, so the NCO offsets benched here are the ones really paid. */
    private static final double SDR_CENTER_HZ = 133_500_005.0;
    private static final double ACARS_WINDOW_CENTER_HZ = 131_687_500.0;
    private static final double VDL2_WINDOW_CENTER_HZ = 136_825_000.0;

    public static void main(String[] args) throws Exception {
        double rate = Double.parseDouble(arg(args, "rate", "8000000"));
        double seconds = Double.parseDouble(arg(args, "seconds", "20"));
        int channels = Integer.parseInt(arg(args, "channels", "5"));
        int m = Integer.parseInt(arg(args, "m", "16"));
        long totalSamples = (long) (rate * seconds);
        int blocks = (int) (totalSamples / BLOCK_SAMPLES);

        try (Arena arena = Arena.ofShared()) {
            MemorySegment block = arena.allocate((long) BLOCK_SAMPLES * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            Random random = new Random(1);
            for (int n = 0; n < BLOCK_SAMPLES * 2; n++) {
                block.setAtIndex(ValueLayout.JAVA_FLOAT, n, random.nextFloat() - 0.5f);
            }
            NativeSampleBlock sample = new NativeSampleBlock(block, BLOCK_SAMPLES, 0, 0);

            System.out.printf(Locale.ROOT, "%.0f Msps, %.0f s of signal, %d ACARS channels, semiLength m=%d%n%n",
                    rate / 1e6, seconds, channels, m);
            System.out.printf(Locale.ROOT, "%-42s %9s %9s%n", "stage", "core-s/s", "x realtime");

            // The existing ACARS front end: one wideband rational resample to the 480 kHz window.
            // Both centres are the real ones, so the NCO that shifts the window off the SDR centre
            // is in the figure. It is not a rounding error: the mix runs at the full input rate,
            // ahead of any decimation, and it is the one cost a full-band channelizer does not pay
            // at all, because its bins are already at absolute frequencies.
            try (Vdl2WidebandResampler resampler =
                         new Vdl2WidebandResampler(rate, 480_000, rate, rate)) {
                bench("msresamp 8 MHz -> 480 kHz, no NCO", seconds, blocks,
                        resampler::process, sample);
            }
            try (Vdl2WidebandResampler resampler =
                         new Vdl2WidebandResampler(rate, 480_000, SDR_CENTER_HZ, ACARS_WINDOW_CENTER_HZ)) {
                bench("msresamp 8 MHz -> 480 kHz (ACARS A0)", seconds, blocks,
                        resampler::process, sample);
            }

            // The VDL2 front end, the other wideband resample a shared raster would replace.
            try (Vdl2WidebandResampler resampler =
                         new Vdl2WidebandResampler(rate, 420_000, rate, rate)) {
                bench("msresamp 8 MHz -> 420 kHz, no NCO", seconds, blocks,
                        resampler::process, sample);
            }
            try (Vdl2WidebandResampler resampler =
                         new Vdl2WidebandResampler(rate, 420_000, SDR_CENTER_HZ, VDL2_WINDOW_CENTER_HZ)) {
                bench("msresamp 8 MHz -> 420 kHz (VDL2 A0)", seconds, blocks,
                        resampler::process, sample);
            }

            // The airband channelizer that is already running, for scale.
            benchPfb("firpfbch 960 branches (airband, existing)", seconds, blocks, rate, 960, m, sample);
            // The proposed second one: 25 kHz raster, one ACARS/VDL2 channel per bin.
            benchPfb("firpfbch 320 branches (25 kHz raster)", seconds, blocks, rate, 320, m, sample);
            benchPfb("firpfbch 640 branches (12.5 kHz raster)", seconds, blocks, rate, 640, m, sample);

            // Cost is nearly flat in both branch count and m, which says the arithmetic is not
            // what dominates. These two isolate the per-frame data movement in
            // LiquidPfbAnalyzer.execute: the copy into the analyzer's input buffer, and the copy
            // of every bin into the frame ring, each of which moves the entire stream again.
            benchPfbRaw("  ^ 320 br", seconds, blocks, rate, 320, m, sample);

            // A cheaper shape for the wideband stage. msresamp is expensive because 8 MHz -> 480
            // or 420 kHz is a rational ratio; 8 MHz -> 500 kHz is an exact /16, which a plain
            // polyphase decimator does at O(taps/16) per input sample. 500 kHz is then 20 x 25 kHz,
            // so the 25 kHz raster comes from a 20-branch channelizer running at a sixteenth of
            // the rate. The catch is coverage: one such window is 500 kHz wide, not 8 MHz.
            for (int taps : new int[] { 129, 257 }) {
                AcarsFir.ComplexFirDecimator dec = new AcarsFir.ComplexFirDecimator(
                        AcarsFir.designLowpass(0.5 / 16.0, taps, 80.0));
                bench("polyphase /16 8 MHz -> 500 kHz, " + taps + " taps", seconds, blocks, b -> {
                    MemorySegment s2 = b.samples();
                    int count = 0;
                    for (int n = 0; n < BLOCK_SAMPLES; n++) {
                        dec.push(s2.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L),
                                 s2.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L + 1));
                        if (++count == 16) {
                            count = 0;
                            dec.compute();
                            dec.imag();
                        }
                    }
                }, sample);
            }

            // A2 has to tune its window off the SDR centre before it can decimate, and unlike the
            // msresamp arms it cannot fold that into an existing pass -- the mix is a separate
            // sweep over the full 8 Msps stream. This is the arm the missing-NCO gap distorted
            // most, so it is benched on its own rather than only inside a combined figure.
            MemorySegment nco = LiquidDsp.nco_crcf_create(0);
            LiquidDsp.nco_crcf_set_frequency(nco,
                    (float) (2.0 * Math.PI * (SDR_CENTER_HZ - ACARS_WINDOW_CENTER_HZ) / rate));
            MemorySegment mixed = arena.allocate((long) BLOCK_SAMPLES * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            bench("  ^ NCO mix at 8 MHz (per window)", seconds, blocks,
                    b -> LiquidDsp.nco_crcf_mix_block_up(nco, b.samples(), mixed, BLOCK_SAMPLES),
                    sample);
            LiquidDsp.nco_crcf_destroy(nco);
            benchPfb("  ^ then firpfbch 20 branches at 500 kHz", seconds,
                    (int) (blocks * (500_000 / rate)), 500_000, 20, m, sample);

            // Per-channel work either front end still has to do afterwards.
            benchChannels("channel chain from 480 kHz window (current)", seconds, blocks, rate,
                    480_000, channels, sample);

            // What the PFB path would add instead: one small rational resample per channel,
            // because a 25 kHz bin is not a multiple of either decoder's rate (ACARS 12 kHz needs
            // x12/25, VDL2's 10500 Bd needs x21/25) where today's windows are exact multiples.
            List<Vdl2WidebandResampler> perChannel = new ArrayList<>();
            for (int c = 0; c < channels; c++) {
                perChannel.add(new Vdl2WidebandResampler(25_000, 12_000, 0, 0));
            }
            int binBlocks = (int) (blocks * (25_000 / rate));
            bench("5x resample 25 kHz bin -> 12 kHz (PFB path)", seconds, Math.max(binBlocks, 1),
                    b -> {
                        for (Vdl2WidebandResampler r : perChannel) {
                            r.process(b);
                        }
                    }, sample);
            for (Vdl2WidebandResampler r : perChannel) {
                r.close();
            }
        }
    }

    private interface Stage {
        void accept(NativeSampleBlock block);
    }

    private static void bench(String name, double seconds, int blocks, Stage stage,
                              NativeSampleBlock sample) {
        for (int i = 0; i < blocks / 10 + 1; i++) {   // warm up the JIT before timing
            stage.accept(sample);
        }
        long start = System.nanoTime();
        for (int i = 0; i < blocks; i++) {
            stage.accept(sample);
        }
        report(name, (System.nanoTime() - start) / 1e9, seconds);
    }

    private static void benchPfb(String name, double seconds, int blocks, double rate, int branches,
                                 int semiLength, NativeSampleBlock sample) {
        PfbConfig config = new PfbConfig(branches, semiLength, 80.0f, rate, rate);
        try (LiquidPfbAnalyzer analyzer = new LiquidPfbAnalyzer(config)) {
            ChannelizedFrameRing ring = new ChannelizedFrameRing(16, branches);
            int frames = BLOCK_SAMPLES / branches;
            bench(name, seconds, blocks, b -> {
                for (int f = 0; f < frames; f++) {
                    analyzer.execute(b, f, ring);
                }
            }, sample);
        }
    }

    /**
     * Splits the per-frame data movement out of the analyzer cost. "no ring" drops the copy of
     * every bin into the frame ring; "no copies" additionally passes the block's own slice
     * straight to liquid instead of staging it through an intermediate buffer, which is possible
     * because that slice is already exactly one contiguous frame of interleaved I/Q.
     */
    private static void benchPfbRaw(String name, double seconds, int blocks, double rate,
                                    int branches, int semiLength, NativeSampleBlock sample) {
        MemorySegment pfb = LiquidDsp.firpfbch_crcf_create_kaiser(
                LiquidDsp.LIQUID_ANALYZER, branches, semiLength, 80.0f);
        try (Arena arena = Arena.ofShared()) {
            MemorySegment in = arena.allocate((long) branches * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment out = arena.allocate((long) branches * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            int frames = BLOCK_SAMPLES / branches;
            long frameBytes = (long) branches * 2L * Float.BYTES;
            bench(name + " (no ring)", seconds, blocks, b -> {
                for (int f = 0; f < frames; f++) {
                    in.copyFrom(b.samples().asSlice(f * frameBytes, frameBytes));
                    LiquidDsp.firpfbch_crcf_analyzer_execute(pfb, in, out);
                }
            }, sample);
            bench(name + " (no ring, no input copy)", seconds, blocks, b -> {
                for (int f = 0; f < frames; f++) {
                    LiquidDsp.firpfbch_crcf_analyzer_execute(
                            pfb, b.samples().asSlice(f * frameBytes, frameBytes), out);
                }
            }, sample);
        } finally {
            LiquidDsp.firpfbch_crcf_destroy(pfb);
        }
    }

    private static void benchChannels(String name, double seconds, int blocks, double rate,
                                      int windowRate, int channels, NativeSampleBlock sample)
            throws Exception {
        // Driven at the window rate, so the block count is scaled to the same span of signal.
        int windowBlocks = (int) (blocks * (windowRate / rate));
        List<AcarsChannelProcessor> processors = new ArrayList<>();
        for (int c = 0; c < channels; c++) {
            processors.add(new AcarsChannelProcessor(131_525_000 + c * 25_000, 131_687_500,
                    windowRate, AcarsChannelFilter.defaults()));
        }
        float[] out = new float[BLOCK_SAMPLES];
        bench(name, seconds, windowBlocks, b -> {
            for (AcarsChannelProcessor p : processors) {
                p.process(b.samples(), BLOCK_SAMPLES, out);
            }
        }, sample);
    }

    private static void report(String name, double elapsed, double seconds) {
        System.out.printf(Locale.ROOT, "%-42s %9.4f %9.0fx%n", name, elapsed / seconds, seconds / elapsed);
    }

    private static String arg(String[] args, String key, String fallback) {
        for (String a : args) {
            if (a.startsWith(key + "=")) {
                return a.substring(key.length() + 1);
            }
        }
        return fallback;
    }

    private PfbCostBench() {
    }
}

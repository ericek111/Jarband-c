package eu.lixko.jarband.dsp.channelizer;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Locale;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Axis A3, second attempt: the same three-bins-into-one-25-kHz-channel question as
 * {@link PfbSynthBench}, but with the oversampled {@code firpfbch2} bank instead of the critically
 * sampled {@code firpfbch} one.
 *
 * <p>{@link PfbSynthBench} settled that the critically sampled bank cannot do it: at the two
 * internal bin crossovers the wanted tone drops ~4 dB and uncancelled alias comes up at -12 dB,
 * and liquid's own matched analyser/synthesiser pair fails identically, so it is the filterbank
 * and not the bin mapping. {@code firpfbch2} is the standard answer to exactly that -- it runs
 * each bin at twice the channel spacing, so a bin is no longer individually aliased and the
 * synthesis has something to reconstruct from.
 *
 * <p>The rates work out without a resampler anywhere in the merge. A {@code firpfbch2} analyser
 * with {@code M} channels consumes {@code M/2} samples per frame and emits {@code M} bins, so each
 * bin runs at {@code 2 fs / M} -- 16667 Hz for the airband bank's 960 branches at 8 Msps. A
 * {@code firpfbch2} synthesiser with {@code M2} channels consumes one sample per bin per frame and
 * emits {@code M2/2}, so feeding it those bins gives {@code M2/2 x 16667} Hz spanning
 * {@code M2 x 8333} Hz. {@code M2} must be even, so the smallest that covers three bins is 4:
 * 33333 Hz of output spanning 33333 Hz, with the wanted 25 kHz inside it. {@code M2 = 6} is the
 * next one up, 50 kHz of both.
 *
 * <p>Neither is a multiple of either decoder's rate, so the merge output still needs the same kind
 * of small rational resample the 25 kHz raster needs -- x63/20 from 33333 Hz to VDL2's 105 kHz,
 * against x21/5 from a 25 kHz bin. That is the honest comparison: A3 does not save the resample,
 * it saves the wideband pass.
 *
 * <p>Usage: {@code java ... Pfb2SynthBench [rate=8000000] [branches=960] [m=4] [synth=4] [cost=1]}
 */
public final class Pfb2SynthBench {

    public static void main(String[] args) {
        double rate = Double.parseDouble(arg(args, "rate", "8000000"));
        int branches = Integer.parseInt(arg(args, "branches", "960"));
        int m = Integer.parseInt(arg(args, "m", "4"));
        int synth = Integer.parseInt(arg(args, "synth", "4"));
        float as = Float.parseFloat(arg(args, "as", "80"));
        int frames = Integer.parseInt(arg(args, "frames", "2048"));

        double spacing = rate / branches;
        double binRate = 2.0 * spacing;
        double outRate = binRate * synth / 2.0;
        System.out.printf(Locale.ROOT,
                "analysis  firpfbch2 %d branches m=%d As=%.0f at %.3f Msps%n"
                + "          -> spacing %.2f Hz, %.2f Hz per bin (2x oversampled)%n",
                branches, m, as, rate / 1e6, spacing, binRate);
        System.out.printf(Locale.ROOT,
                "synthesis firpfbch2 %d channels m=%d -> %.2f Hz spanning %.2f Hz, three bins fed%n%n",
                synth, m, outRate, synth * spacing);

        if (arg(args, "cost", "0").equals("1")) {
            cost(rate, branches, m, as, synth, binRate);
            return;
        }
        if (arg(args, "bin", "0").equals("1")) {
            binResponse(rate, branches, m, as, Integer.parseInt(arg(args, "steps", "50")),
                    Integer.parseInt(arg(args, "frames", "2048")), spacing, binRate);
            return;
        }

        int steps = Integer.parseInt(arg(args, "steps", "25"));
        double step = 12500.0 / steps;
        System.out.printf(Locale.ROOT, "%10s | %8s %8s | %s%n",
                "offset Hz", "synth dB", "spur dB", "note");
        double[] zero = measure(rate, branches, m, as, synth, frames, 0.0, outRate);
        for (int s = -steps; s <= steps; s++) {
            double offset = s * step;
            double[] r = s == 0 ? zero : measure(rate, branches, m, as, synth, frames, offset, outRate);
            double synthDb = 10.0 * Math.log10(r[0] / zero[0] + 1e-30);
            double spurDb = 10.0 * Math.log10(r[1] / zero[0] + 1e-30);
            String note = Math.abs(offset) <= 8400
                    ? (synthDb < -0.5 || spurDb > -40.0 ? "BAD in VDL2 band" : "ok") : "";
            System.out.printf(Locale.ROOT, "%10.0f | %8.2f %8.2f | %s%n", offset, synthDb, spurDb, note);
        }
    }

    /** One tone through analysis, three-bin selection and synthesis. */
    private static double[] measure(double rate, int branches, int m, float as, int synth,
                                    int frames, double offset, double outRate) {
        int half = branches / 2;
        int settle = frames / 4;
        try (Arena arena = Arena.ofShared()) {
            MemorySegment in = arena.allocate((long) half * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment bins = arena.allocate((long) branches * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment synthIn = arena.allocate((long) synth * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment synthOut = arena.allocate((long) synth * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());

            MemorySegment analyzer = LiquidDsp.firpfbch2_crcf_create_kaiser(
                    LiquidDsp.LIQUID_ANALYZER, branches, m, as);
            MemorySegment synthesizer = LiquidDsp.firpfbch2_crcf_create_kaiser(
                    LiquidDsp.LIQUID_SYNTHESIZER, synth, m, as);

            int perFrame = synth / 2;
            int counted = frames - settle;
            float[] outRe = new float[counted * perFrame];
            float[] outIm = new float[counted * perFrame];
            int outIndex = 0;
            double phase = 0.0;
            double dphase = 2.0 * Math.PI * offset / rate;
            for (int f = 0; f < frames; f++) {
                for (int n = 0; n < half; n++) {
                    in.setAtIndex(ValueLayout.JAVA_FLOAT, n * 2L, (float) Math.cos(phase));
                    in.setAtIndex(ValueLayout.JAVA_FLOAT, n * 2L + 1, (float) Math.sin(phase));
                    phase += dphase;
                    if (phase > Math.PI) {
                        phase -= 2.0 * Math.PI;
                    } else if (phase < -Math.PI) {
                        phase += 2.0 * Math.PI;
                    }
                }
                check(LiquidDsp.firpfbch2_crcf_execute(analyzer, in, bins), "analyzer");
                for (int k = 0; k < synth; k++) {
                    synthIn.setAtIndex(ValueLayout.JAVA_FLOAT, k * 2L, 0.0f);
                    synthIn.setAtIndex(ValueLayout.JAVA_FLOAT, k * 2L + 1, 0.0f);
                }
                // Centre bin to synthesis bin 0, the bin above to 1, the bin below to the top one.
                copyBin(bins, 0, synthIn, 0);
                copyBin(bins, 1, synthIn, 1);
                copyBin(bins, branches - 1, synthIn, synth - 1);
                check(LiquidDsp.firpfbch2_crcf_execute(synthesizer, synthIn, synthOut), "synthesizer");
                if (f < settle) {
                    continue;
                }
                for (int k = 0; k < perFrame; k++) {
                    outRe[outIndex] = synthOut.getAtIndex(ValueLayout.JAVA_FLOAT, k * 2L);
                    outIm[outIndex] = synthOut.getAtIndex(ValueLayout.JAVA_FLOAT, k * 2L + 1);
                    outIndex++;
                }
            }
            LiquidDsp.firpfbch2_crcf_destroy(analyzer);
            LiquidDsp.firpfbch2_crcf_destroy(synthesizer);

            double total = 0.0;
            for (int i = 0; i < outIndex; i++) {
                total += outRe[i] * outRe[i] + outIm[i] * outIm[i];
            }
            double tone = tonePower(outRe, outIm, outIndex, offset / outRate);
            return new double[] { tone, Math.max(0.0, total / outIndex - tone) };
        }
    }

    /**
     * One bin's response, oversampled bank against critically sampled one, for the 8333 Hz voice
     * channel the airband path decodes straight out of a single bin.
     *
     * <p>Measured at m=16, 960 branches, 8333 Hz spacing: the critically sampled bin is flat to
     * 3.6 kHz and -6.02 dB at 4167, the half-spacing crossover, so it is a channel filter on its
     * own. The oversampled bin is flat to 7.8 kHz and -6.02 dB at **8333** -- its prototype is cut
     * at the full spacing, not half of it, because the output rate is doubled and there is no fold
     * to protect against. So an oversampled bin is two channels wide: the whole adjacent 8333 Hz
     * channel sits inside its passband, its near half at 0 dB.
     *
     * <p>That is not fatal, but it moves work. The neighbour arrives at its true offset rather
     * than folded, so a per-channel lowpass on the 16667 Hz bin still removes it -- where the
     * critically sampled bank folds everything past 4167 Hz on top of the wanted signal, which no
     * downstream filter can undo (-43 dB at 4688 Hz, landing at -3646). The "lands at" column is
     * that distinction. A voice channel decoded straight out of one bin relies on the bank being
     * its channel filter today, and would need its own filter behind an oversampled bank.
     */
    private static void binResponse(double rate, int branches, int m, float as, int steps,
                                    int frames, double spacing, double binRate) {
        System.out.printf(Locale.ROOT, "%10s | %10s %10s | %10s %10s%n",
                "offset Hz", "pfbch2 dB", "lands at", "pfbch dB", "lands at");
        double step = 2.0 * spacing / steps;
        double ref2 = binPower(rate, branches, m, as, frames, 0.0, true);
        double ref1 = binPower(rate, branches, m, as, frames, 0.0, false);
        for (int i = 0; i <= steps; i++) {
            double offset = i * step;
            double p2 = i == 0 ? ref2 : binPower(rate, branches, m, as, frames, offset, true);
            double p1 = i == 0 ? ref1 : binPower(rate, branches, m, as, frames, offset, false);
            System.out.printf(Locale.ROOT, "%10.0f | %10.2f %10.0f | %10.2f %10.0f%n",
                    offset, 10.0 * Math.log10(p2 / ref2 + 1e-30), wrap(offset, binRate),
                    10.0 * Math.log10(p1 / ref1 + 1e-30), wrap(offset, spacing));
        }
    }

    /** Where a tone at {@code offset} appears in a stream of rate {@code r}, after any folding. */
    private static double wrap(double offset, double r) {
        double f = Math.IEEEremainder(offset, r);
        return f;
    }

    /** Mean power in bin 0 for a tone at {@code offset}, from either bank. */
    private static double binPower(double rate, int branches, int m, float as, int frames,
                                   double offset, boolean oversampled) {
        int chunk = oversampled ? branches / 2 : branches;
        int settle = frames / 4;
        try (Arena arena = Arena.ofShared()) {
            MemorySegment in = arena.allocate((long) chunk * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment bins = arena.allocate((long) branches * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment bank = oversampled
                    ? LiquidDsp.firpfbch2_crcf_create_kaiser(LiquidDsp.LIQUID_ANALYZER, branches, m, as)
                    : LiquidDsp.firpfbch_crcf_create_kaiser(LiquidDsp.LIQUID_ANALYZER, branches, m, as);
            double phase = 0.0;
            double dphase = 2.0 * Math.PI * offset / rate;
            double power = 0.0;
            int counted = 0;
            for (int f = 0; f < frames; f++) {
                for (int n = 0; n < chunk; n++) {
                    in.setAtIndex(ValueLayout.JAVA_FLOAT, n * 2L, (float) Math.cos(phase));
                    in.setAtIndex(ValueLayout.JAVA_FLOAT, n * 2L + 1, (float) Math.sin(phase));
                    phase += dphase;
                    if (phase > Math.PI) {
                        phase -= 2.0 * Math.PI;
                    } else if (phase < -Math.PI) {
                        phase += 2.0 * Math.PI;
                    }
                }
                check(oversampled
                        ? LiquidDsp.firpfbch2_crcf_execute(bank, in, bins)
                        : LiquidDsp.firpfbch_crcf_analyzer_execute(bank, in, bins), "analyzer");
                if (f < settle) {
                    continue;
                }
                float re = bins.getAtIndex(ValueLayout.JAVA_FLOAT, 0);
                float im = bins.getAtIndex(ValueLayout.JAVA_FLOAT, 1);
                power += re * re + im * im;
                counted++;
            }
            if (oversampled) {
                LiquidDsp.firpfbch2_crcf_destroy(bank);
            } else {
                LiquidDsp.firpfbch_crcf_destroy(bank);
            }
            return power / counted;
        }
    }

    /** What the merge costs, in core-seconds per second of 8 Msps signal. */
    private static void cost(double rate, int branches, int m, float as, int synth, double binRate) {
        int half = branches / 2;
        try (Arena arena = Arena.ofShared()) {
            MemorySegment in = arena.allocate((long) half * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment bins = arena.allocate((long) branches * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment synthIn = arena.allocate((long) synth * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment synthOut = arena.allocate((long) synth * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment analyzer2 = LiquidDsp.firpfbch2_crcf_create_kaiser(
                    LiquidDsp.LIQUID_ANALYZER, branches, m, as);
            MemorySegment analyzer1 = LiquidDsp.firpfbch_crcf_create_kaiser(
                    LiquidDsp.LIQUID_ANALYZER, branches, m, as);
            MemorySegment synthesizer = LiquidDsp.firpfbch2_crcf_create_kaiser(
                    LiquidDsp.LIQUID_SYNTHESIZER, synth, m, as);
            MemorySegment wide = arena.allocate((long) branches * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());

            int analysisFrames = (int) (rate / half);          // one second of signal
            int synthFrames = (int) binRate;                   // one second, one merged channel
            System.out.printf(Locale.ROOT, "%-52s %9s %9s%n", "stage", "core-s/s", "x realtime");
            time("firpfbch2 " + branches + " br analysis (oversampled)", analysisFrames,
                    () -> LiquidDsp.firpfbch2_crcf_execute(analyzer2, in, bins));
            time("firpfbch  " + branches + " br analysis (critically sampled)", (int) (rate / branches),
                    () -> LiquidDsp.firpfbch_crcf_analyzer_execute(analyzer1, wide, bins));
            time("firpfbch2 " + synth + " ch synthesis, one 25 kHz channel", synthFrames,
                    () -> LiquidDsp.firpfbch2_crcf_execute(synthesizer, synthIn, synthOut));
            LiquidDsp.firpfbch2_crcf_destroy(analyzer2);
            LiquidDsp.firpfbch_crcf_destroy(analyzer1);
            LiquidDsp.firpfbch2_crcf_destroy(synthesizer);
        }
    }

    private static void time(String name, int frames, Runnable stage) {
        for (int i = 0; i < frames / 4 + 1; i++) {
            stage.run();
        }
        long start = System.nanoTime();
        for (int i = 0; i < frames; i++) {
            stage.run();
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        System.out.printf(Locale.ROOT, "%-52s %9.4f %8.0fx%n", name, seconds, 1.0 / seconds);
    }

    private static double tonePower(float[] re, float[] im, int n, double f) {
        double sumRe = 0.0;
        double sumIm = 0.0;
        double phase = 0.0;
        double dphase = -2.0 * Math.PI * f;
        for (int i = 0; i < n; i++) {
            double c = Math.cos(phase);
            double s = Math.sin(phase);
            sumRe += re[i] * c - im[i] * s;
            sumIm += im[i] * c + re[i] * s;
            phase += dphase;
            if (phase < -Math.PI) {
                phase += 2.0 * Math.PI;
            }
        }
        return (sumRe * sumRe + sumIm * sumIm) / ((double) n * n);
    }

    private static void copyBin(MemorySegment src, int from, MemorySegment dst, int to) {
        dst.setAtIndex(ValueLayout.JAVA_FLOAT, to * 2L, src.getAtIndex(ValueLayout.JAVA_FLOAT, from * 2L));
        dst.setAtIndex(ValueLayout.JAVA_FLOAT, to * 2L + 1, src.getAtIndex(ValueLayout.JAVA_FLOAT, from * 2L + 1));
    }

    private static void check(int rc, String what) {
        if (rc != 0) {
            throw new IllegalStateException(what + " failed: " + rc);
        }
    }

    private static String arg(String[] args, String key, String fallback) {
        for (String a : args) {
            if (a.startsWith(key + "=")) {
                return a.substring(key.length() + 1);
            }
        }
        return fallback;
    }

    private Pfb2SynthBench() {
    }
}

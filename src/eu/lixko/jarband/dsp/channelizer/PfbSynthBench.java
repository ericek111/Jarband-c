package eu.lixko.jarband.dsp.channelizer;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Locale;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Axis A3 of the 25 kHz raster plan: can three adjacent bins of the airband channelizer be put
 * back together into one 25 kHz channel, so that a 25 kHz raster costs no extra wideband work at
 * all?
 *
 * <p>A 25 kHz channel is exactly three of the airband bank's 8333 Hz bins, and the crossover
 * between neighbouring bins is power-complementary, which is suggestive but is not a proof: the
 * bank is maximally decimated, so every bin is individually aliased and the aliasing only cancels
 * against a matched synthesis. This measures whether it does.
 *
 * <p>The synthesis is a three-branch {@code firpfbch} synthesizer running at 25 kHz. That is the
 * matched partner of the analysis bank rather than an arbitrary choice: the analyser's prototype
 * has its cutoff at {@code 0.5/960} of 8 MHz and the synthesizer's at {@code 0.5/3} of 25 kHz,
 * which is the same 4167 Hz, and at equal {@code m} the two Kaiser designs have the same transition
 * width in Hz as well. The two banks are the same filter seen at two rates.
 *
 * <p>Three arms are reported per tone offset:
 * <ul>
 *   <li><b>synth</b> -- the three bins through that synthesizer.</li>
 *   <li><b>centre</b> -- the centre bin alone, i.e. what a 25 kHz raster would get by ignoring the
 *       neighbours. This is the response {@code PfbResponseBench} already measures, repeated here
 *       so the widening is visible against it.</li>
 *   <li><b>mean</b> -- the three bins averaged at the 8333 Hz frame rate, which is what
 *       {@code AirbandFrameProcessor} does today. Included to show it does not widen anything.</li>
 * </ul>
 *
 * <p>The number that decides A3 is not the response but the spur column: power that comes out of
 * the synthesizer at any frequency other than the tone's is uncancelled alias, and it lands on top
 * of wanted signal. VDL2 needs about +/-8.4 kHz of the +/-12.5 kHz the three bins span.
 *
 * <p>Usage: {@code java ... PfbSynthBench [rate=8000000] [branches=960] [m=16] [as=80]}
 */
public final class PfbSynthBench {

    private static final int SYNTH_BRANCHES = 3;

    public static void main(String[] args) {
        double rate = Double.parseDouble(arg(args, "rate", "8000000"));
        int branches = Integer.parseInt(arg(args, "branches", "960"));
        int m = Integer.parseInt(arg(args, "m", "16"));
        float as = Float.parseFloat(arg(args, "as", "80"));
        int frames = Integer.parseInt(arg(args, "frames", "4096"));

        double spacing = rate / branches;
        double outRate = spacing * SYNTH_BRANCHES;
        System.out.printf(Locale.ROOT,
                "analysis firpfbch %d branches m=%d As=%.0f at %.3f Msps -> bin spacing %.2f Hz%n",
                branches, m, as, rate / 1e6, spacing);
        System.out.printf(Locale.ROOT,
                "synthesis firpfbch %d branches m=%d As=%.0f at %.2f Hz (three bins merged)%n%n",
                SYNTH_BRANCHES, m, as, outRate);
        System.out.printf(Locale.ROOT, "%10s | %8s %8s | %8s | %8s | %s%n",
                "offset Hz", "synth dB", "spur dB", "centre dB", "mean dB", "note");

        if (arg(args, "scan", "0").equals("1")) {
            phaseScan(rate, branches, m, as, frames, outRate);
            return;
        }
        // Step in a divisor of the output rate so the tone lands on an exact output DFT bin and the
        // spur measurement is not just leakage from the tone itself.
        int sweepSteps = Integer.parseInt(arg(args, "steps", "50"));
        double step = outRate / 2.0 / sweepSteps;
        // On-centre first: every column is reported relative to its own arm at zero offset, so the
        // three arms are each compared against themselves rather than against each other's gain.
        double[] zero = measure(rate, branches, m, as, frames, 0.0, outRate);
        double[] ref = { zero[0], zero[2], zero[3] };
        for (int s = -sweepSteps; s <= sweepSteps; s++) {
            double offset = s * step;
            double[] r = s == 0 ? zero : measure(rate, branches, m, as, frames, offset, outRate);
            double synthDb = 10.0 * Math.log10(r[0] + 1e-30) - 10.0 * Math.log10(ref[0] + 1e-30);
            double spurDb = 10.0 * Math.log10(r[1] + 1e-30) - 10.0 * Math.log10(ref[0] + 1e-30);
            double centreDb = 10.0 * Math.log10(r[2] + 1e-30) - 10.0 * Math.log10(ref[1] + 1e-30);
            double meanDb = 10.0 * Math.log10(r[3] + 1e-30) - 10.0 * Math.log10(ref[2] + 1e-30);
            String note = Math.abs(offset) <= 8400 ? (synthDb < -0.5 ? "<-0.5 dB in VDL2 band" : "flat") : "";
            System.out.printf(Locale.ROOT, "%10.0f | %8.2f %8.2f | %8.2f | %8.2f | %s%n",
                    offset, synthDb, spurDb, centreDb, meanDb, note);
        }
    }

    /**
     * One tone through the whole chain.
     *
     * @return {@code {synthesised tone power, synthesised power everywhere else, centre-bin power,
     *         three-bin-average power}}
     */
    private static double[] measure(double rate, int branches, int m, float as, int frames,
                                    double offset, double outRate) {
        return measure(rate, branches, m, as, frames, offset, outRate, 0.0, 0.0);
    }

    /**
     * As above, with a fixed phase rotation applied to the upper and lower neighbour bins before
     * synthesis. Two banks written to different conventions would differ by exactly such a pair of
     * constants, so scanning them separates a convention mismatch from real uncancelled aliasing.
     */
    private static double[] measure(double rate, int branches, int m, float as, int frames,
                                    double offset, double outRate, double phaseUp, double phaseDown) {
        int samples = frames * branches;
        int settle = frames / 4;               // let both prototypes fill
        int counted = frames - settle;

        try (Arena arena = Arena.ofShared()) {
            MemorySegment in = arena.allocate((long) branches * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment bins = arena.allocate((long) branches * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment synthIn = arena.allocate(SYNTH_BRANCHES * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            MemorySegment synthOut = arena.allocate(SYNTH_BRANCHES * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());

            MemorySegment analyzer = LiquidDsp.firpfbch_crcf_create_kaiser(
                    LiquidDsp.LIQUID_ANALYZER, branches, m, as);
            MemorySegment synth = LiquidDsp.firpfbch_crcf_create_kaiser(
                    LiquidDsp.LIQUID_SYNTHESIZER, SYNTH_BRANCHES, m, as);

            int outCount = counted * SYNTH_BRANCHES;
            float[] outRe = new float[outCount];
            float[] outIm = new float[outCount];
            double centrePower = 0.0;
            double meanPower = 0.0;
            int outIndex = 0;

            float upCos = (float) Math.cos(phaseUp);
            float upSin = (float) Math.sin(phaseUp);
            float downCos = (float) Math.cos(phaseDown);
            float downSin = (float) Math.sin(phaseDown);
            double phase = 0.0;
            double dphase = 2.0 * Math.PI * offset / rate;
            for (int f = 0; f < frames; f++) {
                for (int n = 0; n < branches; n++) {
                    in.setAtIndex(ValueLayout.JAVA_FLOAT, n * 2L, (float) Math.cos(phase));
                    in.setAtIndex(ValueLayout.JAVA_FLOAT, n * 2L + 1, (float) Math.sin(phase));
                    phase += dphase;
                    if (phase > Math.PI) {
                        phase -= 2.0 * Math.PI;
                    } else if (phase < -Math.PI) {
                        phase += 2.0 * Math.PI;
                    }
                }
                check(LiquidDsp.firpfbch_crcf_analyzer_execute(analyzer, in, bins), "analyzer");

                // Synthesizer bin k sits at k*outRate/3 of the 25 kHz stream, so bin 2 is -8333 Hz,
                // not +16667: the bin below the centre goes there.
                copyBin(bins, 0, synthIn, 0);
                rotateBin(bins, 1, synthIn, 1, upCos, upSin);
                rotateBin(bins, branches - 1, synthIn, 2, downCos, downSin);
                check(LiquidDsp.firpfbch_crcf_synthesizer_execute(synth, synthIn, synthOut), "synthesizer");

                if (f < settle) {
                    continue;
                }
                for (int k = 0; k < SYNTH_BRANCHES; k++) {
                    outRe[outIndex] = synthOut.getAtIndex(ValueLayout.JAVA_FLOAT, k * 2L);
                    outIm[outIndex] = synthOut.getAtIndex(ValueLayout.JAVA_FLOAT, k * 2L + 1);
                    outIndex++;
                }
                float cRe = bins.getAtIndex(ValueLayout.JAVA_FLOAT, 0);
                float cIm = bins.getAtIndex(ValueLayout.JAVA_FLOAT, 1);
                centrePower += cRe * cRe + cIm * cIm;
                float mRe = (cRe + bins.getAtIndex(ValueLayout.JAVA_FLOAT, 2L)
                        + bins.getAtIndex(ValueLayout.JAVA_FLOAT, (branches - 1) * 2L)) / 3.0f;
                float mIm = (cIm + bins.getAtIndex(ValueLayout.JAVA_FLOAT, 3L)
                        + bins.getAtIndex(ValueLayout.JAVA_FLOAT, (branches - 1) * 2L + 1)) / 3.0f;
                meanPower += mRe * mRe + mIm * mIm;
            }

            LiquidDsp.firpfbch_crcf_destroy(analyzer);
            LiquidDsp.firpfbch_crcf_destroy(synth);

            double total = 0.0;
            for (int i = 0; i < outCount; i++) {
                total += outRe[i] * outRe[i] + outIm[i] * outIm[i];
            }
            double tone = goertzelPower(outRe, outIm, offset / outRate);
            double spur = Math.max(0.0, total / outCount - tone);
            return new double[] { tone, spur, centrePower / counted, meanPower / counted };
        }
    }

    /** Mean power of the complex tone at normalised frequency {@code f}, by direct correlation. */
    private static double goertzelPower(float[] re, float[] im, double f) {
        double sumRe = 0.0;
        double sumIm = 0.0;
        double dphase = -2.0 * Math.PI * f;
        double phase = 0.0;
        for (int i = 0; i < re.length; i++) {
            double c = Math.cos(phase);
            double s = Math.sin(phase);
            sumRe += re[i] * c - im[i] * s;
            sumIm += im[i] * c + re[i] * s;
            phase += dphase;
            if (phase < -Math.PI) {
                phase += 2.0 * Math.PI;
            }
        }
        double n = re.length;
        return (sumRe * sumRe + sumIm * sumIm) / (n * n);
    }

    private static void rotateBin(MemorySegment bins, int from, MemorySegment dst, int to,
                                  float c, float sn) {
        float re = bins.getAtIndex(ValueLayout.JAVA_FLOAT, from * 2L);
        float im = bins.getAtIndex(ValueLayout.JAVA_FLOAT, from * 2L + 1);
        dst.setAtIndex(ValueLayout.JAVA_FLOAT, to * 2L, re * c - im * sn);
        dst.setAtIndex(ValueLayout.JAVA_FLOAT, to * 2L + 1, im * c + re * sn);
    }

    /**
     * Scans both neighbour phases at the bin crossover, where a convention mismatch would do the
     * most damage: the two bins contribute equally there, so a wrong relative phase both cancels
     * wanted signal and leaves the alias standing.
     */
    private static void phaseScan(double rate, int branches, int m, float as, int frames,
                                  double outRate) {
        // Not the crossover itself: there the tone lands exactly on both bins' Nyquist edge, which
        // is degenerate and insensitive to phase. Just inside it is where the sweep does its damage.
        double crossover = Double.parseDouble(System.getProperty("scan.offset", "4250"));
        double reference = measure(rate, branches, m, as, frames, 0.0, outRate)[0];
        System.out.printf(Locale.ROOT, "phase scan at %.0f Hz (near the bin crossover), %d x %d steps%n",
                crossover, 12, 12);
        System.out.printf(Locale.ROOT, "%8s %8s %10s %10s%n", "up deg", "down deg", "tone dB", "spur dB");
        double bestTone = Double.NEGATIVE_INFINITY;
        double bestUp = 0.0;
        double bestDown = 0.0;
        double bestSpur = 0.0;
        for (int i = 0; i < 12; i++) {
            for (int j = 0; j < 12; j++) {
                double up = 2.0 * Math.PI * i / 12.0;
                double down = 2.0 * Math.PI * j / 12.0;
                double[] r = measure(rate, branches, m, as, frames, crossover, outRate, up, down);
                double tone = 10.0 * Math.log10(r[0] / reference + 1e-30);
                double spur = 10.0 * Math.log10(r[1] / reference + 1e-30);
                if (tone > bestTone) {
                    bestTone = tone;
                    bestSpur = spur;
                    bestUp = Math.toDegrees(up);
                    bestDown = Math.toDegrees(down);
                }
                System.out.printf(Locale.ROOT, "%8.0f %8.0f %10.2f %10.2f%n",
                        Math.toDegrees(up), Math.toDegrees(down), tone, spur);
            }
        }
        System.out.printf(Locale.ROOT, "%nbest: up=%.0f down=%.0f  tone %.2f dB  spur %.2f dB%n",
                bestUp, bestDown, bestTone, bestSpur);
    }

    private static void copyBin(MemorySegment bins, int from, MemorySegment dst, int to) {
        dst.setAtIndex(ValueLayout.JAVA_FLOAT, to * 2L, bins.getAtIndex(ValueLayout.JAVA_FLOAT, from * 2L));
        dst.setAtIndex(ValueLayout.JAVA_FLOAT, to * 2L + 1, bins.getAtIndex(ValueLayout.JAVA_FLOAT, from * 2L + 1));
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

    private PfbSynthBench() {
    }
}

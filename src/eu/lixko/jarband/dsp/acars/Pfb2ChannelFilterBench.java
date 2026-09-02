package eu.lixko.jarband.dsp.acars;

import java.util.Locale;


/**
 * What it costs to give every {@code firpfbch2} bin the adjacent-channel isolation the critically
 * sampled bank provides for free.
 *
 * <p>An oversampled bin is two channels wide (measured in {@code Pfb2SynthBench}: flat to 7.8 kHz,
 * -6 dB at the neighbour's centre), so a voice channel decoded straight out of one needs a complex
 * lowpass of its own ahead of the AM detector. The reference it has to match is the critically
 * sampled bin at m=16: -6.02 dB at 4167 Hz, -43.1 at 4688, -82.9 at 5208, -96.2 at 5729. That is a
 * stiff spec -- 80 dB inside 1 kHz -- and this measures both the taps it needs and what running one
 * per channel costs.
 *
 * <p>The comparison that matters is against the bank itself, because the bank filters all 960 bins
 * in one FFT-driven pass while this pays per channel, and {@code ChannelPlan.visibleAirband} builds
 * a channel for every 8333 Hz slot in the SDR passband -- 900 of them at 8 Msps.
 *
 * <p>Usage: {@code java ... Pfb2ChannelFilterBench [binRate=16666.67] [channels=900] [seconds=2]}
 */
public final class Pfb2ChannelFilterBench {

    /** {offset Hz, dB} the critically sampled bin achieves at m=16, from Pfb2SynthBench bin=1. */
    private static final double[][] REFERENCE = {
        { 3646, -0.06 }, { 4167, -6.02 }, { 4688, -43.12 }, { 5208, -82.94 }, { 5729, -96.18 },
    };

    public static void main(String[] args) {
        double binRate = Double.parseDouble(arg(args, "binRate", "16666.666667"));
        int channels = Integer.parseInt(arg(args, "channels", "900"));
        double seconds = Double.parseDouble(arg(args, "seconds", "2"));

        System.out.printf(Locale.ROOT,
                "complex lowpass on a %.0f Hz bin, decimating /2 to %.0f Hz%n%n",
                binRate, binRate / 2);
        System.out.printf(Locale.ROOT, "%6s | %9s %9s %9s %9s %9s | %s%n",
                "taps", "3646", "4167", "4688", "5208", "5729", "meets firpfbch m=16");
        int chosen = 0;
        for (int taps : new int[] { 63, 79, 95, 111, 127, 159, 191 }) {
            float[] h = AcarsFir.designLowpass(0.25, taps, 100.0);
            boolean ok = true;
            StringBuilder row = new StringBuilder();
            for (double[] ref : REFERENCE) {
                double db = responseDb(h, ref[0] / binRate);
                // Match or beat the reference, with a tenth of a dB of slack for design noise.
                ok &= db <= ref[1] + 0.1;
                row.append(String.format(Locale.ROOT, " %9.2f", db));
            }
            System.out.printf(Locale.ROOT, "%6d |%s | %s%n", taps, row, ok ? "yes" : "no");
            if (ok && chosen == 0) {
                chosen = taps;
            }
        }
        if (chosen == 0) {
            System.out.println("\nnone of the tried lengths meets it; widen the sweep");
            return;
        }
        System.out.printf(Locale.ROOT, "%nsmallest that meets it: %d taps%n%n", chosen);

        for (int n : new int[] { 1, 12, channels }) {
            time(n, chosen, binRate, seconds);
        }
    }

    /** |H| in dB at normalised frequency {@code f}, relative to DC. */
    private static double responseDb(float[] h, double f) {
        double re = 0.0;
        double im = 0.0;
        double dc = 0.0;
        for (int n = 0; n < h.length; n++) {
            double phase = -2.0 * Math.PI * f * n;
            re += h[n] * Math.cos(phase);
            im += h[n] * Math.sin(phase);
            dc += h[n];
        }
        return 10.0 * Math.log10((re * re + im * im) / (dc * dc) + 1e-30);
    }

    private static void time(int channels, int taps, double binRate, double seconds) {
        float[] h = AcarsFir.designLowpass(0.25, taps, 100.0);
        AcarsFir.ComplexFirDecimator[] filters = new AcarsFir.ComplexFirDecimator[channels];
        for (int c = 0; c < channels; c++) {
            filters[c] = new AcarsFir.ComplexFirDecimator(h);
        }
        int samples = (int) (binRate * seconds);
        // Warm up, then time. Content is irrelevant to throughput, so a cheap ramp will do.
        for (int pass = 0; pass < 2; pass++) {
            long start = System.nanoTime();
            for (int n = 0; n < samples; n++) {
                float re = (n & 63) * 0.01f;
                float im = (n & 31) * 0.01f;
                for (int c = 0; c < channels; c++) {
                    AcarsFir.ComplexFirDecimator f = filters[c];
                    f.push(re, im);
                    if ((n & 1) == 1) {
                        f.compute();
                        f.imag();
                    }
                }
            }
            if (pass == 1) {
                double wall = (System.nanoTime() - start) / 1e9;
                System.out.printf(Locale.ROOT,
                        "%4d channels x %d taps: %.4f core-s per second of signal (%.5f per channel)%n",
                        channels, taps, wall / seconds, wall / seconds / channels);
            }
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

    private Pfb2ChannelFilterBench() {
    }
}

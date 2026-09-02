package eu.lixko.jarband.dsp.acars;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Locale;

import eu.lixko.jarband.capture.NativeSampleBlock;
import eu.lixko.jarband.dsp.channelizer.ChannelizedFrame;
import eu.lixko.jarband.dsp.channelizer.ChannelizedFrameRing;
import eu.lixko.jarband.dsp.channelizer.LiquidPfbAnalyzer;
import eu.lixko.jarband.dsp.channelizer.PfbConfig;

/**
 * Measures how much of one polyphase bin is actually usable, by sweeping a tone across the bin and
 * reading the power that comes out of it.
 *
 * <p>This is the number that decides whether a 25 kHz-raster channelizer can feed a mode: the bin
 * spacing is not the bin's flat bandwidth. {@code firpfbch} is maximally decimated, so each bin
 * runs at exactly the branch spacing and its prototype filter has to roll off inside that -- the
 * outer part of the bin is both attenuated and alias-contaminated by its neighbours. ACARS needs
 * roughly +/-4 kHz clean; VDL2's D8PSK needs about +/-8.4 kHz. Where the curve below crosses
 * -0.5 dB and -3 dB says which of those the raster can carry.
 */
public final class PfbResponseBench {

    public static void main(String[] args) {
        double rate = Double.parseDouble(arg(args, "rate", "8000000"));
        int branches = Integer.parseInt(arg(args, "branches", "320"));
        int m = Integer.parseInt(arg(args, "m", "16"));
        double spacing = rate / branches;
        int frames = 4096;
        int samples = frames * branches;

        System.out.printf(Locale.ROOT,
                "firpfbch %d branches, m=%d, at %.0f Msps: spacing %.0f Hz, bin runs at %.0f Hz%n",
                branches, m, rate / 1e6, spacing, spacing);
        System.out.printf(Locale.ROOT, "%n%10s %10s %10s   %s%n",
                "offset Hz", "in-bin dB", "leak dB", "note");

        double reference = Double.NaN;
        try (Arena arena = Arena.ofShared()) {
            MemorySegment block = arena.allocate((long) samples * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            for (double offset = 0; offset <= spacing * 0.75; offset += spacing / 40.0) {
                for (int n = 0; n < samples; n++) {
                    double phase = 2.0 * Math.PI * offset * n / rate;
                    block.setAtIndex(ValueLayout.JAVA_FLOAT, n * 2L, (float) Math.cos(phase));
                    block.setAtIndex(ValueLayout.JAVA_FLOAT, n * 2L + 1, (float) Math.sin(phase));
                }
                double[] power = binPower(rate, branches, m, frames, block, samples);
                double db = 10.0 * Math.log10(power[0] + 1e-30);
                double leak = 10.0 * Math.log10(power[1] + 1e-30);
                if (Double.isNaN(reference)) {
                    reference = db;
                }
                String note = "";
                if (offset > 0 && offset <= spacing / 2) {
                    note = db - reference < -3.0 ? "past -3 dB" : db - reference < -0.5 ? "past -0.5 dB" : "flat";
                }
                System.out.printf(Locale.ROOT, "%10.0f %10.2f %10.2f   %s%n",
                        offset, db - reference, leak - reference, note);
            }
        }
    }

    /** Power in bin 0 and in its immediate neighbour, for one tone. */
    private static double[] binPower(double rate, int branches, int semiLength, int frames,
                                     MemorySegment block, int samples) {
        PfbConfig config = new PfbConfig(branches, semiLength, 80.0f, rate, rate);
        try (LiquidPfbAnalyzer analyzer = new LiquidPfbAnalyzer(config)) {
            ChannelizedFrameRing ring = new ChannelizedFrameRing(4, branches);
            NativeSampleBlock nb = new NativeSampleBlock(block, samples, 0, 0);
            double self = 0.0;
            double neighbour = 0.0;
            int counted = 0;
            for (int f = 0; f < frames; f++) {
                ChannelizedFrame frame = analyzer.execute(nb, f, ring);
                if (f < frames / 4) {
                    continue;                       // let the prototype filter fill
                }
                self += frame.i(0) * frame.i(0) + frame.q(0) * frame.q(0);
                neighbour += frame.i(1) * frame.i(1) + frame.q(1) * frame.q(1);
                counted++;
            }
            return new double[] { self / counted, neighbour / counted };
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

    private PfbResponseBench() {
    }
}

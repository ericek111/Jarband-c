package eu.lixko.jarband.dsp.vdl2;

import java.util.Locale;

/**
 * Receive channel filter for the dumpvdl2-style D8PSK demodulator: a short linear-phase
 * windowed-sinc low-pass on the decimated 105 kHz stream, just before the symbol phase decision.
 * dumpvdl2 channelises with only a 2-pole Chebyshev IIR, whose non-linear phase and gentle
 * roll-off leak out-of-band noise into that decision, so this filter is where essentially all of
 * the decode-rate gain over dumpvdl2 comes from.
 *
 * <p>It is not, and must not become, a matched filter: the transmit chain is full raised-cosine,
 * Nyquist at the transmitter, so an RRC receive filter multiplies RC*RRC, breaks the Nyquist
 * property and injects heavy ISI. Measured on real signal it more than halved decode yield.
 *
 * <p>The cutoff does sit inside the signal band, which is not a mistake. It belongs just past the
 * signal edge while each symbol is referenced against one preceding sample, but an averaged
 * reference (see {@code DumpVdl2ChannelProcessor#DEFAULT_DFDD_ALPHA}) is far less noise-limited,
 * and narrow filtering correlates noise between a symbol and the neighbours its reference is built
 * from, so part of it cancels. Cutoff and reference are coupled -- re-measure one after the other.
 *
 * <p>The optimum is a plateau, measured at 6875-7375 Hz under the two-sided reference, and the
 * default is its centre. Erring wide costs a little; erring narrow past the knee -- somewhere below
 * 6875, with 6500 already down 1.7% -- collapses into ISI. The argmax inside the plateau is not
 * stable: it lands at 7000 on one half of the reference capture and 7250 on the other, a few frames
 * either way, so the centre is the only defensible point in it. Taps below ~47 lose a few percent;
 * 63 matches 95 and costs almost nothing.
 */
public final class Vdl2MatchedFilter {

    public static final float DEFAULT_CUTOFF_HZ = 7_100.0f;
    public static final int DEFAULT_TAPS = 63;

    /** {@code taps} of 0 disables the filter entirely; only benchmarks should do that. */
    public record Config(float cutoffHz, int taps) {
        public Config {
            if (taps != 0 && (taps < 3 || (taps & 1) == 0)) {
                throw new IllegalArgumentException("taps must be 0 or an odd number >= 3");
            }
            if (taps != 0 && !(cutoffHz > 0.0f)) {
                throw new IllegalArgumentException("cutoffHz must be positive");
            }
        }

        public static Config defaults() {
            return new Config(DEFAULT_CUTOFF_HZ, DEFAULT_TAPS);
        }

        public String describe() {
            return taps == 0 ? "disabled"
                    : String.format(Locale.ROOT, "%.0f Hz, %d taps", cutoffHz, taps);
        }
    }

    /** Designs the FIR taps at the demod rate, or an empty array when disabled. */
    public static float[] design(Config config, int demodRateHz) {
        if (config.taps() == 0) {
            return new float[0];
        }
        return normalizeDc(windowedSinc(config.cutoffHz() / demodRateHz, config.taps()));
    }

    // Hamming-windowed sinc low-pass. normalizedCutoff is fc/fs in (0, 0.5).
    private static float[] windowedSinc(float normalizedCutoff, int taps) {
        float[] h = new float[taps];
        int m = taps - 1;
        double fc = normalizedCutoff;
        for (int i = 0; i < taps; i++) {
            double x = i - m / 2.0;
            double sinc = (Math.abs(x) < 1e-9) ? 2.0 * fc
                    : Math.sin(2.0 * Math.PI * fc * x) / (Math.PI * x);
            double window = 0.54 - 0.46 * Math.cos(2.0 * Math.PI * i / m);
            h[i] = (float) (sinc * window);
        }
        return h;
    }

    private static float[] normalizeDc(float[] h) {
        double sum = 0.0;
        for (float v : h) {
            sum += v;
        }
        if (Math.abs(sum) > 1e-12) {
            for (int i = 0; i < h.length; i++) {
                h[i] /= (float) sum;
            }
        }
        return h;
    }

    private Vdl2MatchedFilter() {
    }
}

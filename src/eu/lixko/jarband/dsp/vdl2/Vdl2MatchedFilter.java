package eu.lixko.jarband.dsp.vdl2;

import java.util.Locale;

/**
 * Receive channel filter for the dumpvdl2-style D8PSK demodulator: a short linear-phase
 * windowed-sinc low-pass applied to the decimated 105 kHz complex stream, just before the
 * symbol phase decision.
 *
 * <p>dumpvdl2 itself channelises with only a 2-pole Chebyshev IIR, which has non-linear phase
 * near cutoff and a gentle roll-off, so it leaks a lot of out-of-band noise into the
 * single-sample phase decision. This filter is where essentially all of the decode-rate gain
 * over dumpvdl2 comes from -- removing it costs about 25% of decoded frames.
 *
 * <p>The passband is deliberately <em>flat across the whole ~8.4 kHz VDL2 signal band</em> with
 * a sharp cut just past it: it rejects noise and adjacent channels without reshaping the pulse.
 * A true matched filter (root-raised-cosine) is <em>not</em> used, because this transmit chain is
 * full raised-cosine (Nyquist at the transmitter); an RRC receive filter would multiply RC*RRC,
 * break the Nyquist property and inject heavy ISI -- measured on real signal, it collapsed decode
 * yield to under 40% of baseline.
 *
 * <p>Measured on a fixed capture, the cutoff optimum sits at 8500 Hz -- just above the VDL2
 * raised-cosine signal edge at Rs*(1+alpha)/2 = 8.4 kHz, which is exactly where theory puts it.
 * It falls away on both sides (8000 and 9500 both lose ~0.4%). Taps below ~47 lose about 2-3%;
 * 63 is marginally ahead of 47 and costs almost nothing. Cost is ~10 MMAC/s per channel.
 */
public final class Vdl2MatchedFilter {

    public static final float DEFAULT_CUTOFF_HZ = 8_500.0f;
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

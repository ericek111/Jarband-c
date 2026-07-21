package eu.lixko.jarband.dsp.vdl2;

/**
 * Receive matched / channel filter for the dumpvdl2-style D8PSK demodulator.
 *
 * <p>dumpvdl2 (and, historically, this backend) uses only a cheap 2-pole Chebyshev IIR at
 * 8 kHz for channelisation. That filter has non-linear phase near cutoff and a gentle
 * 40 dB/decade roll-off, so it passes a lot of out-of-band noise into the single-sample
 * D8PSK phase decision. A short <em>linear-phase</em> FIR applied to the decimated
 * 105 kHz complex stream, matched to the VDL2 signal band, sharply reduces the noise at
 * the decision instant without distorting the differential phases.
 *
 * <p>An offline AWGN Monte-Carlo benchmark (synthetic VDL2 bursts, D8PSK, alpha=0.6;
 * see {@link Vdl2DemodBench}) shows the {@link Mode#LPF} default cutting symbol-error-rate
 * roughly 1.5-3x versus the bare 2-pole across the marginal Es/N0 range, robustly better
 * than baseline whether the transmit pulse is modelled as root-raised-cosine or full
 * raised-cosine. Real captures on this project's signal chain behave like a full-RC
 * (Nyquist-at-transmitter) source, so the LPF is deliberately a <em>flat</em> pass through
 * the whole signal band with a sharp cut just past it -- it rejects noise/adjacent channels
 * without reshaping the pulse.
 *
 * <p>{@link Mode#RRC} is a true matched filter, optimal only when the <em>transmit</em>
 * chain is RRC-shaped. On a full-RC chain RRC multiplies RC*RRC, breaking the Nyquist
 * property and injecting heavy ISI -- on this project's real signal it collapsed decode
 * yield to under 40% of baseline. Leave it off unless a capture proves the chain is RRC.
 *
 * <p>Taps run at the 105 kHz demod rate (10 samples/symbol), so even the longest presets
 * are only a couple of MMAC/s per channel.
 */
public final class Vdl2MatchedFilter {

    public enum Mode {
        /** No FIR; exact dumpvdl2 behaviour (2-pole IIR only). */
        OFF,
        /** Linear-phase windowed-sinc low-pass at the VDL2 signal edge (robust default). */
        LPF,
        /** Root-raised-cosine matched filter (optimal for an RRC-shaped transmit chain). */
        RRC
    }

    public static final Mode DEFAULT_MODE = Mode.LPF;
    /**
     * The VDL2 raised-cosine spectrum ends at Rs*(1+alpha)/2 = 8.4 kHz. The default cutoff sits
     * a bit above that so the passband stays flat through the whole signal (no reshaping, hence
     * no ISI on a Nyquist/full-RC transmit chain) and only rejects noise past the signal edge.
     * Cutting right at 8.4 kHz measurably hurts on an RC chain; 9.5 kHz does not.
     */
    public static final float DEFAULT_LPF_CUTOFF_HZ = 9_500.0f;
    public static final int DEFAULT_LPF_TAPS = 47;
    public static final float DEFAULT_RRC_ALPHA = 0.6f;
    public static final int DEFAULT_RRC_SPAN_SYMBOLS = 8;

    public record Config(Mode mode, float lpfCutoffHz, int lpfTaps, float rrcAlpha, int rrcSpanSymbols) {
        public Config {
            if (mode == null) {
                throw new IllegalArgumentException("mode must not be null");
            }
            if (mode == Mode.LPF) {
                if (!(lpfCutoffHz > 0.0f)) {
                    throw new IllegalArgumentException("lpfCutoffHz must be positive");
                }
                if (lpfTaps < 3 || (lpfTaps & 1) == 0) {
                    throw new IllegalArgumentException("lpfTaps must be an odd number >= 3");
                }
            }
            if (mode == Mode.RRC) {
                if (!(rrcAlpha > 0.0f) || rrcAlpha > 1.0f) {
                    throw new IllegalArgumentException("rrcAlpha must be in (0, 1]");
                }
                if (rrcSpanSymbols < 2) {
                    throw new IllegalArgumentException("rrcSpanSymbols must be >= 2");
                }
            }
        }

        public static Config defaults() {
            return new Config(DEFAULT_MODE, DEFAULT_LPF_CUTOFF_HZ, DEFAULT_LPF_TAPS,
                    DEFAULT_RRC_ALPHA, DEFAULT_RRC_SPAN_SYMBOLS);
        }

        public static Config off() {
            return new Config(Mode.OFF, DEFAULT_LPF_CUTOFF_HZ, DEFAULT_LPF_TAPS,
                    DEFAULT_RRC_ALPHA, DEFAULT_RRC_SPAN_SYMBOLS);
        }

        public String describe() {
            return switch (mode) {
                case OFF -> "off (2-pole IIR only)";
                case LPF -> String.format(java.util.Locale.ROOT, "LPF %.0f Hz, %d taps", lpfCutoffHz, lpfTaps);
                case RRC -> String.format(java.util.Locale.ROOT, "RRC alpha=%.2f, span=%d sym", rrcAlpha, rrcSpanSymbols);
            };
        }
    }

    public static Mode parseMode(String value) {
        if (value == null) {
            return DEFAULT_MODE;
        }
        return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "off", "none", "false", "disabled" -> Mode.OFF;
            case "lpf", "sinc", "on", "true" -> Mode.LPF;
            case "rrc", "matched" -> Mode.RRC;
            default -> throw new IllegalArgumentException("Unknown VDL2 matched filter mode: " + value);
        };
    }

    /**
     * Designs the FIR taps at the demod rate (10 samples/symbol). Returns an empty array
     * when the filter is disabled.
     */
    public static float[] design(Config config, int demodRateHz, int samplesPerSymbol) {
        return switch (config.mode()) {
            case OFF -> new float[0];
            case LPF -> normalizeDc(windowedSinc(config.lpfCutoffHz() / demodRateHz, config.lpfTaps()));
            case RRC -> normalizeDc(rootRaisedCosine(config.rrcAlpha(), samplesPerSymbol, config.rrcSpanSymbols()));
        };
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

    private static float[] rootRaisedCosine(float beta, int sps, int spanSymbols) {
        int n = spanSymbols * sps;               // -> n+1 symmetric taps
        float[] h = new float[n + 1];
        for (int i = 0; i <= n; i++) {
            double t = (i - n / 2.0) / sps;       // time in symbols
            h[i] = (float) rrcTap(t, beta);
        }
        return h;
    }

    private static double rrcTap(double t, double beta) {
        if (Math.abs(t) < 1e-8) {
            return 1.0 - beta + 4.0 * beta / Math.PI;
        }
        double at = Math.abs(t);
        if (Math.abs(at - 1.0 / (4.0 * beta)) < 1e-6) {
            double x = Math.PI / (4.0 * beta);
            return (beta / Math.sqrt(2.0))
                    * ((1.0 + 2.0 / Math.PI) * Math.sin(x) + (1.0 - 2.0 / Math.PI) * Math.cos(x));
        }
        double num = Math.sin(Math.PI * t * (1.0 - beta))
                + 4.0 * beta * t * Math.cos(Math.PI * t * (1.0 + beta));
        double den = Math.PI * t * (1.0 - Math.pow(4.0 * beta * t, 2));
        return num / den;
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

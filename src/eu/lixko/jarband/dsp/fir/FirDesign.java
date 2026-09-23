package eu.lixko.jarband.dsp.fir;

/**
 * Kaiser-windowed-sinc low-pass design, shared by the decoders that filter their own channel.
 *
 * <p>It lived in the ACARS chain first and moved here unchanged when the VOR analyser needed the
 * same thing: a linear-phase prototype whose group delay is exactly half its span, which is what
 * lets a phase measurement downstream be corrected by a known constant.
 */
public final class FirDesign {

    private FirDesign() {
    }

    /** Windowed-sinc low-pass, DC-normalised. {@code normalizedCutoff} is fc/fs in (0, 0.5). */
    public static float[] lowpass(double normalizedCutoff, int taps, double stopbandDb) {
        float[] h = new float[taps];
        int m = taps - 1;
        double beta = kaiserBeta(stopbandDb);
        double i0beta = besselI0(beta);
        double sum = 0.0;
        for (int i = 0; i < taps; i++) {
            double x = i - m / 2.0;
            double sinc = (Math.abs(x) < 1e-9) ? 2.0 * normalizedCutoff
                    : Math.sin(2.0 * Math.PI * normalizedCutoff * x) / (Math.PI * x);
            double r = 2.0 * i / m - 1.0;
            double window = besselI0(beta * Math.sqrt(Math.max(0.0, 1.0 - r * r))) / i0beta;
            h[i] = (float) (sinc * window);
            sum += h[i];
        }
        if (Math.abs(sum) > 1e-12) {
            for (int i = 0; i < taps; i++) {
                h[i] /= (float) sum;
            }
        }
        return h;
    }

    /**
     * Odd tap count meeting a transition width and stopband attenuation, by the Kaiser estimate.
     * Odd keeps the group delay a whole number of samples, which matters only for tidiness here.
     */
    public static int tapsFor(double transitionWidth, double stopbandDb) {
        int taps = (int) Math.ceil((stopbandDb - 8.0) / (2.285 * 2.0 * Math.PI * transitionWidth));
        return (taps & 1) == 1 ? taps : taps + 1;
    }

    private static double kaiserBeta(double stopbandDb) {
        if (stopbandDb > 50.0) {
            return 0.1102 * (stopbandDb - 8.7);
        }
        if (stopbandDb >= 21.0) {
            return 0.5842 * Math.pow(stopbandDb - 21.0, 0.4) + 0.07886 * (stopbandDb - 21.0);
        }
        return 0.0;
    }

    private static double besselI0(double x) {
        double sum = 1.0;
        double term = 1.0;
        for (int k = 1; k < 40; k++) {
            term *= (x / (2.0 * k)) * (x / (2.0 * k));
            sum += term;
            if (term < 1e-14 * sum) {
                break;
            }
        }
        return sum;
    }
}

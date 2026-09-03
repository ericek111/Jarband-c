package eu.lixko.jarband.dsp.acars;

/**
 * Kaiser-windowed low-pass design plus the decimating complex FIR the ACARS channel chain runs on.
 *
 * <p>Deliberately a copy of the equivalent private helpers in the VDL2 demodulator rather than a
 * shared extraction: those constants are tuned against a measured decode-rate curve and are not to
 * be perturbed by a refactor done for a different mode.
 */
final class AcarsFir {

    /**
     * Quarter-degree sine and cosine for the channel downmix, one entry past a full turn so the
     * interpolation between {@code i} and {@code i + 1} never wraps. Shared by every channel: the
     * tables are read-only and the phase accumulator lives in the caller.
     */
    static final float[] SIN_LUT = trigLut(true);
    static final float[] COS_LUT = trigLut(false);

    private static float[] trigLut(boolean sine) {
        float[] lut = new float[257];
        for (int i = 0; i < lut.length; i++) {
            double phase = 2.0 * Math.PI * i / 256.0;
            lut[i] = (float) (sine ? Math.sin(phase) : Math.cos(phase));
        }
        return lut;
    }

    /** Windowed-sinc low-pass, DC-normalised. {@code normalizedCutoff} is fc/fs in (0, 0.5). */
    static float[] designLowpass(double normalizedCutoff, int taps, double stopbandDb) {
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
    static int tapsFor(double transitionWidth, double stopbandDb) {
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

    /**
     * Linear-phase complex FIR evaluated only at decimation instants: {@link #push} is O(1) per
     * input sample, {@link #compute} is O(taps) once per output sample. The history is duplicated
     * so the dot product is a straight-line loop with no circular wrap.
     */
    static final class ComplexFirDecimator {
        private final float[] taps;
        private final float[] histRe;
        private final float[] histIm;
        private final int length;
        private int pos;
        private float outImag;

        ComplexFirDecimator(float[] source) {
            this.length = source.length;
            this.taps = reversed(source);
            this.histRe = new float[length * 2];
            this.histIm = new float[length * 2];
        }

        int taps() {
            return length;
        }

        void push(float re, float im) {
            histRe[pos] = re;
            histRe[pos + length] = re;
            histIm[pos] = im;
            histIm[pos + length] = im;
            if (++pos == length) {
                pos = 0;
            }
        }

        float compute() {
            outImag = dot(taps, histIm, pos, length);
            return dot(taps, histRe, pos, length);
        }

        float imag() {
            return outImag;
        }
    }

    private static float dot(float[] taps, float[] hist, int from, int n) {
        float sum = 0.0f;
        for (int i = 0; i < n; i++) {
            sum += taps[i] * hist[from + i];
        }
        return sum;
    }

    private static float[] reversed(float[] h) {
        float[] r = new float[h.length];
        for (int i = 0; i < h.length; i++) {
            r[i] = h[h.length - 1 - i];
        }
        return r;
    }

    private AcarsFir() {
    }
}

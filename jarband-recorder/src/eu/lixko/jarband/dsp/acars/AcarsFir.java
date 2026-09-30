package eu.lixko.jarband.dsp.acars;

import eu.lixko.jarband.dsp.fir.FirDesign;

/**
 * The downmix tables and the decimating complex FIR the ACARS channel chain runs on.
 *
 * <p>The window design itself moved to {@link FirDesign} when the VOR analyser needed the same
 * prototype; what stays here is this chain's own. The VDL2 demodulator keeps its equivalent
 * helpers private on purpose: its constants are tuned against a measured decode-rate curve and are
 * not to be perturbed by a refactor done for a different mode.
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
        return FirDesign.lowpass(normalizedCutoff, taps, stopbandDb);
    }

    /** @see FirDesign#tapsFor */
    static int tapsFor(double transitionWidth, double stopbandDb) {
        return FirDesign.tapsFor(transitionWidth, stopbandDb);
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

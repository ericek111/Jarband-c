package eu.lixko.jarband.dsp.vdl2;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

public final class DumpVdl2ChannelProcessor implements Vdl2ChannelBackend {
    public static final int SYMBOL_RATE = 10_500;
    public static final int SAMPLES_PER_SYMBOL = 10;
    public static final int DEMOD_SAMPLE_RATE = SYMBOL_RATE * SAMPLES_PER_SYMBOL;

    private static final int PREAMBLE_SYMBOLS = 16;
    private static final int SYNC_BUFFER_LENGTH = PREAMBLE_SYMBOLS * SAMPLES_PER_SYMBOL;
    // Preamble sync is attempted every 3rd sample. Measured optimal: a shorter stride makes the
    // parabola-vertex timing fit ill-conditioned, a longer one loses timing resolution.
    private static final int SYNC_SEARCH_STRIDE = 3;
    public static final float DEFAULT_SYNC_THRESHOLD = 4.0f;
    public static final float DEFAULT_MAX_PPM = 0.0f;
    public static final Vdl2MatchedFilter.Config DEFAULT_MATCHED_FILTER = Vdl2MatchedFilter.Config.defaults();
    /**
     * Taps for the linear-phase polyphase FIR that replaces dumpvdl2's 2-pole Chebyshev as the
     * anti-alias filter ahead of the /oversample decimation. 0 selects the legacy 2-pole.
     *
     * <p>The 2-pole only reaches ~44 dB at 100 kHz, and 100 kHz folds to -5 kHz under /10
     * decimation -- i.e. straight into the passband. VDL2 channels are commonly spaced 100 kHz
     * apart, so a strong neighbour aliases on top of a weak wanted signal. A decimating FIR is
     * evaluated only at the output rate, so ~63 taps costs about the same as the 2-pole running
     * on every input sample, while giving ~80 dB alias rejection and linear phase.
     */
    private static final int DECIMATION_FIR_TAPS = 63;
    private static final float DECIMATION_FIR_STOPBAND_DB = 80.0f;
    private static final float TIMING_SEARCH_SWITCH_MARGIN_SYMBOLS = 0.04f;
    private static final float PHASE_ERROR_MAX = 1000.0f;
    private static final float MAG_LP = 0.9f;
    private static final float NF_LP = 0.85f;
    private static final int ARITY = 8;
    private static final int BPS = 3;
    private static final int PHASE_MASK = 0x00ff_ffff;
    private static final float PI_OVER_4 = (float) (Math.PI / 4.0);
    private static final float TWO_PI = (float) (2.0 * Math.PI);
    private static final int[] GRAY_CODE = { 0, 1, 3, 2, 6, 7, 5, 4 };
    private static final float[] PREAMBLE_PHASE = {
            0.0f * PI_OVER_4, 3.0f * PI_OVER_4, -3.0f * PI_OVER_4, 1.0f * PI_OVER_4,
            1.0f * PI_OVER_4, 2.0f * PI_OVER_4, 0.0f * PI_OVER_4, 4.0f * PI_OVER_4,
            -3.0f * PI_OVER_4, 4.0f * PI_OVER_4, -2.0f * PI_OVER_4, 3.0f * PI_OVER_4,
            1.0f * PI_OVER_4, -2.0f * PI_OVER_4, -3.0f * PI_OVER_4, 0.0f * PI_OVER_4
    };
    private static final float[] LR_X = linearRegressionX();
    private static final float LR_DENOM = linearRegressionDenominator();
    private static final float[] SIN_LUT = sinLut();
    private static final float[] COS_LUT = cosLut();

    private final int frequencyHz;
    private final int centerFrequencyHz;
    private final int sourceRateHz;
    private final int oversample;
    private final float syncThreshold;
    private final float maxPpm;
    private final boolean offsetTuning;
    private final int downmixDelta;
    private final Vdl2SymbolSink sink;
    private final ComplexFir matchedFilter; // null only in benchmarks (taps = 0)
    private final ComplexFirDecimator decimator;
    private final Vdl2BurstLengthTracker burstTracker = new Vdl2BurstLengthTracker();
    private final float[] syncBuffer = new float[SYNC_BUFFER_LENGTH];
    private final float[] syncError = new float[PREAMBLE_SYMBOLS];
    private final float[] phaseError = new float[3];
    private final char[] headerSymbols = new char[9];

    private State state;
    private int downmixPhase;
    private int decimationCounter;
    private int syncBufferIndex;
    private int symbolClock;
    private int symbolsSinceSync;
    private int noiseFloorCount;
    private int framePowerCount;
    private int headerSymbolCount;
    private volatile boolean resetRequested;
    private float previousPhase;
    private float previousPhaseDelta;
    private float phaseDelta;
    private float samplePhaseM2;
    private float samplePhaseM1;
    private float samplePhase;
    private float samplePowerM2;
    private float samplePowerM1;
    private float samplePower;
    private float ppmError;
    private float magnitudeLp;
    private float noiseFloorMagnitude = 2.0f;
    private float framePower;
    private long syncs;
    private long symbols;
    private float lastSyncError = Float.NaN;
    private float bestSyncError = Float.POSITIVE_INFINITY;
    private float lastFramePowerDbfs = Float.NaN;
    private float lastNoiseFloorDbfs = Float.NaN;
    private float lastSearchPowerDbfs = Float.NaN;
    private String lastHeaderSymbols = "";
    private long unixMillisBase = System.currentTimeMillis();
    private long nanosBase = System.nanoTime();

    public DumpVdl2ChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz,
                                    int oversample, Vdl2SymbolSink sink) {
        this(frequencyHz, centerFrequencyHz, sourceRateHz, oversample,
                DEFAULT_SYNC_THRESHOLD, DEFAULT_MAX_PPM, DEFAULT_MATCHED_FILTER, sink);
    }

    public DumpVdl2ChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz,
                                    int oversample, float syncThreshold, float maxPpm,
                                    Vdl2MatchedFilter.Config matchedFilterConfig, Vdl2SymbolSink sink) {
        if (sourceRateHz <= 0) {
            throw new IllegalArgumentException("sourceRateHz must be positive");
        }
        if (oversample <= 0 || sourceRateHz % oversample != 0
                || sourceRateHz / oversample != DEMOD_SAMPLE_RATE) {
            throw new IllegalArgumentException("dumpvdl2 backend requires sourceRateHz / oversample = 105000");
        }
        if (!(syncThreshold > 0.0f)) {
            throw new IllegalArgumentException("syncThreshold must be positive");
        }
        if (maxPpm < 0.0f) {
            throw new IllegalArgumentException("maxPpm must be non-negative");
        }
        this.frequencyHz = frequencyHz;
        this.centerFrequencyHz = centerFrequencyHz;
        this.sourceRateHz = sourceRateHz;
        this.oversample = oversample;
        this.syncThreshold = syncThreshold;
        this.maxPpm = maxPpm;
        this.offsetTuning = centerFrequencyHz != frequencyHz;
        // double, not float: a float cannot represent ~137 MHz exactly (16 Hz ULP).
        this.downmixDelta = (int) (((double) centerFrequencyHz - (double) frequencyHz)
                / (double) sourceRateHz * 256.0 * 65536.0);
        this.sink = sink;
        Vdl2MatchedFilter.Config mfConfig = matchedFilterConfig == null
                ? DEFAULT_MATCHED_FILTER : matchedFilterConfig;
        float[] mfTaps = Vdl2MatchedFilter.design(mfConfig, DEMOD_SAMPLE_RATE);
        this.matchedFilter = mfTaps.length > 0 ? new ComplexFir(mfTaps) : null;
        // Cutoff at half the decimated rate: the transition band then straddles 52.5 kHz, leaving
        // the final passband flat while the first alias image (105 kHz +/- passband) is in stopband.
        this.decimator = new ComplexFirDecimator(designKaiserLowpass(
                (float) DEMOD_SAMPLE_RATE / 2.0f / sourceRateHz,
                DECIMATION_FIR_TAPS, DECIMATION_FIR_STOPBAND_DB));
        resetDemod();
    }

    @Override
    public int frequencyHz() {
        return frequencyHz;
    }

    public int centerFrequencyHz() {
        return centerFrequencyHz;
    }

    public int sourceRateHz() {
        return sourceRateHz;
    }

    public int oversample() {
        return oversample;
    }

    @Override
    public void process(MemorySegment samples, int sampleCount, long blockStartNanos) {
        for (int n = 0; n < sampleCount; n++) {
            if (resetRequested) {
                resetRequested = false;
                resetDemod();
            }
            float re = samples.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L);
            float im = samples.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L + 1L);
            if (offsetTuning) {
                int lutIndex = downmixPhase >>> 16;
                float lutFraction = (downmixPhase & 0xffff) / 65536.0f;
                float sine = SIN_LUT[lutIndex] + (SIN_LUT[lutIndex + 1] - SIN_LUT[lutIndex]) * lutFraction;
                float cosine = COS_LUT[lutIndex] + (COS_LUT[lutIndex + 1] - COS_LUT[lutIndex]) * lutFraction;
                float mixedRe = re * cosine - im * sine;
                float mixedIm = im * cosine + re * sine;
                re = mixedRe;
                im = mixedIm;
                downmixPhase = (downmixPhase + downmixDelta) & PHASE_MASK;
            }
            decimator.push(re, im);
            if (++decimationCounter == oversample) {
                decimationCounter = 0;
                long nanos = blockStartNanos + Math.round((n + 1) / (double) sourceRateHz * 1_000_000_000.0);
                float lpRe = decimator.compute();
                float lpIm = decimator.imag();
                float demodRe = lpRe;
                float demodIm = lpIm;
                if (matchedFilter != null) {
                    demodRe = matchedFilter.accept(lpRe, lpIm);
                    demodIm = matchedFilter.imag();
                }
                demod(demodRe, demodIm, unixMillisForNanos(nanos));
            }
        }
    }

    @Override
    public Vdl2DemodStats statusAndReset() {
        Vdl2DemodStats stats = new Vdl2DemodStats(syncs, symbols, lastFramePowerDbfs,
                lastNoiseFloorDbfs, lastSearchPowerDbfs, ppmError, lastSyncError,
                Float.isFinite(bestSyncError) ? bestSyncError : Float.NaN, lastHeaderSymbols);
        syncs = 0;
        symbols = 0;
        bestSyncError = Float.POSITIVE_INFINITY;
        return stats;
    }

    @Override
    public void close() {
    }

    public void decoderIdle() {
        resetRequested = true;
    }

    private void demod(float re, float im, long unixMillis) {
        if (state == State.SEARCHING) {
            syncBufferIndex = (syncBufferIndex + 1) % SYNC_BUFFER_LENGTH;
            syncBuffer[syncBufferIndex] = (float) Math.atan2(im, re);
            if (++symbolClock < SYNC_SEARCH_STRIDE) {
                return;
            }
            symbolClock = 0;
            float magnitude = (float) Math.sqrt(re * re + im * im);
            magnitudeLp = magnitudeLp * MAG_LP + magnitude * (1.0f - MAG_LP);
            lastSearchPowerDbfs = noiseDb(magnitudeLp);
            lastNoiseFloorDbfs = noiseDb(noiseFloorMagnitude);
            if (++noiseFloorCount == 1000) {
                noiseFloorCount = 0;
                noiseFloorMagnitude = NF_LP * noiseFloorMagnitude
                        + (1.0f - NF_LP) * Math.min(magnitudeLp, noiseFloorMagnitude)
                        + 0.0001f;
            }
            if (gotSync()) {
                state = State.SYNCED;
                symbolsSinceSync = 0;
                syncs++;
            }
            return;
        }

        float phase = (float) Math.atan2(im, re);
        float symbolPower = re * re + im * im;
        samplePhaseM2 = samplePhaseM1;
        samplePhaseM1 = samplePhase;
        samplePhase = phase;
        samplePowerM2 = samplePowerM1;
        samplePowerM1 = samplePower;
        samplePower = symbolPower;

        if (++symbolClock < SAMPLES_PER_SYMBOL + 1) {
            return;
        }
        SlicedSymbol sliced = bestTimedSymbol();
        symbolClock = 1;
        framePower = (framePower * framePowerCount + sliced.power) / (framePowerCount + 1);
        framePowerCount++;
        previousPhase = sliced.phase;
        symbols++;
        lastFramePowerDbfs = powerDb(framePower);
        lastNoiseFloorDbfs = noiseDb(noiseFloorMagnitude);
        int symbolBits = GRAY_CODE[sliced.symbol];
        if (headerSymbolCount < headerSymbols.length) {
            headerSymbols[headerSymbolCount++] = (char) ('0' + symbolBits);
            if (headerSymbolCount == headerSymbols.length) {
                lastHeaderSymbols = new String(headerSymbols);
            }
        }
        boolean burstStart = symbolsSinceSync == 0;
        sink.accept(frequencyHz, unixMillis, symbolBits,
                lastFramePowerDbfs, lastNoiseFloorDbfs, ppmError, burstStart);

        if (burstTracker.acceptSymbol(symbolBits)) {
            resetDemod();
            return;
        }
        if (++symbolsSinceSync > 8_192) {
            resetDemod();
        }
    }

    private boolean gotSync() {
        float errorMean = 0.0f;
        float unwrap = 0.0f;
        float previousError = syncBuffer[(syncBufferIndex + SAMPLES_PER_SYMBOL) % SYNC_BUFFER_LENGTH]
                - PREAMBLE_PHASE[0];
        syncError[0] = previousError;
        errorMean += previousError;
        for (int i = 1; i < PREAMBLE_SYMBOLS; i++) {
            float currentError = syncBuffer[(syncBufferIndex + (i + 1) * SAMPLES_PER_SYMBOL) % SYNC_BUFFER_LENGTH]
                    - PREAMBLE_PHASE[i];
            float diff = currentError - previousError;
            previousError = currentError;
            if (diff > Math.PI) {
                unwrap -= TWO_PI;
            } else if (diff < -Math.PI) {
                unwrap += TWO_PI;
            }
            syncError[i] = currentError + unwrap;
            errorMean += syncError[i];
        }
        errorMean /= PREAMBLE_SYMBOLS;

        float frequencyError = 0.0f;
        for (int i = 0; i < PREAMBLE_SYMBOLS; i++) {
            syncError[i] -= errorMean;
            frequencyError += LR_X[i] * syncError[i];
        }
        frequencyError /= LR_DENOM;

        phaseError[0] = 0.0f;
        for (int i = 0; i < PREAMBLE_SYMBOLS; i++) {
            float corrected = syncError[i] - frequencyError * LR_X[i];
            phaseError[0] += corrected * corrected;
        }
        lastSyncError = phaseError[0];
        bestSyncError = Math.min(bestSyncError, phaseError[0]);

        if (phaseError[1] < syncThreshold && phaseError[0] > phaseError[1]) {
            float vertexX = parabolaVertex(symbolClock, SYNC_SEARCH_STRIDE, phaseError[2], phaseError[1], phaseError[0]);
            symbolClock = -Math.round(vertexX);
            int syncPoint = syncBufferIndex - symbolClock;
            if (syncPoint < 0) {
                syncPoint += SYNC_BUFFER_LENGTH;
            }
            previousPhase = syncBuffer[syncPoint];
            phaseDelta = previousPhaseDelta;
            ppmError = SYMBOL_RATE * phaseDelta / (TWO_PI * frequencyHz) * 1.0e6f;
            phaseError[1] = PHASE_ERROR_MAX;
            phaseError[2] = PHASE_ERROR_MAX;
            framePower = 0.0f;
            framePowerCount = 0;
            headerSymbolCount = 0;
            burstTracker.reset();
            return maxPpm == 0.0f || Math.abs(ppmError) <= maxPpm;
        }
        phaseError[2] = phaseError[1];
        phaseError[1] = phaseError[0];
        previousPhaseDelta = frequencyError;
        return false;
    }

    private void resetDemod() {
        state = State.SEARCHING;
        symbolClock = 0;
        symbolsSinceSync = 0;
        headerSymbolCount = 0;
        phaseError[0] = 0.0f;
        phaseError[1] = PHASE_ERROR_MAX;
        phaseError[2] = PHASE_ERROR_MAX;
        framePower = 0.0f;
        framePowerCount = 0;
        burstTracker.reset();
    }

    private SlicedSymbol bestTimedSymbol() {
        SlicedSymbol early = sliceSymbol(samplePhaseM2, samplePowerM2);
        SlicedSymbol center = sliceSymbol(samplePhaseM1, samplePowerM1);
        SlicedSymbol late = sliceSymbol(samplePhase, samplePower);
        SlicedSymbol best = center;
        float switchThreshold = center.quality - TIMING_SEARCH_SWITCH_MARGIN_SYMBOLS;
        if (early.quality < switchThreshold) {
            best = early;
        }
        if (late.quality < Math.min(best.quality, switchThreshold)) {
            best = late;
        }
        return best;
    }

    private SlicedSymbol sliceSymbol(float phase, float power) {
        float dphi = wrapPositivePhase(phase - previousPhase - phaseDelta);
        float dphiSymbols = dphi / PI_OVER_4;
        int rawSymbol = Math.round(dphiSymbols);
        return new SlicedSymbol(rawSymbol & (ARITY - 1), phase, power,
                dphiSymbols - rawSymbol, Math.abs(dphiSymbols - rawSymbol));
    }

    private static float wrapPositivePhase(float phase) {
        if (phase < 0.0f) {
            phase += TWO_PI;
        } else if (phase > TWO_PI) {
            phase -= TWO_PI;
        }
        return phase;
    }

    private long unixMillisForNanos(long nanos) {
        long elapsedNanos = nanos - nanosBase;
        return unixMillisBase + Math.round(elapsedNanos / 1_000_000.0);
    }

    private static float powerDb(float power) {
        return 10.0f * (float) Math.log10(Math.max(power, 1.0e-20f));
    }

    private static float noiseDb(float magnitude) {
        return 20.0f * (float) Math.log10(magnitude + 0.001f);
    }

    private static float parabolaVertex(float x, int d, float y1, float y2, float y3) {
        float denom = d * 2.0f * d * -d;
        float a = (x * (y2 - y1) + (x - d) * (y1 - y3) + (x - 2 * d) * (y3 - y2)) / denom;
        float b = (x * x * (y1 - y2)
                + (x - d) * (x - d) * (y3 - y1)
                + (x - 2 * d) * (x - 2 * d) * (y2 - y3)) / denom;
        return -b / (2.0f * a);
    }

    private static float[] sinLut() {
        float[] lut = new float[257];
        for (int i = 0; i < 256; i++) {
            lut[i] = (float) Math.sin(TWO_PI * i / 256.0f);
        }
        lut[256] = lut[0];
        return lut;
    }

    private static float[] cosLut() {
        float[] lut = new float[257];
        for (int i = 0; i < 256; i++) {
            lut[i] = (float) Math.cos(TWO_PI * i / 256.0f);
        }
        lut[256] = lut[0];
        return lut;
    }

    private static float[] linearRegressionX() {
        float mean = (PREAMBLE_SYMBOLS - 1) / 2.0f;
        float[] x = new float[PREAMBLE_SYMBOLS];
        for (int i = 0; i < PREAMBLE_SYMBOLS; i++) {
            x[i] = i - mean;
        }
        return x;
    }

    private static float linearRegressionDenominator() {
        float denom = 0.0f;
        for (float x : LR_X) {
            denom += x * x;
        }
        return denom;
    }

    // Kaiser-windowed linear-phase lowpass, unit DC gain. normalizedCutoff is fc/fs.
    private static float[] designKaiserLowpass(float normalizedCutoff, int taps, float stopbandDb) {
        float[] h = new float[taps];
        int m = taps - 1;
        double beta = kaiserBeta(stopbandDb);
        double i0beta = besselI0(beta);
        double fc = normalizedCutoff;
        double sum = 0.0;
        for (int i = 0; i < taps; i++) {
            double x = i - m / 2.0;
            double sinc = (Math.abs(x) < 1e-9) ? 2.0 * fc : Math.sin(2.0 * Math.PI * fc * x) / (Math.PI * x);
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

    private enum State {
        SEARCHING,
        SYNCED
    }

    private record SlicedSymbol(int symbol, float phase, float power, float residualSymbols, float quality) {
    }

    /**
     * Dot product of reversed taps against a duplicated history buffer. Writing every sample twice
     * (at i and i+n) makes the newest-n window a contiguous run, so this is a straight stride-1
     * loop over two arrays with no circular-wrap branch -- which the JIT can auto-vectorise.
     *
     * <p>Deliberately plain Java rather than the Vector API: {@code jdk.incubator.vector} is not
     * resolved when the shaded jar is launched from the classpath, so using it explicitly would
     * make the demodulator throw NoClassDefFoundError unless every launch passes --add-modules.
     */
    private static float dotRe(float[] taps, float[] hist, int from, int n) {
        float sum = 0.0f;
        for (int i = 0; i < n; i++) {
            sum += taps[i] * hist[from + i];
        }
        return sum;
    }

    // Symmetric linear-phase complex FIR (same real taps applied to I and Q) running at the
    // 105 kHz demod rate. accept() pushes a sample and returns the filtered real part; imag()
    // returns the imaginary part computed by the same call.
    private static final class ComplexFir {
        private final float[] taps;
        private final float[] histRe;
        private final float[] histIm;
        private final int length;
        private int pos;
        private float outImag;

        ComplexFir(float[] source) {
            this.length = source.length;
            this.taps = reversed(source);
            this.histRe = new float[length * 2];
            this.histIm = new float[length * 2];
        }

        float accept(float re, float im) {
            histRe[pos] = re;
            histRe[pos + length] = re;
            histIm[pos] = im;
            histIm[pos + length] = im;
            if (++pos == length) {
                pos = 0;
            }
            outImag = dotRe(taps, histIm, pos, length);
            return dotRe(taps, histRe, pos, length);
        }

        float imag() {
            return outImag;
        }
    }

    private static float[] reversed(float[] h) {
        float[] r = new float[h.length];
        for (int i = 0; i < h.length; i++) {
            r[i] = h[h.length - 1 - i];
        }
        return r;
    }

    // Linear-phase complex FIR evaluated only at decimation instants (polyphase decimator):
    // push() is O(1) per input sample, compute() is O(taps) once per output sample.
    private static final class ComplexFirDecimator {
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
            outImag = dotRe(taps, histIm, pos, length);
            return dotRe(taps, histRe, pos, length);
        }

        float imag() {
            return outImag;
        }
    }

}

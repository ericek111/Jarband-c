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
     * Forgetting factor of the decision-feedback phase reference (DFDD). 0 reproduces plain
     * differential detection, where each symbol's reference is the single preceding sample.
     *
     * <p>The optimum is broad, and it shifts upward as the rest of the detector improves: anything
     * that makes the reference survive longer makes more memory affordable. Re-measure it if the
     * front end changes. Past the optimum, error propagation takes over sharply.
     *
     * @see #updateReference
     */
    public static final float DEFAULT_DFDD_ALPHA = 0.75f;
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
    private static final float[] PREAMBLE_COS = preambleCos();
    private static final float[] PREAMBLE_SIN = preambleSin();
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
    private final float dfddAlpha;
    private final float[] preambleY = new float[PREAMBLE_SYMBOLS * 2];
    private final boolean offsetTuning;
    private final int downmixDelta;
    private final Vdl2SymbolSink sink;
    private final ComplexFir matchedFilter; // null only in benchmarks (taps = 0)
    private final ComplexFirDecimator decimator;
    private final Vdl2BurstLengthTracker burstTracker = new Vdl2BurstLengthTracker();
    private final float[] syncBuffer = new float[SYNC_BUFFER_LENGTH];
    // Complex history alongside the phase history: the DFDD reference has to be seeded with a
    // real phasor (magnitude included), and a unit-magnitude seed would swamp the first symbols.
    private final float[] syncBufferRe = new float[SYNC_BUFFER_LENGTH];
    private final float[] syncBufferIm = new float[SYNC_BUFFER_LENGTH];
    private final float[] dfddRotRe = new float[ARITY];
    private final float[] dfddRotIm = new float[ARITY];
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
    private float phaseDelta;
    private float referenceRe;
    private float referenceIm;
    private float previousRe;
    private float previousIm;
    private float previousPower;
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
        this(frequencyHz, centerFrequencyHz, sourceRateHz, oversample, syncThreshold, maxPpm,
                matchedFilterConfig, DEFAULT_DFDD_ALPHA, sink);
    }

    public DumpVdl2ChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz,
                                    int oversample, float syncThreshold, float maxPpm,
                                    Vdl2MatchedFilter.Config matchedFilterConfig, float dfddAlpha,
                                    Vdl2SymbolSink sink) {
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
        if (!(dfddAlpha >= 0.0f) || dfddAlpha >= 1.0f) {
            throw new IllegalArgumentException("dfddAlpha must be in [0, 1)");
        }
        this.dfddAlpha = dfddAlpha;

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
            syncBufferRe[syncBufferIndex] = re;
            syncBufferIm[syncBufferIndex] = im;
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

        // No atan2 here: the phase is only ever needed relative to the reference, and that comes
        // from the complex product at decision time -- once per symbol, not once per sample. The
        // one-sample delay keeps the decision on the sample the sync timing picked.
        float delayedRe = previousRe;
        float delayedIm = previousIm;
        float delayedPower = previousPower;
        previousRe = re;
        previousIm = im;
        previousPower = re * re + im * im;

        if (++symbolClock < SAMPLES_PER_SYMBOL + 1) {
            return;
        }
        symbolClock = 1;
        int symbol = sliceSymbol(delayedRe, delayedIm);
        framePower = (framePower * framePowerCount + delayedPower) / (framePowerCount + 1);
        framePowerCount++;
        updateReference(symbol, delayedRe, delayedIm);
        symbols++;
        lastFramePowerDbfs = powerDb(framePower);
        lastNoiseFloorDbfs = noiseDb(noiseFloorMagnitude);
        int symbolBits = GRAY_CODE[symbol];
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
            acquireFromPreamble(syncPoint);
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

    private int sliceSymbol(float re, float im) {
        // arg(z * conj(reference)) -- the differential phase, in one atan2 rather than two.
        float productRe = re * referenceRe + im * referenceIm;
        float productIm = im * referenceRe - re * referenceIm;
        float dphi = (float) Math.atan2(productIm, productRe) - phaseDelta;
        // No wrap into [0, 2pi) first: the mask below already reduces modulo 8, and rounding is
        // invariant under the whole-symbol shift a wrap would apply.
        return Math.round(dphi / PI_OVER_4) & (ARITY - 1);
    }

    /**
     * Derives what a burst needs from its sixteen known preamble symbols: the residual carrier
     * offset, the rotation table stepping the phase reference forward, and that reference's initial
     * value. All three read off one derotated copy of the preamble, hence one method.
     *
     * <p>Derotating by the known phases leaves a tone at the carrier offset, which falls out with
     * no phase unwrapping anywhere: sum the lag-1 products and take the argument, then refine by
     * comparing the two halves across their eight-symbol lever arm. The detector's own estimate
     * (unwrap the phase errors, least-squares a slope) is cheap enough for every sync trial but
     * fragile and unweighted; this runs once per burst and can afford to be done properly.
     *
     * <p>The reference is seeded by advancing every preamble symbol into the last one's frame and
     * summing -- a coherent 16-fold combination rather than one sample, which matters because the
     * symbols right after sync are the frame header. It is left unnormalised because
     * {@link #updateReference} combines by addition, so magnitude is weight. The seed needs an
     * offset estimate this good: the oldest symbol is advanced by fifteen times the estimate, so a
     * poor one decoheres the sum instead of sharpening it.
     */
    private void acquireFromPreamble(int syncPoint) {
        int index = Math.floorMod(syncPoint - (PREAMBLE_SYMBOLS - 1) * SAMPLES_PER_SYMBOL,
                SYNC_BUFFER_LENGTH);
        for (int i = 0; i < PREAMBLE_SYMBOLS; i++) {
            float re = syncBufferRe[index];
            float im = syncBufferIm[index];
            float cosine = PREAMBLE_COS[i];
            float sine = PREAMBLE_SIN[i];
            preambleY[i * 2] = re * cosine + im * sine;
            preambleY[i * 2 + 1] = im * cosine - re * sine;
            index += SAMPLES_PER_SYMBOL;
            if (index >= SYNC_BUFFER_LENGTH) {
                index -= SYNC_BUFFER_LENGTH;
            }
        }

        float lagRe = 0.0f;
        float lagIm = 0.0f;
        for (int i = 1; i < PREAMBLE_SYMBOLS; i++) {
            float re = preambleY[i * 2];
            float im = preambleY[i * 2 + 1];
            float previousRe = preambleY[(i - 1) * 2];
            float previousIm = preambleY[(i - 1) * 2 + 1];
            lagRe += re * previousRe + im * previousIm;
            lagIm += im * previousRe - re * previousIm;
        }
        float omega = (float) Math.atan2(lagIm, lagRe);

        int half = PREAMBLE_SYMBOLS / 2;
        float firstRe = 0.0f;
        float firstIm = 0.0f;
        float secondRe = 0.0f;
        float secondIm = 0.0f;
        float stepRe = (float) Math.cos(omega);
        float stepIm = (float) Math.sin(omega);
        float rotRe = 1.0f;
        float rotIm = 0.0f;
        for (int i = 0; i < PREAMBLE_SYMBOLS; i++) {
            float re = preambleY[i * 2] * rotRe - preambleY[i * 2 + 1] * rotIm;
            float im = preambleY[i * 2 + 1] * rotRe + preambleY[i * 2] * rotIm;
            if (i < half) {
                firstRe += re;
                firstIm += im;
            } else {
                secondRe += re;
                secondIm += im;
            }
            float nextRe = rotRe * stepRe + rotIm * stepIm;
            rotIm = rotIm * stepRe - rotRe * stepIm;
            rotRe = nextRe;
        }
        float deltaRe = secondRe * firstRe + secondIm * firstIm;
        float deltaIm = secondIm * firstRe - secondRe * firstIm;
        phaseDelta = omega + (float) Math.atan2(deltaIm, deltaRe) / half;

        for (int k = 0; k < ARITY; k++) {
            double angle = k * PI_OVER_4 + phaseDelta;
            dfddRotRe[k] = (float) Math.cos(angle);
            dfddRotIm[k] = (float) Math.sin(angle);
        }

        // Walk backwards from the last preamble symbol, advancing each older sample into its frame
        // by one more carrier-offset step, and sum. dfddRot[0] is exactly that step.
        stepRe = dfddRotRe[0];
        stepIm = dfddRotIm[0];
        rotRe = 1.0f;
        rotIm = 0.0f;
        float seedRe = 0.0f;
        float seedIm = 0.0f;
        for (int i = PREAMBLE_SYMBOLS - 1; i >= 0; i--) {
            float re = preambleY[i * 2];
            float im = preambleY[i * 2 + 1];
            seedRe += re * rotRe - im * rotIm;
            seedIm += im * rotRe + re * rotIm;
            float nextRe = rotRe * stepRe - rotIm * stepIm;
            rotIm = rotIm * stepRe + rotRe * stepIm;
            rotRe = nextRe;
        }
        // The sum is in the preamble-derotated frame; put it back into absolute phase.
        float lastCos = PREAMBLE_COS[PREAMBLE_SYMBOLS - 1];
        float lastSin = PREAMBLE_SIN[PREAMBLE_SYMBOLS - 1];
        referenceRe = seedRe * lastCos - seedIm * lastSin;
        referenceIm = seedIm * lastCos + seedRe * lastSin;
    }

    /**
     * Advances the phase reference past the symbol just decided.
     *
     * <p>At alpha 0 the reference is just the sample used -- ordinary differential detection, where
     * that sample's noise lands on the decision in full, costing ~3 dB against coherent. Above 0
     * the previous reference is rotated forward by the decided increment plus the carrier offset
     * and mixed in, making it an exponentially weighted average whose noise falls towards the
     * coherent bound. The price is error propagation, which bounds alpha well below 1.
     *
     * <p>Deliberately not a carrier loop: nothing here feeds back into {@link #phaseDelta}. A
     * decision-directed frequency loop was measured on this signal and lost decodes, because a
     * wrong decision steers it and the error then persists for the rest of the burst.
     */
    private void updateReference(int symbol, float re, float im) {
        float rotRe = dfddRotRe[symbol];
        float rotIm = dfddRotIm[symbol];
        float rotatedRe = referenceRe * rotRe - referenceIm * rotIm;
        float rotatedIm = referenceIm * rotRe + referenceRe * rotIm;
        referenceRe = re + dfddAlpha * rotatedRe;
        referenceIm = im + dfddAlpha * rotatedIm;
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

    private static float[] preambleCos() {
        float[] c = new float[PREAMBLE_SYMBOLS];
        for (int i = 0; i < PREAMBLE_SYMBOLS; i++) {
            c[i] = (float) Math.cos(PREAMBLE_PHASE[i]);
        }
        return c;
    }

    private static float[] preambleSin() {
        float[] s = new float[PREAMBLE_SYMBOLS];
        for (int i = 0; i < PREAMBLE_SYMBOLS; i++) {
            s[i] = (float) Math.sin(PREAMBLE_PHASE[i]);
        }
        return s;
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

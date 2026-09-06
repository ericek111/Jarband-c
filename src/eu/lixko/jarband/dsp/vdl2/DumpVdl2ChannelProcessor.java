package eu.lixko.jarband.dsp.vdl2;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

public final class DumpVdl2ChannelProcessor implements Vdl2ChannelBackend {
    public static final int SYMBOL_RATE = 10_500;
    /**
     * Default samples per symbol at the demodulator's input, and so its own sample rate. Decodes
     * are flat above four and the per-sample stages -- channel filter, preamble search -- are not,
     * so the rate is a cost knob. Below four the interpolator binds.
     */
    public static final int SAMPLES_PER_SYMBOL = 4;
    public static final int DEMOD_SAMPLE_RATE = SYMBOL_RATE * SAMPLES_PER_SYMBOL;

    private static final int PREAMBLE_SYMBOLS = 16;
    // Preamble search interval, rounded to whole samples at the demodulator's rate. Shorter makes
    // the parabola-vertex timing fit ill-conditioned, longer loses timing resolution.
    private static final double SYNC_SEARCH_STRIDE_SYMBOLS = 0.30;
    // Preamble phase-residual acceptance. Strict is right: the demodulator stops searching once it
    // syncs, so a false acquisition is deafness, not merely wasted work. Too strict and real
    // preambles are rejected.
    public static final float DEFAULT_SYNC_THRESHOLD = 0.8f;
    public static final float DEFAULT_MAX_PPM = 0.0f;
    public static final Vdl2MatchedFilter.Config DEFAULT_MATCHED_FILTER = Vdl2MatchedFilter.Config.defaults();
    /**
     * Forgetting factor of the decision-feedback phase reference (DFDD). 0 reproduces plain
     * differential detection, where each symbol's reference is the single preceding sample.
     *
     * <p>The optimum is broad and shifts upward as the rest of the detector improves. Past it,
     * error propagation takes over sharply.
     *
     * @see Reference
     */
    public static final float DEFAULT_DFDD_ALPHA = 0.75f;
    /**
     * Forgetting factor of the anticausal reference, and its gain relative to the causal one.
     *
     * <p>The backward half is the weaker of the two, being built from first-pass decisions that
     * were themselves made against a one-sided reference, so it carries about half the forward
     * half's mass. Overweighting it loses.
     *
     * @see #decideOldest
     */
    public static final float DEFAULT_BACK_ALPHA = 0.75f;
    public static final float DEFAULT_BACK_WEIGHT = 0.50f;
    /**
     * Symbols of decision delay, and so how far the anticausal reference reaches.
     *
     * <p>The backward weights decay as {@code backAlpha^(d-1)}, so the gain saturates while cost
     * and latency keep growing. The burst-length tracker learns the frame ended this many symbols
     * late; sample recovery searches that interval after reset without increasing the decision
     * window. Longer lookahead still increases both reference work and the retained sample history.
     */
    public static final int DEFAULT_LOOKAHEAD = 16;
    /**
     * Largest burst the two-pass detector will buffer, in symbols. Also the runaway cut-off for the
     * streaming detector, which has no buffer to bound it.
     */
    private static final int MAX_BURST_SYMBOLS = 8_192;
    /**
     * Taps for the linear-phase polyphase FIR that replaces dumpvdl2's 2-pole Chebyshev as the
     * anti-alias filter ahead of the /oversample decimation. 0 selects the legacy 2-pole.
     *
     * <p>The 2-pole rolls off gently enough that a neighbour channel folds straight into the
     * passband under decimation. A decimating FIR is evaluated only at the output rate, so it costs
     * about the same as the 2-pole running on every input sample, with ~80 dB alias rejection and
     * linear phase.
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
    private final int samplesPerSymbol;
    private final int demodRateHz;
    private final int syncBufferLength;
    private final int syncSearchStride;
    private final int centerFrequencyHz;
    private final int sourceRateHz;
    private final int oversample;
    private final float syncThreshold;
    private final float maxPpm;
    private final float dfddAlpha;
    private final Detector detector;
    private final float[] preambleY = new float[PREAMBLE_SYMBOLS * 2];
    private final boolean offsetTuning;
    private final int downmixDelta;
    private final Vdl2SymbolSink sink;
    private final ComplexFir matchedFilter; // null only in benchmarks (taps = 0)
    private final ComplexFirDecimator decimator;
    private final ComplexDelay decimationDelay;
    private final Vdl2BurstLengthTracker burstTracker = new Vdl2BurstLengthTracker();
    private final float[] syncBuffer;
    // Complex history alongside the phase history: the DFDD reference has to be seeded with a
    // real phasor (magnitude included), and a unit-magnitude seed would swamp the first symbols.
    private final float[] syncBufferRe;
    private final float[] syncBufferIm;
    private final float[] dfddRotRe = new float[ARITY];
    private final float[] dfddRotIm = new float[ARITY];
    private final float[] syncError = new float[PREAMBLE_SYMBOLS];
    private final float[] phaseError = new float[3];
    private final char[] headerSymbols = new char[9];
    // Symbols in flight between the immediate decision and the delayed one, oldest first. Sized
    // lookahead + 1, so it is a handful of symbols rather than a whole buffered burst.
    private final int lookahead;
    private final float[] ringRe;
    private final float[] ringIm;
    private final int[] ringSymbol;
    private final long[] ringMillis;
    private final float[] recoveryRe;
    private final float[] recoveryIm;
    private final long[] recoveryMillis;
    private int recoveryPosition;
    private boolean recoveryRequested;

    private State state;
    private int downmixPhase;
    private int decimationCounter;
    private int syncBufferIndex;
    private int syncSampleCount;
    private int symbolClock;
    private int symbolsSinceSync;
    private int noiseFloorCount;
    private int framePowerCount;
    private int headerSymbolCount;
    private volatile boolean resetRequested;
    private float phaseDelta;
    // Confidence of the most recent sliceSymbol() decision, in [0, 1], non-thread-safe.
    private float sliceConfidence;
    private final Reference reference = new Reference();
    private final Reference leadReference = new Reference();
    private float seedRe;
    private float seedIm;
    private int ringHead;
    private int ringCount;
    // Four-deep complex history supplies both integer and interpolated decision instants. With a
    // sub-sample remainder a cubic wants a point either side of the interval it lands in.
    // history[3] is the newest sample, history[2] the one the integer clock would have decided on.
    private final float[] historyRe = new float[4];
    private final float[] historyIm = new float[4];
    // Sub-sample part of the sync parabola's vertex, in samples, in (-1, 0]. Zero means the vertex
    // fell on a sample and the interpolator degenerates to picking history[2] exactly.
    private float timingMu;
    private float timingW0;
    private float timingW1;
    private float timingW2 = 1.0f;
    private float timingW3;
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
                matchedFilterConfig, Detector.defaults(), sink);
    }

    /**
     * How the phase reference is formed once a burst has been acquired.
     *
     * <p>{@code alpha} is the forgetting factor of the causal reference and is always in use.
     * {@code lookahead} turns on the anticausal half: decisions are delayed by that many symbols so
     * each one can also be referenced against its future.
     *
     * <p>Knobs that were measured and are not here: re-deciding the burst more than once (each
     * extra pass lost, error propagation outrunning the better decisions), a coherent-preamble
     * acceptance gate (the sync trigger already is one -- at a threshold of 0.4 it rejected a single
     * acquisition in a ten-minute capture), and a gain on the preamble seed (flat from 0.125 to 1,
     * because the backward reference already covers the start of the burst, which is what the seed
     * was for).
     *
     * @param alpha      forgetting factor of the causal (forward) reference; 0 is plain
     *                   differential detection
     * @param lookahead  symbols of delay before a decision is committed, and so how far the
     *                   anticausal reference reaches; 0 disables it and restores streaming DFDD
     * @param backAlpha  forgetting factor of the anticausal (backward) reference
     * @param backWeight gain applied to the backward reference before it is added to the forward
     *                   one; 0 makes the delayed decision reproduce the immediate one exactly
     */
    /**
     * Shipped symbol timing: interpolating to the sync parabola's vertex decodes more of the bursts
     * already heard than rounding it away does, and the lever grows as the sample rate drops,
     * because a whole sample is then a larger part of a symbol. {@link Timing#INTERPOLATED_EDGE}
     * rather than {@link Timing#INTERPOLATED}, because at four samples per symbol the vertex often
     * lands on the newest sample, which plain {@code INTERPOLATED} rounds away.
     */
    public static final Timing DEFAULT_TIMING = Timing.INTERPOLATED_EDGE;

    /** Symbol timing quantisation. @see Detector#timing */
    public enum Timing {
        /** As shipped: the sync parabola's vertex is rounded to a whole sample and the rest lost. */
        ROUNDED,
        /**
         * Control arm for {@link #INTERPOLATED}: the vertex is taken to the next whole sample up
         * instead of the nearest one, so the decision instant moves by up to a sample but is still
         * read straight off the sample grid.
         */
        CEILED,
        /** The vertex is kept whole: whole-sample clock plus a cubic at the remainder. */
        INTERPOLATED,
        /**
         * As {@link #INTERPOLATED}, but a vertex landing within one sample of the newest one keeps
         * its sub-sample instant instead of being rounded away: it is re-expressed against the
         * previous sample -- the same instant, a remainder in (0, 1] instead of (-1, 0] -- which
         * moves the cubic into the outer interval of its four points but leaves every read on a
         * sample that has been written, preamble tail included.
         */
        INTERPOLATED_EDGE
    }

    /** recoverDelayedSamples replays the decision-delay interval into a fresh preamble search. */
    public record Detector(float alpha, int lookahead, float backAlpha, float backWeight,
                          Timing timing, boolean recoverDelayedSamples) {
        public Detector(float alpha, int lookahead, float backAlpha, float backWeight, Timing timing) {
            this(alpha, lookahead, backAlpha, backWeight, timing, true);
        }

        /** With the default symbol timing. */
        public Detector(float alpha, int lookahead, float backAlpha, float backWeight) {
            this(alpha, lookahead, backAlpha, backWeight, DEFAULT_TIMING);
        }

        public Detector {
            if (timing == null) {
                throw new IllegalArgumentException("timing must not be null");
            }
            if (!(alpha >= 0.0f) || alpha >= 1.0f) {
                throw new IllegalArgumentException("alpha must be in [0, 1)");
            }
            if (!(backAlpha >= 0.0f) || backAlpha >= 1.0f) {
                throw new IllegalArgumentException("backAlpha must be in [0, 1)");
            }
            if (lookahead < 0 || lookahead > MAX_BURST_SYMBOLS) {
                throw new IllegalArgumentException("lookahead must be in [0, " + MAX_BURST_SYMBOLS + "]");
            }
        }

        /** Plain streaming DFDD: immediate decisions, no backward reference, default timing. */
        public static Detector streaming(float alpha) {
            return new Detector(alpha, 0, 0.0f, 0.0f, DEFAULT_TIMING);
        }

        /** This detector with a different treatment of the sync parabola's sub-sample vertex. */
        public Detector withTiming(Timing t) {
            return new Detector(alpha, lookahead, backAlpha, backWeight, t, recoverDelayedSamples);
        }

        /** A control for capture comparisons of search recovery after a delayed burst end. */
        public Detector withRecovery(boolean enabled) {
            return new Detector(alpha, lookahead, backAlpha, backWeight, timing, enabled);
        }

        public static Detector defaults() {
            return new Detector(DEFAULT_DFDD_ALPHA, DEFAULT_LOOKAHEAD,
                    DEFAULT_BACK_ALPHA, DEFAULT_BACK_WEIGHT, DEFAULT_TIMING);
        }
    }

    public DumpVdl2ChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz,
                                    int oversample, float syncThreshold, float maxPpm,
                                    Vdl2MatchedFilter.Config matchedFilterConfig, Detector detector,
                                    Vdl2SymbolSink sink) {
        this(frequencyHz, centerFrequencyHz, sourceRateHz, oversample, syncThreshold, maxPpm,
                matchedFilterConfig, detector, SAMPLES_PER_SYMBOL, 0, sink);
    }

    /**
     * As above, with the demodulator's own sample rate given as samples per symbol.
     *
     * @param samplesPerSymbol samples per symbol at the demodulator's input; the input rate must
     *                         then be {@code SYMBOL_RATE * samplesPerSymbol * oversample}
     * @param syncSearchStride samples between preamble-search trials, or 0 for the default stride
     *                         at this rate
     */
    public DumpVdl2ChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz,
                                    int oversample, float syncThreshold, float maxPpm,
                                    Vdl2MatchedFilter.Config matchedFilterConfig, Detector detector,
                                    int samplesPerSymbol, int syncSearchStride,
                                    Vdl2SymbolSink sink) {
        if (samplesPerSymbol < 3) {
            throw new IllegalArgumentException("samplesPerSymbol must be at least 3");
        }
        float dfddAlpha = detector.alpha();
        this.samplesPerSymbol = samplesPerSymbol;
        this.demodRateHz = SYMBOL_RATE * samplesPerSymbol;
        this.syncBufferLength = PREAMBLE_SYMBOLS * samplesPerSymbol;
        this.syncSearchStride = syncSearchStride > 0 ? syncSearchStride
                : Math.max(1, (int) Math.round(SYNC_SEARCH_STRIDE_SYMBOLS * samplesPerSymbol));
        this.syncBuffer = new float[syncBufferLength];
        this.syncBufferRe = new float[syncBufferLength];
        this.syncBufferIm = new float[syncBufferLength];
        this.detector = detector;
        this.lookahead = detector.lookahead();
        // One slot per symbol still in flight, plus the one being decided.
        int ring = lookahead + 1;
        this.ringRe = new float[ring];
        this.ringIm = new float[ring];
        this.ringSymbol = new int[ring];
        this.ringMillis = new long[ring];
        int recoverySamples = detector.recoverDelayedSamples() && lookahead > 0
                ? Math.addExact(Math.multiplyExact(lookahead, samplesPerSymbol), 1) : 0;
        this.recoveryRe = new float[recoverySamples];
        this.recoveryIm = new float[recoverySamples];
        this.recoveryMillis = new long[recoverySamples];
        if (sourceRateHz <= 0) {
            throw new IllegalArgumentException("sourceRateHz must be positive");
        }
        if (oversample <= 0 || sourceRateHz % oversample != 0
                || sourceRateHz / oversample != demodRateHz) {
            throw new IllegalArgumentException("dumpvdl2 backend requires sourceRateHz / oversample = "
                    + demodRateHz);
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
        float[] mfTaps = Vdl2MatchedFilter.design(mfConfig, demodRateHz);
        this.matchedFilter = mfTaps.length > 0 ? new ComplexFir(mfTaps) : null;
        // Cutoff at half the decimated rate: the transition band then straddles half the demod
        // rate, leaving the final passband flat while the first alias image is in stopband.
        this.decimator = oversample == 1 ? null : new ComplexFirDecimator(designKaiserLowpass(
                (float) demodRateHz / 2.0f / sourceRateHz,
                DECIMATION_FIR_TAPS, DECIMATION_FIR_STOPBAND_DB));
        // At unity rate the FIR is an impulse at its centre. Preserve its group delay.
        this.decimationDelay = oversample == 1 ? new ComplexDelay(DECIMATION_FIR_TAPS / 2) : null;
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
                if (state == State.SYNCED) {
                    sink.endBurst(frequencyHz);
                }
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
            float lpRe;
            float lpIm;
            if (decimator != null) {
                decimator.push(re, im);
                if (++decimationCounter < oversample) {
                    continue;
                }
                decimationCounter = 0;
                lpRe = decimator.compute();
                lpIm = decimator.imag();
            } else {
                lpRe = decimationDelay.accept(re, im);
                lpIm = decimationDelay.imag();
            }
            long nanos = blockStartNanos + Math.round((n + 1) / (double) sourceRateHz * 1_000_000_000.0);
            float demodRe = lpRe;
            float demodIm = lpIm;
            if (matchedFilter != null) {
                demodRe = matchedFilter.accept(lpRe, lpIm);
                demodIm = matchedFilter.imag();
            }
            acceptDemodSample(demodRe, demodIm, unixMillisForNanos(nanos));
        }
    }

    @Override
    public Vdl2DemodStats statusAndReset() {
        Vdl2DemodStats stats = new Vdl2DemodStats(syncs, symbols, lastFramePowerDbfs,
                noiseDb(noiseFloorMagnitude), noiseDb(magnitudeLp), ppmError, lastSyncError,
                Float.isFinite(bestSyncError) ? bestSyncError : Float.NaN, lastHeaderSymbols);
        syncs = 0;
        symbols = 0;
        bestSyncError = Float.POSITIVE_INFINITY;
        return stats;
    }

    @Override
    public void close() {
        if (state == State.SYNCED) {
            sink.endBurst(frequencyHz);
            resetDemod();
        }
    }

    public void decoderIdle() {
        resetRequested = true;
    }

    private void acceptDemodSample(float re, float im, long unixMillis) {
        if (state == State.SYNCED && recoveryRe.length > 0) {
            recoveryRe[recoveryPosition] = re;
            recoveryIm[recoveryPosition] = im;
            recoveryMillis[recoveryPosition] = unixMillis;
            if (++recoveryPosition == recoveryRe.length) {
                recoveryPosition = 0;
            }
        }
        demod(re, im, unixMillis);
        if (recoveryRequested) {
            recoveryRequested = false;
            // The oldest pending symbol has just ended the burst. Search the samples consumed
            // after it, without re-running either filter or changing their timestamps. A fresh
            // acquisition needs a preamble plus lookahead before it can commit, so this replay
            // (lookahead symbols plus the one-sample decision delay) cannot itself end another burst.
            int index = recoveryPosition;
            for (int n = 0; n < recoveryRe.length; n++) {
                demod(recoveryRe[index], recoveryIm[index], recoveryMillis[index]);
                if (++index == recoveryRe.length) {
                    index = 0;
                }
            }
        }
    }

    private void demod(float re, float im, long unixMillis) {
        if (state == State.SEARCHING) {
            syncBufferIndex = (syncBufferIndex + 1) % syncBufferLength;
            syncBuffer[syncBufferIndex] = fastAtan2(im, re);
            syncBufferRe[syncBufferIndex] = re;
            syncBufferIm[syncBufferIndex] = im;
            if (syncSampleCount < syncBufferLength) {
                syncSampleCount++;
            }
            if (++symbolClock < syncSearchStride) {
                return;
            }
            symbolClock = 0;
            float magnitude = (float) Math.sqrt(re * re + im * im);
            magnitudeLp = magnitudeLp * MAG_LP + magnitude * (1.0f - MAG_LP);
            if (++noiseFloorCount == 1000) {
                noiseFloorCount = 0;
                noiseFloorMagnitude = NF_LP * noiseFloorMagnitude
                        + (1.0f - NF_LP) * Math.min(magnitudeLp, noiseFloorMagnitude)
                        + 0.0001f;
            }
            if (syncSampleCount == syncBufferLength && gotSync()) {
                state = State.SYNCED;
                symbolsSinceSync = 0;
                lastNoiseFloorDbfs = noiseDb(noiseFloorMagnitude);
                syncs++;
            }
            return;
        }

        // No atan2 here: the phase is only ever needed relative to the reference, and that comes
        // from the complex product at decision time -- once per symbol, not once per sample. The
        // one-sample delay keeps the decision on the sample the sync timing picked.
        historyRe[0] = historyRe[1];
        historyRe[1] = historyRe[2];
        historyRe[2] = historyRe[3];
        historyRe[3] = re;
        historyIm[0] = historyIm[1];
        historyIm[1] = historyIm[2];
        historyIm[2] = historyIm[3];
        historyIm[3] = im;
        if (++symbolClock < samplesPerSymbol + 1) {
            return;
        }
        symbolClock = 1;
        float delayedRe = historyRe[2];
        float delayedIm = historyIm[2];
        if (timingMu != 0.0f) {
            delayedRe = timingW0 * historyRe[0] + timingW1 * historyRe[1]
                    + timingW2 * historyRe[2] + timingW3 * historyRe[3];
            delayedIm = timingW0 * historyIm[0] + timingW1 * historyIm[1]
                    + timingW2 * historyIm[2] + timingW3 * historyIm[3];
        }
        float delayedPower = delayedRe * delayedRe + delayedIm * delayedIm;
        onSymbolInstant(delayedRe, delayedIm, delayedPower, unixMillis);
    }

    /**
     * Everything a decision instant triggers once the signal has been read at it: the immediate
     * decision, the reference it advances, and either the commit or the delay line that defers it.
     */
    private void onSymbolInstant(float zRe, float zIm, float power, long unixMillis) {
        framePower = (framePower * framePowerCount + power) / (framePowerCount + 1);
        framePowerCount++;
        symbols++;
        lastFramePowerDbfs = powerDb(framePower);

        // The immediate decision. With no lookahead it is the only one and goes straight out;
        // otherwise it exists to supply the rotations the delayed decision needs to fold this
        // symbol into its neighbours' frames.
        int symbol = sliceSymbol(zRe, zIm, leadReference.re, leadReference.im);
        float confidence = sliceConfidence;
        leadReference.advance(symbol, zRe, zIm, dfddAlpha, dfddRotRe, dfddRotIm);
        if (lookahead == 0) {
            commitSymbol(symbol, zRe, zIm, 0.0f, 0.0f, confidence, unixMillis);
            return;
        }

        ringRe[ringHead] = zRe;
        ringIm[ringHead] = zIm;
        ringSymbol[ringHead] = symbol;
        ringMillis[ringHead] = unixMillis;
        ringHead = ringHead + 1 == ringRe.length ? 0 : ringHead + 1;
        if (++ringCount <= lookahead) {
            return;   // still filling the delay line
        }
        ringCount = lookahead;
        decideOldest();
    }

    /**
     * Decides the symbol at the tail of the delay line, which by now has {@code lookahead} symbols
     * of future behind it, and commits it.
     *
     * <p>The streaming detector can only build its reference out of the past, which costs it twice:
     * the noise on the reference is averaged over one side only, and a residual carrier offset
     * leaves the reference lagging the signal by roughly {@code alpha/(1-alpha)} times the
     * per-symbol offset error, eating decision margin only {@code pi/8} wide. A symmetric window of
     * neighbours fixes both -- twice as many symbols averaged, and the lag of the forward half
     * cancels against the lead of the backward half.
     *
     * <p>Mirror image of {@link Reference#advance}: that rotates the accumulated past forward by
     * each decided increment, this rotates the accumulated future backward by it, walking
     * {@code G[n-1] = conj(step[n]) * (z[n] + alpha*G[n])} down the delay line. The symbol being
     * decided is excluded, which puts its neighbours at {@code alpha^(d-1)} for distance d on both
     * sides, so the window really is symmetric.
     *
     * <p>Both halves are decision-directed, so one wrong decision misrotates everything past it.
     * That is what bounds the window to a handful of symbols rather than the whole burst.
     */
    private void decideOldest() {
        int capacity = ringRe.length;
        int oldest = ringHead - ringCount - 1;
        if (oldest < 0) {
            oldest += capacity;
        }
        float alpha = detector.backAlpha();
        float futureRe = 0.0f;
        float futureIm = 0.0f;
        for (int d = lookahead; d >= 1; d--) {
            int i = oldest + d;
            if (i >= capacity) {
                i -= capacity;
            }
            int rot = ringSymbol[i];
            float rotRe = dfddRotRe[rot];
            float rotIm = -dfddRotIm[rot];
            float sumRe = ringRe[i] + alpha * futureRe;
            float sumIm = ringIm[i] + alpha * futureIm;
            futureRe = sumRe * rotRe - sumIm * rotIm;
            futureIm = sumIm * rotRe + sumRe * rotIm;
        }
        // Into the decided symbol's own reference frame, one step back from its successor's.
        int rot = ringSymbol[oldest];
        float rotRe = dfddRotRe[rot];
        float rotIm = -dfddRotIm[rot];
        float backRe = futureRe * rotRe - futureIm * rotIm;
        float backIm = futureIm * rotRe + futureRe * rotIm;

        float weight = detector.backWeight();
        float re = ringRe[oldest];
        float im = ringIm[oldest];
        int symbol = sliceSymbol(re, im,
                reference.re + weight * backRe, reference.im + weight * backIm);
        commitSymbol(symbol, re, im, weight * backRe, weight * backIm, sliceConfidence, ringMillis[oldest]);
    }

    /**
     * Advances the causal reference past a decided symbol and sends it on, ending the burst if the
     * length tracker says the frame is complete. The backward reference is deliberately not folded
     * into what carries forward: it is a local view of this symbol's neighbours, not part of the
     * running average of the past.
     */
    private void commitSymbol(int symbol, float re, float im, float backRe, float backIm,
                             float confidence, long unixMillis) {
        reference.advance(symbol, re, im, dfddAlpha, dfddRotRe, dfddRotIm);
        int symbolBits = GRAY_CODE[symbol];
        // Quantise the [0, 1] confidence to the 5 bits the JV2S wire format carries per symbol.
        int reliability = Math.round(Math.max(0.0f, Math.min(1.0f, confidence)) * 31.0f);
        if (headerSymbolCount < headerSymbols.length) {
            headerSymbols[headerSymbolCount++] = (char) ('0' + symbolBits);
            if (headerSymbolCount == headerSymbols.length) {
                lastHeaderSymbols = new String(headerSymbols);
            }
        }
        sink.accept(frequencyHz, unixMillis, symbolBits, reliability,
                lastFramePowerDbfs, lastNoiseFloorDbfs, ppmError, symbolsSinceSync == 0);
        // The tracker runs on committed decisions, so the burst is delimited by the better of the
        // two -- a header the immediate decision got wrong no longer truncates the frame.
        if (burstTracker.acceptSymbol(symbolBits) || ++symbolsSinceSync > MAX_BURST_SYMBOLS) {
            sink.endBurst(frequencyHz);
            resetDemod();
            recoveryRequested = recoveryRe.length > 0;
        }
    }

    private boolean gotSync() {
        float errorMean = 0.0f;
        float unwrap = 0.0f;
        float previousError = syncBuffer[(syncBufferIndex + samplesPerSymbol) % syncBufferLength]
                - PREAMBLE_PHASE[0];
        syncError[0] = previousError;
        errorMean += previousError;
        for (int i = 1; i < PREAMBLE_SYMBOLS; i++) {
            float currentError = syncBuffer[(syncBufferIndex + (i + 1) * samplesPerSymbol) % syncBufferLength]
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
            float vertexX = parabolaVertex(symbolClock, syncSearchStride, phaseError[2], phaseError[1], phaseError[0]);
            // The vertex is a sub-sample estimate of where the preamble really sits; splitting it
            // into a whole-sample clock plus a remainder keeps it instead of quantising every
            // decision instant in the burst. Ceiling rather than rounding puts the remainder in
            // (-1, 0], so the interpolated point lands in the middle interval of the cubic below.
            if (detector.timing() != Timing.ROUNDED && Float.isFinite(vertexX)) {
                int whole = (int) Math.ceil(vertexX);
                float mu = vertexX - whole;
                if (whole == 0 && detector.timing() == Timing.INTERPOLATED_EDGE) {
                    // Same instant, expressed against the previous sample so the interpolation
                    // partner the preamble tail needs is one that has actually been written.
                    whole = -1;
                    mu = vertexX + 1.0f;
                }
                symbolClock = -whole;
                timingMu = detector.timing() == Timing.CEILED ? 0.0f : mu;
            } else {
                symbolClock = -Math.round(vertexX);
                timingMu = 0.0f;
            }
            int syncPoint = syncBufferIndex - symbolClock;
            if (syncPoint < 0) {
                syncPoint += syncBufferLength;
            }
            // The interpolated preamble reads one sample past syncPoint. That sample is only stale
            // if the vertex extrapolated forward past the newest one, which the clock being <= 0
            // reports.
            if (symbolClock < 1) {
                timingMu = 0.0f;
            }
            updateTimingWeights();
            primeHistory();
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

    /**
     * Fills the decision history from the sync buffer so the first symbol of a burst interpolates
     * against real samples rather than the tail of the previous one.
     */
    private void primeHistory() {
        for (int k = 0; k < 4; k++) {
            int idx = Math.floorMod(syncBufferIndex - 3 + k, syncBufferLength);
            historyRe[k] = syncBufferRe[idx];
            historyIm[k] = syncBufferIm[idx];
        }
    }

    private void resetDemod() {
        state = State.SEARCHING;
        syncSampleCount = 0;
        recoveryRequested = false;
        ringHead = 0;
        ringCount = 0;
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

    private void updateTimingWeights() {
        float x = 2.0f + timingMu;
        timingW0 = -(x - 1.0f) * (x - 2.0f) * (x - 3.0f) / 6.0f;
        timingW1 = x * (x - 2.0f) * (x - 3.0f) / 2.0f;
        timingW2 = -x * (x - 1.0f) * (x - 3.0f) / 2.0f;
        timingW3 = x * (x - 1.0f) * (x - 2.0f) / 6.0f;
    }

    /**
     * Decides one symbol against an arbitrary phase reference: {@code arg(z * conj(reference))} is
     * the differential phase, in one atan2 rather than two.
     */
    private int sliceSymbol(float re, float im, float refRe, float refIm) {
        float productRe = re * refRe + im * refIm;
        float productIm = im * refRe - re * refIm;
        float dphi = (float) Math.atan2(productIm, productRe) - phaseDelta;
        // No wrap into [0, 2pi) first: the mask below already reduces modulo 8, and rounding is
        // invariant under the whole-symbol shift a wrap would apply.
        float scaled = dphi / PI_OVER_4;
        int k = Math.round(scaled);
        // How far this landed from the nearest constellation point, as a soft confidence in [0, 1]:
        // 1 is dead on a point, 0 is exactly on the boundary between two. The residual is in
        // [-0.5, 0.5] symbols regardless of the whole-symbol wrap the mask removes.
        sliceConfidence = 1.0f - 2.0f * Math.abs(scaled - k);
        return k & (ARITY - 1);
    }

    /**
     * Derives what a burst needs from its sixteen known preamble symbols: the residual carrier
     * offset, the rotation table stepping the phase reference forward, and that reference's initial
     * value. All three read off one derotated copy of the preamble, hence one method.
     *
     * <p>Derotating by the known phases leaves a tone at the carrier offset, which falls out with
     * no phase unwrapping anywhere: sum the lag-1 products and take the argument, then refine by
     * comparing the two halves across their eight-symbol lever arm. The detector's own estimate is
     * cheap enough for every sync trial but fragile; this runs once per burst.
     *
     * <p>The reference is seeded by advancing every preamble symbol into the last one's frame and
     * summing -- a coherent 16-fold combination rather than one sample, left unnormalised because
     * {@link Reference} combines by addition, so magnitude is weight. The oldest symbol is advanced
     * by fifteen offset steps, so a poor offset estimate decoheres the sum instead of sharpening
     * it.
     */
    private void acquireFromPreamble(int syncPoint) {
        int index = Math.floorMod(syncPoint - (PREAMBLE_SYMBOLS - 1) * samplesPerSymbol,
                syncBufferLength);
        for (int i = 0; i < PREAMBLE_SYMBOLS; i++) {
            float re = syncBufferRe[index];
            float im = syncBufferIm[index];
            if (timingMu != 0.0f) {
                // Same interpolation as the data symbols. The carrier estimate and the reference
                // seed both come off these samples, so reading them on the integer grid while the
                // data is read off the vertex would leave a fixed offset between the two.
                int i0 = Math.floorMod(index - 2, syncBufferLength);
                int i1 = Math.floorMod(index - 1, syncBufferLength);
                int i3 = Math.floorMod(index + 1, syncBufferLength);
                re = timingW0 * syncBufferRe[i0] + timingW1 * syncBufferRe[i1]
                        + timingW2 * syncBufferRe[index] + timingW3 * syncBufferRe[i3];
                im = timingW0 * syncBufferIm[i0] + timingW1 * syncBufferIm[i1]
                        + timingW2 * syncBufferIm[index] + timingW3 * syncBufferIm[i3];
            }
            float cosine = PREAMBLE_COS[i];
            float sine = PREAMBLE_SIN[i];
            preambleY[i * 2] = re * cosine + im * sine;
            preambleY[i * 2 + 1] = im * cosine - re * sine;
            index += samplesPerSymbol;
            if (index >= syncBufferLength) {
                index -= syncBufferLength;
            }
        }
        finishAcquire();
    }

    /**
     * Reads the carrier offset, the DFDD rotation table and the reference seed off the derotated
     * preamble the two acquire paths leave in {@code preambleY}. Split out because only the reading
     * of the sixteen symbols depends on the sample grid; everything derived from them does not.
     */
    private void finishAcquire() {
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
        // Kept as well as installed: a two-pass detector restarts the forward reference from it.
        this.seedRe = seedRe * lastCos - seedIm * lastSin;
        this.seedIm = seedIm * lastCos + seedRe * lastSin;
        reference.re = this.seedRe;
        reference.im = this.seedIm;
        leadReference.re = this.seedRe;
        leadReference.im = this.seedIm;
    }

    /**
     * The causal half of the phase reference: an exponentially weighted average of the symbols
     * already decided, carried in the frame of the most recent one.
     *
     * <p>At alpha 0 it is just the last symbol -- ordinary differential detection, where that
     * sample's noise lands on the decision in full, costing ~3 dB against coherent. Above 0 the
     * previous value is rotated forward by the decided increment plus the carrier offset and mixed
     * in, so its noise falls towards the coherent bound. The price is error propagation, which
     * bounds alpha well below 1.
     *
     * <p>Deliberately not a carrier loop: nothing here feeds back into {@code phaseDelta}. A
     * decision-directed frequency loop loses decodes, because a wrong decision steers it and the
     * error then persists for the rest of the burst.
     *
     * <p>Two of these run at once when the detector looks ahead -- one on the immediate decisions,
     * one on the committed ones -- which is the only reason this is a type rather than two fields.
     */
    private static final class Reference {
        private float re;
        private float im;

        void advance(int symbol, float zRe, float zIm, float alpha, float[] rotReTab, float[] rotImTab) {
            float rotRe = rotReTab[symbol];
            float rotIm = rotImTab[symbol];
            float rotatedRe = re * rotRe - im * rotIm;
            float rotatedIm = im * rotRe + re * rotIm;
            re = zRe + alpha * rotatedRe;
            im = zIm + alpha * rotatedIm;
        }
    }

    private long unixMillisForNanos(long nanos) {
        long elapsedNanos = nanos - nanosBase;
        return unixMillisBase + Math.round(elapsedNanos / 1_000_000.0);
    }

    /**
     * Polynomial atan2 for the preamble search, max error ~1e-5 rad.
     *
     * <p>Not an option, because it is decode-identical to the library atan2 and saves a few percent
     * of the chain: this is the only atan2 running at the sample rate rather than the symbol rate,
     * and its error is far below both the sync threshold and the {@code pi/8} decision margin.
     */
    private static float fastAtan2(float y, float x) {
        float ax = Math.abs(x);
        float ay = Math.abs(y);
        float a = Math.min(ax, ay) / (Math.max(ax, ay) + 1.0e-30f);
        float s2 = a * a;
        float r = ((-0.0464964749f * s2 + 0.15931422f) * s2 - 0.327622764f) * s2 * a + a;
        if (ay > ax) {
            r = 1.57079637f - r;
        }
        if (x < 0.0f) {
            r = 3.14159274f - r;
        }
        return y < 0.0f ? -r : r;
    }

    private static float powerDb(float power) {
        return 10.0f * (float) Math.log10(Math.max(power, 1.0e-20f));
    }

    private static float noiseDb(float magnitude) {
        return 20.0f * (float) Math.log10(magnitude + 0.001f);
    }

    private static float parabolaVertex(float x, float d, float y1, float y2, float y3) {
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

    private static final class ComplexDelay {
        private final float[] re;
        private final float[] im;
        private int position;
        private float outImag;

        ComplexDelay(int samples) {
            re = new float[samples];
            im = new float[samples];
        }

        float accept(float inputRe, float inputIm) {
            float outputRe = re[position];
            outImag = im[position];
            re[position] = inputRe;
            im[position] = inputIm;
            if (++position == re.length) {
                position = 0;
            }
            return outputRe;
        }

        float imag() {
            return outImag;
        }
    }

    // Symmetric linear-phase complex FIR (same real taps applied to I and Q) running at the demod
    // rate. accept() pushes a sample and returns the filtered real part; imag() returns the
    // imaginary part computed by the same call.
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

package eu.lixko.jarband.dsp.vdl2;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

public final class DumpVdl2ChannelProcessor implements Vdl2ChannelBackend {
    public static final int SYMBOL_RATE = 10_500;
    public static final int SAMPLES_PER_SYMBOL = 10;
    public static final int DEMOD_SAMPLE_RATE = SYMBOL_RATE * SAMPLES_PER_SYMBOL;

    private static final int PREAMBLE_SYMBOLS = 16;
    private static final int SYNC_BUFFER_LENGTH = PREAMBLE_SYMBOLS * SAMPLES_PER_SYMBOL;
    /** dumpvdl2 attempts preamble sync every 3rd sample purely to save CPU; 1 searches every sample. */
    public static final int DEFAULT_SYNC_SEARCH_STRIDE = 3;
    public static final float DEFAULT_SYNC_THRESHOLD = 4.0f;
    public static final float DEFAULT_INPUT_LPF_CUTOFF_HZ = 8_000.0f;
    public static final float DEFAULT_MAX_PPM = 0.0f;
    public static final float DEFAULT_CARRIER_TRACKING_GAIN = 0.0f;
    public static final float DEFAULT_CARRIER_TRACKING_MAX_PPM = 3.0f;
    // Early/centre/late per-symbol timing pick. Unlike a decision-directed feedback loop this
    // is a per-symbol best-of-three by slice quality, so it does not walk off on noisy symbols.
    // Measured worth ~+1% decoded frames on a fixed capture; costs two extra slices per symbol.
    public static final boolean DEFAULT_DECISION_TIMING_SEARCH = true;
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
    public static final int DEFAULT_DECIMATION_FIR_TAPS = 63;
    public static final float DEFAULT_DECIMATION_FIR_STOPBAND_DB = 80.0f;
    private static final float TIMING_SEARCH_SWITCH_MARGIN_SYMBOLS = 0.04f;
    private static final float PHASE_ERROR_MAX = 1000.0f;
    private static final float MAG_LP = 0.9f;
    private static final float NF_LP = 0.85f;
    private static final int ARITY = 8;
    private static final int BPS = 3;
    private static final int PHASE_MASK = 0x00ff_ffff;
    private static final float PI_OVER_4 = (float) (Math.PI / 4.0);
    private static final float TWO_PI = (float) (2.0 * Math.PI);
    private static final float INPUT_LPF_RIPPLE_PERCENT = 0.5f;
    private static final int INPUT_LPF_POLES = 2;
    private static final float INT16_SCALE = 32767.0f;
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
    private final boolean quantizeS16;
    private final float syncThreshold;
    private final float maxPpm;
    private final float carrierTrackingGain;
    private final float carrierTrackingMaxRadians;
    private final boolean decisionTimingSearch;
    private final int syncSearchStride;
    private final boolean offsetTuning;
    private final int downmixDelta;
    private final Vdl2SymbolSink sink;
    private final Chebyshev2Pole lowpassRe;
    private final Chebyshev2Pole lowpassIm;
    private final ComplexFir matchedFilter; // null when disabled (exact dumpvdl2 behaviour)
    private final ComplexFirDecimator decimator; // null => legacy 2-pole Chebyshev + pick-Nth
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
    private float preamblePhaseDelta;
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
                                    int oversample, boolean quantizeS16, Vdl2SymbolSink sink) {
        this(frequencyHz, centerFrequencyHz, sourceRateHz, oversample, quantizeS16,
                DEFAULT_INPUT_LPF_CUTOFF_HZ, DEFAULT_SYNC_THRESHOLD, DEFAULT_MAX_PPM,
                DEFAULT_CARRIER_TRACKING_GAIN, DEFAULT_CARRIER_TRACKING_MAX_PPM,
                DEFAULT_DECISION_TIMING_SEARCH, DEFAULT_MATCHED_FILTER, sink);
    }

    public DumpVdl2ChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz,
                                    int oversample, boolean quantizeS16, float inputLpfCutoffHz,
                                    float syncThreshold, float maxPpm, float carrierTrackingGain,
                                    float carrierTrackingMaxPpm, boolean decisionTimingSearch,
                                    Vdl2MatchedFilter.Config matchedFilterConfig, Vdl2SymbolSink sink) {
        this(frequencyHz, centerFrequencyHz, sourceRateHz, oversample, quantizeS16, inputLpfCutoffHz,
                syncThreshold, maxPpm, carrierTrackingGain, carrierTrackingMaxPpm, decisionTimingSearch,
                matchedFilterConfig, DEFAULT_DECIMATION_FIR_TAPS, DEFAULT_DECIMATION_FIR_STOPBAND_DB, sink);
    }

    public DumpVdl2ChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz,
                                    int oversample, boolean quantizeS16, float inputLpfCutoffHz,
                                    float syncThreshold, float maxPpm, float carrierTrackingGain,
                                    float carrierTrackingMaxPpm, boolean decisionTimingSearch,
                                    Vdl2MatchedFilter.Config matchedFilterConfig,
                                    int decimationFirTaps, float decimationFirStopbandDb,
                                    Vdl2SymbolSink sink) {
        this(frequencyHz, centerFrequencyHz, sourceRateHz, oversample, quantizeS16, inputLpfCutoffHz,
                syncThreshold, maxPpm, carrierTrackingGain, carrierTrackingMaxPpm, decisionTimingSearch,
                matchedFilterConfig, decimationFirTaps, decimationFirStopbandDb,
                DEFAULT_SYNC_SEARCH_STRIDE, sink);
    }

    public DumpVdl2ChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz,
                                    int oversample, boolean quantizeS16, float inputLpfCutoffHz,
                                    float syncThreshold, float maxPpm, float carrierTrackingGain,
                                    float carrierTrackingMaxPpm, boolean decisionTimingSearch,
                                    Vdl2MatchedFilter.Config matchedFilterConfig,
                                    int decimationFirTaps, float decimationFirStopbandDb,
                                    int syncSearchStride, Vdl2SymbolSink sink) {
        if (syncSearchStride < 1) {
            throw new IllegalArgumentException("syncSearchStride must be >= 1");
        }
        this.syncSearchStride = syncSearchStride;
        if (sourceRateHz <= 0) {
            throw new IllegalArgumentException("sourceRateHz must be positive");
        }
        if (oversample <= 0 || sourceRateHz % oversample != 0
                || sourceRateHz / oversample != DEMOD_SAMPLE_RATE) {
            throw new IllegalArgumentException("dumpvdl2 backend requires sourceRateHz / oversample = 105000");
        }
        if (!(inputLpfCutoffHz > 0.0f) || inputLpfCutoffHz >= sourceRateHz / 2.0f) {
            throw new IllegalArgumentException("inputLpfCutoffHz must be between 0 and Nyquist");
        }
        if (!(syncThreshold > 0.0f)) {
            throw new IllegalArgumentException("syncThreshold must be positive");
        }
        if (maxPpm < 0.0f) {
            throw new IllegalArgumentException("maxPpm must be non-negative");
        }
        if (carrierTrackingGain < 0.0f || carrierTrackingGain >= 1.0f) {
            throw new IllegalArgumentException("carrierTrackingGain must be in [0, 1)");
        }
        if (carrierTrackingMaxPpm < 0.0f) {
            throw new IllegalArgumentException("carrierTrackingMaxPpm must be non-negative");
        }
        this.frequencyHz = frequencyHz;
        this.centerFrequencyHz = centerFrequencyHz;
        this.sourceRateHz = sourceRateHz;
        this.oversample = oversample;
        this.quantizeS16 = quantizeS16;
        this.syncThreshold = syncThreshold;
        this.maxPpm = maxPpm;
        this.carrierTrackingGain = carrierTrackingGain;
        this.carrierTrackingMaxRadians = ppmToRadiansPerSymbol(carrierTrackingMaxPpm, frequencyHz);
        this.decisionTimingSearch = decisionTimingSearch;
        this.offsetTuning = centerFrequencyHz != frequencyHz;
        this.downmixDelta = (int) (((float) centerFrequencyHz - (float) frequencyHz)
                / (float) sourceRateHz * 256.0f * 65536.0f);
        this.sink = sink;
        float[] coeffs = chebyshevLowpass(inputLpfCutoffHz / sourceRateHz,
                INPUT_LPF_RIPPLE_PERCENT, INPUT_LPF_POLES);
        this.lowpassRe = new Chebyshev2Pole(coeffs);
        this.lowpassIm = new Chebyshev2Pole(coeffs);
        Vdl2MatchedFilter.Config mfConfig = matchedFilterConfig == null
                ? DEFAULT_MATCHED_FILTER : matchedFilterConfig;
        float[] mfTaps = Vdl2MatchedFilter.design(mfConfig, DEMOD_SAMPLE_RATE, SAMPLES_PER_SYMBOL);
        this.matchedFilter = mfTaps.length > 0 ? new ComplexFir(mfTaps) : null;
        // Cutoff at half the decimated rate: the transition band then straddles 52.5 kHz, leaving
        // the final passband flat while the first alias image (105 kHz +/- passband) is in stopband.
        this.decimator = decimationFirTaps > 0
                ? new ComplexFirDecimator(designKaiserLowpass(
                        (float) DEMOD_SAMPLE_RATE / 2.0f / sourceRateHz,
                        decimationFirTaps, decimationFirStopbandDb))
                : null;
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
            if (quantizeS16) {
                re = quantizeLikeDumpvdl2Input(re);
                im = quantizeLikeDumpvdl2Input(im);
            }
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
                lpRe = 0.0f;   // only meaningful at decimation instants, computed below
                lpIm = 0.0f;
            } else {
                lpRe = lowpassRe.accept(re);
                lpIm = lowpassIm.accept(im);
            }
            if (++decimationCounter == oversample) {
                decimationCounter = 0;
                long nanos = blockStartNanos + Math.round((n + 1) / (double) sourceRateHz * 1_000_000_000.0);
                if (decimator != null) {
                    lpRe = decimator.compute();
                    lpIm = decimator.imag();
                }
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
    public Vdl2Demodulator.Stats statusAndReset() {
        Vdl2Demodulator.Stats stats = new Vdl2Demodulator.Stats(syncs, symbols, lastFramePowerDbfs,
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
            if (++symbolClock < syncSearchStride) {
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

        int decisionInterval = decisionTimingSearch ? SAMPLES_PER_SYMBOL + 1 : SAMPLES_PER_SYMBOL;
        if (++symbolClock < decisionInterval) {
            return;
        }
        SlicedSymbol sliced = decisionTimingSearch ? bestTimedSymbol() : sliceSymbol(samplePhase, samplePower);
        symbolClock = decisionTimingSearch ? 1 : 0;
        trackCarrier(sliced.residualSymbols);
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
            float vertexX = parabolaVertex(symbolClock, syncSearchStride, phaseError[2], phaseError[1], phaseError[0]);
            symbolClock = -Math.round(vertexX);
            int syncPoint = syncBufferIndex - symbolClock;
            if (syncPoint < 0) {
                syncPoint += SYNC_BUFFER_LENGTH;
            }
            previousPhase = syncBuffer[syncPoint];
            phaseDelta = previousPhaseDelta;
            preamblePhaseDelta = phaseDelta;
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

    private void trackCarrier(float residualSymbols) {
        if (carrierTrackingGain == 0.0f || carrierTrackingMaxRadians == 0.0f) {
            return;
        }
        float correction = residualSymbols * PI_OVER_4 * carrierTrackingGain;
        float tracked = phaseDelta + correction;
        float low = preamblePhaseDelta - carrierTrackingMaxRadians;
        float high = preamblePhaseDelta + carrierTrackingMaxRadians;
        phaseDelta = Math.max(low, Math.min(high, tracked));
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

    private static float quantizeLikeDumpvdl2Input(float value) {
        float clamped = Math.max(-1.0f, Math.min(1.0f, value));
        short s16 = (short) Math.round(clamped * INT16_SCALE);
        return s16 / 32768.0f;
    }

    private static float powerDb(float power) {
        return 10.0f * (float) Math.log10(Math.max(power, 1.0e-20f));
    }

    private static float noiseDb(float magnitude) {
        return 20.0f * (float) Math.log10(magnitude + 0.001f);
    }

    private static float ppmToRadiansPerSymbol(float ppm, int frequencyHz) {
        return TWO_PI * frequencyHz * ppm / (SYMBOL_RATE * 1.0e6f);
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

    private static float[] chebyshevLowpass(float cutoffFreq, float ripple, int poles) {
        int size = poles + 3;
        float[] a = new float[size];
        float[] b = new float[size];
        float[] ta = new float[size];
        float[] tb = new float[size];
        float[] aa = new float[3];
        float[] bb = new float[3];
        a[2] = 1.0f;
        b[2] = 1.0f;
        for (int p = 1; p <= poles / 2; p++) {
            chebyshevPole(p, cutoffFreq, ripple, poles, aa, bb);
            System.arraycopy(a, 0, ta, 0, size);
            System.arraycopy(b, 0, tb, 0, size);
            for (int i = 2; i < size; i++) {
                a[i] = aa[0] * ta[i] + aa[1] * ta[i - 1] + aa[2] * ta[i - 2];
                b[i] = tb[i] - bb[1] * tb[i - 1] - bb[2] * tb[i - 2];
            }
        }
        b[2] = 0.0f;
        for (int i = 0; i < size - 2; i++) {
            a[i] = a[i + 2];
            b[i] = -b[i + 2];
        }
        float sa = 0.0f;
        float sb = 0.0f;
        for (int i = 0; i < size - 2; i++) {
            sa += a[i];
            sb += b[i];
        }
        float gain = sa / (1.0f - sb);
        for (int i = 0; i < size - 2; i++) {
            a[i] /= gain;
        }
        return new float[] { a[0], a[1], a[2], b[1], b[2] };
    }

    private static void chebyshevPole(int p, float cutoffFreq, float ripple, int poles, float[] aa, float[] bb) {
        float angle = (float) (Math.PI / (2 * poles) + (p - 1) * Math.PI / poles);
        float ip = (float) Math.sin(angle);
        float rp = -(float) Math.cos(angle);
        if (ripple != 0.0f) {
            float es = (float) Math.sqrt(Math.pow(100.0f / (100.0f - ripple), 2.0f) - 1.0f);
            float vx = (1.0f / poles) * (float) Math.log((1.0f / es)
                    + Math.sqrt(1.0f / (es * es) + 1.0f));
            float kx = (1.0f / poles) * (float) Math.log((1.0f / es)
                    + Math.sqrt(1.0f / (es * es) - 1.0f));
            kx = ((float) Math.exp(kx) + (float) Math.exp(-kx)) / 2.0f;
            rp *= (((float) Math.exp(vx) - (float) Math.exp(-vx)) / 2.0f) / kx;
            ip *= (((float) Math.exp(vx) + (float) Math.exp(-vx)) / 2.0f) / kx;
        }
        float t = 2.0f * (float) Math.tan(0.5f);
        float w = TWO_PI * cutoffFreq;
        float m = rp * rp + ip * ip;
        float d = 4.0f - 4.0f * rp * t + m * t * t;
        float x0 = t * t / d;
        float x1 = 2.0f * x0;
        float x2 = x0;
        float y1 = (8.0f - 2.0f * m * t * t) / d;
        float y2 = (-4.0f - 4.0f * rp * t - m * t * t) / d;
        float k = (float) Math.sin(0.5f - w / 2.0f) / (float) Math.sin(0.5f + w / 2.0f);
        d = 1.0f + y1 * k - y2 * k * k;
        aa[0] = (x0 - x1 * k + x2 * k * k) / d;
        aa[1] = (-2.0f * x0 * k + x1 + x1 * k * k - 2.0f * x2 * k) / d;
        aa[2] = (x0 * k * k - x1 * k + x2) / d;
        bb[0] = 0.0f;
        bb[1] = (2.0f * k + y1 + y1 * k * k - 2.0f * y2 * k) / d;
        bb[2] = (-(k * k) - y1 * k + y2) / d;
    }

    private enum State {
        SEARCHING,
        SYNCED
    }

    private record SlicedSymbol(int symbol, float phase, float power, float residualSymbols, float quality) {
    }

    private static final class Chebyshev2Pole {
        private final float a0;
        private final float a1;
        private final float a2;
        private final float b1;
        private final float b2;
        private float x0;
        private float x1;
        private float x2;
        private float y0;
        private float y1;
        private float y2;

        Chebyshev2Pole(float[] coeffs) {
            this.a0 = coeffs[0];
            this.a1 = coeffs[1];
            this.a2 = coeffs[2];
            this.b1 = coeffs[3];
            this.b2 = coeffs[4];
        }

        float accept(float input) {
            x2 = x1;
            x1 = x0;
            x0 = input;
            y2 = y1;
            y1 = y0;
            y0 = a0 * x0 + a1 * x1 + a2 * x2 + b1 * y1 + b2 * y2;
            return y0;
        }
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

        ComplexFir(float[] taps) {
            this.taps = taps.clone();
            this.length = taps.length;
            this.histRe = new float[length];
            this.histIm = new float[length];
        }

        float accept(float re, float im) {
            histRe[pos] = re;
            histIm[pos] = im;
            float accRe = 0.0f;
            float accIm = 0.0f;
            int idx = pos;
            for (int k = 0; k < length; k++) {
                float c = taps[k];
                accRe += c * histRe[idx];
                accIm += c * histIm[idx];
                if (--idx < 0) {
                    idx = length - 1;
                }
            }
            if (++pos == length) {
                pos = 0;
            }
            outImag = accIm;
            return accRe;
        }

        float imag() {
            return outImag;
        }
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

        ComplexFirDecimator(float[] taps) {
            this.taps = taps.clone();
            this.length = taps.length;
            this.histRe = new float[length];
            this.histIm = new float[length];
        }

        void push(float re, float im) {
            histRe[pos] = re;
            histIm[pos] = im;
            if (++pos == length) {
                pos = 0;
            }
        }

        float compute() {
            int idx = pos - 1;
            if (idx < 0) {
                idx = length - 1;
            }
            float accRe = 0.0f;
            float accIm = 0.0f;
            for (int k = 0; k < length; k++) {
                float c = taps[k];
                accRe += c * histRe[idx];
                accIm += c * histIm[idx];
                if (--idx < 0) {
                    idx = length - 1;
                }
            }
            outImag = accIm;
            return accRe;
        }

        float imag() {
            return outImag;
        }
    }
}

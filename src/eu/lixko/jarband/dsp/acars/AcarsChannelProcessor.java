package eu.lixko.jarband.dsp.acars;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * One ACARS channel: tune, filter, decimate to acarsdec's 12 kHz internal rate and AM-envelope
 * detect. Nothing else -- the MSK demodulator, bit clock, framing and CRC all stay in acarsdec,
 * whose per-channel input {@code dm_buffer} is exactly this: real signal magnitude at 12 kHz.
 *
 * <p>The split is where it is because acarsdec's own SDR front end does no channel filtering at
 * all: it mixes and boxcar-integrates {@code rateMult} samples, then takes the magnitude. That is
 * the same weakness the VDL2 work found in dumpvdl2, and the same fix applies -- a linear-phase
 * FIR just wide enough for the signal.
 *
 * <p>Decimation is two-stage. The first stage only has to keep aliases out of the intermediate
 * 48 kHz band's inner +/-6 kHz, so its transition may sprawl over 36 kHz and 67 taps suffice; the
 * second stage, running at 48 kHz where a 25 kHz-spaced neighbour is deep in its stopband, does
 * the real channel selection. Both are polyphase: O(1) per input sample, O(taps) per output.
 */
public final class AcarsChannelProcessor {

    /** acarsdec's INTRATE. Its sndfile input accepts any integer multiple, but 12 kHz is native. */
    public static final int AUDIO_RATE_HZ = 12_000;
    /** Intermediate rate between the two decimation stages. */
    private static final int STAGE2_RATE_HZ = AUDIO_RATE_HZ * 4;
    private static final int STAGE2_DECIMATION = 4;
    private static final int STAGE1_TAPS = 67;
    private static final double STOPBAND_DB = 80.0;
    private static final int PHASE_MASK = 0x00ff_ffff;
    private static final float[] SIN_LUT = sinLut();
    private static final float[] COS_LUT = cosLut();

    private final int frequencyHz;
    private final boolean offsetTuning;
    private final int downmixDelta;
    private final int stage1Decimation;
    private final AcarsFir.ComplexFirDecimator stage1;
    private final AcarsFir.ComplexFirDecimator stage2;

    private int downmixPhase;
    private int stage1Counter;
    private int stage2Counter;
    private double magnitudeSquaredSum;
    private long magnitudeCount;
    private float peakMagnitude;

    public AcarsChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz,
                                 AcarsChannelFilter filter) {
        if (sourceRateHz % (AUDIO_RATE_HZ * STAGE2_DECIMATION) != 0) {
            throw new IllegalArgumentException("ACARS window rate must be a multiple of "
                    + (AUDIO_RATE_HZ * STAGE2_DECIMATION) + " Hz, got " + sourceRateHz);
        }
        this.frequencyHz = frequencyHz;
        this.offsetTuning = centerFrequencyHz != frequencyHz;
        // double, not float: a float cannot represent ~132 MHz exactly (16 Hz ULP).
        this.downmixDelta = (int) (((double) centerFrequencyHz - (double) frequencyHz)
                / (double) sourceRateHz * 256.0 * 65536.0);
        this.stage1Decimation = sourceRateHz / STAGE2_RATE_HZ;
        // Cutoff at half the intermediate rate, so the transition band straddles 24 kHz: the
        // final +/-6 kHz stays flat while everything that would fold into it (>= 42 kHz) is in
        // stopband. The second stage does the actual channel selection.
        // Null when the input already arrives at the intermediate rate, which is what the 25 kHz
        // raster bank delivers: a decimate-by-one stage at a cutoff of half Nyquist is an expensive
        // no-op. The second stage still has to reject everything from 6 kHz up, and does, so
        // nothing that would fold gets through unfiltered.
        this.stage1 = stage1Decimation == 1 ? null
                : new AcarsFir.ComplexFirDecimator(AcarsFir.designLowpass(
                        STAGE2_RATE_HZ / 2.0 / sourceRateHz, STAGE1_TAPS, STOPBAND_DB));
        this.stage2 = new AcarsFir.ComplexFirDecimator(AcarsFir.designLowpass(
                filter.cutoffHz() / (double) STAGE2_RATE_HZ, filter.taps(), STOPBAND_DB));
    }

    public int frequencyHz() {
        return frequencyHz;
    }

    /**
     * Consumes one resampled window block and appends AM-envelope samples at {@link #AUDIO_RATE_HZ}.
     *
     * @return the number of samples written to {@code out}
     */
    public int process(MemorySegment samples, int sampleCount, float[] out) {
        int produced = 0;
        for (int n = 0; n < sampleCount; n++) {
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
            if (stage1 == null) {
                stage2.push(re, im);
            } else {
                stage1.push(re, im);
                if (++stage1Counter != stage1Decimation) {
                    continue;
                }
                stage1Counter = 0;
                stage2.push(stage1.compute(), stage1.imag());
            }
            if (++stage2Counter == STAGE2_DECIMATION) {
                stage2Counter = 0;
                float outRe = stage2.compute();
                float outIm = stage2.imag();
                // Envelope, unmodified: no AGC, no DC blocker, no limiter. acarsdec derives its
                // signal level and noise floor from this magnitude and normalises per bit, so
                // anything that reshapes it here only distorts its reporting and its squelch.
                float magnitude = (float) Math.sqrt(outRe * outRe + outIm * outIm);
                out[produced++] = magnitude;
                magnitudeSquaredSum += (double) magnitude * magnitude;
                magnitudeCount++;
                if (magnitude > peakMagnitude) {
                    peakMagnitude = magnitude;
                }
            }
        }
        return produced;
    }

    /** Upper bound on the samples {@link #process} can emit for a block of this many inputs. */
    public int maxOutputSamples(int inputSamples) {
        return inputSamples / (stage1Decimation * STAGE2_DECIMATION) + 2;
    }

    /** Envelope RMS and peak since the last call, in dBFS, for level sanity checks. */
    public Levels levelsAndReset() {
        double rms = magnitudeCount == 0 ? 0.0 : Math.sqrt(magnitudeSquaredSum / magnitudeCount);
        Levels levels = new Levels(frequencyHz,
                (float) (20.0 * Math.log10(Math.max(rms, 1e-12))),
                (float) (20.0 * Math.log10(Math.max(peakMagnitude, 1e-12))));
        magnitudeSquaredSum = 0.0;
        magnitudeCount = 0;
        peakMagnitude = 0.0f;
        return levels;
    }

    public record Levels(int frequencyHz, float rmsDbfs, float peakDbfs) {
    }

    private static float[] sinLut() {
        float[] lut = new float[257];
        for (int i = 0; i < lut.length; i++) {
            lut[i] = (float) Math.sin(2.0 * Math.PI * i / 256.0);
        }
        return lut;
    }

    private static float[] cosLut() {
        float[] lut = new float[257];
        for (int i = 0; i < lut.length; i++) {
            lut[i] = (float) Math.cos(2.0 * Math.PI * i / 256.0);
        }
        return lut;
    }
}

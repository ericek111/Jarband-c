package eu.lixko.jarband.dsp.acars;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Reference front end that reproduces what acarsdec's own SDR path does: mix to the channel, sum
 * {@code rateMult} consecutive samples, take the magnitude ({@code lib.c:channels_push_and_demod_sample}).
 * A boxcar of that length is the entire channel selectivity acarsdec has.
 *
 * <p>It exists only as the control arm of {@link AcarsFileReplay}: acarsdec cannot be pointed at
 * this receiver's 8 MHz capture directly (its SDR inputs demand a rate that is an exact multiple of
 * 12 kHz), so the honest baseline is its algorithm running on the identical window.
 */
final class AcarsBoxcarChannelProcessor {

    private static final int PHASE_MASK = 0x00ff_ffff;

    private final boolean offsetTuning;
    private final int downmixDelta;
    private final int decimation;

    private int downmixPhase;
    private int counter;
    private float sumRe;
    private float sumIm;

    AcarsBoxcarChannelProcessor(int frequencyHz, int centerFrequencyHz, int sourceRateHz) {
        // The boxcar length is acarsdec's rateMult, which only exists for an exact multiple. A
        // truncating division would leave the baseline arm quietly integrating over the wrong
        // window, which is worse than not having a baseline at all.
        if (sourceRateHz % AcarsChannelProcessor.AUDIO_RATE_HZ != 0) {
            throw new IllegalArgumentException("boxcar source rate must be a multiple of "
                    + AcarsChannelProcessor.AUDIO_RATE_HZ + " Hz, got " + sourceRateHz);
        }
        this.offsetTuning = centerFrequencyHz != frequencyHz;
        this.downmixDelta = (int) (((double) centerFrequencyHz - (double) frequencyHz)
                / (double) sourceRateHz * 256.0 * 65536.0);
        this.decimation = sourceRateHz / AcarsChannelProcessor.AUDIO_RATE_HZ;
    }

    int process(MemorySegment samples, int sampleCount, float[] out) {
        int produced = 0;
        for (int n = 0; n < sampleCount; n++) {
            float re = samples.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L);
            float im = samples.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L + 1L);
            if (offsetTuning) {
                int lutIndex = downmixPhase >>> 16;
                float lutFraction = (downmixPhase & 0xffff) / 65536.0f;
                float sine = AcarsFir.SIN_LUT[lutIndex]
                        + (AcarsFir.SIN_LUT[lutIndex + 1] - AcarsFir.SIN_LUT[lutIndex]) * lutFraction;
                float cosine = AcarsFir.COS_LUT[lutIndex]
                        + (AcarsFir.COS_LUT[lutIndex + 1] - AcarsFir.COS_LUT[lutIndex]) * lutFraction;
                float mixedRe = re * cosine - im * sine;
                float mixedIm = im * cosine + re * sine;
                re = mixedRe;
                im = mixedIm;
                downmixPhase = (downmixPhase + downmixDelta) & PHASE_MASK;
            }
            sumRe += re;
            sumIm += im;
            if (++counter == decimation) {
                counter = 0;
                float scaleRe = sumRe / decimation;
                float scaleIm = sumIm / decimation;
                out[produced++] = (float) Math.sqrt(scaleRe * scaleRe + scaleIm * scaleIm);
                sumRe = 0.0f;
                sumIm = 0.0f;
            }
        }
        return produced;
    }

    int maxOutputSamples(int inputSamples) {
        return inputSamples / decimation + 2;
    }
}

package eu.lixko.jarband.capture;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Level, peak and near-full-scale share of the SDR input, sampled from every 16th sample and
 * reset each time it is reported.
 */
public final class CaptureStats {
    private static final int SAMPLE_STRIDE = 16;
    private static final float NEAR_FULL_SCALE_SQUARED = 0.98f * 0.98f;

    private long samples;
    private long nearFullScale;
    private double sumSquares;
    private float peak;

    public synchronized void accept(NativeSampleBlock block) {
        MemorySegment samplesSegment = block.samples();
        int availableSamples = block.availableSampleCount();
        for (int n = 0; n < availableSamples; n += SAMPLE_STRIDE) {
            float i = samplesSegment.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L);
            float q = samplesSegment.getAtIndex(ValueLayout.JAVA_FLOAT, n * 2L + 1L);
            float magnitudeSquared = i * i + q * q;
            samples++;
            sumSquares += magnitudeSquared;
            peak = Math.max(peak, Math.max(Math.abs(i), Math.abs(q)));
            if (Math.abs(i) >= 0.98f || Math.abs(q) >= 0.98f
                    || magnitudeSquared >= NEAR_FULL_SCALE_SQUARED) {
                nearFullScale++;
            }
        }
    }

    public synchronized String statusAndReset() {
        double rms = samples == 0 ? 0.0 : Math.sqrt(sumSquares / samples);
        double clippedPercent = samples == 0 ? 0.0 : nearFullScale * 100.0 / samples;
        String status = String.format(java.util.Locale.ROOT,
                "RF input sampled-rms %.4f peak %.4f full-scale %.3f%%",
                rms, peak, clippedPercent);
        samples = 0;
        nearFullScale = 0;
        sumSquares = 0.0;
        peak = 0.0f;
        return status;
    }
}

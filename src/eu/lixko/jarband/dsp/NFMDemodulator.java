package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.dsp.stage.*;

/**
 * Narrow FM (NFM) demodulator for voice communications.
 *
 * Processing chain:
 * 1. Low-pass filter to isolate the channel
 * 2. Signal level measurement (for squelch)
 * 3. FM demodulation (quadrature demodulator)
 * 4. De-emphasis filter (for pre-emphasized signals)
 * 5. Resample to output audio rate
 * 6. Audio low-pass filter
 * 7. Squelch (mute when signal is weak)
 */
public class NFMDemodulator extends Demodulator {

    /** FM deviation in Hz (typical: 5 kHz for WBFM voice, 2.5 kHz for NBFM) */
    private float maxDeviation = 5000.0f;

    /** De-emphasis time constant in microseconds (750 µs for amateur radio) */
    private float deemphasisTau = 750.0f;

    private FirFilterComplex channelFilter;
    private SignalMeter signalMeter;
    private FmDemodulator fmDemod;
    private Deemphasis deemphasis;
    private Resampler resampler;
    private FirFilterReal audioFilter;
    private Squelch squelch;

    // Working buffers
    private MemorySegment buffer1;
    private MemorySegment buffer2;
    private int bufferSize = 0;

    public NFMDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.NFM, inputSampleRate, outputSampleRate);
    }

    @Override
    public void initialize() {
        super.initialize();
        double audioBandwidth = Math.min(4000.0, bandwidth / 4.0);

        channelFilter = new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0);
        signalMeter = new SignalMeter(arena, inputSampleRate);
        fmDemod = new FmDemodulator(arena, inputSampleRate, maxDeviation);
        deemphasis = new Deemphasis(arena, inputSampleRate, deemphasisTau);
        resampler = new Resampler(arena, inputSampleRate, outputSampleRate);
        audioFilter = new FirFilterReal(arena, outputSampleRate, audioBandwidth);
        squelch = new Squelch(arena, outputSampleRate);
        squelch.setThreshold(squelchLevel);
    }

    @Override
    protected int processImpl(MemorySegment iqSamples, int numSamples, float[] output) {
        ensureBuffers(numSamples);

        // Channel filter (Complex → Complex)
        int count = channelFilter.process(iqSamples, numSamples, buffer1);

        // Signal meter (Complex → Complex, pass-through)
        count = signalMeter.process(buffer1, count, buffer2);

        // Update squelch with signal level
        squelch.setSignalLevel(signalMeter.getLevelDb());
        squelch.setThreshold(squelchLevel);

        // FM demod (Complex → Real)
        count = fmDemod.process(buffer2, count, buffer1);

        // De-emphasis (Real → Real)
        count = deemphasis.process(buffer1, count, buffer2);

        // Resample (Real → Real)
        count = resampler.process(buffer2, count, buffer1);

        // Audio filter (Real → Real)
        count = audioFilter.process(buffer1, count, buffer2);

        // Squelch (Real → Real)
        count = squelch.process(buffer2, count, buffer1);
        squelchOpen = squelch.isOpen();

        // Copy to output
        BufferPool.copyToFloatArray(buffer1, output, count);
        return count;
    }

    private void ensureBuffers(int inputSamples) {
        int resampledSize = (int) (inputSamples * getResampleRatio()) + 64;
        int requiredSize = Math.max(inputSamples, resampledSize);

        if (requiredSize > bufferSize) {
            buffer1 = arena.allocate((long) requiredSize * 2 * Float.BYTES);
            buffer2 = arena.allocate((long) requiredSize * 2 * Float.BYTES);
            bufferSize = requiredSize;
        }
    }

    @Override
    public void reset() {
        super.reset();
        if (channelFilter != null) channelFilter.reset();
        if (signalMeter != null) signalMeter.reset();
        if (fmDemod != null) fmDemod.reset();
        if (deemphasis != null) deemphasis.reset();
        if (resampler != null) resampler.reset();
        if (audioFilter != null) audioFilter.reset();
        if (squelch != null) squelch.reset();
    }

    @Override
    public void close() {
        if (channelFilter != null) { channelFilter.close(); channelFilter = null; }
        if (signalMeter != null) { signalMeter.close(); signalMeter = null; }
        if (fmDemod != null) { fmDemod.close(); fmDemod = null; }
        if (deemphasis != null) { deemphasis.close(); deemphasis = null; }
        if (resampler != null) { resampler.close(); resampler = null; }
        if (audioFilter != null) { audioFilter.close(); audioFilter = null; }
        if (squelch != null) { squelch.close(); squelch = null; }
        super.close();
    }

    /**
     * Set the maximum FM deviation in Hz.
     */
    public void setMaxDeviation(float deviation) {
        if (this.maxDeviation != deviation) {
            this.maxDeviation = deviation;
            if (initialized) {
                initialize();
            }
        }
    }

    /**
     * Get the maximum FM deviation in Hz.
     */
    public float getMaxDeviation() {
        return maxDeviation;
    }

    /**
     * Set the de-emphasis time constant in microseconds.
     * Common values: 750 µs (amateur), 50 µs (FM broadcast EU), 75 µs (FM broadcast US)
     */
    public void setDeemphasisTau(float tau) {
        if (this.deemphasisTau != tau) {
            this.deemphasisTau = tau;
            if (initialized) {
                initialize();
            }
        }
    }

    /**
     * Get the de-emphasis time constant in microseconds.
     */
    public float getDeemphasisTau() {
        return deemphasisTau;
    }

    /**
     * Get the current signal level in dB.
     */
    public float getSignalLevel() {
        return signalMeter != null ? signalMeter.getLevelDb() : -100.0f;
    }
}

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

    /** Signal meter for squelch */
    private SignalMeter signalMeter;

    /** Squelch gate */
    private Squelch squelch;

    public NFMDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.NFM, inputSampleRate, outputSampleRate);
    }

    @Override
    protected DspPipeline buildPipeline() {
        // Create signal meter and squelch with references for later access
        signalMeter = new SignalMeter(arena, inputSampleRate);
        squelch = new Squelch(arena, outputSampleRate);
        squelch.setThreshold(squelchLevel);

        // Audio bandwidth: typically 3-4 kHz for voice
        double audioBandwidth = Math.min(4000.0, bandwidth / 4.0);

        return new DspPipeline.Builder(arena)
            // Channel filter: isolate the FM signal
            .add(new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0))
            // Signal meter: measure level for squelch (pass-through)
            .add(signalMeter)
            // FM demodulation
            .add(new FmDemodulator(arena, inputSampleRate, maxDeviation))
            // De-emphasis: compensate for pre-emphasis
            .add(new Deemphasis(arena, inputSampleRate, deemphasisTau))
            // Resample to audio output rate
            .add(new Resampler(arena, inputSampleRate, outputSampleRate))
            // Audio filter: limit bandwidth
            .add(new FirFilterReal(arena, outputSampleRate, audioBandwidth))
            // Squelch: mute weak signals
            .add(squelch)
            .build();
    }

    @Override
    protected int processWithPipeline(MemorySegment iqSamples, int numSamples, float[] output) {
        // Update squelch with current signal level before processing
        if (squelch != null && signalMeter != null) {
            squelch.setSignalLevel(signalMeter.getLevelDb());
            squelch.setThreshold(squelchLevel);
        }

        int outputCount = super.processWithPipeline(iqSamples, numSamples, output);

        // Update squelch status
        if (squelch != null) {
            squelchOpen = squelch.isOpen();
        }

        return outputCount;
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

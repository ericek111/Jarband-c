package eu.lixko.jarband.dsp;

import eu.lixko.jarband.dsp.stage.*;

/**
 * SSB (Single Sideband) demodulator for USB and LSB.
 *
 * Uses the Weaver method for sideband demodulation:
 * 1. Bandpass filter to isolate the sideband
 * 2. AGC to normalize signal level
 * 3. Mix with carrier (NCO at audio center frequency)
 * 4. Low-pass filter
 * 5. Extract real part
 * 6. Resample to output audio rate
 * 7. Audio filter
 */
public class SSBDemodulator extends Demodulator {

    /** Whether this is USB (true) or LSB (false) */
    private final boolean upperSideband;

    /** Carrier offset for Weaver method (center of audio passband) */
    private static final double AUDIO_CENTER = 1500.0;

    /** Audio bandwidth for voice (Hz) */
    private static final double AUDIO_BANDWIDTH = 3000.0;

    public SSBDemodulator(double inputSampleRate, double outputSampleRate, boolean upperSideband) {
        super(upperSideband ? DemodulatorType.USB : DemodulatorType.LSB, inputSampleRate, outputSampleRate);
        this.upperSideband = upperSideband;
    }

    @Override
    protected DspPipeline buildPipeline() {
        // Weaver method: mix frequency depends on sideband
        double mixFrequency = upperSideband ? AUDIO_CENTER : -AUDIO_CENTER;

        return new DspPipeline.Builder(arena)
            // Channel filter: isolate the sideband
            .add(new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0))
            // AGC: normalize signal level
            .add(new Agc(arena, inputSampleRate))
            // Weaver method: mix down with carrier
            .add(new NcoMixer(arena, inputSampleRate, mixFrequency, true))
            // Low-pass filter after mixing
            .add(new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0))
            // Extract real part to get audio
            .add(new RealExtractor(arena, inputSampleRate))
            // Resample to audio output rate
            .add(new Resampler(arena, inputSampleRate, outputSampleRate))
            // Audio filter: final cleanup
            .add(new FirFilterReal(arena, outputSampleRate, AUDIO_BANDWIDTH))
            .build();
    }

    /**
     * Returns true if this is USB, false if LSB.
     */
    public boolean isUpperSideband() {
        return upperSideband;
    }
}

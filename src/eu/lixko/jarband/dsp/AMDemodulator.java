package eu.lixko.jarband.dsp;

import eu.lixko.jarband.dsp.stage.*;

/**
 * AM (Amplitude Modulation) demodulator using envelope detection.
 *
 * Processing chain:
 * 1. Low-pass filter to isolate the signal
 * 2. AGC to normalize signal level
 * 3. Envelope detection (magnitude of complex signal)
 * 4. DC blocking filter
 * 5. Resample to output audio rate
 * 6. Audio low-pass filter (3 kHz)
 */
public class AMDemodulator extends Demodulator {

    /** Audio bandwidth for voice (Hz) */
    private static final double AUDIO_BANDWIDTH = 3000.0;

    public AMDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.AM, inputSampleRate, outputSampleRate);
    }

    @Override
    protected DspPipeline buildPipeline() {
        return new DspPipeline.Builder(arena)
            // Channel filter: isolate the AM signal
            .add(new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0))
            // AGC: normalize signal level
            .add(new Agc(arena, inputSampleRate))
            // Envelope detection: extract audio from AM carrier
            .add(new EnvelopeDetector(arena, inputSampleRate))
            // DC blocker: remove DC offset from envelope
            .add(new DcBlocker(arena, inputSampleRate))
            // Resample to audio output rate
            .add(new Resampler(arena, inputSampleRate, outputSampleRate))
            // Audio filter: limit bandwidth for voice
            .add(new FirFilterReal(arena, outputSampleRate, AUDIO_BANDWIDTH))
            .build();
    }
}

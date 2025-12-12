package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;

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

    private FirFilterComplex channelFilter;
    private Agc agc;
    private EnvelopeDetector envelopeDetector;
    private DcBlocker dcBlocker;
    private Resampler resampler;
    private FirFilterReal audioFilter;

    // Working buffers
    private MemorySegment buffer1;
    private MemorySegment buffer2;
    private int bufferSize = 0;

    public AMDemodulator(double inputSampleRate, double outputSampleRate) {
        super(DemodulatorType.AM, inputSampleRate, outputSampleRate);
    }

    @Override
    public void initialize() {
        super.initialize();
        channelFilter = new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0);
        agc = new Agc(arena, inputSampleRate);
        envelopeDetector = new EnvelopeDetector(arena, inputSampleRate);
        dcBlocker = new DcBlocker(arena, inputSampleRate);
        resampler = new Resampler(arena, inputSampleRate, outputSampleRate);
        audioFilter = new FirFilterReal(arena, outputSampleRate, AUDIO_BANDWIDTH);
    }

    @Override
    protected int processImpl(MemorySegment iqSamples, int numSamples, float[] output) {
        ensureBuffers(numSamples);

        // Channel filter (Complex → Complex)
        int count = channelFilter.process(iqSamples, numSamples, buffer1);

        // AGC (Complex → Complex)
        count = agc.process(buffer1, count, buffer2);

        // Envelope detection (Complex → Real)
        count = envelopeDetector.process(buffer2, count, buffer1);

        // DC blocker (Real → Real)
        count = dcBlocker.process(buffer1, count, buffer2);

        // Resample (Real → Real)
        count = resampler.process(buffer2, count, buffer1);

        // Audio filter (Real → Real)
        count = audioFilter.process(buffer1, count, buffer2);

        // Copy to output
        BufferPool.copyToFloatArray(buffer2, output, count);
        return count;
    }

    private void ensureBuffers(int inputSamples) {
        int resampledSize = (int) (inputSamples * getResampleRatio()) + 64;
        int requiredSize = Math.max(inputSamples, resampledSize);

        if (requiredSize > bufferSize) {
            buffer1 = arena.allocate((long) requiredSize * 2 * Float.BYTES); // complex sized
            buffer2 = arena.allocate((long) requiredSize * 2 * Float.BYTES);
            bufferSize = requiredSize;
        }
    }

    @Override
    public void reset() {
        super.reset();
        if (channelFilter != null) channelFilter.reset();
        if (agc != null) agc.reset();
        if (envelopeDetector != null) envelopeDetector.reset();
        if (dcBlocker != null) dcBlocker.reset();
        if (resampler != null) resampler.reset();
        if (audioFilter != null) audioFilter.reset();
    }

    @Override
    public void close() {
        if (channelFilter != null) { channelFilter.close(); channelFilter = null; }
        if (agc != null) { agc.close(); agc = null; }
        if (envelopeDetector != null) { envelopeDetector.close(); envelopeDetector = null; }
        if (dcBlocker != null) { dcBlocker.close(); dcBlocker = null; }
        if (resampler != null) { resampler.close(); resampler = null; }
        if (audioFilter != null) { audioFilter.close(); audioFilter = null; }
        super.close();
    }
}

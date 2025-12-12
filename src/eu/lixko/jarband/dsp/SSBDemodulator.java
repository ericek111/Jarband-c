package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;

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

    private FirFilterComplex channelFilter;
    private Agc agc;
    private NcoMixer ncoMixer;
    private FirFilterComplex lpFilter;
    private RealExtractor realExtractor;
    private Resampler resampler;
    private FirFilterReal audioFilter;

    // Working buffers
    private MemorySegment buffer1;
    private MemorySegment buffer2;
    private int bufferSize = 0;

    public SSBDemodulator(double inputSampleRate, double outputSampleRate, boolean upperSideband) {
        super(upperSideband ? DemodulatorType.USB : DemodulatorType.LSB, inputSampleRate, outputSampleRate);
        this.upperSideband = upperSideband;
    }

    @Override
    public void initialize() {
        super.initialize();
        double mixFrequency = upperSideband ? AUDIO_CENTER : -AUDIO_CENTER;

        channelFilter = new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0);
        agc = new Agc(arena, inputSampleRate);
        ncoMixer = new NcoMixer(arena, inputSampleRate, mixFrequency, true);
        lpFilter = new FirFilterComplex(arena, inputSampleRate, bandwidth / 2.0);
        realExtractor = new RealExtractor(arena, inputSampleRate);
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

        // NCO mixer (Complex → Complex)
        count = ncoMixer.process(buffer2, count, buffer1);

        // Low-pass filter (Complex → Complex)
        count = lpFilter.process(buffer1, count, buffer2);

        // Real extractor (Complex → Real)
        count = realExtractor.process(buffer2, count, buffer1);

        // Resample (Real → Real)
        count = resampler.process(buffer1, count, buffer2);

        // Audio filter (Real → Real)
        count = audioFilter.process(buffer2, count, buffer1);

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
        if (agc != null) agc.reset();
        if (ncoMixer != null) ncoMixer.reset();
        if (lpFilter != null) lpFilter.reset();
        if (realExtractor != null) realExtractor.reset();
        if (resampler != null) resampler.reset();
        if (audioFilter != null) audioFilter.reset();
    }

    @Override
    public void close() {
        if (channelFilter != null) { channelFilter.close(); channelFilter = null; }
        if (agc != null) { agc.close(); agc = null; }
        if (ncoMixer != null) { ncoMixer.close(); ncoMixer = null; }
        if (lpFilter != null) { lpFilter.close(); lpFilter = null; }
        if (realExtractor != null) { realExtractor.close(); realExtractor = null; }
        if (resampler != null) { resampler.close(); resampler = null; }
        if (audioFilter != null) { audioFilter.close(); audioFilter = null; }
        super.close();
    }

    /**
     * Returns true if this is USB, false if LSB.
     */
    public boolean isUpperSideband() {
        return upperSideband;
    }
}

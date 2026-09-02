package eu.lixko.jarband.dsp.channelizer;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Replay buffer for 25 kHz voice channels taken from the raster bank, and the channel filter that
 * makes them channels.
 *
 * <p>The airband bank puts a channel in every 8333 Hz bin, and a bin is its own channel filter --
 * flat to 3.6 kHz, -6 dB at the 4167 Hz crossover -- which is why voice can be demodulated straight
 * out of one. A 25 kHz channel does not fit that: it is three bins wide, and what the recorder did
 * before was average the three at the bin frame rate, which sums three individually aliased bins
 * and does not widen the channel at all. The 25 kHz raster bin is the same spectrum done properly,
 * so a 25 kHz channel comes out of it whole.
 *
 * <p>What a raw bin is not is a channel. It is 25 kHz wide, and handing that to an AM detector
 * admits about three times the noise a matched channel would, which would cost several dB of audio
 * SNR and make the fix a regression. So each channel is filtered here, once, on the way in: the
 * ring stores the filtered channel, which keeps the squelch power, the replayed audio and the
 * status display all reading the same signal.
 *
 * <p>The default passband is deliberately wider than an 8.33 kHz bin. A frequency is marked 25 kHz
 * in the config precisely because it is not a narrow channel -- offset-carrier ground stations sit
 * several kHz either side of centre -- and cutting back to the bin width would throw away the
 * reason for going to the raster.
 *
 * <p>Indexed by the airband bank's frame sequence, because that is the clock the squelch and the
 * recorder run on. The two banks divide the same input: 8 MHz over 960 branches is 8333.33 frames
 * per second and over 320 branches is 25000 samples per second, exactly {@link #SAMPLES_PER_FRAME}
 * per frame, so the two streams stay locked without any resampling between them.
 */
public final class RasterVoiceRing {

    /** 25 kHz raster samples per 8333.33 Hz airband frame. Exact by construction. */
    public static final int SAMPLES_PER_FRAME = 3;
    /** Channel half-bandwidth, wide enough for offset-carrier 25 kHz stations. */
    public static final double DEFAULT_CUTOFF_HZ = 8_000.0;
    private static final int FILTER_TAPS = 63;

    private final int channels;
    private final int capacityFrames;
    private final float[][] iq;            // [channel][frame slot * SAMPLES_PER_FRAME * 2]
    private final long[] capturedNanos;    // per frame slot
    private final ComplexFir[] filters;
    private volatile long nextSequence;
    private volatile int size;

    public RasterVoiceRing(int channels, int capacityFrames, double sampleRateHz) {
        this(channels, capacityFrames, sampleRateHz, DEFAULT_CUTOFF_HZ);
    }

    public RasterVoiceRing(int channels, int capacityFrames, double sampleRateHz, double cutoffHz) {
        if (capacityFrames <= 0) {
            throw new IllegalArgumentException("capacityFrames must be positive");
        }
        this.channels = channels;
        this.capacityFrames = capacityFrames;
        this.iq = new float[channels][capacityFrames * SAMPLES_PER_FRAME * 2];
        this.capturedNanos = new long[capacityFrames];
        this.filters = new ComplexFir[channels];
        float[] taps = lowPass(cutoffHz / sampleRateHz, FILTER_TAPS);
        for (int c = 0; c < channels; c++) {
            filters[c] = new ComplexFir(taps);
        }
    }

    /**
     * Files one frame's worth of raster samples for every voice channel.
     *
     * @param sequence airband frame sequence this group of samples belongs to
     * @param front    the bank, already advanced over this block
     * @param offset   index of the first of this frame's {@link #SAMPLES_PER_FRAME} samples within
     *                 the bank's output for this block
     */
    public void append(long sequence, RasterFrontEnd front, int offset, long capturedNanos) {
        int slot = slot(sequence);
        this.capturedNanos[slot] = capturedNanos;
        for (int c = 0; c < channels; c++) {
            MemorySegment samples = front.voiceSamples(c);
            int available = front.voiceSampleCount(c);
            float[] dst = iq[c];
            int base = slot * SAMPLES_PER_FRAME * 2;
            ComplexFir filter = filters[c];
            for (int k = 0; k < SAMPLES_PER_FRAME; k++) {
                int index = offset + k;
                // Only a short final block can come up short, since both banks divide the capture
                // block exactly; padding it keeps the ring's frame indexing intact rather than
                // slipping every later frame by the shortfall.
                float re = 0.0f;
                float im = 0.0f;
                if (index < available) {
                    re = samples.getAtIndex(ValueLayout.JAVA_FLOAT, index * 2L);
                    im = samples.getAtIndex(ValueLayout.JAVA_FLOAT, index * 2L + 1L);
                }
                dst[base + k * 2] = filter.accept(re, im);
                dst[base + k * 2 + 1] = filter.imag();
            }
        }
        if (sequence >= nextSequence) {
            nextSequence = sequence + 1;
            size = Math.min(size + 1, capacityFrames);
        }
    }

    /** Mean power of one channel over the samples belonging to {@code sequence}. */
    public float power(int channel, long sequence) {
        float[] src = iq[channel];
        int base = slot(sequence) * SAMPLES_PER_FRAME * 2;
        float sum = 0.0f;
        for (int k = 0; k < SAMPLES_PER_FRAME; k++) {
            float re = src[base + k * 2];
            float im = src[base + k * 2 + 1];
            sum += re * re + im * im;
        }
        return sum / SAMPLES_PER_FRAME;
    }

    private long oldestSequence() {
        return nextSequence - size;
    }

    /** Replays a proven range, {@link #SAMPLES_PER_FRAME} samples per frame, oldest first. */
    public void replay(int channel, long firstSequence, long lastSequenceExclusive,
                       ChannelizedFrameRing.ReplaySink sink) {
        long first = Math.max(firstSequence, oldestSequence());
        long last = Math.min(lastSequenceExclusive, nextSequence);
        float[] src = iq[channel];
        for (long sequence = first; sequence < last; sequence++) {
            int slot = slot(sequence);
            int base = slot * SAMPLES_PER_FRAME * 2;
            long nanos = capturedNanos[slot];
            for (int k = 0; k < SAMPLES_PER_FRAME; k++) {
                sink.accept(src[base + k * 2], src[base + k * 2 + 1], nanos);
            }
        }
    }

    private int slot(long sequence) {
        return (int) Math.floorMod(sequence, capacityFrames);
    }

    // Hamming-windowed sinc, unit DC gain. Short and linear-phase; the passband edge is nowhere
    // near critical here, the point is only to stop the other 17 kHz of the bin reaching the
    // envelope detector.
    private static float[] lowPass(double normalizedCutoff, int taps) {
        float[] h = new float[taps];
        int m = taps - 1;
        double sum = 0.0;
        for (int i = 0; i < taps; i++) {
            double x = i - m / 2.0;
            double sinc = Math.abs(x) < 1e-9 ? 2.0 * normalizedCutoff
                    : Math.sin(2.0 * Math.PI * normalizedCutoff * x) / (Math.PI * x);
            double window = 0.54 - 0.46 * Math.cos(2.0 * Math.PI * i / m);
            h[i] = (float) (sinc * window);
            sum += h[i];
        }
        for (int i = 0; i < taps; i++) {
            h[i] /= (float) sum;
        }
        return h;
    }

    /** Same real taps on I and Q, duplicated history so the dot product has no wrap branch. */
    private static final class ComplexFir {
        private final float[] taps;
        private final float[] histRe;
        private final float[] histIm;
        private final int length;
        private int pos;
        private float outImag;

        ComplexFir(float[] source) {
            this.length = source.length;
            this.taps = new float[length];
            for (int i = 0; i < length; i++) {
                this.taps[i] = source[length - 1 - i];
            }
            this.histRe = new float[length * 2];
            this.histIm = new float[length * 2];
        }

        float accept(float re, float im) {
            histRe[pos] = re;
            histRe[pos + length] = re;
            histIm[pos] = im;
            histIm[pos + length] = im;
            if (++pos == length) {
                pos = 0;
            }
            float sumRe = 0.0f;
            float sumIm = 0.0f;
            for (int i = 0; i < length; i++) {
                sumRe += taps[i] * histRe[pos + i];
                sumIm += taps[i] * histIm[pos + i];
            }
            outImag = sumIm;
            return sumRe;
        }

        float imag() {
            return outImag;
        }
    }
}

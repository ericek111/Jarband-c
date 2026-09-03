package eu.lixko.jarband.dsp.acars;

/**
 * Per-channel carry for the interleaved envelope stream.
 *
 * <p>Channels are decimated independently, so a block can leave one channel a sample ahead of
 * another. Interleaving demands one count for all of them, and a channel's surplus must be held
 * rather than dropped: discarding it would shift that channel against the others for the rest of
 * the run, and the decoder has no way to notice.
 */
final class AcarsChannelBuffer {

    private final float[][] buffers;
    private final int[] counts;

    AcarsChannelBuffer(int channels) {
        this.buffers = new float[channels][0];
        this.counts = new int[channels];
    }

    /** Appends {@code count} samples of channel {@code c}, growing the buffer if it must. */
    void append(int c, float[] samples, int count) {
        int needed = counts[c] + count;
        if (buffers[c].length < needed) {
            float[] grown = new float[Math.max(needed, buffers[c].length * 2)];
            System.arraycopy(buffers[c], 0, grown, 0, counts[c]);
            buffers[c] = grown;
        }
        System.arraycopy(samples, 0, buffers[c], counts[c], count);
        counts[c] = needed;
    }

    /** Samples every channel can supply, i.e. how many may be interleaved now. */
    int ready() {
        int ready = Integer.MAX_VALUE;
        for (int count : counts) {
            ready = Math.min(ready, count);
        }
        return ready;
    }

    /** The channel buffers; the first {@link #ready()} samples of each are aligned. */
    float[][] buffers() {
        return buffers;
    }

    /** Drops the {@code count} samples just interleaved, keeping each channel's surplus. */
    void consume(int count) {
        for (int c = 0; c < buffers.length; c++) {
            System.arraycopy(buffers[c], count, buffers[c], 0, counts[c] - count);
            counts[c] -= count;
        }
    }
}

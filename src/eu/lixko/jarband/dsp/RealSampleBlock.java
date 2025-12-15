package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A sample block for real (audio) samples.
 *
 * <p>Real samples are stored as single floats: [S0, S1, S2, ...]
 * where each sample is one float (4 bytes).
 *
 * <p>This is used for mono audio signals and real-valued DSP operations.
 *
 * <p>Example usage:
 * <pre>{@code
 * RealSampleBlock block = bufferPool.getRealBlock(0, 1024);
 * // After processing:
 * block.setSampleCount(actualOutputCount);
 * }</pre>
 */
public final class RealSampleBlock extends SampleBlock {

    /** Bytes per real sample (1 float = 4 bytes) */
    public static final int BYTES_PER_SAMPLE = Float.BYTES;

    /**
     * Create a new real sample block.
     *
     * @param storage the backing MemorySegment
     * @param sampleCount the initial number of samples
     */
    public RealSampleBlock(MemorySegment storage, int sampleCount) {
        super(storage, sampleCount);
    }

    /**
     * Create a real sample block with zero initial sample count.
     *
     * @param storage the backing MemorySegment
     */
    public RealSampleBlock(MemorySegment storage) {
        this(storage, 0);
    }

    @Override
    public int capacity() {
        return (int) (storage.byteSize() / BYTES_PER_SAMPLE);
    }

    @Override
    public int bytesPerSample() {
        return BYTES_PER_SAMPLE;
    }

    @Override
    public RealSampleBlock setSampleCount(int count) {
        super.setSampleCount(count);
        return this;
    }

    @Override
    public RealSampleBlock clear() {
        super.clear();
        return this;
    }

    /**
     * Get a sample value at the given index.
     *
     * @param index the sample index
     * @return the sample value
     */
    @Override
    public float getSample(int index) {
        return storage.getAtIndex(ValueLayout.JAVA_FLOAT, index);
    }

    /**
     * Set a sample value at the given index.
     *
     * @param index the sample index
     * @param value the sample value
     */
    @Override
    public void setSample(int index, float value) {
        storage.setAtIndex(ValueLayout.JAVA_FLOAT, index, value);
    }

    /**
     * Copy samples to a float array.
     *
     * @param dst the destination array
     * @param count the number of samples to copy
     */
    @Override
    public void copyTo(float[] dst, int count) {
        MemorySegment.copy(storage, ValueLayout.JAVA_FLOAT, 0, dst, 0, count);
    }

    /**
     * Copy samples from a float array.
     *
     * @param src the source array
     * @param count the number of samples to copy
     */
    @Override
    public void copyFrom(float[] src, int count) {
        MemorySegment.copy(src, 0, storage, ValueLayout.JAVA_FLOAT, 0, count);
    }

    /**
     * Copy samples from another RealSampleBlock.
     *
     * @param src the source block
     */
    public void copyFrom(RealSampleBlock src) {
        int count = src.sampleCount();
        MemorySegment.copy(src.storage, 0, storage, 0, (long) count * BYTES_PER_SAMPLE);
        this.sampleCount = count;
    }

    /**
     * Copy a range of samples from this block to another block.
     *
     * @param srcOffset starting sample index in this block
     * @param dst destination block
     * @param dstOffset starting sample index in destination
     * @param count number of samples to copy
     */
    public void copyRangeTo(int srcOffset, RealSampleBlock dst, int dstOffset, int count) {
        MemorySegment.copy(
            storage, (long) srcOffset * BYTES_PER_SAMPLE,
            dst.storage, (long) dstOffset * BYTES_PER_SAMPLE,
            (long) count * BYTES_PER_SAMPLE
        );
    }

    /**
     * Fill a range of samples with a value.
     *
     * @param startIndex starting sample index
     * @param count number of samples to fill
     * @param value the value to fill with
     */
    public void fill(int startIndex, int count, float value) {
        for (int i = 0; i < count; i++) {
            storage.setAtIndex(ValueLayout.JAVA_FLOAT, startIndex + i, value);
        }
    }

    /**
     * Fill all samples up to the current sample count with a value.
     *
     * @param value the value to fill with
     */
    public void fill(float value) {
        fill(0, sampleCount, value);
    }

    /**
     * Scale all samples in place by a factor.
     *
     * @param factor the scale factor
     */
    public void scale(float factor) {
        for (int i = 0; i < sampleCount; i++) {
            float val = storage.getAtIndex(ValueLayout.JAVA_FLOAT, i);
            storage.setAtIndex(ValueLayout.JAVA_FLOAT, i, val * factor);
        }
    }

    @Override
    public String toString() {
        return String.format("RealSampleBlock[samples=%d, capacity=%d]", sampleCount, capacity());
    }
}

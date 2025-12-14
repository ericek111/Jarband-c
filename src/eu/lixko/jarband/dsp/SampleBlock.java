package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Base class for sample blocks that wrap a MemorySegment buffer with a sample count.
 *
 * <p>A SampleBlock encapsulates:
 * <ul>
 *   <li>A backing storage (MemorySegment) for the sample data</li>
 *   <li>A mutable sample count indicating how many valid samples are in the buffer</li>
 * </ul>
 *
 * <p>This eliminates the need to pass sample counts as separate arguments throughout
 * the DSP chain, making the API cleaner and less error-prone.
 *
 * <p>The sample count can be modified to allow buffer reuse across multiple DSP stages,
 * where each stage may produce a different number of output samples.
 *
 * @see ComplexSampleBlock
 * @see RealSampleBlock
 */
public sealed abstract class SampleBlock permits ComplexSampleBlock, RealSampleBlock {

    /** The backing storage for sample data */
    protected final MemorySegment storage;

    /** The current number of valid samples in the buffer */
    protected int sampleCount;

    /**
     * Create a new sample block with the given storage and initial sample count.
     *
     * @param storage the backing MemorySegment
     * @param sampleCount the initial number of samples
     */
    protected SampleBlock(MemorySegment storage, int sampleCount) {
        this.storage = storage;
        this.sampleCount = sampleCount;
    }

    /**
     * Get the backing storage.
     *
     * @return the MemorySegment containing sample data
     */
    public MemorySegment storage() {
        return storage;
    }

    /**
     * Get the current number of valid samples in the buffer.
     *
     * @return the sample count
     */
    public int sampleCount() {
        return sampleCount;
    }

    /**
     * Set the number of valid samples in the buffer.
     *
     * @param count the new sample count
     * @return this block for method chaining
     * @throws IllegalArgumentException if count exceeds capacity
     */
    public SampleBlock setSampleCount(int count) {
        if (count < 0) {
            throw new IllegalArgumentException("Sample count cannot be negative: " + count);
        }
        if (count > capacity()) {
            throw new IllegalArgumentException(
                "Sample count " + count + " exceeds capacity " + capacity());
        }
        this.sampleCount = count;
        return this;
    }

    /**
     * Get the maximum number of samples that can fit in this buffer.
     *
     * @return the capacity in samples
     */
    public abstract int capacity();

    /**
     * Get the number of bytes per sample for this block type.
     *
     * @return bytes per sample (4 for real, 8 for complex)
     */
    public abstract int bytesPerSample();

    /**
     * Check if this block is empty (no valid samples).
     *
     * @return true if sampleCount is 0
     */
    public boolean isEmpty() {
        return sampleCount == 0;
    }

    /**
     * Clear this block by setting the sample count to 0.
     * Does not actually clear the buffer contents.
     *
     * @return this block for method chaining
     */
    public SampleBlock clear() {
        this.sampleCount = 0;
        return this;
    }

    /**
     * Get the size of valid data in bytes.
     *
     * @return the byte size of valid samples
     */
    public long byteSize() {
        return (long) sampleCount * bytesPerSample();
    }

    /**
     * Get a sample value at the given index.
     * For complex samples, this returns the real (I) component.
     *
     * @param index the sample index
     * @return the sample value
     */
    public abstract float getSample(int index);

    /**
     * Set a sample value at the given index.
     * For complex samples, this sets the real (I) component.
     *
     * @param index the sample index
     * @param value the sample value
     */
    public abstract void setSample(int index, float value);

    /**
     * Copy samples from this block to a float array.
     *
     * @param dst the destination array
     * @param count the number of samples to copy
     */
    public abstract void copyTo(float[] dst, int count);

    /**
     * Copy samples from a float array to this block.
     * Does not update the sample count.
     *
     * @param src the source array
     * @param count the number of samples to copy
     */
    public abstract void copyFrom(float[] src, int count);
}

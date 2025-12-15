package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A sample block for complex (I/Q) samples.
 *
 * <p>Complex samples are stored as interleaved floats: [I0, Q0, I1, Q1, ...]
 * where each sample consists of two floats (8 bytes total per sample).
 *
 * <p>This is the standard format used by SDR hardware and DSP libraries
 * for representing I/Q (in-phase/quadrature) signals.
 *
 * <p>Example usage:
 * <pre>{@code
 * ComplexSampleBlock block = bufferPool.getComplexBlock(0, 1024);
 * // After processing:
 * block.setSampleCount(actualOutputCount);
 * }</pre>
 */
public final class ComplexSampleBlock extends SampleBlock {

    /** Bytes per complex sample (2 floats = 8 bytes) */
    public static final int BYTES_PER_SAMPLE = Float.BYTES * 2;

    /**
     * Create a new complex sample block.
     *
     * @param storage the backing MemorySegment (must be sized for complex samples)
     * @param sampleCount the initial number of complex samples
     */
    public ComplexSampleBlock(MemorySegment storage, int sampleCount) {
        super(storage, sampleCount);
    }

    /**
     * Create a complex sample block with zero initial sample count.
     *
     * @param storage the backing MemorySegment
     */
    public ComplexSampleBlock(MemorySegment storage) {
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
    public ComplexSampleBlock setSampleCount(int count) {
        super.setSampleCount(count);
        return this;
    }

    @Override
    public ComplexSampleBlock clear() {
        super.clear();
        return this;
    }

    /**
     * Get the real (I) component of a complex sample.
     *
     * @param index the sample index
     * @return the real component
     */
    @Override
    public float getSample(int index) {
        return getReal(index);
    }

    /**
     * Set the real (I) component of a complex sample.
     *
     * @param index the sample index
     * @param value the real component value
     */
    @Override
    public void setSample(int index, float value) {
        setReal(index, value);
    }

    /**
     * Get the real (I) component of a complex sample.
     *
     * @param index the sample index
     * @return the real component
     */
    public float getReal(int index) {
        return storage.getAtIndex(ValueLayout.JAVA_FLOAT, index * 2L);
    }

    /**
     * Get the imaginary (Q) component of a complex sample.
     *
     * @param index the sample index
     * @return the imaginary component
     */
    public float getImag(int index) {
        return storage.getAtIndex(ValueLayout.JAVA_FLOAT, index * 2L + 1);
    }

    /**
     * Set the real (I) component of a complex sample.
     *
     * @param index the sample index
     * @param value the real component value
     */
    public void setReal(int index, float value) {
        storage.setAtIndex(ValueLayout.JAVA_FLOAT, index * 2L, value);
    }

    /**
     * Set the imaginary (Q) component of a complex sample.
     *
     * @param index the sample index
     * @param value the imaginary component value
     */
    public void setImag(int index, float value) {
        storage.setAtIndex(ValueLayout.JAVA_FLOAT, index * 2L + 1, value);
    }

    /**
     * Set both components of a complex sample.
     *
     * @param index the sample index
     * @param real the real (I) component
     * @param imag the imaginary (Q) component
     */
    public void setComplex(int index, float real, float imag) {
        long baseIndex = index * 2L;
        storage.setAtIndex(ValueLayout.JAVA_FLOAT, baseIndex, real);
        storage.setAtIndex(ValueLayout.JAVA_FLOAT, baseIndex + 1, imag);
    }

    /**
     * Copy interleaved complex samples to a float array.
     * Copies 2 floats (I and Q) per sample.
     *
     * @param dst the destination array
     * @param count the number of complex samples to copy
     */
    @Override
    public void copyTo(float[] dst, int count) {
        MemorySegment.copy(storage, ValueLayout.JAVA_FLOAT, 0, dst, 0, count * 2);
    }

    /**
     * Copy interleaved complex samples from a float array.
     *
     * @param src the source array (interleaved I/Q)
     * @param count the number of complex samples to copy
     */
    @Override
    public void copyFrom(float[] src, int count) {
        MemorySegment.copy(src, 0, storage, ValueLayout.JAVA_FLOAT, 0, count * 2);
    }

    /**
     * Copy samples from another ComplexSampleBlock.
     *
     * @param src the source block
     */
    public void copyFrom(ComplexSampleBlock src) {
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
    public void copyRangeTo(int srcOffset, ComplexSampleBlock dst, int dstOffset, int count) {
        MemorySegment.copy(
            storage, (long) srcOffset * BYTES_PER_SAMPLE,
            dst.storage, (long) dstOffset * BYTES_PER_SAMPLE,
            (long) count * BYTES_PER_SAMPLE
        );
    }

    @Override
    public String toString() {
        return String.format("ComplexSampleBlock[samples=%d, capacity=%d]", sampleCount, capacity());
    }
}

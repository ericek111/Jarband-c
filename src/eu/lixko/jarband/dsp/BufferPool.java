package eu.lixko.jarband.dsp;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A pool of pre-allocated native memory buffers for DSP processing.
 *
 * <p>This class provides zero-allocation buffer management for hot paths in DSP code.
 * Buffers grow dynamically (power of 2) but are reused across calls.
 *
 * <p>Design principles:
 * <ul>
 *   <li>Buffers are allocated lazily on first use</li>
 *   <li>Buffer sizes grow to accommodate larger inputs (power of 2 growth)</li>
 *   <li>Once allocated, buffers are reused without reallocation</li>
 *   <li>Thread-safe for single-writer usage (typical DSP pattern)</li>
 *   <li>Returns SampleBlock wrappers with mutable sample counts</li>
 * </ul>
 */
public class BufferPool {

    /** Memory arena for native allocations */
    private final Arena arena;

    /** Pre-allocated complex sample blocks */
    private final ComplexSampleBlock[] complexBlocks;

    /** Pre-allocated real sample blocks */
    private final RealSampleBlock[] realBlocks;

    /** Number of buffers in each pool */
    private final int poolSize;

    /** Minimum buffer size (samples) */
    private static final int MIN_BUFFER_SIZE = 1024;

    /** Default number of buffers per type */
    private static final int DEFAULT_POOL_SIZE = 16;

    /**
     * Create a buffer pool with the default number of buffers.
     *
     * @param arena the memory arena to use for allocations
     */
    public BufferPool(Arena arena) {
        this(arena, DEFAULT_POOL_SIZE);
    }

    /**
     * Create a buffer pool with a specified number of buffers.
     *
     * @param arena the memory arena to use for allocations
     * @param poolSize number of buffers in each pool (complex and real)
     */
    public BufferPool(Arena arena, int poolSize) {
        this.arena = arena;
        this.poolSize = poolSize;
        this.complexBlocks = new ComplexSampleBlock[poolSize];
        this.realBlocks = new RealSampleBlock[poolSize];
    }

    /**
     * Get or allocate a complex sample block.
     *
     * <p>The returned block's sample count is set to 0. The caller should
     * set the sample count after populating the buffer.
     *
     * @param index buffer index (0 to poolSize-1)
     * @param minCapacity minimum number of complex samples the buffer must hold
     * @return a ComplexSampleBlock with at least minCapacity capacity
     */
    public ComplexSampleBlock getComplexBlock(int index, int minCapacity) {
        if (index < 0 || index >= poolSize) {
            throw new IndexOutOfBoundsException("Buffer index " + index + " out of range [0, " + poolSize + ")");
        }

        int requiredSize = roundUpToPowerOf2(Math.max(minCapacity, MIN_BUFFER_SIZE));
        ComplexSampleBlock block = complexBlocks[index];

        if (block == null || block.capacity() < requiredSize) {
            MemorySegment storage = arena.allocate((long) requiredSize * ComplexSampleBlock.BYTES_PER_SAMPLE);
            block = new ComplexSampleBlock(storage, 0);
            complexBlocks[index] = block;
        } else {
            block.setSampleCount(0);
        }

        return block;
    }

    /**
     * Get or allocate a real sample block.
     *
     * <p>The returned block's sample count is set to 0. The caller should
     * set the sample count after populating the buffer.
     *
     * @param index buffer index (0 to poolSize-1)
     * @param minCapacity minimum number of real samples the buffer must hold
     * @return a RealSampleBlock with at least minCapacity capacity
     */
    public RealSampleBlock getRealBlock(int index, int minCapacity) {
        if (index < 0 || index >= poolSize) {
            throw new IndexOutOfBoundsException("Buffer index " + index + " out of range [0, " + poolSize + ")");
        }

        int requiredSize = roundUpToPowerOf2(Math.max(minCapacity, MIN_BUFFER_SIZE));
        RealSampleBlock block = realBlocks[index];

        if (block == null || block.capacity() < requiredSize) {
            MemorySegment storage = arena.allocate((long) requiredSize * RealSampleBlock.BYTES_PER_SAMPLE);
            block = new RealSampleBlock(storage, 0);
            realBlocks[index] = block;
        } else {
            block.setSampleCount(0);
        }

        return block;
    }

    /**
     * Get or allocate a complex sample buffer (interleaved I/Q floats).
     *
     * @param index buffer index (0 to poolSize-1)
     * @param minSamples minimum number of complex samples needed
     * @return a MemorySegment capable of holding at least minSamples complex samples
     * @deprecated Use {@link #getComplexBlock(int, int)} instead
     */
    @Deprecated
    public MemorySegment getComplexBuffer(int index, int minSamples) {
        return getComplexBlock(index, minSamples).storage();
    }

    /**
     * Get or allocate a real sample buffer (floats).
     *
     * @param index buffer index (0 to poolSize-1)
     * @param minSamples minimum number of real samples needed
     * @return a MemorySegment capable of holding at least minSamples real samples
     * @deprecated Use {@link #getRealBlock(int, int)} instead
     */
    @Deprecated
    public MemorySegment getRealBuffer(int index, int minSamples) {
        return getRealBlock(index, minSamples).storage();
    }

    /**
     * Get the current capacity of a complex buffer.
     *
     * @param index buffer index
     * @return capacity in complex samples, or 0 if not allocated
     */
    public int getComplexBufferCapacity(int index) {
        if (index < 0 || index >= poolSize || complexBlocks[index] == null) {
            return 0;
        }
        return complexBlocks[index].capacity();
    }

    /**
     * Get the current capacity of a real buffer.
     *
     * @param index buffer index
     * @return capacity in real samples, or 0 if not allocated
     */
    public int getRealBufferCapacity(int index) {
        if (index < 0 || index >= poolSize || realBlocks[index] == null) {
            return 0;
        }
        return realBlocks[index].capacity();
    }

    /**
     * Copy data from a MemorySegment to a float array efficiently.
     * Uses bulk operations when possible.
     *
     * @param src source memory segment
     * @param dst destination float array
     * @param count number of floats to copy
     */
    public static void copyToFloatArray(MemorySegment src, float[] dst, int count) {
        MemorySegment.copy(src, ValueLayout.JAVA_FLOAT, 0, dst, 0, count);
    }

    /**
     * Copy data from a float array to a MemorySegment efficiently.
     * Uses bulk operations when possible.
     *
     * @param src source float array
     * @param dst destination memory segment
     * @param count number of floats to copy
     */
    public static void copyFromFloatArray(float[] src, MemorySegment dst, int count) {
        MemorySegment.copy(src, 0, dst, ValueLayout.JAVA_FLOAT, 0, count);
    }

    /**
     * Round up to the next power of 2.
     */
    private static int roundUpToPowerOf2(int n) {
        if (n <= 0) return 1;
        n--;
        n |= n >> 1;
        n |= n >> 2;
        n |= n >> 4;
        n |= n >> 8;
        n |= n >> 16;
        return n + 1;
    }

    /**
     * Get the pool size.
     */
    public int getPoolSize() {
        return poolSize;
    }
}

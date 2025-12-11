package eu.lixko.jarband.dsp;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A pool of pre-allocated native memory buffers for DSP processing.
 *
 * This class provides zero-allocation buffer management for hot paths in DSP code.
 * Buffers grow dynamically (power of 2) but are reused across calls.
 *
 * Design principles:
 * - Buffers are allocated lazily on first use
 * - Buffer sizes grow to accommodate larger inputs (power of 2 growth)
 * - Once allocated, buffers are reused without reallocation
 * - Thread-safe for single-writer usage (typical DSP pattern)
 */
public class BufferPool {

    /** Memory arena for native allocations */
    private final Arena arena;

    /** Pre-allocated complex sample buffers (interleaved I/Q floats) */
    private final MemorySegment[] complexBuffers;
    private final int[] complexBufferSizes;

    /** Pre-allocated real sample buffers (float) */
    private final MemorySegment[] realBuffers;
    private final int[] realBufferSizes;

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
        this.complexBuffers = new MemorySegment[poolSize];
        this.complexBufferSizes = new int[poolSize];
        this.realBuffers = new MemorySegment[poolSize];
        this.realBufferSizes = new int[poolSize];
    }

    /**
     * Get or allocate a complex sample buffer (interleaved I/Q floats).
     *
     * @param index buffer index (0 to poolSize-1)
     * @param minSamples minimum number of complex samples needed
     * @return a MemorySegment capable of holding at least minSamples complex samples
     */
    public MemorySegment getComplexBuffer(int index, int minSamples) {
        if (index < 0 || index >= poolSize) {
            throw new IndexOutOfBoundsException("Buffer index " + index + " out of range [0, " + poolSize + ")");
        }

        int requiredSize = roundUpToPowerOf2(Math.max(minSamples, MIN_BUFFER_SIZE));

        if (complexBuffers[index] == null || complexBufferSizes[index] < requiredSize) {
            complexBuffers[index] = arena.allocate((long) requiredSize * Float.BYTES * 2);
            complexBufferSizes[index] = requiredSize;
        }

        return complexBuffers[index];
    }

    /**
     * Get or allocate a real sample buffer (floats).
     *
     * @param index buffer index (0 to poolSize-1)
     * @param minSamples minimum number of real samples needed
     * @return a MemorySegment capable of holding at least minSamples real samples
     */
    public MemorySegment getRealBuffer(int index, int minSamples) {
        if (index < 0 || index >= poolSize) {
            throw new IndexOutOfBoundsException("Buffer index " + index + " out of range [0, " + poolSize + ")");
        }

        int requiredSize = roundUpToPowerOf2(Math.max(minSamples, MIN_BUFFER_SIZE));

        if (realBuffers[index] == null || realBufferSizes[index] < requiredSize) {
            realBuffers[index] = arena.allocate((long) requiredSize * Float.BYTES);
            realBufferSizes[index] = requiredSize;
        }

        return realBuffers[index];
    }

    /**
     * Get the current capacity of a complex buffer.
     *
     * @param index buffer index
     * @return capacity in complex samples, or 0 if not allocated
     */
    public int getComplexBufferCapacity(int index) {
        if (index < 0 || index >= poolSize) {
            return 0;
        }
        return complexBufferSizes[index];
    }

    /**
     * Get the current capacity of a real buffer.
     *
     * @param index buffer index
     * @return capacity in real samples, or 0 if not allocated
     */
    public int getRealBufferCapacity(int index) {
        if (index < 0 || index >= poolSize) {
            return 0;
        }
        return realBufferSizes[index];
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

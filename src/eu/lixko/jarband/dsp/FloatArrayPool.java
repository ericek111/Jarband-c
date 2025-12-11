package eu.lixko.jarband.dsp;

/**
 * A pool of pre-allocated float arrays for DSP output buffers.
 *
 * This class provides zero-allocation float array management for hot paths.
 * Arrays grow dynamically (power of 2) but are reused across calls.
 *
 * Usage pattern:
 * - Call getArray(minSize) to get a reusable array
 * - The returned array may be larger than requested
 * - Use the returned ArraySlice which contains the array and the actual valid length
 * - The array is automatically reused on the next getArray() call
 *
 * Thread safety: NOT thread-safe. Use one pool per processing thread.
 */
public class FloatArrayPool {

    /** Pre-allocated arrays */
    private final float[][] arrays;
    private final int[] arrayCapacities;

    /** Pool size */
    private final int poolSize;

    /** Minimum array size */
    private static final int MIN_ARRAY_SIZE = 256;

    /** Default pool size */
    private static final int DEFAULT_POOL_SIZE = 8;

    /**
     * Create a float array pool with default size.
     */
    public FloatArrayPool() {
        this(DEFAULT_POOL_SIZE);
    }

    /**
     * Create a float array pool.
     *
     * @param poolSize number of arrays in the pool
     */
    public FloatArrayPool(int poolSize) {
        this.poolSize = poolSize;
        this.arrays = new float[poolSize][];
        this.arrayCapacities = new int[poolSize];
    }

    /**
     * Get or allocate an array with at least the specified size.
     *
     * @param index array index (0 to poolSize-1)
     * @param minSize minimum number of elements needed
     * @return a float array with at least minSize elements
     */
    public float[] getArray(int index, int minSize) {
        if (index < 0 || index >= poolSize) {
            throw new IndexOutOfBoundsException("Array index " + index + " out of range [0, " + poolSize + ")");
        }

        int requiredSize = roundUpToPowerOf2(Math.max(minSize, MIN_ARRAY_SIZE));

        if (arrays[index] == null || arrayCapacities[index] < requiredSize) {
            arrays[index] = new float[requiredSize];
            arrayCapacities[index] = requiredSize;
        }

        return arrays[index];
    }

    /**
     * Get an array and clear it to zero.
     *
     * @param index array index
     * @param minSize minimum size needed
     * @param clearSize number of elements to clear (typically the actual used size)
     * @return a zeroed float array
     */
    public float[] getZeroedArray(int index, int minSize, int clearSize) {
        float[] arr = getArray(index, minSize);
        java.util.Arrays.fill(arr, 0, clearSize, 0.0f);
        return arr;
    }

    /**
     * Get the current capacity of an array.
     *
     * @param index array index
     * @return capacity, or 0 if not allocated
     */
    public int getCapacity(int index) {
        if (index < 0 || index >= poolSize) {
            return 0;
        }
        return arrayCapacities[index];
    }

    /**
     * Check if an array at the given index has been allocated.
     */
    public boolean isAllocated(int index) {
        return index >= 0 && index < poolSize && arrays[index] != null;
    }

    /**
     * Get the pool size.
     */
    public int getPoolSize() {
        return poolSize;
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
     * A slice of a float array with a defined valid length.
     * Used to return array data without allocating new arrays.
     */
    public static class ArraySlice {
        /** The backing array (may be larger than length) */
        public final float[] array;
        /** The valid length within the array */
        public final int length;

        public ArraySlice(float[] array, int length) {
            this.array = array;
            this.length = length;
        }
    }
}

package eu.lixko.jarband.capture;

import java.lang.foreign.MemorySegment;

public final class NativeSampleBlock {
    public static final NativeSampleBlock POISON =
            new NativeSampleBlock(MemorySegment.NULL, -1, -1, -1);

    private final MemorySegment samples;
    private final int sampleCount;
    private final long firstSampleIndex;
    private final long capturedNanos;
    private final NativeBlockPool pool;
    private int references;

    public NativeSampleBlock(MemorySegment samples, int sampleCount, long firstSampleIndex,
                             long capturedNanos) {
        this(samples, sampleCount, firstSampleIndex, capturedNanos, null);
    }

    NativeSampleBlock(MemorySegment samples, int sampleCount, long firstSampleIndex,
                      long capturedNanos, NativeBlockPool pool) {
        this.samples = samples;
        this.sampleCount = sampleCount;
        this.firstSampleIndex = firstSampleIndex;
        this.capturedNanos = capturedNanos;
        this.pool = pool;
        this.references = pool == null ? 0 : 1;
    }

    public MemorySegment samples() {
        return samples;
    }

    public int sampleCount() {
        return sampleCount;
    }

    public long firstSampleIndex() {
        return firstSampleIndex;
    }

    public long capturedNanos() {
        return capturedNanos;
    }

    public boolean isPoison() {
        return sampleCount < 0;
    }

    public int availableSampleCount() {
        if (isPoison()) {
            return sampleCount;
        }
        long completeComplexSamples = samples.byteSize() / (2L * Float.BYTES);
        return (int) Math.min(sampleCount, completeComplexSamples);
    }

    public synchronized NativeSampleBlock retain() {
        if (pool != null) {
            if (references <= 0) {
                throw new IllegalStateException("retaining an already released sample block");
            }
            references++;
        }
        return this;
    }

    public synchronized void release() {
        if (pool == null) {
            return;
        }
        if (references <= 0) {
            throw new IllegalStateException("sample block released too many times");
        }
        references--;
        if (references == 0) {
            pool.release(samples);
        }
    }
}

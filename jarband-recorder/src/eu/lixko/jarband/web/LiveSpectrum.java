package eu.lixko.jarband.web;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicInteger;

import eu.lixko.jarband.fft.FFT;
import eu.lixko.jarband.capture.NativeSampleBlock;
import io.undertow.websockets.core.WebSocketCallback;
import io.undertow.websockets.core.WebSocketChannel;
import io.undertow.websockets.core.WebSockets;

/**
 * The browser's waterfall for one SDR. It does the same FFT as the Swing debug waterfall, but
 * only while a browser is watching, on a thread of its own, and it sends each viewer only the
 * span it is looking at, cut down to the viewer's width and to one byte per bin.
 *
 * <p>A line is the average (or the peak) of a fixed number of FFTs, counted in samples rather
 * than in wall time, so every line has the same noise.
 */
public final class LiveSpectrum implements Runnable, AutoCloseable {
    public static final int LINE_MAGIC = 0x4a425350; // JBSP
    /** One byte per bin: 0 is {@link #DB_OFFSET}, each step is {@link #DB_STEP}. */
    public static final float DB_OFFSET = -160.0f;
    public static final float DB_STEP = 0.625f;
    public static final int MAX_BINS = 8192;
    private static final int HEADER_BYTES = 48;
    /** A viewer with this many lines still unsent skips lines until it catches up. */
    private static final int MAX_IN_FLIGHT = 4;
    private static final int QUEUE_CAPACITY = 4;

    private final int index;
    private final double centerHz;
    private final double sampleRateHz;
    private final int fftSize;
    private final int fftsPerLine;
    private final FFT fft;
    private final float[] shifted;
    private final float[] sum;
    private final float[] peak;
    private final ArrayBlockingQueue<NativeSampleBlock> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final CopyOnWriteArraySet<Viewer> viewers = new CopyOnWriteArraySet<>();
    private volatile boolean stopped;
    private volatile Throwable failure;
    private long droppedBlocks;

    /** Builds the FFT plan here, on the caller's thread, because FFTW's planner is not thread-safe. */
    public LiveSpectrum(int index, double centerHz, double sampleRateHz, int fftSize, int linesPerSecond) {
        if (Integer.bitCount(fftSize) != 1) {
            throw new IllegalArgumentException("web.spectrum_fft_size must be a power of two");
        }
        this.index = index;
        this.centerHz = centerHz;
        this.sampleRateHz = sampleRateHz;
        this.fftSize = fftSize;
        this.fftsPerLine = Math.max(1,
                (int) Math.round(sampleRateHz / fftSize / Math.max(1, linesPerSecond)));
        this.fft = new FFT(fftSize);
        this.shifted = new float[fftSize];
        this.sum = new float[fftSize];
        this.peak = new float[fftSize];
    }

    public int index() {
        return index;
    }

    public double centerHz() {
        return centerHz;
    }

    public double sampleRateHz() {
        return sampleRateHz;
    }

    public int fftSize() {
        return fftSize;
    }

    public double linesPerSecond() {
        return sampleRateHz / fftSize / fftsPerLine;
    }

    /** Cheap enough to ask for every block: the channelizer only hands blocks over when true. */
    public boolean wanted() {
        return !viewers.isEmpty() && !stopped;
    }

    public void submit(NativeSampleBlock block) {
        if (stopped || failure != null || !queue.offer(block)) {
            // The worker notices the gap from the sample index and starts the FFT over.
            droppedBlocks++;
            block.release();
        }
    }

    public Viewer addViewer(WebSocketChannel channel) {
        Viewer viewer = new Viewer(channel);
        viewers.add(viewer);
        return viewer;
    }

    public void removeViewer(Viewer viewer) {
        viewers.remove(viewer);
    }

    public void stop() {
        stopped = true;
        while (!queue.offer(NativeSampleBlock.POISON)) {
            NativeSampleBlock stale = queue.poll();
            if (stale != null) {
                stale.release();
            }
        }
    }

    public void throwIfFailed() {
        if (failure != null) {
            throw new IllegalStateException("spectrum " + index + " thread failed", failure);
        }
    }

    /** Null when nothing worth printing happened. */
    public String statusAndReset() {
        long dropped = droppedBlocks;
        droppedBlocks = 0;
        if (dropped == 0) {
            return null;
        }
        return String.format(java.util.Locale.ROOT,
                "Spectrum %d: %,d viewers, dropped %,d blocks", index, viewers.size(), dropped);
    }

    @Override
    public void run() {
        int fill = 0;
        int ffts = 0;
        long expectedSample = -1;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                NativeSampleBlock block = queue.take();
                if (block.isPoison()) {
                    break;
                }
                try {
                    if (block.firstSampleIndex() != expectedSample) {
                        // Splicing two stretches of signal into one FFT puts a step in it, and the
                        // step shows up as broadband noise -- exactly what this view is for finding.
                        fill = 0;
                    }
                    int available = block.availableSampleCount();
                    expectedSample = block.firstSampleIndex() + available;
                    int consumed = 0;
                    while (consumed < available) {
                        int copied = Math.min(fftSize - fill, available - consumed);
                        MemorySegment.copy(block.samples(), (long) consumed * 2L * Float.BYTES,
                                fft.fft_in, (long) fill * 2L * Float.BYTES, (long) copied * 2L * Float.BYTES);
                        fill += copied;
                        consumed += copied;
                        if (fill == fftSize) {
                            fill = 0;
                            accumulate(ffts++ == 0);
                            if (ffts == fftsPerLine) {
                                emit(ffts);
                                ffts = 0;
                            }
                        }
                    }
                } finally {
                    block.release();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            failure = t;
        } finally {
            NativeSampleBlock stale;
            while ((stale = queue.poll()) != null) {
                if (!stale.isPoison()) {
                    stale.release();
                }
            }
        }
    }

    private void accumulate(boolean first) {
        fft.execute();
        // The FFT puts DC first; the view wants the lowest frequency first.
        int half = fftSize / 2;
        MemorySegment.copy(fft.fft_out, ValueLayout.JAVA_FLOAT, 0, shifted, half, half);
        MemorySegment.copy(fft.fft_out, ValueLayout.JAVA_FLOAT, (long) half * Float.BYTES, shifted, 0, half);
        if (first) {
            System.arraycopy(shifted, 0, sum, 0, fftSize);
            System.arraycopy(shifted, 0, peak, 0, fftSize);
            return;
        }
        for (int i = 0; i < fftSize; i++) {
            float value = shifted[i];
            sum[i] += value;
            if (value > peak[i]) {
                peak[i] = value;
            }
        }
    }

    private void emit(int ffts) {
        long unixMillis = System.currentTimeMillis();
        double binHz = sampleRateHz / fftSize;
        // Bin k is centred on lowHz + k * binHz.
        double lowHz = centerHz - sampleRateHz / 2.0;
        for (Viewer viewer : viewers) {
            if (!viewer.channel.isOpen() || viewer.inFlight.get() >= MAX_IN_FLIGHT) {
                continue;
            }
            View view = viewer.view;
            int first = (int) Math.floor((view.startHz - lowHz) / binHz + 0.5);
            int end = (int) Math.ceil((view.endHz - lowHz) / binHz + 0.5);
            first = Math.clamp(first, 0, fftSize - 1);
            end = Math.clamp(end, first + 1, fftSize);
            int span = end - first;
            int bins = Math.min(view.bins, span);
            float[] source = view.peak ? peak : sum;
            float scale = view.peak ? 1.0f : 1.0f / ffts;

            ByteBuffer buffer = ByteBuffer.allocate(HEADER_BYTES + bins).order(ByteOrder.LITTLE_ENDIAN);
            buffer.putInt(LINE_MAGIC);
            buffer.putShort((short) 1);
            buffer.putShort((short) index);
            buffer.putLong(unixMillis);
            buffer.putDouble(lowHz + (first - 0.5) * binHz);
            buffer.putDouble(lowHz + (end - 0.5) * binHz);
            buffer.putFloat(DB_OFFSET);
            buffer.putFloat(DB_STEP);
            buffer.putShort((short) bins);
            buffer.putShort((short) (view.peak ? 1 : 0));
            buffer.putInt(ffts);
            for (int j = 0; j < bins; j++) {
                int from = first + (int) ((long) j * span / bins);
                int to = Math.max(from + 1, first + (int) ((long) (j + 1) * span / bins));
                // The loudest FFT bin in each column, so that a narrow carrier is not averaged away.
                float max = source[from];
                for (int k = from + 1; k < to; k++) {
                    if (source[k] > max) {
                        max = source[k];
                    }
                }
                int level = Math.round((max * scale - DB_OFFSET) / DB_STEP);
                buffer.put((byte) Math.clamp(level, 0, 255));
            }
            buffer.flip();
            viewer.inFlight.incrementAndGet();
            WebSockets.sendBinary(buffer, viewer.channel, viewer.callback);
        }
    }

    @Override
    public void close() throws Exception {
        fft.close();
    }

    /** What one browser is looking at. */
    record View(double startHz, double endHz, int bins, boolean peak) {
    }

    public final class Viewer {
        private final WebSocketChannel channel;
        private final AtomicInteger inFlight = new AtomicInteger();
        private final WebSocketCallback<Void> callback = new WebSocketCallback<>() {
            @Override
            public void complete(WebSocketChannel channel, Void context) {
                inFlight.decrementAndGet();
            }

            @Override
            public void onError(WebSocketChannel channel, Void context, Throwable throwable) {
                inFlight.decrementAndGet();
            }
        };
        private volatile View view = new View(centerHz - sampleRateHz / 2.0, centerHz + sampleRateHz / 2.0,
                1024, false);

        private Viewer(WebSocketChannel channel) {
            this.channel = channel;
        }

        public void setView(double startHz, double endHz, int bins, boolean peak) {
            if (!Double.isFinite(startHz) || !Double.isFinite(endHz) || endHz <= startHz) {
                throw new IllegalArgumentException("bad span");
            }
            view = new View(startHz, endHz, Math.clamp(bins, 16, MAX_BINS), peak);
        }
    }
}

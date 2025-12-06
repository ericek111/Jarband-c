package eu.lixko.jarband.channelizer;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Worker pool for processing active VHF airband channels.
 * Manages a pool of threads that handle AM demodulation and Opus encoding
 * for channels with detected activity.
 *
 * Designed to handle sudden bursts of simultaneous transmissions efficiently.
 */
public class ChannelWorkerPool implements AutoCloseable {

    // Worker threads
    private final ExecutorService workerExecutor;
    private final int numWorkers;
    private final AtomicBoolean running = new AtomicBoolean(true);

    // Work queue
    private final BlockingQueue<ChannelWork> workQueue;
    private static final int MAX_QUEUE_SIZE = 1000;

    // Channel processors (one per active channel, reused)
    private final Map<Integer, ChannelProcessor> processors;
    private final Object processorsLock = new Object();

    // Configuration
    private final double channelSampleRate;
    private final int audioSampleRate;
    private final Path outputDirectory;
    private final int maxSamplesPerBlock;

    // Statistics
    private final AtomicLong totalTasksSubmitted = new AtomicLong(0);
    private final AtomicLong totalTasksCompleted = new AtomicLong(0);
    private final AtomicLong totalSamplesProcessed = new AtomicLong(0);
    private final AtomicInteger activeProcessors = new AtomicInteger(0);

    // Date formatter for output filenames
    private static final DateTimeFormatter FILE_DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    /**
     * Create a new channel worker pool.
     *
     * @param numWorkers          Number of worker threads
     * @param channelSampleRate   Sample rate of channelized output (Hz)
     * @param audioSampleRate     Target audio sample rate (typically 48000 Hz)
     * @param outputDirectory     Directory for output audio files
     * @param maxSamplesPerBlock  Maximum samples to process in one block
     */
    public ChannelWorkerPool(int numWorkers, double channelSampleRate, int audioSampleRate,
                             Path outputDirectory, int maxSamplesPerBlock) {
        this.numWorkers = numWorkers;
        this.channelSampleRate = channelSampleRate;
        this.audioSampleRate = audioSampleRate;
        this.outputDirectory = outputDirectory;
        this.maxSamplesPerBlock = maxSamplesPerBlock;

        this.workQueue = new LinkedBlockingQueue<>(MAX_QUEUE_SIZE);
        this.processors = new ConcurrentHashMap<>();

        // Create worker thread pool using virtual threads for efficiency
        this.workerExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("channel-worker-", 0).factory()
        );

        // Start worker threads
        for (int i = 0; i < numWorkers; i++) {
            workerExecutor.submit(this::workerLoop);
        }
    }

    /**
     * Submit a channel for processing.
     *
     * @param channel       The channel with activity
     * @param samples       Complex samples to process
     * @param numSamples    Number of samples
     * @param frequencyHz   Channel frequency (for filename)
     * @return true if submitted successfully, false if queue is full
     */
    public boolean submitWork(Channel channel, MemorySegment samples, int numSamples, double frequencyHz) {
        if (!running.get() || numSamples <= 0) {
            return false;
        }

        // Try to acquire the channel for processing
        if (!channel.tryAcquireForProcessing()) {
            // Channel is already being processed
            return false;
        }

        // Copy samples to a new buffer (so the original can be reused)
        Arena arena = Arena.ofShared();
        MemorySegment samplesCopy = arena.allocate((long) numSamples * 2 * Float.BYTES, 16);
        samplesCopy.copyFrom(samples.asSlice(0, (long) numSamples * 2 * Float.BYTES));

        ChannelWork work = new ChannelWork(
            channel,
            samplesCopy,
            numSamples,
            frequencyHz,
            arena,
            System.currentTimeMillis()
        );

        boolean submitted = workQueue.offer(work);
        if (submitted) {
            totalTasksSubmitted.incrementAndGet();
        } else {
            // Queue is full, release the channel
            channel.releaseFromProcessing();
            arena.close();
        }

        return submitted;
    }

    /**
     * Worker thread loop.
     */
    private void workerLoop() {
        while (running.get()) {
            try {
                ChannelWork work = workQueue.poll(100, TimeUnit.MILLISECONDS);
                if (work == null) {
                    continue;
                }

                processWork(work);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                System.err.println("Worker error: " + e.getMessage());
                e.printStackTrace();
            }
        }
    }

    /**
     * Process a work item.
     */
    private void processWork(ChannelWork work) {
        try {
            // Get or create processor for this channel
            ChannelProcessor processor = getOrCreateProcessor(work.channel.getChannelIndex(), work.frequencyHz);

            // Process the samples
            int packetsWritten = processor.processSamplesFast(work.samples, work.numSamples);

            totalSamplesProcessed.addAndGet(work.numSamples);
            totalTasksCompleted.incrementAndGet();

        } catch (Exception e) {
            System.err.println("Error processing channel " + work.channel.getChannelIndex() + ": " + e.getMessage());
            e.printStackTrace();
        } finally {
            // Release the channel
            work.channel.releaseFromProcessing();

            // Close the work's arena
            work.arena.close();
        }
    }

    /**
     * Get or create a processor for a channel.
     */
    private ChannelProcessor getOrCreateProcessor(int channelIndex, double frequencyHz) throws IOException {
        return processors.computeIfAbsent(channelIndex, idx -> {
            try {
                activeProcessors.incrementAndGet();
                Path outputPath = generateOutputPath(idx, frequencyHz);
                return new ChannelProcessor(channelSampleRate, audioSampleRate,
                                            outputPath, maxSamplesPerBlock);
            } catch (IOException e) {
                activeProcessors.decrementAndGet();
                throw new RuntimeException("Failed to create processor for channel " + idx, e);
            }
        });
    }

    /**
     * Generate an output file path for a channel.
     */
    private Path generateOutputPath(int channelIndex, double frequencyHz) {
        String timestamp = LocalDateTime.now().format(FILE_DATE_FORMAT);
        String freqStr = String.format("%.3f", frequencyHz / 1_000_000.0);
        String filename = String.format("ch%04d_%sMHz_%s.opus", channelIndex, freqStr, timestamp);
        return outputDirectory.resolve(filename);
    }

    /**
     * Close a processor for a channel that has become inactive.
     */
    public void closeProcessor(int channelIndex) {
        ChannelProcessor processor = processors.remove(channelIndex);
        if (processor != null) {
            try {
                processor.flush();
                processor.close();
                activeProcessors.decrementAndGet();
            } catch (Exception e) {
                System.err.println("Error closing processor for channel " + channelIndex + ": " + e.getMessage());
            }
        }
    }

    /**
     * Get the number of pending work items.
     */
    public int getPendingWorkCount() {
        return workQueue.size();
    }

    /**
     * Get the number of active processors.
     */
    public int getActiveProcessorCount() {
        return activeProcessors.get();
    }

    /**
     * Get statistics about the worker pool.
     */
    public WorkerPoolStats getStats() {
        return new WorkerPoolStats(
            numWorkers,
            activeProcessors.get(),
            workQueue.size(),
            totalTasksSubmitted.get(),
            totalTasksCompleted.get(),
            totalSamplesProcessed.get()
        );
    }

    /**
     * Shutdown the worker pool gracefully.
     */
    public void shutdown() {
        running.set(false);

        // Shutdown executor
        workerExecutor.shutdown();
        try {
            if (!workerExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                workerExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            workerExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }

        // Close all processors
        synchronized (processorsLock) {
            for (ChannelProcessor processor : processors.values()) {
                try {
                    processor.flush();
                    processor.close();
                } catch (Exception e) {
                    System.err.println("Error closing processor: " + e.getMessage());
                }
            }
            processors.clear();
        }
    }

    @Override
    public void close() {
        shutdown();
    }

    /**
     * Work item for the queue.
     */
    private record ChannelWork(
        Channel channel,
        MemorySegment samples,
        int numSamples,
        double frequencyHz,
        Arena arena,
        long submittedTime
    ) {}

    /**
     * Worker pool statistics.
     */
    public record WorkerPoolStats(
        int numWorkers,
        int activeProcessors,
        int pendingWork,
        long totalTasksSubmitted,
        long totalTasksCompleted,
        long totalSamplesProcessed
    ) {}
}

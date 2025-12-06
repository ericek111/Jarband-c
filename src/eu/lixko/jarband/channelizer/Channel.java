package eu.lixko.jarband.channelizer;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Represents a single VHF airband channel with its associated state and sample buffer.
 * Each channel is 8.33 kHz wide and maintains a ring buffer for storing complex samples.
 * The buffer holds approximately 3 seconds of data to handle intermittent transmissions.
 */
public class Channel implements AutoCloseable {

    // Channel identification
    private final int channelIndex;
    private final double centerFrequencyHz;
    private final double channelWidthHz;

    // Ring buffer for complex samples (interleaved real/imag floats)
    private final MemorySegment ringBuffer;
    private final int bufferCapacitySamples;
    private int writePosition;
    private int samplesInBuffer;
    private final ReentrantLock bufferLock = new ReentrantLock();

    // Activity detection state
    private volatile float currentPowerDb;
    private volatile float peakPowerDb;
    private volatile long lastActivityTimestamp;
    private volatile long activityStartTimestamp;
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicBoolean beingProcessed = new AtomicBoolean(false);

    // Power measurement for activity detection
    private volatile float recentPowerSum;
    private volatile int recentPowerCount;
    private volatile float averagePowerDb;

    // Processing state
    private final AtomicLong totalSamplesReceived = new AtomicLong(0);
    private volatile boolean squelchOpen = false;
    private volatile int squelchHoldoffSamples = 0;

    // Arena for memory management
    private final Arena arena;

    // Configuration
    private static final int SQUELCH_HOLDOFF_MS = 500; // Hold squelch open for 500ms after signal drops

    /**
     * Create a new channel.
     *
     * @param channelIndex     The index of this channel in the channelizer
     * @param centerFrequencyHz The center frequency of this channel in Hz
     * @param channelWidthHz   The RF width of the channel (8.33 kHz for VHF airband)
     * @param channelSampleRate The sample rate of the channelized output
     * @param bufferDurationSec Duration of the ring buffer in seconds (e.g., 3 seconds)
     */
    public Channel(int channelIndex, double centerFrequencyHz, double channelWidthHz,
                   double channelSampleRate, double bufferDurationSec) {
        this.channelIndex = channelIndex;
        this.centerFrequencyHz = centerFrequencyHz;
        this.channelWidthHz = channelWidthHz;

        // Calculate buffer size for the specified duration
        // Complex samples = 2 floats per sample (I/Q)
        this.bufferCapacitySamples = (int) (channelSampleRate * bufferDurationSec);
        int bufferSizeBytes = bufferCapacitySamples * 2 * Float.BYTES;

        // Allocate ring buffer
        this.arena = Arena.ofShared();
        this.ringBuffer = arena.allocate(bufferSizeBytes, 16); // 16-byte aligned for SIMD

        this.writePosition = 0;
        this.samplesInBuffer = 0;
        this.currentPowerDb = -160.0f;
        this.peakPowerDb = -160.0f;
        this.averagePowerDb = -160.0f;
        this.lastActivityTimestamp = 0;
        this.activityStartTimestamp = 0;
    }

    /**
     * Write complex samples to the ring buffer.
     * Samples are expected as interleaved I/Q float pairs.
     *
     * @param samples Memory segment containing complex samples
     * @param numSamples Number of complex samples to write
     */
    public void writeSamples(MemorySegment samples, int numSamples) {
        bufferLock.lock();
        try {
            int samplesToWrite = Math.min(numSamples, bufferCapacitySamples);

            for (int i = 0; i < samplesToWrite; i++) {
                int bufferIdx = (writePosition + i) % bufferCapacitySamples;
                long srcOffset = (long) i * 2 * Float.BYTES;
                long dstOffset = (long) bufferIdx * 2 * Float.BYTES;

                // Copy I and Q components
                float real = samples.get(ValueLayout.JAVA_FLOAT, srcOffset);
                float imag = samples.get(ValueLayout.JAVA_FLOAT, srcOffset + Float.BYTES);
                ringBuffer.set(ValueLayout.JAVA_FLOAT, dstOffset, real);
                ringBuffer.set(ValueLayout.JAVA_FLOAT, dstOffset + Float.BYTES, imag);
            }

            writePosition = (writePosition + samplesToWrite) % bufferCapacitySamples;
            samplesInBuffer = Math.min(samplesInBuffer + samplesToWrite, bufferCapacitySamples);
            totalSamplesReceived.addAndGet(samplesToWrite);
        } finally {
            bufferLock.unlock();
        }
    }

    /**
     * Read samples from the ring buffer, starting from the oldest.
     * Returns the actual number of samples read.
     *
     * @param output Destination memory segment for samples
     * @param maxSamples Maximum number of samples to read
     * @return Actual number of samples read
     */
    public int readSamples(MemorySegment output, int maxSamples) {
        bufferLock.lock();
        try {
            int samplesToRead = Math.min(maxSamples, samplesInBuffer);
            if (samplesToRead == 0) {
                return 0;
            }

            // Calculate read position (oldest data)
            int readPosition = (writePosition - samplesInBuffer + bufferCapacitySamples) % bufferCapacitySamples;

            for (int i = 0; i < samplesToRead; i++) {
                int bufferIdx = (readPosition + i) % bufferCapacitySamples;
                long srcOffset = (long) bufferIdx * 2 * Float.BYTES;
                long dstOffset = (long) i * 2 * Float.BYTES;

                float real = ringBuffer.get(ValueLayout.JAVA_FLOAT, srcOffset);
                float imag = ringBuffer.get(ValueLayout.JAVA_FLOAT, srcOffset + Float.BYTES);
                output.set(ValueLayout.JAVA_FLOAT, dstOffset, real);
                output.set(ValueLayout.JAVA_FLOAT, dstOffset + Float.BYTES, imag);
            }

            return samplesToRead;
        } finally {
            bufferLock.unlock();
        }
    }

    /**
     * Read all samples from the buffer and clear it.
     * Used when processing an active transmission.
     *
     * @param output Destination memory segment
     * @return Number of samples read
     */
    public int drainSamples(MemorySegment output) {
        bufferLock.lock();
        try {
            int samplesToRead = samplesInBuffer;
            if (samplesToRead == 0) {
                return 0;
            }

            int readPosition = (writePosition - samplesInBuffer + bufferCapacitySamples) % bufferCapacitySamples;

            for (int i = 0; i < samplesToRead; i++) {
                int bufferIdx = (readPosition + i) % bufferCapacitySamples;
                long srcOffset = (long) bufferIdx * 2 * Float.BYTES;
                long dstOffset = (long) i * 2 * Float.BYTES;

                float real = ringBuffer.get(ValueLayout.JAVA_FLOAT, srcOffset);
                float imag = ringBuffer.get(ValueLayout.JAVA_FLOAT, srcOffset + Float.BYTES);
                output.set(ValueLayout.JAVA_FLOAT, dstOffset, real);
                output.set(ValueLayout.JAVA_FLOAT, dstOffset + Float.BYTES, imag);
            }

            samplesInBuffer = 0;
            return samplesToRead;
        } finally {
            bufferLock.unlock();
        }
    }

    /**
     * Update the power measurement for this channel.
     *
     * @param powerDb Measured power in dB
     */
    public void updatePower(float powerDb) {
        this.currentPowerDb = powerDb;
        if (powerDb > this.peakPowerDb) {
            this.peakPowerDb = powerDb;
        }

        // Update running average
        recentPowerSum += powerDb;
        recentPowerCount++;

        // Update average periodically
        if (recentPowerCount >= 10) {
            averagePowerDb = recentPowerSum / recentPowerCount;
            recentPowerSum = 0;
            recentPowerCount = 0;
        }
    }

    /**
     * Mark the channel as active (transmission detected).
     */
    public void setActive(boolean active) {
        boolean wasActive = this.active.getAndSet(active);
        long now = System.currentTimeMillis();

        if (active && !wasActive) {
            // Transmission just started
            activityStartTimestamp = now;
            squelchOpen = true;
        }

        if (active) {
            lastActivityTimestamp = now;
        }
    }

    /**
     * Check if the channel is currently active.
     */
    public boolean isActive() {
        return active.get();
    }

    /**
     * Check if squelch is open (including holdoff period).
     */
    public boolean isSquelchOpen() {
        if (active.get()) {
            return true;
        }

        // Check holdoff period
        long timeSinceActivity = System.currentTimeMillis() - lastActivityTimestamp;
        return timeSinceActivity < SQUELCH_HOLDOFF_MS;
    }

    /**
     * Try to acquire this channel for processing.
     * Returns true if successfully acquired, false if already being processed.
     */
    public boolean tryAcquireForProcessing() {
        return beingProcessed.compareAndSet(false, true);
    }

    /**
     * Release this channel after processing.
     */
    public void releaseFromProcessing() {
        beingProcessed.set(false);
    }

    /**
     * Check if this channel is currently being processed.
     */
    public boolean isBeingProcessed() {
        return beingProcessed.get();
    }

    /**
     * Reset peak power measurement.
     */
    public void resetPeakPower() {
        this.peakPowerDb = this.currentPowerDb;
    }

    /**
     * Clear the sample buffer.
     */
    public void clearBuffer() {
        bufferLock.lock();
        try {
            writePosition = 0;
            samplesInBuffer = 0;
        } finally {
            bufferLock.unlock();
        }
    }

    // Getters

    public int getChannelIndex() {
        return channelIndex;
    }

    public double getCenterFrequencyHz() {
        return centerFrequencyHz;
    }

    public double getChannelWidthHz() {
        return channelWidthHz;
    }

    public float getCurrentPowerDb() {
        return currentPowerDb;
    }

    public float getPeakPowerDb() {
        return peakPowerDb;
    }

    public float getAveragePowerDb() {
        return averagePowerDb;
    }

    public long getLastActivityTimestamp() {
        return lastActivityTimestamp;
    }

    public long getActivityStartTimestamp() {
        return activityStartTimestamp;
    }

    public long getTotalSamplesReceived() {
        return totalSamplesReceived.get();
    }

    public int getSamplesInBuffer() {
        bufferLock.lock();
        try {
            return samplesInBuffer;
        } finally {
            bufferLock.unlock();
        }
    }

    public int getBufferCapacitySamples() {
        return bufferCapacitySamples;
    }

    public MemorySegment getRingBuffer() {
        return ringBuffer;
    }

    /**
     * Get the duration of data currently in the buffer in seconds.
     *
     * @param sampleRate The sample rate of the channel
     * @return Duration in seconds
     */
    public double getBufferDurationSeconds(double sampleRate) {
        return (double) getSamplesInBuffer() / sampleRate;
    }

    @Override
    public void close() {
        arena.close();
    }

    @Override
    public String toString() {
        return String.format("Channel[%d, %.3f MHz, %.1f dB, %s]",
            channelIndex,
            centerFrequencyHz / 1_000_000.0,
            currentPowerDb,
            active.get() ? "ACTIVE" : "idle");
    }
}

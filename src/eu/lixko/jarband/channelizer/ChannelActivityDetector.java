package eu.lixko.jarband.channelizer;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

import eu.lixko.jarband.fft.Volk;

/**
 * Detects activity in VHF airband channels by comparing channel power to the noise floor.
 * Uses statistical analysis to determine the noise floor and identify active transmissions.
 *
 * The detector is designed to be efficient for many thousands of channels by:
 * - Only performing full analysis periodically
 * - Using SIMD-accelerated operations where possible
 * - Maintaining a running estimate of the noise floor
 */
public class ChannelActivityDetector {

    // Noise floor estimation
    private float noiseFloorDb;
    private float noiseFloorStdDev;
    private final float[] noiseFloorHistory;
    private int noiseFloorHistoryIndex;

    // Detection thresholds
    private float squelchThresholdDb;
    private final float squelchHysteresisDb;

    // Configuration
    private final int numChannels;
    private final int analysisIntervalMs;
    private long lastAnalysisTime;

    // Channel power tracking
    private final float[] channelPowers;
    private final float[] channelPeaks;
    private final boolean[] channelActive;
    private final long[] channelLastActiveTime;

    // For calculating median (noise floor estimation)
    private final float[] sortBuffer;

    // VOLK buffers
    private final MemorySegment powerBuffer;
    private final MemorySegment meanPtr;
    private final MemorySegment stddevPtr;
    private final Arena arena;

    // Squelch holdoff - keep active for a while after signal drops
    private static final long SQUELCH_HOLDOFF_MS = 500;

    // Default thresholds
    private static final float DEFAULT_SQUELCH_DB = 6.0f;  // 6 dB above noise floor
    private static final float DEFAULT_HYSTERESIS_DB = 3.0f;  // 3 dB hysteresis

    /**
     * Create a new activity detector.
     *
     * @param numChannels        Number of channels to monitor
     * @param analysisIntervalMs How often to perform full noise floor analysis (ms)
     */
    public ChannelActivityDetector(int numChannels, int analysisIntervalMs) {
        this.numChannels = numChannels;
        this.analysisIntervalMs = analysisIntervalMs;
        this.noiseFloorDb = -120.0f;  // Initial estimate
        this.noiseFloorStdDev = 3.0f;
        this.squelchThresholdDb = DEFAULT_SQUELCH_DB;
        this.squelchHysteresisDb = DEFAULT_HYSTERESIS_DB;

        // History for noise floor tracking
        this.noiseFloorHistory = new float[64];
        Arrays.fill(noiseFloorHistory, -120.0f);
        this.noiseFloorHistoryIndex = 0;

        // Per-channel state
        this.channelPowers = new float[numChannels];
        this.channelPeaks = new float[numChannels];
        this.channelActive = new boolean[numChannels];
        this.channelLastActiveTime = new long[numChannels];
        Arrays.fill(channelPowers, -160.0f);
        Arrays.fill(channelPeaks, -160.0f);

        // Sorting buffer for median calculation
        this.sortBuffer = new float[numChannels];

        // VOLK buffers
        this.arena = Arena.ofShared();
        this.powerBuffer = arena.allocate((long) numChannels * Float.BYTES, 16);
        this.meanPtr = arena.allocate(Float.BYTES);
        this.stddevPtr = arena.allocate(Float.BYTES);

        this.lastAnalysisTime = 0;
    }

    /**
     * Update the power measurement for a single channel.
     *
     * @param channelIndex Index of the channel
     * @param powerDb      Measured power in dB
     */
    public void updateChannelPower(int channelIndex, float powerDb) {
        if (channelIndex < 0 || channelIndex >= numChannels) {
            return;
        }

        channelPowers[channelIndex] = powerDb;
        if (powerDb > channelPeaks[channelIndex]) {
            channelPeaks[channelIndex] = powerDb;
        }
    }

    /**
     * Update power measurements for all channels at once.
     * Uses SIMD-accelerated operations.
     *
     * @param powers Memory segment containing power values for all channels
     */
    public void updateAllChannelPowers(MemorySegment powers) {
        // Copy to local array and VOLK buffer
        for (int i = 0; i < numChannels; i++) {
            float power = powers.get(ValueLayout.JAVA_FLOAT, (long) i * Float.BYTES);
            channelPowers[i] = power;
            powerBuffer.set(ValueLayout.JAVA_FLOAT, (long) i * Float.BYTES, power);

            if (power > channelPeaks[i]) {
                channelPeaks[i] = power;
            }
        }
    }

    /**
     * Perform activity detection for all channels.
     * This should be called periodically (e.g., every 10-50ms).
     *
     * @return Array of channel indices that became active
     */
    public int[] detectActivity() {
        long now = System.currentTimeMillis();

        // Perform full noise floor analysis periodically
        if (now - lastAnalysisTime >= analysisIntervalMs) {
            analyzeNoiseFloor();
            lastAnalysisTime = now;
        }

        // Calculate activity threshold
        float activationThreshold = noiseFloorDb + squelchThresholdDb;
        float deactivationThreshold = noiseFloorDb + squelchThresholdDb - squelchHysteresisDb;

        // Detect activity changes
        int newActiveCount = 0;
        int[] newActive = new int[numChannels];

        for (int i = 0; i < numChannels; i++) {
            boolean wasActive = channelActive[i];
            float power = channelPowers[i];

            if (wasActive) {
                // Currently active - check if should deactivate
                if (power < deactivationThreshold) {
                    // Below threshold, but check holdoff
                    if (now - channelLastActiveTime[i] > SQUELCH_HOLDOFF_MS) {
                        channelActive[i] = false;
                    }
                } else {
                    // Still above threshold
                    channelLastActiveTime[i] = now;
                }
            } else {
                // Currently inactive - check if should activate
                if (power >= activationThreshold) {
                    channelActive[i] = true;
                    channelLastActiveTime[i] = now;
                    newActive[newActiveCount++] = i;
                }
            }
        }

        // Return only the new activations
        return Arrays.copyOf(newActive, newActiveCount);
    }

    /**
     * Analyze the noise floor using statistical methods.
     * Uses the median of channel powers as a robust noise floor estimate.
     */
    private void analyzeNoiseFloor() {
        // Copy powers to sort buffer
        System.arraycopy(channelPowers, 0, sortBuffer, 0, numChannels);

        // Sort to find median (robust against outliers/active channels)
        Arrays.sort(sortBuffer);

        // Use lower percentile for noise floor (e.g., 25th percentile)
        // This assumes most channels are inactive most of the time
        int percentileIndex = numChannels / 4;
        float medianPower = sortBuffer[percentileIndex];

        // Calculate standard deviation of lower half (noise region)
        float sum = 0;
        float sumSq = 0;
        int count = Math.max(1, numChannels / 2);
        for (int i = 0; i < count; i++) {
            sum += sortBuffer[i];
            sumSq += sortBuffer[i] * sortBuffer[i];
        }
        float mean = sum / count;
        float variance = (sumSq / count) - (mean * mean);
        float stddev = (float) Math.sqrt(Math.max(0, variance));

        // Smooth the noise floor estimate
        noiseFloorHistory[noiseFloorHistoryIndex] = medianPower;
        noiseFloorHistoryIndex = (noiseFloorHistoryIndex + 1) % noiseFloorHistory.length;

        float smoothedNoise = 0;
        for (float nf : noiseFloorHistory) {
            smoothedNoise += nf;
        }
        smoothedNoise /= noiseFloorHistory.length;

        this.noiseFloorDb = smoothedNoise;
        this.noiseFloorStdDev = stddev;
    }

    /**
     * Check if a specific channel is currently active.
     *
     * @param channelIndex Index of the channel
     * @return true if the channel is active
     */
    public boolean isChannelActive(int channelIndex) {
        if (channelIndex < 0 || channelIndex >= numChannels) {
            return false;
        }
        return channelActive[channelIndex];
    }

    /**
     * Get all currently active channel indices.
     *
     * @return Array of active channel indices
     */
    public int[] getActiveChannels() {
        int count = 0;
        int[] active = new int[numChannels];

        for (int i = 0; i < numChannels; i++) {
            if (channelActive[i]) {
                active[count++] = i;
            }
        }

        return Arrays.copyOf(active, count);
    }

    /**
     * Get the number of currently active channels.
     */
    public int getActiveChannelCount() {
        int count = 0;
        for (boolean active : channelActive) {
            if (active) count++;
        }
        return count;
    }

    /**
     * Set the squelch threshold above noise floor.
     *
     * @param thresholdDb Threshold in dB above noise floor
     */
    public void setSquelchThreshold(float thresholdDb) {
        this.squelchThresholdDb = thresholdDb;
    }

    /**
     * Get the current noise floor estimate.
     *
     * @return Noise floor in dB
     */
    public float getNoiseFloorDb() {
        return noiseFloorDb;
    }

    /**
     * Get the noise floor standard deviation.
     *
     * @return Standard deviation in dB
     */
    public float getNoiseFloorStdDev() {
        return noiseFloorStdDev;
    }

    /**
     * Get the power of a specific channel.
     *
     * @param channelIndex Index of the channel
     * @return Power in dB
     */
    public float getChannelPower(int channelIndex) {
        if (channelIndex < 0 || channelIndex >= numChannels) {
            return -160.0f;
        }
        return channelPowers[channelIndex];
    }

    /**
     * Get the peak power of a specific channel.
     *
     * @param channelIndex Index of the channel
     * @return Peak power in dB
     */
    public float getChannelPeakPower(int channelIndex) {
        if (channelIndex < 0 || channelIndex >= numChannels) {
            return -160.0f;
        }
        return channelPeaks[channelIndex];
    }

    /**
     * Reset peak power for a channel.
     */
    public void resetChannelPeak(int channelIndex) {
        if (channelIndex >= 0 && channelIndex < numChannels) {
            channelPeaks[channelIndex] = channelPowers[channelIndex];
        }
    }

    /**
     * Reset all peak powers.
     */
    public void resetAllPeaks() {
        System.arraycopy(channelPowers, 0, channelPeaks, 0, numChannels);
    }

    /**
     * Force a channel to be active (e.g., for manual override).
     */
    public void forceChannelActive(int channelIndex, boolean active) {
        if (channelIndex >= 0 && channelIndex < numChannels) {
            channelActive[channelIndex] = active;
            if (active) {
                channelLastActiveTime[channelIndex] = System.currentTimeMillis();
            }
        }
    }

    /**
     * Get statistics about the detector state.
     */
    public DetectorStats getStats() {
        return new DetectorStats(
            noiseFloorDb,
            noiseFloorStdDev,
            squelchThresholdDb,
            getActiveChannelCount(),
            numChannels
        );
    }

    /**
     * Close and release resources.
     */
    public void close() {
        arena.close();
    }

    /**
     * Detector statistics record.
     */
    public record DetectorStats(
        float noiseFloorDb,
        float noiseFloorStdDev,
        float squelchThresholdDb,
        int activeChannels,
        int totalChannels
    ) {}
}

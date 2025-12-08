package eu.lixko.jarband.channelizer;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import eu.lixko.jarband.fft.LiquidDsp;
import eu.lixko.jarband.fft.Volk;

/**
 * FFT-based channelizer for VHF airband.
 *
 * Uses a polyphase filterbank channelizer (LiquidDSP's firpfbch2) to efficiently
 * split a wideband input into many narrowband channels (8.33 kHz each for airband).
 *
 * The channelizer:
 * - Splits incoming samples into N channels using a polyphase filterbank
 * - Monitors each channel for activity (transmissions)
 * - When activity is detected, buffers samples and submits to worker pool
 * - Workers perform AM demodulation and Opus encoding
 *
 * Example usage:
 * <pre>
 * FFTChannelizer channelizer = new FFTChannelizer(
 *     10_000_000.0,    // 10 MHz input sample rate
 *     118_000_000.0,   // Center frequency (118 MHz)
 *     8_333.0,         // 8.33 kHz channel width
 *     Path.of("output"),
 *     8                // 8 worker threads
 * );
 *
 * // In sample processing loop:
 * channelizer.processSamples(sampleBuffer, numSamples);
 * </pre>
 */
public class FFTChannelizer implements AutoCloseable {

    // Configuration
    private final double inputSampleRate;
    private final double centerFrequencyHz;
    private final double channelWidthHz;
    private final int numChannels;
    private final double channelSampleRate;

    // LiquidDSP polyphase filterbank channelizer
    private final MemorySegment channelizer;
    private final int channelizerM;  // Number of channels (must be even)
    private final int channelizerM2; // M/2 - samples per execution

    // Channels array
    private final Channel[] channels;

    // Activity detection
    private final ChannelActivityDetector activityDetector;
    private static final int ACTIVITY_CHECK_INTERVAL_MS = 100;

    // Worker pool for processing active channels
    private final ChannelWorkerPool workerPool;

    // Buffers
    private final MemorySegment inputBuffer;
    private final MemorySegment outputBuffer;
    private final MemorySegment powerBuffer;
    private int inputBufferFill;

    // Power measurement
    private final MemorySegment magnitudeBuffer;

    // Memory management
    private final Arena arena;

    // Statistics
    private final AtomicLong totalInputSamples = new AtomicLong(0);
    private final AtomicLong totalChannelizerExecutions = new AtomicLong(0);
    private long lastActivityCheckTime = 0;

    // Buffer duration for channels (3 seconds as specified)
    private static final double CHANNEL_BUFFER_DURATION_SEC = 3.0;

    // Audio sample rate for Opus encoding
    private static final int AUDIO_SAMPLE_RATE = 48000;

    /**
     * Create a new FFT channelizer.
     *
     * @param inputSampleRate   Sample rate of the input stream (Hz)
     * @param centerFrequencyHz Center frequency of the input (Hz)
     * @param channelWidthHz    Width of each channel (Hz), typically 8333 for VHF airband
     * @param outputDirectory   Directory for output audio files
     * @param numWorkers        Number of worker threads for processing
     */
    public FFTChannelizer(double inputSampleRate, double centerFrequencyHz,
                          double channelWidthHz, Path outputDirectory, int numWorkers) {
        this.inputSampleRate = inputSampleRate;
        this.centerFrequencyHz = centerFrequencyHz;
        this.channelWidthHz = channelWidthHz;

        // Calculate number of channels
        // The number of channels must be even for firpfbch2
        int rawNumChannels = (int) (inputSampleRate / channelWidthHz);
        this.numChannels = (rawNumChannels / 2) * 2;  // Make even
        this.channelizerM = numChannels;
        this.channelizerM2 = channelizerM / 2;

        // Calculate actual channel sample rate
        this.channelSampleRate = inputSampleRate / numChannels;

        System.out.printf("FFTChannelizer: %d channels, %.2f Hz each, channel sample rate: %.2f Hz%n",
                         numChannels, channelWidthHz, channelSampleRate);

        // Allocate arena for native memory
        this.arena = Arena.ofShared();

        // Create the polyphase filterbank channelizer
        // Type 0 = analyzer (input is wideband, output is channelized)
        // m = filter semi-length (higher = better isolation, more latency)
        // As = stopband attenuation in dB
        int filterSemiLength = 4;  // Good balance of performance and quality
        float stopbandAttenuation = 60.0f;  // 60 dB stopband rejection

        this.channelizer = LiquidDsp.firpfbch2_crcf_create_kaiser(
            0,  // LIQUID_ANALYZER
            channelizerM,
            filterSemiLength,
            stopbandAttenuation
        );

        if (this.channelizer == null || this.channelizer.equals(MemorySegment.NULL)) {
            throw new RuntimeException("Failed to create polyphase filterbank channelizer");
        }

        // Allocate buffers
        // Input buffer holds M/2 complex samples
        this.inputBuffer = arena.allocate((long) channelizerM2 * 2 * Float.BYTES, 16);
        // Output buffer holds M complex samples (all channels)
        this.outputBuffer = arena.allocate((long) channelizerM * 2 * Float.BYTES, 16);
        // Power buffer for activity detection
        this.powerBuffer = arena.allocate((long) numChannels * Float.BYTES, 16);
        // Magnitude buffer for power calculation
        this.magnitudeBuffer = arena.allocate((long) channelizerM * Float.BYTES, 16);

        this.inputBufferFill = 0;

        // Create channels
        this.channels = new Channel[numChannels];
        for (int i = 0; i < numChannels; i++) {
            double channelFreq = getChannelFrequency(i);
            channels[i] = new Channel(i, channelFreq, channelWidthHz,
                                      channelSampleRate, CHANNEL_BUFFER_DURATION_SEC);
        }

        // Create activity detector
        this.activityDetector = new ChannelActivityDetector(numChannels, ACTIVITY_CHECK_INTERVAL_MS);

        // Create worker pool
        int maxSamplesPerBlock = (int) (channelSampleRate * 0.1);  // 100ms blocks
        this.workerPool = new ChannelWorkerPool(numWorkers, channelSampleRate,
                                                AUDIO_SAMPLE_RATE, outputDirectory, maxSamplesPerBlock);
    }

    /**
     * Process a block of input samples.
     * Samples should be complex floats (interleaved I/Q).
     *
     * @param samples    Memory segment containing complex samples
     * @param numSamples Number of complex samples
     */
    public void processSamples(MemorySegment samples, int numSamples) {
        totalInputSamples.addAndGet(numSamples);

        int sampleOffset = 0;
        while (sampleOffset < numSamples) {
            // Fill input buffer
            int spaceInBuffer = channelizerM2 - inputBufferFill;
            int samplesToAdd = Math.min(spaceInBuffer, numSamples - sampleOffset);

            // Copy samples to input buffer
            for (int i = 0; i < samplesToAdd; i++) {
                long srcOffset = (long) (sampleOffset + i) * 2 * Float.BYTES;
                long dstOffset = (long) (inputBufferFill + i) * 2 * Float.BYTES;

                float real = samples.get(ValueLayout.JAVA_FLOAT, srcOffset);
                float imag = samples.get(ValueLayout.JAVA_FLOAT, srcOffset + Float.BYTES);
                inputBuffer.set(ValueLayout.JAVA_FLOAT, dstOffset, real);
                inputBuffer.set(ValueLayout.JAVA_FLOAT, dstOffset + Float.BYTES, imag);
            }

            inputBufferFill += samplesToAdd;
            sampleOffset += samplesToAdd;

            // Execute channelizer when buffer is full
            if (inputBufferFill >= channelizerM2) {
                executeChannelizer();
                inputBufferFill = 0;
            }
        }

        // Periodically check for activity
        long now = System.currentTimeMillis();
        if (now - lastActivityCheckTime >= ACTIVITY_CHECK_INTERVAL_MS) {
            checkActivity();
            lastActivityCheckTime = now;
        }
    }

    /**
     * Execute the polyphase filterbank channelizer.
     */
    private void executeChannelizer() {
        // Execute channelizer: M/2 input samples -> M output channels
        LiquidDsp.firpfbch2_crcf_execute(channelizer, inputBuffer, outputBuffer);
        totalChannelizerExecutions.incrementAndGet();

        // Calculate power for each channel
        calculateChannelPowers();

        // Distribute samples to active channel buffers
        distributeToChannels();
    }

    /**
     * Calculate power for each channel using VOLK.
     */
    private void calculateChannelPowers() {
        // Calculate magnitude squared for all channels
        Volk.volk_32fc_magnitude_squared_32f(magnitudeBuffer, outputBuffer, channelizerM);

        // Convert to dB and update activity detector
        for (int i = 0; i < numChannels; i++) {
            float magSq = magnitudeBuffer.get(ValueLayout.JAVA_FLOAT, (long) i * Float.BYTES);
            float powerDb = 10.0f * (float) Math.log10(magSq + 1e-20f);
            powerBuffer.set(ValueLayout.JAVA_FLOAT, (long) i * Float.BYTES, powerDb);
            channels[i].updatePower(powerDb);
        }

        activityDetector.updateAllChannelPowers(powerBuffer);
    }

    /**
     * Distribute channelizer output to individual channel buffers.
     */
    private void distributeToChannels() {
        // Each channel gets one complex sample per channelizer execution
        for (int i = 0; i < numChannels; i++) {
            if (activityDetector.isChannelActive(i) || channels[i].isSquelchOpen()) {
                long offset = (long) i * 2 * Float.BYTES;
                // Create a single-sample segment
                channels[i].writeSamples(outputBuffer.asSlice(offset, 2 * Float.BYTES), 1);
            }
        }
    }

    /**
     * Check for activity and submit active channels for processing.
     */
    private void checkActivity() {
        int[] newActive = activityDetector.detectActivity();

        // Submit newly active channels for processing
        for (int channelIdx : newActive) {
            Channel channel = channels[channelIdx];
            channel.setActive(true);

            // If channel has buffered samples, submit for processing
            int samplesInBuffer = channel.getSamplesInBuffer();
            if (samplesInBuffer > 0) {
                // Use a temporary arena - submitWork copies the data, so we can free this immediately
                try (Arena tempArena = Arena.ofConfined()) {
                    MemorySegment sampleBuffer = tempArena.allocate(
                        (long) samplesInBuffer * 2 * Float.BYTES, 16
                    );
                    int actualSamples = channel.drainSamples(sampleBuffer);

                    if (actualSamples > 0) {
                        double freq = getChannelFrequency(channelIdx);
                        workerPool.submitWork(channel, sampleBuffer, actualSamples, freq);
                    }
                }
            }
        }

        // Check for channels that have become inactive
        for (int i = 0; i < numChannels; i++) {
            if (channels[i].isActive() && !activityDetector.isChannelActive(i)) {
                channels[i].setActive(false);

                // Drain remaining samples
                int samplesInBuffer = channels[i].getSamplesInBuffer();
                if (samplesInBuffer > 0) {
                    try (Arena tempArena = Arena.ofConfined()) {
                        MemorySegment sampleBuffer = tempArena.allocate(
                            (long) samplesInBuffer * 2 * Float.BYTES, 16
                        );
                        int actualSamples = channels[i].drainSamples(sampleBuffer);

                        if (actualSamples > 0) {
                            double freq = getChannelFrequency(i);
                            workerPool.submitWork(channels[i], sampleBuffer, actualSamples, freq);
                        }
                    }
                }

                // Note: Don't close processors here - they will be reused when the
                // channel becomes active again. Closing is handled during shutdown.
                // This avoids race conditions with pending work items in the queue.
            }
        }
    }

    /**
     * Get the center frequency of a channel.
     *
     * @param channelIndex Index of the channel (0 to numChannels-1)
     * @return Center frequency in Hz
     */
    public double getChannelFrequency(int channelIndex) {
        // Channels are arranged with DC in the center
        // Index 0 is at -sampleRate/2, index numChannels/2 is at DC
        int offsetFromCenter = channelIndex - numChannels / 2;
        return centerFrequencyHz + offsetFromCenter * channelWidthHz;
    }

    /**
     * Get the channel index for a given frequency.
     *
     * @param frequencyHz Frequency in Hz
     * @return Channel index, or -1 if outside range
     */
    public int getChannelIndex(double frequencyHz) {
        double offsetHz = frequencyHz - centerFrequencyHz;
        int channelOffset = (int) Math.round(offsetHz / channelWidthHz);
        int channelIndex = numChannels / 2 + channelOffset;

        if (channelIndex < 0 || channelIndex >= numChannels) {
            return -1;
        }
        return channelIndex;
    }

    /**
     * Get the number of channels.
     */
    public int getNumChannels() {
        return numChannels;
    }

    /**
     * Get the channel sample rate.
     */
    public double getChannelSampleRate() {
        return channelSampleRate;
    }

    /**
     * Get a specific channel.
     */
    public Channel getChannel(int index) {
        if (index < 0 || index >= numChannels) {
            return null;
        }
        return channels[index];
    }

    /**
     * Get the activity detector.
     */
    public ChannelActivityDetector getActivityDetector() {
        return activityDetector;
    }

    /**
     * Get the worker pool.
     */
    public ChannelWorkerPool getWorkerPool() {
        return workerPool;
    }

    /**
     * Set the squelch threshold for activity detection.
     *
     * @param thresholdDb Threshold in dB above noise floor
     */
    public void setSquelchThreshold(float thresholdDb) {
        activityDetector.setSquelchThreshold(thresholdDb);
    }

    /**
     * Get statistics about the channelizer.
     */
    public ChannelizerStats getStats() {
        return new ChannelizerStats(
            numChannels,
            inputSampleRate,
            channelSampleRate,
            centerFrequencyHz,
            channelWidthHz,
            totalInputSamples.get(),
            totalChannelizerExecutions.get(),
            activityDetector.getActiveChannelCount(),
            activityDetector.getNoiseFloorDb(),
            workerPool.getPendingWorkCount(),
            workerPool.getActiveProcessorCount()
        );
    }

    @Override
    public void close() {
        // Close worker pool
        workerPool.close();

        // Close activity detector
        activityDetector.close();

        // Close all channels
        for (Channel channel : channels) {
            channel.close();
        }

        // Destroy channelizer
        if (channelizer != null && !channelizer.equals(MemorySegment.NULL)) {
            LiquidDsp.firpfbch2_crcf_destroy(channelizer);
        }

        // Close arena
        arena.close();
    }

    /**
     * Channelizer statistics.
     */
    public record ChannelizerStats(
        int numChannels,
        double inputSampleRate,
        double channelSampleRate,
        double centerFrequencyHz,
        double channelWidthHz,
        long totalInputSamples,
        long totalChannelizerExecutions,
        int activeChannels,
        float noiseFloorDb,
        int pendingWork,
        int activeProcessors
    ) {
        @Override
        public String toString() {
            return String.format(
                "Channelizer: %d channels @ %.0f Hz | Input: %.2f MHz | Active: %d | " +
                "Noise floor: %.1f dB | Pending: %d | Processors: %d",
                numChannels, channelSampleRate, inputSampleRate / 1e6,
                activeChannels, noiseFloorDb, pendingWork, activeProcessors
            );
        }
    }
}

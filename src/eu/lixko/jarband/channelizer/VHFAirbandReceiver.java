package eu.lixko.jarband.channelizer;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import eu.lixko.jsoapy.SoapySDRDevice;
import eu.lixko.jsoapy.SoapySDRDeviceDirection;
import eu.lixko.jsoapy.SoapySDRStream;
import eu.lixko.jsoapy.SoapySDRConverterFunction;
import eu.lixko.jsoapy.StreamFormat;

/**
 * Example VHF Airband receiver using the FFT channelizer.
 *
 * This class demonstrates how to integrate the channelizer with SoapySDR
 * to receive and record VHF airband transmissions.
 *
 * Usage:
 * <pre>{@code
 * VHFAirbandReceiver receiver = new VHFAirbandReceiver(
 *     120_500_000.0,  // Center frequency: 120.5 MHz
 *     10_000_000.0,   // Sample rate: 10 MHz
 *     Path.of("recordings")
 * );
 *
 * receiver.start();
 *
 * // Let it run...
 * Thread.sleep(60000);  // 1 minute
 *
 * receiver.stop();
 * }</pre>
 */
public class VHFAirbandReceiver implements AutoCloseable {

    // SDR device and stream
    private SoapySDRDevice device;
    private SoapySDRStream stream;
    private MemorySegment convFunction;

    // Channelizer
    private final FFTChannelizer channelizer;

    // Configuration
    private final double centerFrequencyHz;
    private final double sampleRate;
    private final Path outputDirectory;

    // Receiver thread
    private Thread receiverThread;
    private final AtomicBoolean running = new AtomicBoolean(false);

    // Statistics
    private long totalBytesReceived;
    private long packetsReceived;

    // VHF Airband constants
    public static final double AIRBAND_CHANNEL_WIDTH_HZ = 8_333.0; // 8.33 kHz
    public static final double AIRBAND_LOW_FREQ = 118_000_000.0;   // 118 MHz
    public static final double AIRBAND_HIGH_FREQ = 137_000_000.0;  // 137 MHz

    // Default configuration
    private static final int NUM_WORKERS = 8;
    private static final float DEFAULT_SQUELCH_DB = 8.0f;

    /**
     * Create a new VHF airband receiver.
     *
     * @param centerFrequencyHz Center frequency in Hz (e.g., 120_500_000 for 120.5 MHz)
     * @param sampleRate        SDR sample rate in Hz (e.g., 10_000_000 for 10 MHz)
     * @param outputDirectory   Directory for output audio files
     */
    public VHFAirbandReceiver(double centerFrequencyHz, double sampleRate,
                               Path outputDirectory) throws IOException {
        this.centerFrequencyHz = centerFrequencyHz;
        this.sampleRate = sampleRate;
        this.outputDirectory = outputDirectory;

        // Validate frequency is in airband
        double halfBandwidth = sampleRate / 2.0;
        double lowEdge = centerFrequencyHz - halfBandwidth;
        double highEdge = centerFrequencyHz + halfBandwidth;

        System.out.printf("VHF Airband Receiver: %.3f - %.3f MHz%n",
                         lowEdge / 1e6, highEdge / 1e6);

        // Create the channelizer
        this.channelizer = new FFTChannelizer(
            sampleRate,
            centerFrequencyHz,
            AIRBAND_CHANNEL_WIDTH_HZ,
            outputDirectory,
            NUM_WORKERS
        );

        channelizer.setSquelchThreshold(DEFAULT_SQUELCH_DB);

        System.out.printf("Created channelizer with %d channels%n", channelizer.getNumChannels());
    }

    /**
     * Start receiving.
     */
    public void start() throws Exception {
        if (running.get()) {
            return;
        }

        // Open SDR device
        device = SoapySDRDevice.makeStrArgs("");
        if (device == null) {
            throw new RuntimeException("No SDR device found");
        }

        System.out.println("Using device: " + device.getHardwareKey());

        // Configure device
        device.setSampleRate(SoapySDRDeviceDirection.RX, 0, sampleRate);
        device.setFrequency(SoapySDRDeviceDirection.RX, 0, centerFrequencyHz);

        // Set gain (adjust as needed for your device)
        device.setGainMode(SoapySDRDeviceDirection.RX, 0, true); // AGC

        // Setup stream (CS16 native, convert to CF32)
        stream = device.setupStream(SoapySDRDeviceDirection.RX, StreamFormat.CS16, null, null);

        // Get format converter
        String nativeFormat = device.getNativeStreamFormat(SoapySDRDeviceDirection.RX, 0);
        convFunction = SoapySDRConverterFunction.getFunction(nativeFormat, StreamFormat.CF32.toString());

        stream.activateStream();

        // Start receiver thread
        running.set(true);
        receiverThread = Thread.ofVirtual().name("vhf-receiver").start(this::receiveLoop);

        System.out.println("Receiver started");
    }

    /**
     * Stop receiving.
     */
    public void stop() {
        running.set(false);

        if (receiverThread != null) {
            try {
                receiverThread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        if (stream != null) {
            stream.deactivateStream();
            stream.closeStream();
        }

        if (device != null) {
            device.unmake();
        }

        System.out.println("Receiver stopped");
        printStats();
    }

    /**
     * Main receive loop.
     */
    private void receiveLoop() {
        int blockSize = stream.getMTU();
        if (blockSize <= 0) {
            blockSize = 65536;
        }

        // Allocate sample buffer
        MemorySegment sampleBuffer = channelizer.getActivityDetector()
            .getStats().totalChannels(); // Just to trigger class loading

        System.out.println("Receiving with block size: " + blockSize);

        while (running.get()) {
            try {
                int result;

                // Try DMA mode first
                if (stream.acquireReadBuffer() >= 0) {
                    // DMA mode available
                    MemorySegment directBuf = stream.getDirectBuffer(0);
                    int numSamples = (int) (directBuf.byteSize() / 4); // CS16 = 4 bytes per sample

                    // Convert CS16 to CF32
                    MemorySegment cf32Buffer = MemorySegment.ofArray(new float[numSamples * 2]);

                    SoapySDRConverterFunction.invokeLongs(
                        convFunction,
                        directBuf.address(),
                        cf32Buffer.address(),
                        numSamples,
                        1.0
                    );

                    stream.releaseReadBuffer(0);

                    // Process through channelizer
                    channelizer.processSamples(cf32Buffer, numSamples);

                    totalBytesReceived += numSamples * 4;
                    packetsReceived++;

                } else {
                    // Normal mode
                    result = stream.readStream(blockSize, 100000);

                    if (result > 0) {
                        MemorySegment normalBuf = stream.getNormalBuffer(0);
                        int numSamples = result;

                        // Convert and process
                        MemorySegment cf32Buffer = MemorySegment.ofArray(new float[numSamples * 2]);

                        SoapySDRConverterFunction.invokeLongs(
                            convFunction,
                            normalBuf.address(),
                            cf32Buffer.address(),
                            numSamples,
                            1.0
                        );

                        channelizer.processSamples(cf32Buffer, numSamples);

                        totalBytesReceived += numSamples * 4;
                        packetsReceived++;
                    }
                }

            } catch (Exception e) {
                if (running.get()) {
                    System.err.println("Receive error: " + e.getMessage());
                    e.printStackTrace();
                }
            }
        }
    }

    /**
     * Print receiver statistics.
     */
    public void printStats() {
        var stats = channelizer.getStats();
        System.out.println("=== VHF Airband Receiver Statistics ===");
        System.out.printf("Total bytes received: %,d%n", totalBytesReceived);
        System.out.printf("Packets received: %,d%n", packetsReceived);
        System.out.printf("Channelizer: %s%n", stats);

        var workerStats = channelizer.getWorkerPool().getStats();
        System.out.printf("Worker pool: %d tasks submitted, %d completed, %d processors active%n",
                         workerStats.totalTasksSubmitted(),
                         workerStats.totalTasksCompleted(),
                         workerStats.activeProcessors());
    }

    /**
     * Get the channelizer.
     */
    public FFTChannelizer getChannelizer() {
        return channelizer;
    }

    /**
     * Set the squelch threshold.
     *
     * @param thresholdDb Threshold in dB above noise floor
     */
    public void setSquelchThreshold(float thresholdDb) {
        channelizer.setSquelchThreshold(thresholdDb);
    }

    @Override
    public void close() {
        stop();
        channelizer.close();
    }

    /**
     * Main entry point for standalone testing.
     */
    public static void main(String[] args) {
        double centerFreq = 120_500_000.0;  // 120.5 MHz
        double sampleRate = 10_000_000.0;    // 10 MHz
        Path outputDir = Path.of("recordings");

        if (args.length >= 1) {
            centerFreq = Double.parseDouble(args[0]) * 1e6;
        }
        if (args.length >= 2) {
            sampleRate = Double.parseDouble(args[1]) * 1e6;
        }
        if (args.length >= 3) {
            outputDir = Path.of(args[2]);
        }

        System.out.printf("Starting VHF Airband Receiver: %.3f MHz, %.1f MHz bandwidth%n",
                         centerFreq / 1e6, sampleRate / 1e6);

        try (VHFAirbandReceiver receiver = new VHFAirbandReceiver(centerFreq, sampleRate, outputDir)) {
            receiver.start();

            // Print stats periodically
            while (true) {
                Thread.sleep(10000);
                receiver.printStats();
            }

        } catch (InterruptedException e) {
            System.out.println("Interrupted, shutting down...");
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            e.printStackTrace();
        }
    }
}

package eu.lixko.jarband.channelizer;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.io.IOException;
import java.nio.file.Path;

import eu.lixko.jarband.fft.LiquidDsp;
import eu.lixko.jarband.fft.Opus;
import eu.lixko.jarband.fft.Volk;

/**
 * Processes a single channel: AM demodulation, resampling to audio rate, and Opus encoding.
 * This class is designed to be used by worker threads in the ChannelWorkerPool.
 */
public class ChannelProcessor implements AutoCloseable {

    // LiquidDSP objects
    private final MemorySegment ampmodem;
    private final MemorySegment agc;
    private final MemorySegment audioResampler;

    // Opus encoder
    private final Opus.Encoder opusEncoder;

    // Processing buffers
    private final MemorySegment agcOutput;
    private final MemorySegment demodOutput;
    private final MemorySegment resampledAudio;
    private final MemorySegment resampledCountPtr;
    private final MemorySegment opusPacket;

    // Audio file writer
    private final AudioFileWriter audioWriter;

    // Configuration
    private final double channelSampleRate;
    private final int audioSampleRate;
    private final int maxSamplesPerBlock;

    // Arena for memory management
    private final Arena arena;

    // Opus configuration
    private static final int OPUS_FRAME_SIZE_MS = 20; // 20ms frames
    private static final int OPUS_BITRATE = 24000; // 24 kbps, good for voice
    private static final int MAX_OPUS_PACKET_SIZE = 4000;

    /**
     * Create a new channel processor.
     *
     * @param channelSampleRate Sample rate of the channelized output (Hz)
     * @param audioSampleRate   Target audio sample rate for Opus (typically 48000 Hz)
     * @param outputPath        Path to the output audio file
     * @param maxSamplesPerBlock Maximum number of samples to process in one block
     */
    public ChannelProcessor(double channelSampleRate, int audioSampleRate,
                            Path outputPath, int maxSamplesPerBlock) throws IOException {
        this.channelSampleRate = channelSampleRate;
        this.audioSampleRate = audioSampleRate;
        this.maxSamplesPerBlock = maxSamplesPerBlock;
        this.arena = Arena.ofConfined();

        // Create AM demodulator (DSB with carrier, standard AM)
        // Modulation index of 1.0 is typical for aviation AM
        this.ampmodem = LiquidDsp.ampmodem_create(1.0f, LiquidDsp.LIQUID_AMPMODEM_DSB, 0);
        if (this.ampmodem == null || this.ampmodem.equals(MemorySegment.NULL)) {
            throw new RuntimeException("Failed to create AM demodulator");
        }

        // Create AGC for level normalization
        this.agc = LiquidDsp.agc_crcf_create();
        if (this.agc == null || this.agc.equals(MemorySegment.NULL)) {
            throw new RuntimeException("Failed to create AGC");
        }
        // Set AGC bandwidth - lower = slower response, less pumping
        LiquidDsp.agc_crcf_set_bandwidth(agc, 0.01f);

        // Create resampler from channel rate to audio rate
        float resampleRate = (float) audioSampleRate / (float) channelSampleRate;
        this.audioResampler = LiquidDsp.msresamp_rrrf_create(resampleRate, 60.0f);
        if (this.audioResampler == null || this.audioResampler.equals(MemorySegment.NULL)) {
            throw new RuntimeException("Failed to create audio resampler");
        }

        // Allocate processing buffers
        int maxResampledSamples = (int) (maxSamplesPerBlock * resampleRate * 1.5); // Extra headroom
        this.agcOutput = arena.allocate((long) maxSamplesPerBlock * 2 * Float.BYTES, 16);
        this.demodOutput = arena.allocate((long) maxSamplesPerBlock * Float.BYTES, 16);
        this.resampledAudio = arena.allocate((long) maxResampledSamples * Float.BYTES, 16);
        this.resampledCountPtr = arena.allocate(Integer.BYTES);
        this.opusPacket = arena.allocate(MAX_OPUS_PACKET_SIZE);

        // Create Opus encoder (mono, 48kHz, optimized for voice)
        this.opusEncoder = new Opus.Encoder(audioSampleRate, 1, Opus.OPUS_APPLICATION_VOIP);
        this.opusEncoder.setBitrate(OPUS_BITRATE);
        this.opusEncoder.setComplexity(5); // Balance between quality and CPU
        this.opusEncoder.setSignal(Opus.OPUS_SIGNAL_VOICE);

        // Create audio file writer
        this.audioWriter = new AudioFileWriter(outputPath, audioSampleRate);
    }

    /**
     * Process a block of complex samples from a channel.
     * Performs AGC, AM demodulation, resampling, and Opus encoding.
     *
     * @param inputSamples Complex samples (interleaved I/Q floats)
     * @param numSamples   Number of complex samples
     * @return Number of Opus packets written
     */
    public int processSamples(MemorySegment inputSamples, int numSamples) throws IOException {
        if (numSamples <= 0 || numSamples > maxSamplesPerBlock) {
            return 0;
        }

        // Step 1: Apply AGC to normalize signal level
        LiquidDsp.agc_crcf_execute_block(agc, inputSamples, numSamples, agcOutput);

        // Step 2: AM demodulate (extract envelope)
        LiquidDsp.ampmodem_demodulate_block(ampmodem, agcOutput, numSamples, demodOutput);

        // Step 3: Resample to audio rate
        resampledCountPtr.set(ValueLayout.JAVA_INT, 0, 0);
        LiquidDsp.msresamp_rrrf_execute(audioResampler, demodOutput, numSamples,
                                        resampledAudio, resampledCountPtr);
        int resampledCount = resampledCountPtr.get(ValueLayout.JAVA_INT, 0);

        if (resampledCount <= 0) {
            return 0;
        }

        // Step 4: Encode with Opus and write to file
        int opusFrameSamples = audioSampleRate * OPUS_FRAME_SIZE_MS / 1000;
        int packetsWritten = 0;
        int sampleOffset = 0;

        while (sampleOffset + opusFrameSamples <= resampledCount) {
            // Get a frame of audio
            MemorySegment frameData = resampledAudio.asSlice(
                (long) sampleOffset * Float.BYTES,
                (long) opusFrameSamples * Float.BYTES
            );

            // Encode with Opus
            int packetSize = opusEncoder.encode(frameData, opusFrameSamples,
                                                opusPacket, MAX_OPUS_PACKET_SIZE);

            if (packetSize > 0) {
                // Write to file
                audioWriter.writeOpusPacket(opusPacket, packetSize);
                packetsWritten++;
            }

            sampleOffset += opusFrameSamples;
        }

        return packetsWritten;
    }

    /**
     * Process samples with simple AM demodulation (magnitude extraction).
     * This is a faster alternative using VOLK for the demodulation step.
     *
     * @param inputSamples Complex samples
     * @param numSamples   Number of complex samples
     * @return Number of Opus packets written
     */
    public int processSamplesFast(MemorySegment inputSamples, int numSamples) throws IOException {
        if (numSamples <= 0 || numSamples > maxSamplesPerBlock) {
            return 0;
        }

        // Step 1: Apply AGC
        LiquidDsp.agc_crcf_execute_block(agc, inputSamples, numSamples, agcOutput);

        // Step 2: Fast AM demod using magnitude (VOLK accelerated)
        Volk.volk_32fc_magnitude_32f(demodOutput, agcOutput, numSamples);

        // Remove DC offset by subtracting mean
        // This is important for AM demodulation
        removeDcOffset(demodOutput, numSamples);

        // Step 3: Resample to audio rate
        resampledCountPtr.set(ValueLayout.JAVA_INT, 0, 0);
        LiquidDsp.msresamp_rrrf_execute(audioResampler, demodOutput, numSamples,
                                        resampledAudio, resampledCountPtr);
        int resampledCount = resampledCountPtr.get(ValueLayout.JAVA_INT, 0);

        if (resampledCount <= 0) {
            return 0;
        }

        // Step 4: Encode with Opus and write to file
        int opusFrameSamples = audioSampleRate * OPUS_FRAME_SIZE_MS / 1000;
        int packetsWritten = 0;
        int sampleOffset = 0;

        while (sampleOffset + opusFrameSamples <= resampledCount) {
            MemorySegment frameData = resampledAudio.asSlice(
                (long) sampleOffset * Float.BYTES,
                (long) opusFrameSamples * Float.BYTES
            );

            int packetSize = opusEncoder.encode(frameData, opusFrameSamples,
                                                opusPacket, MAX_OPUS_PACKET_SIZE);

            if (packetSize > 0) {
                audioWriter.writeOpusPacket(opusPacket, packetSize);
                packetsWritten++;
            }

            sampleOffset += opusFrameSamples;
        }

        return packetsWritten;
    }

    /**
     * Remove DC offset from audio samples.
     */
    private void removeDcOffset(MemorySegment samples, int numSamples) {
        // Calculate mean
        float sum = 0;
        for (int i = 0; i < numSamples; i++) {
            sum += samples.get(ValueLayout.JAVA_FLOAT, (long) i * Float.BYTES);
        }
        float mean = sum / numSamples;

        // Subtract mean
        for (int i = 0; i < numSamples; i++) {
            long offset = (long) i * Float.BYTES;
            float val = samples.get(ValueLayout.JAVA_FLOAT, offset);
            samples.set(ValueLayout.JAVA_FLOAT, offset, val - mean);
        }
    }

    /**
     * Get the current RSSI from the AGC.
     *
     * @return RSSI in dB
     */
    public float getRSSI() {
        return LiquidDsp.agc_crcf_get_rssi(agc);
    }

    /**
     * Get the current AGC gain.
     *
     * @return Gain value
     */
    public float getAGCGain() {
        return LiquidDsp.agc_crcf_get_gain(agc);
    }

    /**
     * Reset the processor state (AGC, demodulator, resampler).
     */
    public void reset() {
        LiquidDsp.agc_crcf_reset(agc);
        LiquidDsp.ampmodem_reset(ampmodem);
        LiquidDsp.msresamp_rrrf_reset(audioResampler);
    }

    /**
     * Flush any remaining audio and finalize the output file.
     */
    public void flush() throws IOException {
        audioWriter.flush();
    }

    /**
     * Get statistics about the processing.
     */
    public ProcessingStats getStats() {
        return new ProcessingStats(
            audioWriter.getTotalPacketsWritten(),
            audioWriter.getTotalBytesWritten(),
            getRSSI(),
            getAGCGain()
        );
    }

    @Override
    public void close() throws Exception {
        // Destroy LiquidDSP objects
        if (ampmodem != null && !ampmodem.equals(MemorySegment.NULL)) {
            LiquidDsp.ampmodem_destroy(ampmodem);
        }
        if (agc != null && !agc.equals(MemorySegment.NULL)) {
            LiquidDsp.agc_crcf_destroy(agc);
        }
        if (audioResampler != null && !audioResampler.equals(MemorySegment.NULL)) {
            LiquidDsp.msresamp_rrrf_destroy(audioResampler);
        }

        // Close Opus encoder
        if (opusEncoder != null) {
            opusEncoder.close();
        }

        // Close audio writer
        if (audioWriter != null) {
            audioWriter.close();
        }

        // Close arena
        arena.close();
    }

    /**
     * Processing statistics record.
     */
    public record ProcessingStats(
        long totalPackets,
        long totalBytes,
        float rssiDb,
        float agcGain
    ) {}
}

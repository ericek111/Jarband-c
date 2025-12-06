/**
 * VHF Airband FFT Channelizer Package.
 *
 * <p>This package provides an efficient FFT-based channelizer for VHF airband
 * (typically 118-137 MHz). It splits a wideband SDR input into many narrowband
 * channels (8.33 kHz each for airband), detects activity, performs AM demodulation,
 * and encodes audio using Opus.</p>
 *
 * <h2>Key Components</h2>
 * <ul>
 *   <li>{@link eu.lixko.jarband.channelizer.FFTChannelizer} - Main channelizer using
 *       LiquidDSP's polyphase filterbank</li>
 *   <li>{@link eu.lixko.jarband.channelizer.Channel} - Per-channel state with ring buffer</li>
 *   <li>{@link eu.lixko.jarband.channelizer.ChannelActivityDetector} - Noise floor estimation
 *       and activity detection</li>
 *   <li>{@link eu.lixko.jarband.channelizer.ChannelProcessor} - AM demodulation and Opus encoding</li>
 *   <li>{@link eu.lixko.jarband.channelizer.ChannelWorkerPool} - Thread pool for parallel processing</li>
 *   <li>{@link eu.lixko.jarband.channelizer.AudioFileWriter} - Ogg/Opus file output</li>
 * </ul>
 *
 * <h2>Architecture</h2>
 * <pre>
 * SDR Input (wideband IQ samples)
 *      |
 *      v
 * FFTChannelizer (polyphase filterbank)
 *      |
 *      +---> Channel 0 ---> [if active] ---> ChannelWorkerPool
 *      +---> Channel 1 ---> [if active] ---> ChannelWorkerPool
 *      +---> ...
 *      +---> Channel N ---> [if active] ---> ChannelWorkerPool
 *                                                  |
 *                                                  v
 *                                          ChannelProcessor
 *                                          (AGC -> AM Demod -> Resample -> Opus)
 *                                                  |
 *                                                  v
 *                                          AudioFileWriter
 *                                          (Ogg/Opus file)
 * </pre>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Create channelizer for 10 MHz bandwidth centered at 120 MHz
 * FFTChannelizer channelizer = new FFTChannelizer(
 *     10_000_000.0,    // 10 MHz input sample rate
 *     120_000_000.0,   // Center frequency (120 MHz)
 *     8_333.0,         // 8.33 kHz channel width
 *     Path.of("recordings"),  // Output directory
 *     8                // 8 worker threads
 * );
 *
 * // Set squelch threshold (dB above noise floor)
 * channelizer.setSquelchThreshold(6.0f);
 *
 * // In sample processing loop:
 * while (receiving) {
 *     // Get samples from SDR (complex floats, interleaved I/Q)
 *     MemorySegment samples = getSamplesFromSDR();
 *     int numSamples = getNumSamples();
 *
 *     // Process through channelizer
 *     channelizer.processSamples(samples, numSamples);
 *
 *     // Optionally get statistics
 *     var stats = channelizer.getStats();
 *     System.out.println(stats);
 * }
 *
 * // Cleanup
 * channelizer.close();
 * }</pre>
 *
 * <h2>Features</h2>
 * <ul>
 *   <li>Efficient polyphase filterbank using LiquidDSP</li>
 *   <li>Automatic noise floor estimation using statistical methods</li>
 *   <li>3-second sample buffer to capture transmission start</li>
 *   <li>Squelch holdoff to handle intermittent transmissions</li>
 *   <li>Virtual threads for efficient parallel processing</li>
 *   <li>Opus encoding optimized for voice (24 kbps)</li>
 *   <li>Ogg container for standard-compliant output files</li>
 * </ul>
 *
 * @since 1.0
 */
package eu.lixko.jarband.channelizer;

package eu.lixko.jarband.capture;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Map;
import java.util.concurrent.BlockingQueue;

import eu.lixko.jsoapy.soapy.Converters;
import eu.lixko.jsoapy.soapy.Errors_h;
import eu.lixko.jsoapy.soapy.SoapySDRDevice;
import eu.lixko.jsoapy.soapy.SoapySDRDeviceDirection;
import eu.lixko.jsoapy.soapy.SoapySDRKwargs;
import eu.lixko.jsoapy.soapy.SoapySDRStream;
import eu.lixko.jsoapy.soapy.StreamFormat;
import eu.lixko.jsoapy.util.NativeUtils;

public final class SoapyCaptureReader implements Runnable {
    public static final int OUTPUT_BLOCK_SAMPLES = 65_280;
    public static final int DEFAULT_POOL_BLOCKS = 16;
    /** Consecutive failed reads (overflows excluded) after which the device is treated as gone. */
    static final int MAX_CONSECUTIVE_READ_ERRORS = 10;

    private final Settings settings;
    private final BlockingQueue<NativeSampleBlock> output;
    private final NativeBlockPool blockPool;
    private volatile boolean running = true;
    private volatile Throwable failure;
    private long droppedBlocks;
    private MemorySegment pendingSamples;
    private int pendingSampleCount;
    private long pendingFirstSampleIndex;
    private long pendingCapturedNanos;

    public SoapyCaptureReader(Settings settings, BlockingQueue<NativeSampleBlock> output) {
        this(settings, output, new NativeBlockPool(DEFAULT_POOL_BLOCKS, OUTPUT_BLOCK_SAMPLES));
    }

    public SoapyCaptureReader(Settings settings, BlockingQueue<NativeSampleBlock> output,
                              NativeBlockPool blockPool) {
        this.settings = settings;
        this.output = output;
        this.blockPool = blockPool;
    }

    public void stop() {
        running = false;
    }

    /** Rethrows whatever ended {@link #run()} abnormally: device open, setup or a dead stream. */
    public void throwIfFailed() {
        if (failure != null) {
            throw new IllegalStateException("SDR capture failed", failure);
        }
    }

    @Override
    public void run() {
        try {
            capture();
        } catch (Throwable t) {
            failure = t;
        } finally {
            if (pendingSampleCount > 0) {
                emitPendingBlock(true);
            }
            while (!output.offer(NativeSampleBlock.POISON)) {
                NativeSampleBlock dropped = output.poll();
                if (dropped != null) {
                    dropped.release();
                }
            }
        }
    }

    private void capture() {
        NativeUtils.loadLibrary();
        SoapySDRDevice device = SoapySDRDevice.makeStrArgs(settings.args());
        device.setSampleRate(SoapySDRDeviceDirection.RX, 0, settings.sampleRateHz());
        device.setFrequency(SoapySDRDeviceDirection.RX, 0, settings.centerFrequencyHz());
        for (var gain : settings.gains().entrySet()) {
            device.setGain(SoapySDRDeviceDirection.RX, 0, gain.getKey(), gain.getValue());
        }
        applyDeviceSettings(device);

        SoapySDRStream stream = openStream(device);
        boolean direct = stream.getNumDirectAccessBuffers() > 0;
        if (!direct) {
            System.out.println("SDR driver has no zero-copy buffers; using readStream");
        }
        var directConverter = Converters.getFunction(stream.getNativeFormat(0).format(), StreamFormat.CF32);
        var copyConverter = Converters.getFunction(stream.getFormat(), StreamFormat.CF32);
        stream.setBlockSize(OUTPUT_BLOCK_SAMPLES);
        stream.activateStream();
        long firstSample = 0;
        pendingFirstSampleIndex = firstSample;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment converted = MemorySegment.NULL;
            int convertedCapacitySamples = 0;
            int consecutiveErrors = 0;
            while (running) {
                int read = direct ? stream.acquireReadBuffer(1_000_000) : stream.readStream(1_000_000);
                if (read <= 0) {
                    if (read < 0) {
                        if (direct && Errors_h.fromCode(read) == Errors_h.SOAPY_SDR_NOT_SUPPORTED) {
                            // Driver advertises direct buffers but doesn't implement acquireReadBuffer.
                            System.out.println("SDR driver rejected zero-copy reads; using readStream");
                            direct = false;
                            continue;
                        }
                        Errors_h error = Errors_h.fromCode(read);
                        System.out.println("SDR read error: " + error.name());
                        if (error != Errors_h.SOAPY_SDR_OVERFLOW
                                && ++consecutiveErrors >= MAX_CONSECUTIVE_READ_ERRORS) {
                            throw new IllegalStateException(consecutiveErrors
                                    + " consecutive SDR read errors, last " + error.name());
                        }
                    }
                    continue;
                }
                consecutiveErrors = 0;
                try {
                    if (read > convertedCapacitySamples) {
                        converted = arena.allocate((long) read * 2L * Float.BYTES,
                                ValueLayout.JAVA_FLOAT.byteAlignment());
                        convertedCapacitySamples = read;
                    }
                    long src = direct ? stream.getDirectBuffer(0).address() : stream.getNormalBuffer(0).address();
                    (direct ? directConverter : copyConverter).invokeLongs(src, converted.address(), read, 1.0);
                    appendConverted(converted, read, firstSample, System.nanoTime());
                    firstSample += read;
                } finally {
                    if (direct) {
                        stream.releaseReadBuffer();
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void applyDeviceSettings(SoapySDRDevice device) {
        Map<String, String> deviceSettings = settings.deviceSettings();
        if (deviceSettings == null || deviceSettings.isEmpty()) {
            return;
        }
        // Keys/values come from the driver's getSettingInfo() (SoapySDRDevice_writeSetting).
        System.out.println("SDR device settings: " + deviceSettings);
        for (var setting : deviceSettings.entrySet()) {
            int rc = device.writeSetting(setting.getKey(), setting.getValue());
            if (rc != 0) {
                System.out.printf("SDR setting %s=%s failed (code %d)%n",
                        setting.getKey(), setting.getValue(), rc);
            }
        }
    }

    private SoapySDRStream openStream(SoapySDRDevice device) {
        Map<String, String> streamArgs = settings.streamArgs();
        if (streamArgs == null || streamArgs.isEmpty()) {
            return device.setupStream(SoapySDRDeviceDirection.RX, StreamFormat.CS16, null, null);
        }
        // getStreamArgsInfo() advertises the accepted keys (e.g. "transfer" -> "BULK").
        // The driver copies these during setupStream, so the kwargs can be freed right after.
        System.out.println("SDR stream args: " + streamArgs);
        try (SoapySDRKwargs kwargs = new SoapySDRKwargs()) {
            for (var arg : streamArgs.entrySet()) {
                kwargs.set(arg.getKey(), arg.getValue());
            }
            return device.setupStream(SoapySDRDeviceDirection.RX, StreamFormat.CS16, null, kwargs);
        }
    }

    private void appendConverted(MemorySegment samples, int sampleCount, long firstSampleIndex,
                                 long capturedNanos) throws InterruptedException {
        int consumed = 0;
        while (consumed < sampleCount) {
            if (pendingSampleCount == 0) {
                pendingSamples = blockPool.acquire();
                pendingFirstSampleIndex = firstSampleIndex + consumed;
            }
            int copied = Math.min(OUTPUT_BLOCK_SAMPLES - pendingSampleCount, sampleCount - consumed);
            pendingSamples.asSlice((long) pendingSampleCount * 2L * Float.BYTES,
                    (long) copied * 2L * Float.BYTES)
                    .copyFrom(samples.asSlice((long) consumed * 2L * Float.BYTES,
                            (long) copied * 2L * Float.BYTES));
            pendingSampleCount += copied;
            consumed += copied;
            pendingCapturedNanos = capturedNanos;
            if (pendingSampleCount == OUTPUT_BLOCK_SAMPLES) {
                emitPendingBlock(false);
            }
        }
    }

    private void emitPendingBlock(boolean partial) {
        NativeSampleBlock block = blockPool.block(pendingSamples, pendingSampleCount,
                pendingFirstSampleIndex, pendingCapturedNanos);
        if (!output.offer(block)) {
            NativeSampleBlock dropped = output.poll();
            if (dropped != null) {
                dropped.release();
            }
            droppedBlocks++;
            if (!output.offer(block)) {
                droppedBlocks++;
                block.release();
            }
        }
        if (droppedBlocks > 0 && (droppedBlocks & 0x3f) == 0) {
            System.out.printf("Capture dropped %,d stale aggregated blocks because processing is behind%n", droppedBlocks);
        }
        pendingSamples = null;
        pendingSampleCount = 0;
    }

    public record Settings(String args, double sampleRateHz, double centerFrequencyHz,
            Map<String, Double> gains, Map<String, String> streamArgs,
            Map<String, String> deviceSettings) {}
}

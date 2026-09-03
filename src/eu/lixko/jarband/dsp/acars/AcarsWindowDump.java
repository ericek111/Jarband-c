package eu.lixko.jarband.dsp.acars;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Writes a resampled ACARS window to a file: the intermediate the chain used to run on, in the
 * shape {@link AcarsFileReplay} reads back.
 *
 * <p>The receiver no longer produces a window -- ACARS takes its channels from the 25 kHz raster
 * bank -- so this is a harness class only, used by the replay to derive a window from a full-band
 * capture and to name the result. It stays because the window arms are still the reference a
 * front-end change is measured against, and because a window is far cheaper to move off a remote
 * receiver than the SDR stream. What such a file fixes in place is the resample itself: window
 * center, width and msresamp quality cannot be re-tuned from it, only everything after them.
 *
 * <p>The file name carries the parameters in the same shape as the VDL2 reference captures
 * ({@code acars_c131687500_s480000.cs16}), so a replay never has to be told them by hand.
 *
 * <p>Writing happens on this dump's own thread. The queue blocks rather than drops when full: a
 * gap in a tuning capture is worse than a moment of back pressure, and at these rates the writer
 * is never the bottleneck. A write failure stops the dump instead of killing the receiver.
 */
public final class AcarsWindowDump implements AutoCloseable, Runnable {

    /** Sample format on disk. Both are little-endian interleaved I/Q, as the replay expects. */
    public enum Format {
        /** 16-bit signed, the format of the reference SDR captures. Half the size, ~90 dB of range. */
        CS16("cs16", 4),
        /** 32-bit float, bit-exact with what the chain saw. Use if the levels are ever in doubt. */
        CF32("cf32", 8);

        private final String extension;
        private final int bytesPerSample;

        Format(String extension, int bytesPerSample) {
            this.extension = extension;
            this.bytesPerSample = bytesPerSample;
        }

        public String extension() {
            return extension;
        }

        public int bytesPerSample() {
            return bytesPerSample;
        }

        public static Format parse(String value) {
            return switch (value.toLowerCase(Locale.ROOT)) {
                case "cs16", "s16", "int16" -> CS16;
                case "cf32", "f32", "float32", "float" -> CF32;
                default -> throw new IllegalArgumentException(
                        "acars.window_dump_format must be cs16 or cf32, got " + value);
            };
        }
    }

    private static final int QUEUE_CAPACITY = 64;
    private static final long CLOSE_DRAIN_MILLIS = 5_000;
    /** Matches {@code AcarsFileReplay}'s 1/32768 decode, so a cs16 round trip is unity gain. */
    private static final float S16_SCALE = 32768.0f;
    private static final byte[] POISON = new byte[0];

    private final Path path;
    private final Format format;
    private final int sampleRateHz;
    private final long limitSamples;
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final Thread writer;

    // Written on the ACARS thread, read by the status thread.
    private volatile long samplesWritten;
    private volatile long clippedSamples;
    private volatile boolean complete;
    private volatile boolean running = true;
    private volatile String failure;

    /**
     * @param path         file, or a prefix to which {@code _c<center>_s<rate>.<ext>} is appended
     * @param maxSeconds   stop after this much signal; 0 records until shutdown
     */
    public AcarsWindowDump(Path path, Format format, int sampleRateHz, int centerFrequencyHz,
                           double maxSeconds) throws IOException {
        this.path = resolvePath(path, format, sampleRateHz, centerFrequencyHz);
        this.format = format;
        this.sampleRateHz = sampleRateHz;
        this.limitSamples = maxSeconds > 0 ? (long) (maxSeconds * sampleRateHz) : Long.MAX_VALUE;
        Path parent = this.path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        this.writer = Thread.ofPlatform().name("jarband-acars-dump").start(this);
    }

    public Path path() {
        return path;
    }

    /** True once {@code maxSeconds} has been reached or a write failed; the file is then closed. */
    public boolean isComplete() {
        return complete;
    }

    /** Appends one resampled window block. Called from the ACARS thread, in block order. */
    public void write(MemorySegment samples, int sampleCount) {
        if (complete || sampleCount <= 0) {
            return;
        }
        if (failure != null) {
            finish();
            return;
        }
        int count = (int) Math.min(sampleCount, limitSamples - samplesWritten);
        byte[] bytes = new byte[count * format.bytesPerSample()];
        if (format == Format.CS16) {
            encodeCs16(samples, count, bytes);
        } else {
            encodeCf32(samples, count, bytes);
        }
        samplesWritten += count;
        try {
            queue.put(bytes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finish();
            return;
        }
        if (samplesWritten >= limitSamples) {
            finish();
        }
    }

    private void encodeCs16(MemorySegment samples, int count, byte[] bytes) {
        int offset = 0;
        for (int n = 0; n < count * 2; n++) {
            float value = samples.getAtIndex(ValueLayout.JAVA_FLOAT, n);
            int scaled = Math.round(value * S16_SCALE);
            if (scaled > Short.MAX_VALUE) {
                scaled = Short.MAX_VALUE;
                clippedSamples++;
            } else if (scaled < Short.MIN_VALUE) {
                scaled = Short.MIN_VALUE;
                clippedSamples++;
            }
            bytes[offset++] = (byte) scaled;
            bytes[offset++] = (byte) (scaled >>> 8);
        }
    }

    private void encodeCf32(MemorySegment samples, int count, byte[] bytes) {
        int offset = 0;
        for (int n = 0; n < count * 2; n++) {
            int bits = Float.floatToRawIntBits(samples.getAtIndex(ValueLayout.JAVA_FLOAT, n));
            bytes[offset++] = (byte) bits;
            bytes[offset++] = (byte) (bits >>> 8);
            bytes[offset++] = (byte) (bits >>> 16);
            bytes[offset++] = (byte) (bits >>> 24);
        }
    }

    /** One line for the periodic status block: how much is on disk and whether it is still going. */
    public String status() {
        double seconds = samplesWritten / (double) sampleRateHz;
        String state;
        if (failure != null) {
            state = "FAILED: " + failure;
        } else if (complete) {
            state = "complete";
        } else if (limitSamples == Long.MAX_VALUE) {
            state = "recording";
        } else {
            state = String.format(Locale.ROOT, "recording, %.0f%% of %.0f s",
                    100.0 * samplesWritten / limitSamples, limitSamples / (double) sampleRateHz);
        }
        return String.format(Locale.ROOT, "%n  window dump %s: %.1f s, %,.1f MiB, %,d clipped, %s",
                path, seconds, samplesWritten * (double) format.bytesPerSample() / (1 << 20),
                clippedSamples, state);
    }

    @Override
    public void close() {
        finish();
    }

    private void finish() {
        if (!complete) {
            complete = true;
            running = false;
            queue.offer(POISON);
            try {
                writer.join(CLOSE_DRAIN_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            System.out.print(status());
            System.out.println();
            System.out.printf(Locale.ROOT, "  replay with: AcarsFileReplay window=%s out=<prefix>%n", path);
        }
    }

    @Override
    public void run() {
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(path), 1 << 20)) {
            while (true) {
                byte[] bytes = queue.poll(200, TimeUnit.MILLISECONDS);
                if (bytes == POISON) {
                    break;
                }
                if (bytes == null) {
                    if (!running) {
                        break;
                    }
                    continue;
                }
                out.write(bytes);
            }
        } catch (IOException e) {
            failure = e.toString();
            System.err.println("ACARS window dump write failed, stopping dump: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Path resolvePath(Path path, Format format, int sampleRateHz, int centerFrequencyHz) {
        String name = path.getFileName().toString();
        if (name.endsWith(".cs16") || name.endsWith(".cf32")) {
            return path;
        }
        return path.resolveSibling(String.format(Locale.ROOT, "%s_c%d_s%d.%s",
                name, centerFrequencyHz, sampleRateHz, format.extension()));
    }
}

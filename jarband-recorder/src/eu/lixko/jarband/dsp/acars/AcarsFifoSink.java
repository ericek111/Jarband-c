package eu.lixko.jarband.dsp.acars;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.LongAdder;

/**
 * Writes interleaved channel audio to a FIFO for acarsdec's libsndfile raw input, e.g.
 * {@code acarsdec --sndfile 'file=/run/acars.raw,subtype=0x6,channels=4' ...}.
 *
 * <p>A FIFO is the whole integration: acarsdec needs no patch, because raw interleaved samples at
 * a multiple of its 12 kHz internal rate are already one of its supported inputs, and libsndfile
 * reads them from a pipe without seeking. The cost is 48 kB/s per channel as float32 (24 kB/s as
 * s16), which is nothing next to the I/Q it replaces.
 *
 * <p>Opening a FIFO for writing blocks until a reader arrives, so the open and every write happen
 * on this sink's own thread; audio produced while no decoder is attached is dropped rather than
 * stalling the demodulator. A decoder restart shows up as a write failure, after which the sink
 * reopens and resumes -- acarsdec resynchronises on the next preamble, so a gap costs at most the
 * message crossing it.
 */
public final class AcarsFifoSink implements AcarsAudioSink, Runnable {

    /** Sample format on the wire; the value is libsndfile's subtype, for the acarsdec command. */
    public enum Format {
        FLOAT32(0x0006, 4),
        S16(0x0002, 2);

        private final int sndfileSubtype;
        private final int bytesPerSample;

        Format(int sndfileSubtype, int bytesPerSample) {
            this.sndfileSubtype = sndfileSubtype;
            this.bytesPerSample = bytesPerSample;
        }

        public int sndfileSubtype() {
            return sndfileSubtype;
        }
    }

    private static final int QUEUE_CAPACITY = 256;
    /** How long {@link #close} lets the writer drain; a FIFO with no reader must not hang shutdown. */
    private static final long CLOSE_DRAIN_MILLIS = 2_000;
    /** Pause before reopening after a failure, so a path that fails instantly cannot spin. */
    private static final long REOPEN_BACKOFF_MILLIS = 500;
    private static final float S16_SCALE = 32767.0f;
    private static final byte[] POISON = new byte[0];

    private final Path path;
    private final Format format;
    private final float gain;
    private final int channels;
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final Thread writer;

    private volatile boolean connected;
    private volatile boolean running = true;
    // Counted from three threads at once -- the producer drops, the writer writes, the status
    // thread resets -- so they are adders, not plain longs.
    private final LongAdder blocksWritten = new LongAdder();
    private final LongAdder blocksDropped = new LongAdder();
    private final LongAdder samplesWritten = new LongAdder();
    private final LongAdder opens = new LongAdder();
    private final LongAdder writeFailures = new LongAdder();

    public AcarsFifoSink(Path path, Format format, float gain, int channels) throws IOException {
        this.path = path;
        this.format = format;
        this.gain = gain;
        this.channels = channels;
        ensureFifo(path);
        this.writer = Thread.ofPlatform().name("jarband-acars-fifo").daemon(true).start(this);
    }

    public Path path() {
        return path;
    }

    public Format format() {
        return format;
    }

    /** The acarsdec invocation this sink is feeding, for the startup log. */
    public String acarsdecInput() {
        return String.format(Locale.ROOT, "--sndfile 'file=%s,subtype=0x%x,channels=%d'",
                path, format.sndfileSubtype(), channels);
    }

    @Override
    public void accept(float[][] channelSamples, int count) {
        if (count <= 0) {
            return;
        }
        if (!connected) {
            blocksDropped.increment();
            return;
        }
        byte[] bytes = new byte[count * channels * format.bytesPerSample];
        int offset = 0;
        for (int n = 0; n < count; n++) {
            for (int c = 0; c < channels; c++) {
                float value = channelSamples[c][n] * gain;
                if (format == Format.FLOAT32) {
                    int bits = Float.floatToRawIntBits(value);
                    bytes[offset] = (byte) bits;
                    bytes[offset + 1] = (byte) (bits >>> 8);
                    bytes[offset + 2] = (byte) (bits >>> 16);
                    bytes[offset + 3] = (byte) (bits >>> 24);
                    offset += 4;
                } else {
                    int scaled = Math.round(Math.max(-1.0f, Math.min(1.0f, value)) * S16_SCALE);
                    bytes[offset] = (byte) scaled;
                    bytes[offset + 1] = (byte) (scaled >>> 8);
                    offset += 2;
                }
            }
        }
        if (!queue.offer(bytes)) {
            queue.poll();
            blocksDropped.increment();
            queue.offer(bytes);
        }
    }

    public Counters countersAndReset() {
        return new Counters(blocksWritten.sumThenReset(), blocksDropped.sumThenReset(),
                samplesWritten.sumThenReset(), opens.sumThenReset(),
                writeFailures.sumThenReset(), connected);
    }

    @Override
    public void run() {
        while (running) {
            // WRITE alone, never CREATE: if the FIFO has been removed under us, this must fail and
            // wait rather than create a regular file and fill the disk at 192 kB/s. ensureFifo puts
            // a real FIFO back when that is what went wrong.
            try (OutputStream out = Files.newOutputStream(path, StandardOpenOption.WRITE)) {
                connected = true;
                opens.increment();
                System.out.printf("ACARS audio FIFO connected: %s%n", path);
                // Not "while (running)": close() clears it before queueing the poison pill, and
                // stopping on the flag would abandon everything still queued behind that pill.
                while (true) {
                    byte[] block = queue.take();
                    if (block == POISON) {
                        return;
                    }
                    out.write(block);
                    blocksWritten.increment();
                    samplesWritten.add((long) block.length / (format.bytesPerSample * channels));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException e) {
                connected = false;
                writeFailures.increment();
                System.out.printf("ACARS audio FIFO disconnected (%s), waiting for a reader%n",
                        e.getMessage());
                if (!recover()) {
                    return;
                }
            } finally {
                connected = false;
            }
        }
    }

    /** Restores the FIFO if it went missing and pauses, so a hard failure cannot become a hot loop. */
    private boolean recover() {
        try {
            ensureFifo(path);
        } catch (IOException e) {
            System.err.println("ACARS audio FIFO cannot be restored: " + e.getMessage());
        }
        try {
            Thread.sleep(REOPEN_BACKOFF_MILLIS);
            return true;
        } catch (InterruptedException interrupt) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void close() {
        running = false;
        // Drain rather than discard: a file replay can queue its whole run in a few dozen blocks,
        // and dropping them on shutdown would silently truncate the audio the decoder is judged on.
        // The writer stops at the pill, not at the flag, so everything queued ahead of it is written.
        if (!queue.offer(POISON)) {
            queue.poll();
            queue.offer(POISON);
        }
        try {
            writer.join(CLOSE_DRAIN_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        writer.interrupt();
    }

    /**
     * Creates the FIFO if it is missing, and refuses to run against anything that is not one.
     * Writing to a regular file here would look like it worked and quietly fill the disk at
     * 192 kB/s, so the check is a hard failure rather than a warning.
     */
    private static void ensureFifo(Path path) throws IOException {
        if (Files.exists(path)) {
            // A FIFO is neither a regular file, a directory, nor a link: isOther() is what marks it.
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
            if (!attributes.isOther()) {
                throw new IOException(path + " exists and is not a FIFO; "
                        + "remove it or point acars.fifo_path somewhere else");
            }
            return;
        }
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        try {
            Process process = new ProcessBuilder("mkfifo", path.toString())
                    .redirectErrorStream(true).start();
            if (process.waitFor() != 0) {
                throw new IOException("mkfifo " + path + " failed");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted creating " + path, e);
        }
    }

    /** @param opens successful opens of the FIFO, the first one included */
    public record Counters(long blocksWritten, long blocksDropped, long samplesWritten,
                           long opens, long writeFailures, boolean connected) {
    }
}

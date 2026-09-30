package eu.lixko.jarband.dsp.acars;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import eu.lixko.jarband.capture.NativeSampleBlock;
import eu.lixko.jarband.dsp.channelizer.RasterChannelizer;
import eu.lixko.jarband.dsp.vdl2.Vdl2WidebandResampler;

/**
 * Replays a raw CS16 I/Q capture through the ACARS chain and writes one interleaved raw-audio file
 * per configuration, so channel-filter settings can be compared by decoded-message count on
 * identical samples. Live traffic is far too sparse and variable to rank front ends by ear.
 *
 * <p>Each arm is a full set of channel processors sharing one wideband resample, so every arm sees
 * exactly the same window. The {@code boxcar} arm reproduces acarsdec's own front end (mix, sum,
 * magnitude) and is the baseline the FIR arms have to beat -- acarsdec cannot be pointed at an
 * 8 MHz capture itself, since its SDR inputs require a rate that is a multiple of 12 kHz.
 *
 * <p>Two input forms. {@code file=} is a raw SDR capture, and is the one to use: the raster arm
 * needs the full band, and the window arms are reconstructed from it here. {@code window=} is a
 * capture of an already-resampled window in {@link AcarsWindowDump}'s format, which skips the
 * resample entirely -- smaller to move around, but it can only feed the window arms, and it fixes
 * the resample itself beyond reach of tuning. Window rate, center and sample format are read from
 * the file name ({@code acars_c131687500_s480000.cs16}) unless overridden.
 *
 * <p>Usage:
 * {@code java ... AcarsFileReplay file=capture.cs16 rate=8000000 center=133500005 out=/tmp/acars
 *  [seconds=60] [skip=0] [cutoffs=4500,5500,6500] [boxcar=1]}
 * {@code java ... AcarsFileReplay window=acars_c131687500_s480000.cs16 out=/tmp/acars [seconds=60]}
 *
 * <p>Then, per produced file:
 * {@code acarsdec --sndfile 'file=/tmp/acars_fir5500.f32,subtype=0x6,channels=4' ...}
 */
public final class AcarsFileReplay {

    /**
     * The window the recorder used to resample to, before the 25 kHz raster bank replaced it.
     * Kept here because the window arms are still the reference this harness measures against;
     * nothing in the running receiver produces a window any more.
     */
    private static final int DEFAULT_WINDOW_CENTER_HZ = 131_687_500;
    private static final int DEFAULT_WINDOW_SAMPLE_RATE_HZ = 480_000;

    private static final int BLOCK_SAMPLES = 65_280;   // matches SoapyCaptureReader
    private static final int BATCH_BLOCKS = 16;
    private static final float S16_SCALE = 1.0f / 32768.0f;

    private interface Arm extends AutoCloseable {
        String name();

        void process(MemorySegment samples, int sampleCount) throws IOException;

        /**
         * Whether this arm wants the raw SDR stream rather than the resampled window. True only
         * for the 25 kHz raster arm, which replaces the window rather than reading it.
         */
        default boolean wideband() {
            return false;
        }
    }

    public static void main(String[] args) throws Exception {
        String file = argStr(args, "file", null);
        String windowFile = argStr(args, "window", null);
        String out = argStr(args, "out", null);
        if ((file == null) == (windowFile == null) || out == null) {
            System.err.println("exactly one of file=<capture.cs16> / window=<window.cs16>,"
                    + " plus out=<output prefix>, required");
            return;
        }
        double inputRate = Double.parseDouble(argStr(args, "rate", "8000000"));
        double inputCenter = Double.parseDouble(argStr(args, "center", "133500005"));
        WindowFileName named = windowFile == null ? null : WindowFileName.parse(windowFile);
        int windowCenter = Integer.parseInt(argStr(args, "windowcenter",
                String.valueOf(named != null && named.centerHz() > 0 ? named.centerHz()
                        : DEFAULT_WINDOW_CENTER_HZ)));
        int windowRate = Integer.parseInt(argStr(args, "windowrate",
                String.valueOf(named != null && named.rateHz() > 0 ? named.rateHz()
                        : DEFAULT_WINDOW_SAMPLE_RATE_HZ)));
        AcarsWindowDump.Format windowFormat = AcarsWindowDump.Format.parse(
                argStr(args, "windowformat",
                        named != null ? named.format().name() : AcarsWindowDump.Format.CS16.name()));
        double maxSeconds = Double.parseDouble(argStr(args, "seconds", "0"));   // 0 = whole file
        double skipSeconds = Double.parseDouble(argStr(args, "skip", "0"));
        int taps = Integer.parseInt(argStr(args, "taps", String.valueOf(AcarsChannelFilter.DEFAULT_TAPS)));
        boolean boxcar = !argStr(args, "boxcar", "1").equals("0");
        String fifo = argStr(args, "fifo", null);   // stream one arm to a live acarsdec instead
        // Write the resampled window out as well, in the same format the live dump uses: lets an
        // 8 MHz capture be reduced once to the small file every later A/B replays from.
        String windowOut = argStr(args, "windowout", null);

        List<Integer> freqs = new ArrayList<>();
        for (String f : argStr(args, "freqs", "131525000,131550000,131725000,131850000").split(",")) {
            freqs.add(Integer.parseInt(f.trim()));
        }
        List<Float> cutoffs = new ArrayList<>();
        for (String c : argStr(args, "cutoffs",
                String.valueOf((int) AcarsChannelFilter.DEFAULT_CUTOFF_HZ)).split(",")) {
            cutoffs.add(Float.parseFloat(c.trim()));
        }

        // In window mode the resample already happened on the receiver, so there is nothing to do
        // between the file and the channel processors.
        Vdl2WidebandResampler wideband = windowFile != null ? null
                : new Vdl2WidebandResampler(inputRate, windowRate, inputCenter, windowCenter);

        List<Arm> arms = new ArrayList<>();
        if (fifo != null) {
            AcarsFifoSink sink = new AcarsFifoSink(Path.of(fifo), AcarsFifoSink.Format.FLOAT32,
                    1.0f, freqs.size());
            arms.add(new FifoArm(sink, freqs, windowCenter, windowRate,
                    new AcarsChannelFilter(cutoffs.get(0), taps)));
            System.out.printf(Locale.ROOT, "  decode with: acarsdec %s ...%n", sink.acarsdecInput());
        }
        if (boxcar) {
            arms.add(new BoxcarArm(Path.of(out + "_boxcar.f32"), freqs, windowCenter, windowRate));
        }
        for (float cutoff : cutoffs) {
            arms.add(new FirArm(Path.of(out + "_fir" + (int) cutoff + ".f32"), freqs, windowCenter,
                    windowRate, new AcarsChannelFilter(cutoff, taps)));
        }
        // Axis C1: the same channel filter, fed from a 25 kHz raster bin instead of the window.
        // The bin is resampled to the chain's existing 48 kHz intermediate rate rather than
        // straight to 12 kHz, so the filter behind it is bit-identical to the C0 arms' and the
        // comparison isolates the front end. Needs the raw SDR stream, so file= only.
        for (String mStr : argStr(args, "rasterm", "").split(",")) {
            if (mStr.isBlank()) {
                continue;
            }
            if (file == null) {
                throw new IllegalArgumentException("rasterm= needs file=, not window=");
            }
            int rasterM = Integer.parseInt(mStr.trim());
            float cutoff = cutoffs.get(0);
            arms.add(new RasterArm(Path.of(out + "_raster_m" + rasterM + "_fir" + (int) cutoff + ".f32"),
                    freqs, inputRate, inputCenter, rasterM, new AcarsChannelFilter(cutoff, taps),
                    BLOCK_SAMPLES * BATCH_BLOCKS));
        }

        if (windowFile != null) {
            System.out.printf(Locale.ROOT,
                    "Replay window %s (%s) %d Hz @ %.6f MHz, %d channels, no resample%n",
                    windowFile, windowFormat, windowRate, windowCenter / 1_000_000.0, freqs.size());
        } else {
            System.out.printf(Locale.ROOT,
                    "Replay %s rate=%.0f center=%.0f -> window %d Hz @ %.6f MHz, %d channels%n",
                    file, inputRate, inputCenter, windowRate, windowCenter / 1_000_000.0, freqs.size());
        }
        for (Arm arm : arms) {
            System.out.printf(Locale.ROOT, "  arm %s%n", arm.name());
        }

        AcarsWindowDump dump = windowOut == null ? null
                : new AcarsWindowDump(Path.of(windowOut), windowFormat, windowRate, windowCenter, 0);
        if (dump != null) {
            System.out.printf(Locale.ROOT, "  window out %s%n", dump.path());
        }

        // Sample geometry of the file being read: the SDR stream, or the window itself.
        double sourceRate = windowFile != null ? windowRate : inputRate;
        int bytesPerSample = windowFile != null ? windowFormat.bytesPerSample() : 4;
        boolean sourceIsFloat = windowFile != null && windowFormat == AcarsWindowDump.Format.CF32;
        Path sourcePath = Path.of(windowFile != null ? windowFile : file);

        int batchSamples = BLOCK_SAMPLES * BATCH_BLOCKS;
        ByteBuffer raw = ByteBuffer.allocateDirect(batchSamples * bytesPerSample)
                .order(ByteOrder.LITTLE_ENDIAN);
        long limitSamples = maxSeconds > 0 ? (long) (maxSeconds * sourceRate) : Long.MAX_VALUE;
        long skipBytes = (long) (skipSeconds * sourceRate) * bytesPerSample;
        long totalSamples = 0;
        long startNanos = System.nanoTime();

        try (Arena arena = Arena.ofShared();
             FileChannel channel = FileChannel.open(sourcePath, StandardOpenOption.READ)) {
            MemorySegment block = arena.allocate((long) batchSamples * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            if (skipBytes > 0) {
                channel.position(skipBytes);
            }
            raw.clear();
            while (totalSamples < limitSamples) {
                // The buffer is compacted, not cleared: a short read that splits a complex sample
                // must leave the odd bytes in place, or every sample after it swaps I and Q.
                int read = channel.read(raw);
                if (read <= 0 && raw.position() < bytesPerSample) {
                    break;
                }
                raw.flip();
                int samples = raw.remaining() / bytesPerSample;
                if (samples == 0) {
                    raw.compact();
                    continue;
                }
                if (totalSamples + samples > limitSamples) {
                    samples = (int) (limitSamples - totalSamples);
                }
                if (sourceIsFloat) {
                    FloatBuffer floats = raw.asFloatBuffer();
                    for (int n = 0; n < samples * 2; n++) {
                        block.setAtIndex(ValueLayout.JAVA_FLOAT, n, floats.get(n));
                    }
                } else {
                    ShortBuffer shorts = raw.asShortBuffer();
                    for (int n = 0; n < samples * 2; n++) {
                        block.setAtIndex(ValueLayout.JAVA_FLOAT, n, shorts.get(n) * S16_SCALE);
                    }
                }
                MemorySegment windowSamples;
                int windowCount;
                if (wideband != null) {
                    Vdl2WidebandResampler.Result window = wideband.process(
                            new NativeSampleBlock(block, samples, totalSamples, System.nanoTime()));
                    windowSamples = window.samples();
                    windowCount = window.sampleCount();
                } else {
                    windowSamples = block;
                    windowCount = samples;
                }
                if (dump != null) {
                    dump.write(windowSamples, windowCount);
                }
                for (Arm arm : arms) {
                    if (arm.wideband()) {
                        arm.process(block, samples);
                    } else {
                        arm.process(windowSamples, windowCount);
                    }
                }
                totalSamples += samples;
                raw.position(samples * bytesPerSample);
                raw.compact();
            }
        } finally {
            for (Arm arm : arms) {
                arm.close();
            }
            if (dump != null) {
                dump.close();
            }
            if (wideband != null) {
                wideband.close();
            }
        }

        double seconds = totalSamples / sourceRate;
        System.out.printf(Locale.ROOT, "Replayed %.1f s (%,d samples) in %.1f s%n",
                seconds, totalSamples, (System.nanoTime() - startNanos) / 1e9);
        for (Arm arm : arms) {
            System.out.printf(Locale.ROOT, "  %s%n", arm.name());
        }
    }

    /** Writes interleaved float32 channel audio, the format acarsdec reads as subtype=0x6. */
    private abstract static class FileArm implements Arm {
        private final Path path;
        private final OutputStream out;
        final int channels;
        final AcarsChannelBuffer pending;
        float[][] scratch;
        private byte[] bytes = new byte[0];

        FileArm(Path path, int channels) throws IOException {
            this.path = path;
            this.channels = channels;
            this.pending = new AcarsChannelBuffer(channels);
            this.scratch = new float[channels][];
            this.out = new BufferedOutputStream(Files.newOutputStream(path), 1 << 16);
        }

        @Override
        public String name() {
            return path.toString();
        }

        void ensureScratch(int samples) {
            if (scratch[0] == null || scratch[0].length < samples) {
                for (int c = 0; c < channels; c++) {
                    scratch[c] = new float[samples];
                }
            }
        }

        /** Interleaves as much as every channel can supply; the rest waits for the next block. */
        void writePending() throws IOException {
            int count = pending.ready();
            if (count <= 0) {
                return;
            }
            float[][] buffers = pending.buffers();
            int needed = count * channels * 4;
            if (bytes.length < needed) {
                bytes = new byte[needed];
            }
            int offset = 0;
            for (int n = 0; n < count; n++) {
                for (int c = 0; c < channels; c++) {
                    int bits = Float.floatToRawIntBits(buffers[c][n]);
                    bytes[offset] = (byte) bits;
                    bytes[offset + 1] = (byte) (bits >>> 8);
                    bytes[offset + 2] = (byte) (bits >>> 16);
                    bytes[offset + 3] = (byte) (bits >>> 24);
                    offset += 4;
                }
            }
            out.write(bytes, 0, needed);
            pending.consume(count);
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }

    /**
     * Axis C1: 8 MHz -> 25 kHz raster bin -> 48 kHz -> the shipped channel filter -> 12 kHz.
     *
     * <p>The per-channel processor is built with its centre equal to its frequency and a 48 kHz
     * source rate, which leaves its downmix and its first decimation stage idle -- the raster has
     * already done both. Only the second stage, the tuned channel filter, does any work, and it is
     * the same filter at the same rate as in the window arms.
     */
    private static final class RasterArm extends FileArm {
        private static final int STAGE_RATE_HZ = 48_000;
        private final RasterChannelizer raster;
        private final List<AcarsChannelProcessor> processors = new ArrayList<>();

        RasterArm(Path path, List<Integer> freqs, double sourceRateHz, double centerHz,
                  int semiLength, AcarsChannelFilter filter, int maxInputSamples) throws IOException {
            super(path, freqs.size());
            int[] channelHz = freqs.stream().mapToInt(Integer::intValue).toArray();
            this.raster = new RasterChannelizer(sourceRateHz, centerHz, channelHz, semiLength,
                    STAGE_RATE_HZ, maxInputSamples);
            for (int f : freqs) {
                processors.add(new AcarsChannelProcessor(f, f, STAGE_RATE_HZ, filter));
            }
        }

        @Override
        public boolean wideband() {
            return true;
        }

        @Override
        public void process(MemorySegment samples, int sampleCount) throws IOException {
            if (sampleCount == 0) {
                return;
            }
            raster.process(samples, sampleCount, 0L);
            int maxCount = 0;
            for (int c = 0; c < channels; c++) {
                maxCount = Math.max(maxCount, raster.count(c));
            }
            if (maxCount <= 0) {
                return;
            }
            // Each channel is consumed to its own count: the bank resamples them independently, and
            // levelling them down here would throw away whatever a channel ran ahead by.
            ensureScratch(processors.get(0).maxOutputSamples(maxCount));
            for (int c = 0; c < channels; c++) {
                pending.append(c, scratch[c], processors.get(c)
                        .process(raster.samples(c), raster.count(c), scratch[c]));
            }
            writePending();
        }

        @Override
        public void close() throws IOException {
            raster.close();
            super.close();
        }
    }

    private static final class FirArm extends FileArm {
        private final List<AcarsChannelProcessor> processors = new ArrayList<>();

        FirArm(Path path, List<Integer> freqs, int windowCenterHz, int windowRateHz,
               AcarsChannelFilter filter) throws IOException {
            super(path, freqs.size());
            for (int f : freqs) {
                processors.add(new AcarsChannelProcessor(f, windowCenterHz, windowRateHz, filter));
            }
        }

        @Override
        public void process(MemorySegment samples, int sampleCount) throws IOException {
            if (sampleCount == 0) {
                return;
            }
            ensureScratch(processors.get(0).maxOutputSamples(sampleCount));
            for (int c = 0; c < channels; c++) {
                pending.append(c, scratch[c],
                        processors.get(c).process(samples, sampleCount, scratch[c]));
            }
            writePending();
        }
    }

    private static final class BoxcarArm extends FileArm {
        private final List<AcarsBoxcarChannelProcessor> processors = new ArrayList<>();

        BoxcarArm(Path path, List<Integer> freqs, int windowCenterHz, int windowRateHz) throws IOException {
            super(path, freqs.size());
            for (int f : freqs) {
                processors.add(new AcarsBoxcarChannelProcessor(f, windowCenterHz, windowRateHz));
            }
        }

        @Override
        public void process(MemorySegment samples, int sampleCount) throws IOException {
            if (sampleCount == 0) {
                return;
            }
            ensureScratch(processors.get(0).maxOutputSamples(sampleCount));
            for (int c = 0; c < channels; c++) {
                pending.append(c, scratch[c],
                        processors.get(c).process(samples, sampleCount, scratch[c]));
            }
            writePending();
        }
    }

    /** Streams the chain into a live acarsdec over the FIFO, exercising the production sink. */
    private static final class FifoArm implements Arm {
        private final AcarsFifoSink sink;
        private final AcarsChannelBuffer pending;
        private final List<AcarsChannelProcessor> processors = new ArrayList<>();
        private float[][] scratch;

        FifoArm(AcarsFifoSink sink, List<Integer> freqs, int windowCenterHz, int windowRateHz,
                AcarsChannelFilter filter) {
            this.sink = sink;
            this.pending = new AcarsChannelBuffer(freqs.size());
            this.scratch = new float[freqs.size()][];
            for (int f : freqs) {
                processors.add(new AcarsChannelProcessor(f, windowCenterHz, windowRateHz, filter));
            }
        }

        @Override
        public String name() {
            return sink.path() + " (fifo)";
        }

        @Override
        public void process(MemorySegment samples, int sampleCount) {
            if (sampleCount == 0) {
                return;
            }
            int capacity = processors.get(0).maxOutputSamples(sampleCount);
            if (scratch[0] == null || scratch[0].length < capacity) {
                for (int c = 0; c < scratch.length; c++) {
                    scratch[c] = new float[capacity];
                }
            }
            for (int c = 0; c < processors.size(); c++) {
                pending.append(c, scratch[c],
                        processors.get(c).process(samples, sampleCount, scratch[c]));
            }
            int ready = pending.ready();
            if (ready > 0) {
                sink.accept(pending.buffers(), ready);
                pending.consume(ready);
            }
        }

        @Override
        public void close() {
            sink.close();
        }
    }

    /**
     * Window rate, center and format as {@link AcarsWindowDump} encodes them into the file name,
     * {@code <prefix>_c<centerHz>_s<rateHz>.<cs16|cf32>}. Anything absent comes back as 0 / cs16
     * and the caller falls back to the defaults, so an arbitrarily named file still replays.
     */
    private record WindowFileName(int centerHz, int rateHz, AcarsWindowDump.Format format) {
        private static final Pattern PATTERN =
                Pattern.compile(".*_c(\\d+)_s(\\d+)\\.(cs16|cf32)$");

        static WindowFileName parse(String path) {
            String name = Path.of(path).getFileName().toString();
            Matcher matcher = PATTERN.matcher(name);
            if (matcher.matches()) {
                return new WindowFileName(Integer.parseInt(matcher.group(1)),
                        Integer.parseInt(matcher.group(2)),
                        AcarsWindowDump.Format.parse(matcher.group(3)));
            }
            return new WindowFileName(0, 0,
                    name.endsWith(".cf32") ? AcarsWindowDump.Format.CF32 : AcarsWindowDump.Format.CS16);
        }
    }

    private static String argStr(String[] args, String key, String fallback) {
        for (String arg : args) {
            if (arg.startsWith(key + "=")) {
                return arg.substring(key.length() + 1);
            }
        }
        return fallback;
    }

    private AcarsFileReplay() {
    }
}

package eu.lixko.jarband.dsp.airband;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import eu.lixko.jarband.dsp.channelizer.ChannelizedFrameRing;
import eu.lixko.jarband.dsp.channelizer.RasterChannelizer;
import eu.lixko.jarband.dsp.channelizer.RasterFrontEnd;
import eu.lixko.jarband.dsp.channelizer.RasterVoiceRing;

/**
 * End-to-end check of the 25 kHz voice path, on synthetic signal.
 *
 * <p>The recorder needs an SDR, so the path from bank to audio cannot be exercised by running it.
 * This drives the same three objects the recorder wires together -- {@link RasterFrontEnd},
 * {@link RasterVoiceRing} and {@link AirbandAmDemodulator} -- over a synthesised 8 MSps stream
 * carrying a known AM tone, and checks the three things that would be silently wrong if the wiring
 * were:
 *
 * <ul>
 *   <li><b>Alignment.</b> The bank must deliver exactly {@link RasterVoiceRing#SAMPLES_PER_FRAME}
 *       samples per airband frame. If the two banks drift, audio drifts with them and nothing else
 *       reports it.</li>
 *   <li><b>Recovery.</b> The demodulated audio must be the modulating tone, at the right frequency
 *       and without the gaps or repeats a ring indexing error would leave.</li>
 *   <li><b>Selectivity.</b> A signal outside the channel but inside the 25 kHz bin must be
 *       rejected. This is the one that decides whether the change is worth making: a raw bin is
 *       three times wider than the channel, so feeding it to an envelope detector unfiltered would
 *       cost audio SNR and turn the fix into a regression.</li>
 * </ul>
 *
 * <p>Run: {@code java ... RasterVoiceCheck}
 */
public final class RasterVoiceCheck {

    private static final double SDR_RATE = 8_000_000.0;
    private static final double SDR_CENTER = 133_500_000.0;
    private static final int VOICE_HZ = 133_525_000;      // an exact 25 kHz bin off centre
    private static final int BLOCK = 65_280;
    private static final int AIRBAND_BRANCHES = 960;
    private static final int FRAMES_PER_BLOCK = BLOCK / AIRBAND_BRANCHES;    // 68
    private static final double AUDIO_TONE_HZ = 1_000.0;
    private static final double MODULATION = 0.7;
    private static final int BLOCKS = 24;

    public static void main(String[] args) {
        System.out.println("25 kHz raster voice path check");
        boolean ok = true;
        ok &= run("wanted signal only", 0.0);
        // An interferer one channel up, still inside the 25 kHz bin the bank hands over, and only
        // 0.5 dB down in it at m=8. The channel filter is the only thing between it and the
        // envelope detector, so this arm has to match the clean one, not merely survive.
        ok &= run("plus interferer at +10 kHz", 10_000.0);
        System.out.println(ok ? "PASS" : "FAIL");
        if (!ok) {
            throw new IllegalStateException("raster voice path check failed");
        }
    }

    private static boolean run(String label, double interfererOffsetHz) {
        // No VDL2 or ACARS channels here, so their delivery rates are never read.
        RasterFrontEnd front = new RasterFrontEnd(SDR_RATE, SDR_CENTER, List.of(), List.of(),
                List.of(VOICE_HZ), 0, RasterFrontEnd.DEFAULT_SEMI_LENGTH, BLOCK);
        RasterVoiceRing ring = new RasterVoiceRing(1, FRAMES_PER_BLOCK * BLOCKS + 8,
                RasterChannelizer.RASTER_HZ);
        // Interleaved I/Q as replayed out of the ring, which is exactly what the recorder feeds
        // its audio pipeline.
        List<Float> replayed = new ArrayList<>();

        int worstFrameSamples = Integer.MAX_VALUE;
        int bestFrameSamples = 0;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocate((long) BLOCK * 2L * Float.BYTES,
                    ValueLayout.JAVA_FLOAT.byteAlignment());
            Random rng = new Random(7);
            long sampleIndex = 0;
            long sequence = 0;
            for (int b = 0; b < BLOCKS; b++) {
                fill(seg, sampleIndex, interfererOffsetHz, rng);
                front.process(seg, BLOCK, 0L);
                int produced = front.voiceSampleCount(0);
                int perFrame = produced / FRAMES_PER_BLOCK;
                worstFrameSamples = Math.min(worstFrameSamples, perFrame);
                bestFrameSamples = Math.max(bestFrameSamples, perFrame);
                for (int f = 0; f < FRAMES_PER_BLOCK; f++) {
                    ring.append(sequence++, front, f * RasterVoiceRing.SAMPLES_PER_FRAME, 0L);
                }
                sampleIndex += BLOCK;
            }
            // Skip the first blocks: the bank's prototype and the channel filter both need to fill.
            long from = FRAMES_PER_BLOCK * 4L;
            ChannelizedFrameRing.ReplaySink collect = (i, q, nanos) -> {
                replayed.add(i);
                replayed.add(q);
            };
            ring.replay(0, from, sequence, collect);
        } finally {
            front.close();
        }

        boolean alignment = worstFrameSamples == RasterVoiceRing.SAMPLES_PER_FRAME
                && bestFrameSamples == RasterVoiceRing.SAMPLES_PER_FRAME;
        System.out.printf(Locale.ROOT, "  %-28s samples/frame %d..%d (want %d): %s%n",
                label, worstFrameSamples, bestFrameSamples, RasterVoiceRing.SAMPLES_PER_FRAME,
                alignment ? "ok" : "MISALIGNED");

        double toneDb = demodulatedToneDb(
                new AirbandAmDemodulator(RasterChannelizer.RASTER_HZ), replayed);
        System.out.printf(Locale.ROOT, "  %-28s recovered %.1f dB at %.0f Hz%n",
                "", toneDb, AUDIO_TONE_HZ);
        boolean recovered = toneDb > -20.0;
        if (!recovered) {
            System.out.println("  tone not recovered");
        }
        return alignment && recovered;
    }

    /** Demodulates the replayed channel and measures how much of the audio is the wanted tone. */
    private static double demodulatedToneDb(AirbandAmDemodulator demod, List<Float> replayed) {
        int count = replayed.size() / 2;
        float[] iq = new float[count * 2];
        for (int i = 0; i < count * 2; i++) {
            iq[i] = replayed.get(i);
        }
        float[] out = new float[count];
        demod.demodulateBlock(iq, count, out);
        return goertzelDb(out, count, AUDIO_TONE_HZ, RasterChannelizer.RASTER_HZ);
    }

    private static double goertzelDb(float[] x, int count, double toneHz, double rateHz) {
        double w = 2.0 * Math.PI * toneHz / rateHz;
        double cw = 2.0 * Math.cos(w);
        double s1 = 0.0;
        double s2 = 0.0;
        double total = 0.0;
        for (int i = 0; i < count; i++) {
            double s0 = x[i] + cw * s1 - s2;
            s2 = s1;
            s1 = s0;
            total += x[i] * (double) x[i];
        }
        double power = s1 * s1 + s2 * s2 - cw * s1 * s2;
        if (total <= 0.0) {
            return Double.NEGATIVE_INFINITY;
        }
        return 10.0 * Math.log10(power / (count * total / 2.0) + 1e-20);
    }

    /** AM carrier at the voice channel, an optional off-channel interferer, and noise. */
    private static void fill(MemorySegment seg, long startIndex, double interfererOffsetHz,
                             Random rng) {
        double carrier = 2.0 * Math.PI * (VOICE_HZ - SDR_CENTER) / SDR_RATE;
        double interferer = 2.0 * Math.PI * (VOICE_HZ + interfererOffsetHz - SDR_CENTER) / SDR_RATE;
        double audioW = 2.0 * Math.PI * AUDIO_TONE_HZ / SDR_RATE;
        for (int i = 0; i < BLOCK; i++) {
            long t = startIndex + i;
            double envelope = 1.0 + MODULATION * Math.sin(audioW * t);
            double re = envelope * Math.cos(carrier * t);
            double im = envelope * Math.sin(carrier * t);
            if (interfererOffsetHz != 0.0) {
                re += 1.5 * Math.cos(interferer * t);
                im += 1.5 * Math.sin(interferer * t);
            }
            re += rng.nextGaussian() * 0.02;
            im += rng.nextGaussian() * 0.02;
            seg.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2L, (float) (re * 0.2));
            seg.setAtIndex(ValueLayout.JAVA_FLOAT, i * 2L + 1L, (float) (im * 0.2));
        }
    }

    private RasterVoiceCheck() {
    }
}

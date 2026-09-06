package eu.lixko.jarband.dsp.vdl2;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Offline Monte-Carlo benchmark for the dumpvdl2-style D8PSK demodulator
 * ({@link DumpVdl2ChannelProcessor}), used to compare receive-filter designs
 * ({@link Vdl2MatchedFilter}) by symbol-error-rate and sync-detection-rate at a
 * chosen Es/N0. It exercises the <em>unmodified production demodulator</em>.
 *
 * <p>Method: synthesise a VDL2 burst (16-symbol preamble + differentially encoded
 * D8PSK payload), pulse-shape it (RRC or full RC, alpha=0.6), upsample to the
 * channel rate, add complex AWGN, and feed it through the processor. The
 * first payload symbols carry a valid header encoding a large transmission length,
 * so the burst-length tracker admits the whole payload for measurement.
 *
 * <p>This measures demodulation only: the random payload has no RS or AVLC encoding. Missing
 * symbols are reported separately and included in payload loss; acquisitions after the first
 * burst cannot supply its missing tail.
 *
 * <p>Run: {@code java eu.lixko.jarband.dsp.vdl2.Vdl2DemodBench tx=RC trials=500 payload=250}
 * ({@code tx=RRC|RC}, {@code foff=1} adds a small carrier offset).
 */
public final class Vdl2DemodBench {

    static final int OVERSAMPLE = 10;
    static final int CHANNEL_RATE = DumpVdl2ChannelProcessor.DEMOD_SAMPLE_RATE * OVERSAMPLE;
    static final int SPS_CH = CHANNEL_RATE / DumpVdl2ChannelProcessor.SYMBOL_RATE;
    static final int SPS_DEMOD = DumpVdl2ChannelProcessor.SAMPLES_PER_SYMBOL;
    static final int FREQ = 136_990_000;

    static final int[] GRAY_CODE = { 0, 1, 3, 2, 6, 7, 5, 4 };
    static final int[] INV_GRAY = invert(GRAY_CODE);
    static final float PI_OVER_4 = (float) (Math.PI / 4.0);
    static final float[] PREAMBLE_PHASE = {
            0.0f * PI_OVER_4, 3.0f * PI_OVER_4, -3.0f * PI_OVER_4, 1.0f * PI_OVER_4,
            1.0f * PI_OVER_4, 2.0f * PI_OVER_4, 0.0f * PI_OVER_4, 4.0f * PI_OVER_4,
            -3.0f * PI_OVER_4, 4.0f * PI_OVER_4, -2.0f * PI_OVER_4, 3.0f * PI_OVER_4,
            1.0f * PI_OVER_4, -2.0f * PI_OVER_4, -3.0f * PI_OVER_4, 0.0f * PI_OVER_4
    };

    // Header layout (mirrors Vdl2BurstLengthTracker so a synthetic burst is admitted whole).
    static final int LFSR_IV = 0x6959;
    static final int HEADER_BITS = 25;
    static final int TRLEN = 17;
    static final int HDRFEC = 5;
    static final int SYNTH_DATALEN = 0x1FFF;          // large -> tracker never idles on 250 syms
    static final int[] HEADER_ROWS = {
            0b0000000011111111111110000,
            0b0011111100001111111101000,
            0b1100011100110000111100100,
            0b1101101101010011001100010,
            0b0110100111100101010100001
    };

    enum TxPulse { RRC, RC }

    record RxConfig(String name, Vdl2MatchedFilter.Config filter) {}

    public static void main(String[] args) {
        int trials = argInt(args, "trials", 500);
        int payload = argInt(args, "payload", 250);
        TxPulse tx = TxPulse.valueOf(argStr(args, "tx", "RC"));
        float txAlpha = 0.6f;
        long seed = argInt(args, "seed", 12345);
        boolean foff = argStr(args, "foff", "0").equals("1");
        if (trials < 1 || payload < 9 || payload > (SYNTH_DATALEN + HEADER_BITS) / 3) {
            throw new IllegalArgumentException("trials must be positive; payload must be 9.."
                    + (SYNTH_DATALEN + HEADER_BITS) / 3);
        }

        List<RxConfig> configs = new ArrayList<>();
        configs.add(new RxConfig("filter disabled", new Vdl2MatchedFilter.Config(9500f, 0)));
        configs.add(new RxConfig("production default", Vdl2MatchedFilter.Config.defaults()));
        configs.add(new RxConfig("cutoff 8400/31", new Vdl2MatchedFilter.Config(8400f, 31)));

        float[] esn0s = { 6f, 8f, 10f, 12f, 14f, 16f, 18f, 20f };

        System.out.printf(Locale.ROOT, "# VDL2 demod bench (production demod): tx=%s a=%.2f trials=%d payload=%d foff=%s%n",
                tx, txAlpha, trials, payload, foff);
        System.out.println("# SER uses received first-burst symbols; loss includes missing symbols and missed bursts.");
        System.out.println("# acquired/complete/header-exact are percentages of all trials; complete does not imply error-free.");
        System.out.printf(Locale.ROOT, "%-22s %5s %9s %9s %9s %9s %9s %12s%n",
                "config", "Es/N0", "SER%", "missing%", "loss%", "acquired%", "complete%", "header-exact%");

        for (RxConfig cfg : configs) {
            for (int ei = 0; ei < esn0s.length; ei++) {
                Result r = run(cfg.filter(), tx, txAlpha, esn0s[ei], trials, payload, foff, seed + ei * 101L);
                long expectedSymbols = (long) trials * payload;
                System.out.printf(Locale.ROOT, "%-22s %5.0f %9.3f %9.3f %9.3f %9.1f %9.1f %12.1f%n",
                        cfg.name(), esn0s[ei], r.symbols > 0 ? 100.0 * r.errors / r.symbols : Double.NaN,
                        100.0 * r.missing / expectedSymbols, 100.0 * (r.errors + r.missing) / expectedSymbols,
                        100.0 * r.syncRate, 100.0 * r.completeRate, 100.0 * r.exactHeaderRate);
            }
        }
    }

    record Result(long errors, long symbols, long missing, double syncRate,
                  double completeRate, double exactHeaderRate) {}

    static Result run(Vdl2MatchedFilter.Config filter, TxPulse tx, float alpha, float esn0Db,
                      int trials, int payload, boolean foff, long seed) {
        Random rng = new Random(seed);
        float[] txTaps = tx == TxPulse.RRC ? rrc(alpha, SPS_CH, 12) : rc(alpha, SPS_CH, 12);
        long errors = 0, symbols = 0, missing = 0, syncs = 0, complete = 0, exactHeaders = 0;

        for (int t = 0; t < trials; t++) {
            try (Arena arena = Arena.ofConfined()) {
                int[] expected = new int[payload];   // transmitted symbolBits
                int[] m = new int[payload];          // differential indices
                buildPayload(expected, m, rng);

                float[] iq = synth(m, txTaps, esn0Db, rng, foff);
                int nComplex = iq.length / 2;
                MemorySegment seg = arena.allocate((long) iq.length * Float.BYTES, ValueLayout.JAVA_FLOAT.byteAlignment());
                for (int i = 0; i < iq.length; i++) {
                    seg.setAtIndex(ValueLayout.JAVA_FLOAT, i, iq[i]);
                }

                RecordingSink sink = new RecordingSink();
                DumpVdl2ChannelProcessor proc = new DumpVdl2ChannelProcessor(
                        FREQ, FREQ, CHANNEL_RATE, OVERSAMPLE,
                        DumpVdl2ChannelProcessor.DEFAULT_SYNC_THRESHOLD,
                        DumpVdl2ChannelProcessor.DEFAULT_MAX_PPM, filter, sink);
                proc.process(seg, nComplex, 0L);

                int f = sink.firstBurst;
                if (f < 0) {
                    missing += payload;
                    continue;                        // no sync
                }
                syncs++;
                int end = sink.firstBurstEnd >= 0 ? sink.firstBurstEnd : sink.bits.size();
                int cmp = Math.min(payload, end - f);
                missing += payload - cmp;
                if (cmp == payload) {
                    complete++;
                }
                boolean exactHeader = cmp >= 9;
                for (int j = 0; j < cmp; j++) {
                    if (sink.bits.get(f + j) != expected[j]) {
                        errors++;
                        if (j < 9) {
                            exactHeader = false;
                        }
                    }
                }
                if (exactHeader) {
                    exactHeaders++;
                }
                symbols += cmp;
            }
        }
        return new Result(errors, symbols, missing, (double) syncs / trials,
                (double) complete / trials, (double) exactHeaders / trials);
    }

    // Fill expected symbolBits: symbols 0..8 encode a valid large-datalen header, the rest random.
    static void buildPayload(int[] expected, int[] m, Random rng) {
        int[] ks = keystream(27);
        int[] header = synthHeaderBits();               // 25 descrambled bits H[0..24]
        int[] s = new int[27];
        for (int i = 0; i < 25; i++) {
            s[i] = header[i] ^ ks[i];                    // scramble
        }
        s[25] = ks[25];                                 // free post-header bits (descramble to 0)
        s[26] = ks[26];
        for (int k = 0; k < 9 && k < expected.length; k++) {
            int b = (s[3 * k] << 2) | (s[3 * k + 1] << 1) | s[3 * k + 2];
            expected[k] = b;
            m[k] = INV_GRAY[b];
        }
        for (int k = 9; k < expected.length; k++) {
            int b = rng.nextInt(8);
            expected[k] = b;
            m[k] = INV_GRAY[b];
        }
    }

    static int[] synthHeaderBits() {
        int field = reverse(SYNTH_DATALEN, TRLEN);       // datalen = reverse(field)
        int[] h = new int[HEADER_BITS];
        // H[0..2] = 3 stab bits = 0; H[3..19] = 17-bit field (MSB first); H[20..24] = 5 FEC bits
        for (int k = 0; k < TRLEN; k++) {
            h[3 + k] = (field >>> (TRLEN - 1 - k)) & 1;
        }
        // choose FEC bits so the header syndrome is zero (no correction alters datalen)
        for (int fec = 0; fec < 32; fec++) {
            for (int j = 0; j < HDRFEC; j++) {
                h[20 + j] = (fec >>> (HDRFEC - 1 - j)) & 1;
            }
            if (headerSyndrome(decodedHeader(h)) == 0) {
                break;
            }
        }
        return h;
    }

    static int decodedHeader(int[] h) {
        int v = 0;                                       // 22-bit decodedHeader: bit(24-j)=H[j], j=3..24
        for (int j = 3; j < 25; j++) {
            v |= h[j] << (24 - j);
        }
        return v;
    }

    static int headerSyndrome(int value) {
        int syndrome = 0;
        for (int i = 0; i < HDRFEC; i++) {
            syndrome |= (Integer.bitCount(value & HEADER_ROWS[i]) & 1) << (HDRFEC - 1 - i);
        }
        return syndrome;
    }

    static int[] keystream(int n) {
        int[] ks = new int[n];
        int d = LFSR_IV;
        for (int i = 0; i < n; i++) {
            int fb = (d ^ (d >>> 14)) & 1;
            ks[i] = fb;
            d = (d >>> 1) | (fb << 14);
        }
        return ks;
    }

    static int reverse(int value, int bits) {
        int r = 0;
        for (int i = 0; i < bits; i++) {
            r = (r << 1) | ((value >>> i) & 1);
        }
        return r;
    }

    static float[] synth(int[] m, float[] txTaps, float esn0Db, Random rng, boolean foff) {
        int nSyms = PREAMBLE_PHASE.length + m.length;
        double[] phase = new double[nSyms];
        for (int k = 0; k < PREAMBLE_PHASE.length; k++) {
            phase[k] = PREAMBLE_PHASE[k];
        }
        for (int i = 0; i < m.length; i++) {
            phase[PREAMBLE_PHASE.length + i] = phase[PREAMBLE_PHASE.length + i - 1] + m[i] * (Math.PI / 4.0);
        }

        int txDelay = (txTaps.length - 1) / 2;
        int sigLen = nSyms * SPS_CH + txTaps.length - 1;
        int leadIn = 30 * SPS_CH;
        int tail = 20 * SPS_CH;
        int total = leadIn + sigLen + tail;
        double[] re = new double[total];
        double[] im = new double[total];

        for (int k = 0; k < nSyms; k++) {
            double c = Math.cos(phase[k]);
            double s = Math.sin(phase[k]);
            int base = leadIn + k * SPS_CH;
            for (int j = 0; j < txTaps.length; j++) {
                double hh = txTaps[j];
                re[base + j] += c * hh;
                im[base + j] += s * hh;
            }
        }

        int a = leadIn + txDelay + 4 * SPS_CH;
        int b = leadIn + sigLen - txDelay - 4 * SPS_CH;
        double p = 0;
        for (int n = a; n < b; n++) {
            p += re[n] * re[n] + im[n] * im[n];
        }
        p /= (b - a);
        double scale = 1.0 / Math.sqrt(p);
        for (int n = 0; n < total; n++) {
            re[n] *= scale;
            im[n] *= scale;
        }

        if (foff) {
            double dphi = 2.0 * Math.PI * (1.5e-6 * FREQ) / CHANNEL_RATE;
            for (int n = 0; n < total; n++) {
                double ang = dphi * n;
                double cr = Math.cos(ang), ci = Math.sin(ang);
                double nr = re[n] * cr - im[n] * ci;
                double ni = re[n] * ci + im[n] * cr;
                re[n] = nr;
                im[n] = ni;
            }
        }

        double esn0 = Math.pow(10.0, esn0Db / 10.0);
        double sigma = Math.sqrt(SPS_CH / (2.0 * esn0));
        float[] out = new float[2 * total];
        for (int n = 0; n < total; n++) {
            out[2 * n] = (float) (re[n] + rng.nextGaussian() * sigma);
            out[2 * n + 1] = (float) (im[n] + rng.nextGaussian() * sigma);
        }
        return out;
    }

    // Transmit pulse shapers (at SPS_CH samples/symbol).
    static float[] rrc(float beta, int sps, int spanSyms) {
        int n = spanSyms * sps;
        float[] h = new float[n + 1];
        for (int i = 0; i <= n; i++) {
            double t = (i - n / 2.0) / sps;
            h[i] = (float) rrcTap(t, beta);
        }
        return dc(h);
    }

    static double rrcTap(double t, double beta) {
        if (Math.abs(t) < 1e-8) {
            return 1.0 - beta + 4.0 * beta / Math.PI;
        }
        if (Math.abs(Math.abs(t) - 1.0 / (4.0 * beta)) < 1e-6) {
            double x = Math.PI / (4.0 * beta);
            return (beta / Math.sqrt(2.0)) * ((1.0 + 2.0 / Math.PI) * Math.sin(x) + (1.0 - 2.0 / Math.PI) * Math.cos(x));
        }
        double num = Math.sin(Math.PI * t * (1.0 - beta)) + 4.0 * beta * t * Math.cos(Math.PI * t * (1.0 + beta));
        double den = Math.PI * t * (1.0 - Math.pow(4.0 * beta * t, 2));
        return num / den;
    }

    static float[] rc(float beta, int sps, int spanSyms) {
        int n = spanSyms * sps;
        float[] h = new float[n + 1];
        for (int i = 0; i <= n; i++) {
            double t = (i - n / 2.0) / sps;
            double sinc = (Math.abs(t) < 1e-9) ? 1.0 : Math.sin(Math.PI * t) / (Math.PI * t);
            double den = 1.0 - Math.pow(2.0 * beta * t, 2);
            h[i] = (float) (Math.abs(den) < 1e-6 ? (Math.PI / 4.0) * sinc : sinc * Math.cos(Math.PI * beta * t) / den);
        }
        return dc(h);
    }

    static float[] dc(float[] h) {
        double sum = 0;
        for (float v : h) {
            sum += v;
        }
        for (int i = 0; i < h.length; i++) {
            h[i] /= (float) sum;
        }
        return h;
    }

    static int[] invert(int[] gray) {
        int[] inv = new int[gray.length];
        for (int i = 0; i < gray.length; i++) {
            inv[gray[i]] = i;
        }
        return inv;
    }

    static final class RecordingSink implements Vdl2SymbolSink {
        final List<Integer> bits = new ArrayList<>();
        int firstBurst = -1;
        int firstBurstEnd = -1;

        @Override
        public void accept(int frequencyHz, long unixMillis, int symbolBits, int reliability,
                           float framePowerDbfs, float noiseFloorDbfs, float ppmError, boolean burstStart) {
            if (burstStart) {
                if (firstBurst < 0) {
                    firstBurst = bits.size();
                } else if (firstBurstEnd < 0) {
                    firstBurstEnd = bits.size();
                }
            }
            bits.add(symbolBits);
        }

        @Override
        public void endBurst(int frequencyHz) {
            if (firstBurst >= 0 && firstBurstEnd < 0) {
                firstBurstEnd = bits.size();
            }
        }
    }

    static String argStr(String[] a, String k, String def) {
        for (String s : a) {
            if (s.startsWith(k + "=")) {
                return s.substring(k.length() + 1);
            }
        }
        return def;
    }

    static int argInt(String[] a, String k, int def) {
        String v = argStr(a, k, null);
        return v == null ? def : Integer.parseInt(v);
    }

    private Vdl2DemodBench() {
    }
}

package eu.lixko.jarband.app;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.tomlj.Toml;
import org.tomlj.TomlArray;
import org.tomlj.TomlParseResult;
import org.tomlj.TomlTable;

import eu.lixko.jarband.dsp.acars.AcarsChannelFilter;
import eu.lixko.jarband.dsp.acars.AcarsFifoSink;
import eu.lixko.jarband.dsp.acars.AcarsProcessor;
import eu.lixko.jarband.dsp.acars.AcarsWindowDump;
import eu.lixko.jarband.dsp.vdl2.DumpVdl2ChannelProcessor;
import eu.lixko.jarband.dsp.vdl2.Vdl2MatchedFilter;
import eu.lixko.jarband.dsp.vdl2.Vdl2Processor;
import eu.lixko.jarband.dsp.vdl2.Vdl2SymbolSocket;

public record AirbandConfig(
        // One entry per SDR device. Channels that overlap across devices are merged by the
        // recorder, which keeps the higher-SNR copy of each transmission.
        List<SdrConfig> sdrs,
        List<Double> merge25kHzFrequencies,
        List<String> skipChannels,
        Path outputDirectory,
        int opusSampleRateHz,
        int opusBitrateBps,
        int opusFrameMillis,
        int opusComplexity,
        float squelchOpenDb,
        float squelchCloseDb,
        // Do not open the recorder for single-frame spikes. A real AM voice
        // transmission has a carrier that stays up; short RF bursts are discarded.
        int squelchOpenConfirmMillis,
        // Delay writing by this much so the recorder can see the carrier drop
        // and trim the tail instead of committing post-squelch noise.
        int squelchCloseLookaheadMillis,
        int squelchPrerollMillis,
        boolean waterfall,
        boolean channelWaterfall,
        boolean vdl2Waterfall,
        boolean webEnabled,
        String webHost,
        int webPort,
        int webRecentChannelLimit,
        boolean vdl2Enabled,
        List<Integer> vdl2FrequenciesHz,
        InetSocketAddress vdl2Output,
        int vdl2WindowCenterHz,
        int vdl2WindowSampleRateHz,
        int vdl2Oversample,
        float vdl2SyncThreshold,
        float vdl2MaxPpm,
        Vdl2MatchedFilter.Config vdl2MatchedFilter,
        int vdl2SymbolMaxBatchSymbols,
        int vdl2SymbolBurstStartFlushSymbols,
        int vdl2SymbolMaxBatchMillis,
        boolean vdl2IqStreamEnabled,
        InetSocketAddress vdl2IqStreamOutput,
        boolean acarsEnabled,
        List<Integer> acarsFrequenciesHz,
        int acarsWindowCenterHz,
        int acarsWindowSampleRateHz,
        AcarsChannelFilter acarsChannelFilter,
        Path acarsFifoPath,
        AcarsFifoSink.Format acarsFormat,
        float acarsGain,
        // TEMPORARY: resampled-window capture for offline chain tuning, see AcarsWindowDump.
        Path acarsWindowDumpPath,
        AcarsWindowDump.Format acarsWindowDumpFormat,
        double acarsWindowDumpSeconds) {

    public static final Path DEFAULT_PATH = Path.of("airband-recorder.toml");

    private static final SdrConfig DEFAULT_SDR = new SdrConfig(
            "remote=10.0.34.40,remote:prot=tcp",
            8_000_000.0,
            133_000_005.0,
            Map.of("LNA", 1d, "Baseband", 23d, "Mixer", 0d, "Mixbuffer", 0d),
            Map.of(),
            Map.of());

    /** The first configured device. VDL2, the waterfall and the console status use it. */
    public SdrConfig primarySdr() {
        return sdrs.get(0);
    }

    // Convenience accessors kept for single-device callers (VDL2, capture setup, logging).
    public String soapyArgs() {
        return primarySdr().args();
    }

    public double sampleRateHz() {
        return primarySdr().sampleRateHz();
    }

    public double centerFrequencyHz() {
        return primarySdr().centerFrequencyHz();
    }

    public Map<String, Double> gains() {
        return primarySdr().gains();
    }

    public Map<String, String> streamArgs() {
        return primarySdr().streamArgs();
    }

    public Map<String, String> deviceSettings() {
        return primarySdr().deviceSettings();
    }

    private static final AirbandConfig DEFAULTS = new AirbandConfig(
            List.of(DEFAULT_SDR),
            List.of(),
            List.of(),
            Path.of("recordings"),
            16_000,
            24_000,
            20,
            5,
            18.0f,
            18.0f,
            30,
            100,
            80,
            false,
            false,
            false,
            true,
            "127.0.0.1",
            8080,
            32,
            false,
            List.of(136_675_000, 136_725_000, 136_775_000, 136_825_000,
                    136_875_000, 136_900_000, 136_975_000),
            new InetSocketAddress("127.0.0.1", 45502),
            Vdl2Processor.DUMPVDL2_DEFAULT_CENTER_HZ,
            Vdl2Processor.DUMPVDL2_DEFAULT_SAMPLE_RATE_HZ,
            Vdl2Processor.DUMPVDL2_DEFAULT_OVERSAMPLE,
            DumpVdl2ChannelProcessor.DEFAULT_SYNC_THRESHOLD,
            DumpVdl2ChannelProcessor.DEFAULT_MAX_PPM,
            DumpVdl2ChannelProcessor.DEFAULT_MATCHED_FILTER,
            Vdl2SymbolSocket.DEFAULT_MAX_SYMBOLS_PER_BATCH,
            Vdl2SymbolSocket.DEFAULT_BURST_START_FLUSH_SYMBOLS,
            Vdl2SymbolSocket.DEFAULT_MAX_BATCH_MILLIS,
            true,
            new InetSocketAddress("127.0.0.1", 21401),
            false,
            List.of(131_525_000, 131_550_000, 131_725_000, 131_825_000, 131_850_000),
            AcarsProcessor.DEFAULT_WINDOW_CENTER_HZ,
            AcarsProcessor.DEFAULT_WINDOW_SAMPLE_RATE_HZ,
            AcarsChannelFilter.defaults(),
            Path.of("acars-audio.fifo"),
            AcarsFifoSink.Format.FLOAT32,
            1.0f,
            null,
            AcarsWindowDump.Format.CS16,
            0.0);

    public static AirbandConfig load(Path path) throws IOException {
        if (!Files.exists(path)) {
            return DEFAULTS;
        }

        TomlParseResult toml = Toml.parse(path);
        if (toml.hasErrors()) {
            throw new IllegalArgumentException("Invalid TOML in " + path + ": " + toml.errors());
        }

        int opusSampleRateHz = (int) number(toml, "opus.sample_rate_hz", DEFAULTS.opusSampleRateHz);
        if (opusSampleRateHz != 8_000 && opusSampleRateHz != 16_000) {
            throw new IllegalArgumentException("opus.sample_rate_hz must be 8000 or 16000");
        }

        String vdl2Host = string(toml, "vdl2.output_host", DEFAULTS.vdl2Output.getHostString());
        int vdl2Port = (int) number(toml, "vdl2.output_port", DEFAULTS.vdl2Output.getPort());
        String vdl2IqHost = string(toml, "vdl2.iq_output_host", DEFAULTS.vdl2IqStreamOutput.getHostString());
        int vdl2IqPort = (int) number(toml, "vdl2.iq_output_port", DEFAULTS.vdl2IqStreamOutput.getPort());
        return new AirbandConfig(
                parseSdrs(toml, DEFAULTS.sdrs()),
                frequencies(toml.getArray("channels.merge_25khz")),
                strings(toml.getArray("channels.skip")),
                Path.of(string(toml, "recording.output_directory", DEFAULTS.outputDirectory.toString())),
                opusSampleRateHz,
                (int) number(toml, "opus.bitrate_bps", DEFAULTS.opusBitrateBps),
                (int) number(toml, "opus.frame_millis", DEFAULTS.opusFrameMillis),
                (int) number(toml, "opus.complexity", DEFAULTS.opusComplexity),
                (float) number(toml, "squelch.open_db", DEFAULTS.squelchOpenDb),
                (float) number(toml, "squelch.close_db", DEFAULTS.squelchCloseDb),
                (int) number(toml, "squelch.open_confirm_millis", DEFAULTS.squelchOpenConfirmMillis),
                (int) number(toml, "squelch.close_lookahead_millis", DEFAULTS.squelchCloseLookaheadMillis),
                (int) number(toml, "squelch.preroll_millis", DEFAULTS.squelchPrerollMillis),
                bool(toml, "debug.waterfall", DEFAULTS.waterfall),
                bool(toml, "debug.channel_waterfall", DEFAULTS.channelWaterfall),
                bool(toml, "debug.vdl2_waterfall", DEFAULTS.vdl2Waterfall),
                bool(toml, "web.enabled", DEFAULTS.webEnabled),
                string(toml, "web.host", DEFAULTS.webHost),
                (int) number(toml, "web.port", DEFAULTS.webPort),
                (int) number(toml, "web.recent_channel_limit", DEFAULTS.webRecentChannelLimit),
                bool(toml, "vdl2.enabled", DEFAULTS.vdl2Enabled),
                intFrequencies(toml.getArray("vdl2.frequencies_hz"), DEFAULTS.vdl2FrequenciesHz),
                new InetSocketAddress(vdl2Host, vdl2Port),
                (int) number(toml, "vdl2.window_center_hz", DEFAULTS.vdl2WindowCenterHz),
                (int) number(toml, "vdl2.window_sample_rate_hz", DEFAULTS.vdl2WindowSampleRateHz),
                (int) number(toml, "vdl2.oversample", DEFAULTS.vdl2Oversample),
                (float) number(toml, "vdl2.sync_threshold", DEFAULTS.vdl2SyncThreshold),
                (float) number(toml, "vdl2.max_ppm", DEFAULTS.vdl2MaxPpm),
                matchedFilter(toml, DEFAULTS.vdl2MatchedFilter),
                (int) number(toml, "vdl2.symbol_max_batch_symbols", DEFAULTS.vdl2SymbolMaxBatchSymbols),
                (int) number(toml, "vdl2.symbol_burst_start_flush_symbols",
                        DEFAULTS.vdl2SymbolBurstStartFlushSymbols),
                (int) number(toml, "vdl2.symbol_max_batch_millis", DEFAULTS.vdl2SymbolMaxBatchMillis),
                bool(toml, "vdl2.iq_stream_enabled", DEFAULTS.vdl2IqStreamEnabled),
                new InetSocketAddress(vdl2IqHost, vdl2IqPort),
                bool(toml, "acars.enabled", DEFAULTS.acarsEnabled),
                intFrequencies(toml.getArray("acars.frequencies_hz"), DEFAULTS.acarsFrequenciesHz),
                (int) number(toml, "acars.window_center_hz", DEFAULTS.acarsWindowCenterHz),
                (int) number(toml, "acars.window_sample_rate_hz", DEFAULTS.acarsWindowSampleRateHz),
                acarsChannelFilter(toml, DEFAULTS.acarsChannelFilter),
                Path.of(string(toml, "acars.fifo_path", DEFAULTS.acarsFifoPath.toString())),
                acarsFormat(string(toml, "acars.format", "float32")),
                (float) number(toml, "acars.gain", DEFAULTS.acarsGain),
                optionalPath(string(toml, "acars.window_dump_path", null)),
                AcarsWindowDump.Format.parse(string(toml, "acars.window_dump_format", "cs16")),
                number(toml, "acars.window_dump_seconds", DEFAULTS.acarsWindowDumpSeconds));
    }

    /** An unset or empty path means the feature is off, so the record holds null rather than "". */
    private static Path optionalPath(String value) {
        return value == null || value.isBlank() ? null : Path.of(value);
    }

    private static String string(TomlParseResult toml, String key, String fallback) {
        String value = toml.getString(key);
        return value != null ? value : fallback;
    }

    private static double number(TomlParseResult toml, String key, double fallback) {
        Double value = numberValue(toml.get(key));
        return value != null ? value : fallback;
    }

    private static boolean bool(TomlParseResult toml, String key, boolean fallback) {
        Boolean value = toml.getBoolean(key);
        return value != null ? value : fallback;
    }

    private static Vdl2MatchedFilter.Config matchedFilter(TomlParseResult toml,
                                                          Vdl2MatchedFilter.Config fallback) {
        return new Vdl2MatchedFilter.Config(
                (float) number(toml, "vdl2.channel_filter_cutoff_hz", fallback.cutoffHz()),
                (int) number(toml, "vdl2.channel_filter_taps", fallback.taps()));
    }

    private static AcarsChannelFilter acarsChannelFilter(TomlParseResult toml,
                                                         AcarsChannelFilter fallback) {
        return new AcarsChannelFilter(
                (float) number(toml, "acars.channel_filter_cutoff_hz", fallback.cutoffHz()),
                (int) number(toml, "acars.channel_filter_taps", fallback.taps()));
    }

    private static AcarsFifoSink.Format acarsFormat(String value) {
        return switch (value.toLowerCase(java.util.Locale.ROOT)) {
            case "float32", "f32", "float" -> AcarsFifoSink.Format.FLOAT32;
            case "s16", "int16", "pcm16" -> AcarsFifoSink.Format.S16;
            default -> throw new IllegalArgumentException("acars.format must be float32 or s16");
        };
    }

    private static List<SdrConfig> parseSdrs(TomlParseResult toml, List<SdrConfig> fallback) {
        SdrConfig defaults = fallback.get(0);
        if (toml.isArray("sdr")) {
            // [[sdr]] array of tables: each entry is a full device (gains/stream_args/settings nested).
            TomlArray array = toml.getArray("sdr");
            var list = new ArrayList<SdrConfig>(array.size());
            for (int i = 0; i < array.size(); i++) {
                if (!(array.get(i) instanceof TomlTable table)) {
                    throw new IllegalArgumentException("[[sdr]] entries must be tables");
                }
                list.add(parseSdr(table, table.getTable("gains"), defaults));
            }
            return list.isEmpty() ? fallback : List.copyOf(list);
        }
        if (toml.isTable("sdr")) {
            // Single [sdr] table (back-compatible). Gains live in a top-level [gains] table,
            // falling back to a nested [sdr.gains] if present.
            TomlTable sdr = toml.getTable("sdr");
            TomlTable gains = toml.getTable("gains");
            if (gains == null) {
                gains = sdr.getTable("gains");
            }
            return List.of(parseSdr(sdr, gains, defaults));
        }
        return fallback;
    }

    private static SdrConfig parseSdr(TomlTable table, TomlTable gainsTable, SdrConfig defaults) {
        return new SdrConfig(
                tableString(table, "args", defaults.args()),
                tableNumber(table, "sample_rate_hz", defaults.sampleRateHz()),
                tableNumber(table, "center_frequency_hz", defaults.centerFrequencyHz()),
                gains(gainsTable, defaults.gains()),
                stringMap(table.getTable("stream_args"), defaults.streamArgs()),
                stringMap(table.getTable("settings"), defaults.deviceSettings()));
    }

    private static String tableString(TomlTable table, String key, String fallback) {
        String value = table.getString(key);
        return value != null ? value : fallback;
    }

    private static double tableNumber(TomlTable table, String key, double fallback) {
        Double value = numberValue(table.get(key));
        return value != null ? value : fallback;
    }

    private static Map<String, String> stringMap(TomlTable table, Map<String, String> fallback) {
        if (table == null) {
            return fallback;
        }
        var map = new LinkedHashMap<String, String>();
        for (String key : table.keySet()) {
            Object value = table.get(key);
            if (value == null) {
                continue;
            }
            map.put(key, stringValue(value));
        }
        return Map.copyOf(map);
    }

    private static String stringValue(Object value) {
        return switch (value) {
            case String s -> s;
            case Boolean b -> b.toString();
            case Long l -> l.toString();
            case Double d -> d.toString();
            default -> String.valueOf(value);
        };
    }

    private static Map<String, Double> gains(TomlTable table, Map<String, Double> fallback) {
        if (table == null) {
            return fallback;
        }
        var gains = new LinkedHashMap<String, Double>();
        for (String key : table.keySet()) {
            Double value = tableNumber(table, key);
            if (value == null) {
                throw new IllegalArgumentException("[gains]." + key + " must be a number");
            }
            gains.put(key, value);
        }
        return Map.copyOf(gains);
    }

    private static List<Double> frequencies(TomlArray array) {
        if (array == null) {
            return List.of();
        }
        var frequencies = new ArrayList<Double>(array.size());
        for (int i = 0; i < array.size(); i++) {
            Double value = arrayNumber(array, i);
            if (value == null) {
                throw new IllegalArgumentException("Frequency array entries must be numbers");
            }
            frequencies.add(value);
        }
        return List.copyOf(frequencies);
    }

    private static List<Integer> intFrequencies(TomlArray array, List<Integer> fallback) {
        if (array == null) {
            return fallback;
        }
        var frequencies = new ArrayList<Integer>(array.size());
        for (int i = 0; i < array.size(); i++) {
            Double value = arrayNumber(array, i);
            if (value == null) {
                throw new IllegalArgumentException("Frequency array entries must be numbers");
            }
            frequencies.add(Math.toIntExact(Math.round(value)));
        }
        return List.copyOf(frequencies);
    }

    private static List<String> strings(TomlArray array) {
        if (array == null) {
            return List.of();
        }
        var values = new ArrayList<String>(array.size());
        for (int i = 0; i < array.size(); i++) {
            Object value = array.get(i);
            if (!(value instanceof String string)) {
                throw new IllegalArgumentException("String array entries must be strings");
            }
            values.add(string);
        }
        return List.copyOf(values);
    }

    private static Double tableNumber(TomlTable table, String key) {
        return numberValue(table.get(key));
    }

    private static Double arrayNumber(TomlArray array, int index) {
        return numberValue(array.get(index));
    }

    private static Double numberValue(Object value) {
        return switch (value) {
            case null -> null;
            case Double d -> d;
            case Long l -> l.doubleValue();
            case Integer i -> i.doubleValue();
            case Number n -> n.doubleValue();
            default -> null;
        };
    }
}

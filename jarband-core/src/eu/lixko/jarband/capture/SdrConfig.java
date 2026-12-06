package eu.lixko.jarband.capture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.tomlj.TomlArray;
import org.tomlj.TomlTable;

/**
 * Configuration for a single SDR device: one {@code [[sdr]]} entry in the TOML.
 * Multiple devices may be configured; overlapping channels are merged downstream
 * by keeping the higher-SNR copy of each transmission.
 */
public record SdrConfig(
        String args,
        double sampleRateHz,
        double centerFrequencyHz,
        Map<String, Double> gains,
        // Extra key/value pairs passed to SoapySDRDevice_setupStream (getStreamArgsInfo() keys).
        Map<String, String> streamArgs,
        // Device settings applied via SoapySDRDevice_writeSetting (getSettingInfo() keys).
        Map<String, String> deviceSettings) {

    /** The settings the capture reader opens this device with. */
    public SoapyCaptureReader.Settings captureSettings() {
        return new SoapyCaptureReader.Settings(args, sampleRateHz, centerFrequencyHz, gains,
                streamArgs, deviceSettings);
    }

    /**
     * Reads the devices from a whole configuration file: either an {@code [[sdr]]} array of tables,
     * or a single {@code [sdr]} table with its gains in a top-level {@code [gains]}. Anything a
     * device leaves out comes from the first entry of {@code fallback}.
     */
    public static List<SdrConfig> parseAll(TomlTable toml, List<SdrConfig> fallback) {
        SdrConfig defaults = fallback.get(0);
        if (toml.isArray("sdr")) {
            // [[sdr]] array of tables: each entry is a full device (gains/stream_args/settings nested).
            TomlArray array = toml.getArray("sdr");
            var list = new ArrayList<SdrConfig>(array.size());
            for (int i = 0; i < array.size(); i++) {
                if (!(array.get(i) instanceof TomlTable table)) {
                    throw new IllegalArgumentException("[[sdr]] entries must be tables");
                }
                list.add(parse(table, table.getTable("gains"), defaults));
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
            return List.of(parse(sdr, gains, defaults));
        }
        return fallback;
    }

    private static SdrConfig parse(TomlTable table, TomlTable gainsTable, SdrConfig defaults) {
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
        return Collections.unmodifiableMap(map);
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
            Double value = numberValue(table.get(key));
            if (value == null) {
                throw new IllegalArgumentException("[gains]." + key + " must be a number");
            }
            gains.put(key, value);
        }
        return Collections.unmodifiableMap(gains);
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

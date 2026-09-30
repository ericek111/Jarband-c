package eu.lixko.jarband.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.tomlj.Toml;
import org.tomlj.TomlParseResult;
import org.tomlj.TomlTable;

import eu.lixko.jarband.dsp.channelizer.ChannelPlan;

/**
 * Optional per-channel station metadata read from {@code stations.toml}. Each table is named after
 * a channel designator ({@code ["134.930"]} or {@code [134.930]}) and carries any of: {@code label}
 * (for example "LZIB APP"), the spoken {@code callsign} (for example "STEFANIK RADAR") and the
 * vertical limits {@code bot}/{@code top} in hundreds of feet (for example "040", which is 4000 ft
 * -- not an octal number).
 *
 * <p>The file is re-read whenever its modification time or size changes, so edits show up in the web
 * UI on the next channel listing without restarting the recorder.
 */
public final class StationDirectory {
    public static final Path DEFAULT_PATH = Path.of("stations.toml");

    public record Station(String label, String callsign, Integer bot, Integer top) {
        public boolean isEmpty() {
            return label == null && callsign == null && bot == null && top == null;
        }
    }

    private static final StationDirectory EMPTY = new StationDirectory(null);

    private final Path path;
    private volatile Map<String, Station> stations = Map.of();
    private long stampMillis = Long.MIN_VALUE;
    private long stampSize = -1;

    private StationDirectory(Path path) {
        this.path = path;
    }

    /** A directory that stays empty; used when no station file is configured. */
    public static StationDirectory empty() {
        return EMPTY;
    }

    /** Reads {@code path} now and again after every change to it. */
    public static StationDirectory watching(Path path) {
        StationDirectory directory = new StationDirectory(path);
        directory.refreshIfModified();
        return directory;
    }

    public Map<String, Station> stations() {
        return stations;
    }

    public Station get(String channelName) {
        return stations.get(channelName);
    }

    /** Re-parses the file if it changed since the last read. Call before serving station data. */
    public synchronized void refreshIfModified() {
        if (path == null) {
            return;
        }
        long modifiedMillis = 0;
        long size = 0;
        try {
            if (Files.isRegularFile(path)) {
                modifiedMillis = Files.getLastModifiedTime(path).toMillis();
                size = Files.size(path);
            }
        } catch (IOException e) {
            System.err.println("Failed to stat " + path + ": " + e.getMessage());
            return;
        }
        if (modifiedMillis == stampMillis && size == stampSize) {
            return;
        }
        stampMillis = modifiedMillis;
        stampSize = size;
        try {
            stations = load(path);
        } catch (IOException e) {
            System.err.println("Failed to read " + path + ": " + e.getMessage());
            stations = Map.of();
        }
    }

    private static Map<String, Station> load(Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            return Map.of();
        }
        TomlParseResult toml = Toml.parse(path);
        if (toml.hasErrors()) {
            toml.errors().forEach(error -> System.err.println(path + ": " + error.toString()));
        }
        Map<String, Station> stations = new LinkedHashMap<>();
        collect(toml, "", stations);
        return Map.copyOf(stations);
    }

    /**
     * Walks nested tables joining their keys with dots, so a bare {@code [134.930]} table (which TOML
     * reads as 134 -> 930) and a quoted {@code ["134.930"]} table both yield the channel "134.930".
     */
    private static void collect(TomlTable table, String prefix, Map<String, Station> stations) {
        for (String key : table.keySet()) {
            Object value = table.get(List.of(key));
            if (value instanceof TomlTable child) {
                collect(child, prefix.isEmpty() ? key : prefix + '.' + key, stations);
            }
        }
        if (prefix.isEmpty()) {
            return;
        }
        Station station = new Station(string(table, "label"), string(table, "callsign"),
                hundredsOfFeet(table, "bot"), hundredsOfFeet(table, "top"));
        if (!station.isEmpty()) {
            stations.put(channelName(prefix), station);
        }
    }

    /** Normalizes a table name to the recorder's channel identifier format, e.g. "134.93" -> "134.930". */
    private static String channelName(String key) {
        try {
            return ChannelPlan.designator(Double.parseDouble(key) * 1_000_000.0);
        } catch (NumberFormatException e) {
            return key;
        }
    }

    private static String string(TomlTable table, String key) {
        Object value = table.get(List.of(key));
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * Vertical limits are hundreds of feet and may be written quoted to keep leading zeros
     * ({@code bot = "040"}) or bare ({@code top = 95}); both mean the same altitude.
     */
    private static Integer hundredsOfFeet(TomlTable table, String key) {
        String text = string(table, key);
        if (text == null) {
            return null;
        }
        try {
            return Integer.valueOf(Integer.parseInt(text, 10));
        } catch (NumberFormatException e) {
            System.err.printf("stations.toml: ignoring %s = \"%s\" (expected hundreds of feet)%n", key, text);
            return null;
        }
    }
}

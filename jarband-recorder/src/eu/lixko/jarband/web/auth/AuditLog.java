package eu.lixko.jarband.web.auth;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An append-only record of who did what: one JSON object per line, such as
 * {@code {"time":"2026-11-02T13:04:05.123Z","action":"key_create","user":"u_ab12cd34","ip":"203.0.113.7","target":"u_ef56gh78"}}.
 * It lives next to the key file as {@code web-audit.jsonl}.
 */
public final class AuditLog {
    public static final String FILE_NAME = "web-audit.jsonl";

    private final Path file;
    private Writer writer;

    public AuditLog(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    /** The log beside a key file. */
    public static AuditLog beside(Path keyFile) {
        return new AuditLog(keyFile.toAbsolutePath().normalize().resolveSibling(FILE_NAME));
    }

    public Path file() {
        return file;
    }

    /**
     * Appends one entry. {@code details} are written as strings in the order given; null values
     * are left out. A failure to write is reported but never fails the action itself.
     */
    public synchronized void log(String action, String userId, String ip, Map<String, ?> details) {
        StringBuilder line = new StringBuilder(160);
        line.append("{\"time\":\"").append(Instant.now().truncatedTo(ChronoUnit.MILLIS)).append('"');
        field(line, "action", action);
        field(line, "user", userId);
        field(line, "ip", ip);
        if (details != null) {
            for (var entry : details.entrySet()) {
                if (entry.getValue() != null) {
                    field(line, entry.getKey(), String.valueOf(entry.getValue()));
                }
            }
        }
        line.append("}\n");
        try {
            if (writer == null) {
                Files.createDirectories(file.getParent());
                writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            writer.write(line.toString());
            writer.flush();
        } catch (IOException e) {
            System.err.println("Airband web: failed to write the audit log " + file + ": " + e.getMessage());
            writer = null;
        }
    }

    public void log(String action, String userId, String ip) {
        log(action, userId, ip, null);
    }

    /** Ordered details, skipping nulls: {@code details("target", id, "label", label)}. */
    public static Map<String, Object> details(Object... keysAndValues) {
        var map = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
            map.put(String.valueOf(keysAndValues[i]), keysAndValues[i + 1]);
        }
        return map;
    }

    /** Grants as one readable string, e.g. {@code channels=A,B history marks}. */
    public static String describe(Grants grants) {
        StringBuilder text = new StringBuilder("channels=").append(String.join(",", grants.channelList()));
        if (grants.history()) text.append(" history");
        if (grants.waterfall()) text.append(" waterfall");
        if (grants.marks()) text.append(" marks");
        if (grants.delegate()) text.append(" delegate");
        return text.toString();
    }

    private static void field(StringBuilder line, String name, String value) {
        if (value == null) {
            return;
        }
        line.append(",\"").append(UsersApi.escape(name)).append("\":\"").append(UsersApi.escape(value)).append('"');
    }
}

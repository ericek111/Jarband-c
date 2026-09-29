package eu.lixko.jarband.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Moments in the recordings that a listener marked, with an optional note.
 * All channels share one file, one JSON object per line, oldest first.
 */
final class RecordingMarks {
    static final int MAX_NOTE_LENGTH = 2000;

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");
    private static final Pattern MILLIS = Pattern.compile("\"millis\"\\s*:\\s*(\\d+)");
    private static final Pattern CREATED = Pattern.compile("\"createdMillis\"\\s*:\\s*(\\d+)");
    private static final Pattern CHANNELS = Pattern.compile("\"channels\"\\s*:\\s*\\[(.*?)]", Pattern.DOTALL);
    private static final Pattern NOTE = Pattern.compile("\"note\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern STRING = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"");

    record Mark(long id, long millis, List<String> channels, String note, long createdMillis) {
        String toJson() {
            StringBuilder json = new StringBuilder(128 + note.length());
            json.append("{\"id\":").append(id)
                    .append(",\"millis\":").append(millis)
                    .append(",\"channels\":[");
            for (int i = 0; i < channels.size(); i++) {
                if (i > 0) json.append(',');
                json.append('"').append(LiveAudioHub.escape(channels.get(i))).append('"');
            }
            json.append("],\"note\":\"").append(LiveAudioHub.escape(note))
                    .append("\",\"createdMillis\":").append(createdMillis)
                    .append('}');
            return json.toString();
        }
    }

    private final Path file;
    private final List<Mark> marks = new ArrayList<>();
    private long nextId = 1;

    RecordingMarks(Path file) {
        this.file = file;
        try {
            load();
        } catch (IOException e) {
            System.err.println("Airband web: failed to read marks from " + file + ": " + e.getMessage());
        }
    }

    synchronized String listJson() {
        StringBuilder json = new StringBuilder(64 + marks.size() * 128);
        json.append("{\"marks\":[");
        for (int i = 0; i < marks.size(); i++) {
            if (i > 0) json.append(',');
            json.append(marks.get(i).toJson());
        }
        return json.append("]}").toString();
    }

    /** Adds a mark from a request body such as {"millis":…,"channels":[…],"note":"…"}. */
    synchronized Mark add(String requestJson) throws IOException {
        Mark request = parse(requestJson);
        if (request == null || request.millis() <= 0 || request.channels().isEmpty()) {
            throw new IllegalArgumentException("A mark needs a time and at least one channel");
        }
        String note = request.note().strip();
        if (note.length() > MAX_NOTE_LENGTH) {
            note = note.substring(0, MAX_NOTE_LENGTH);
        }
        Mark mark = new Mark(nextId++, request.millis(), request.channels(), note, System.currentTimeMillis());
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, mark.toJson() + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        marks.add(mark);
        marks.sort(Comparator.comparingLong(Mark::millis));
        return mark;
    }

    synchronized boolean delete(long id) throws IOException {
        if (!marks.removeIf(mark -> mark.id() == id)) {
            return false;
        }
        StringBuilder lines = new StringBuilder(marks.size() * 128);
        for (Mark mark : marks) {
            lines.append(mark.toJson()).append('\n');
        }
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, lines, StandardCharsets.UTF_8);
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return true;
    }

    private void load() throws IOException {
        if (!Files.isRegularFile(file)) {
            return;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            Mark mark;
            try {
                mark = parse(line);
            } catch (IllegalArgumentException e) {
                mark = null;
            }
            if (mark == null || mark.id() <= 0) {
                System.err.println("Airband web: skipping unreadable mark: " + line);
                continue;
            }
            marks.add(mark);
            nextId = Math.max(nextId, mark.id() + 1);
        }
        marks.sort(Comparator.comparingLong(Mark::millis));
    }

    private static Mark parse(String json) {
        Matcher millis = MILLIS.matcher(json);
        if (!millis.find()) {
            return null;
        }
        Matcher id = ID.matcher(json);
        Matcher created = CREATED.matcher(json);
        Matcher note = NOTE.matcher(json);
        return new Mark(
                id.find() ? Long.parseLong(id.group(1)) : 0,
                Long.parseLong(millis.group(1)),
                channels(json),
                note.find() ? unescape(note.group(1)) : "",
                created.find() ? Long.parseLong(created.group(1)) : 0);
    }

    private static List<String> channels(String json) {
        Matcher array = CHANNELS.matcher(json);
        if (!array.find()) {
            return List.of();
        }
        var channels = new ArrayList<String>();
        Matcher strings = STRING.matcher(array.group(1));
        while (strings.find()) {
            String channel = unescape(strings.group(1)).strip();
            if (!channel.isEmpty() && !channels.contains(channel)) {
                channels.add(channel);
            }
        }
        return List.copyOf(channels);
    }

    /** Undoes JSON string escapes, which a note typed in the browser may contain. */
    static String unescape(String input) {
        StringBuilder out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c != '\\' || i + 1 >= input.length()) {
                out.append(c);
                continue;
            }
            char next = input.charAt(++i);
            switch (next) {
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'u' -> {
                    if (i + 4 < input.length()) {
                        out.append((char) Integer.parseInt(input.substring(i + 1, i + 5), 16));
                        i += 4;
                    }
                }
                default -> out.append(next);
            }
        }
        return out.toString();
    }
}

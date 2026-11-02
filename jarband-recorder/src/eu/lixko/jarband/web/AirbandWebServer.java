package eu.lixko.jarband.web;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

import eu.lixko.jarband.web.auth.AuditLog;
import eu.lixko.jarband.web.auth.Grants;
import eu.lixko.jarband.web.auth.Principal;
import eu.lixko.jarband.web.auth.UsersApi;
import eu.lixko.jarband.web.auth.WebAuth;
import io.undertow.Handlers;
import io.undertow.Undertow;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.Methods;
import io.undertow.util.StatusCodes;
import io.undertow.websockets.WebSocketConnectionCallback;
import io.undertow.websockets.core.AbstractReceiveListener;
import io.undertow.websockets.core.BufferedTextMessage;
import io.undertow.websockets.core.StreamSourceFrameChannel;
import io.undertow.websockets.core.WebSocketChannel;
import io.undertow.websockets.core.WebSockets;
import io.undertow.websockets.spi.WebSocketHttpExchange;

public final class AirbandWebServer implements AutoCloseable {
    private static final Pattern TYPE = Pattern.compile("\"type\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern CHANNELS = Pattern.compile("\"channels\"\\s*:\\s*\\[(.*?)]", Pattern.DOTALL);
    private static final Pattern STRING = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern PEAK = Pattern.compile("\"peak\"\\s*:\\s*(true|false)");

    private final Undertow undertow;
    private final LiveAudioHub hub;
    private final HistoricalRecordings history;
    private final RecordingMarks marks;
    private final Path outputDir;
    private final int recentChannelLimit;
    private final int opusSampleRateHz;
    private final int opusFrameMillis;
    private final Path runtimeJar = runtimeJarPath();
    private final List<LiveSpectrum> spectra;
    private final WebAuth auth;
    private final Set<Watched> sockets = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "airband-web-auth-sweep");
        thread.setDaemon(true);
        return thread;
    });

    public AirbandWebServer(String host, int port, int recentChannelLimit, Path outputDir,
                            LiveAudioHub hub, int opusSampleRateHz, int opusFrameMillis,
                            List<LiveSpectrum> spectra, WebAuth auth) {
        this.hub = hub;
        this.spectra = List.copyOf(spectra);
        this.auth = auth;
        this.outputDir = outputDir;
        this.opusSampleRateHz = opusSampleRateHz;
        this.opusFrameMillis = opusFrameMillis;
        this.history = new HistoricalRecordings(outputDir, hub, opusSampleRateHz, opusFrameMillis);
        try {
            int seeded = history.seedLastActivityFromDbEnds();
            if (seeded > 0) {
                System.out.printf("Airband web: seeded last activity for %,d channels from recording DBs%n", seeded);
            }
        } catch (IOException e) {
            System.err.println("Airband web: failed to seed last activity from recording DBs: " + e.getMessage());
        }
        this.marks = new RecordingMarks(outputDir.resolve("marks.jsonl"));
        this.recentChannelLimit = recentChannelLimit;
        HttpHandler routes = Handlers.path()
                .addExactPath("/airband/ws", Handlers.websocket(new Callback()))
                .addExactPath("/airband/spectrum/ws", spectrumUpgrade(Handlers.websocket(new SpectrumCallback())))
                .addExactPath("/airband/api/me", this::meResource)
                .addExactPath("/airband/api/last-utterance", this::lastUtteranceResource)
                .addPrefixPath("/airband/api/users", new UsersApi(auth))
                .addExactPath("/airband/api/recording-files", this::recordingFilesResource)
                .addExactPath("/airband/api/marks", this::marksResource)
                .addPrefixPath("/airband/recordings", this::recordingResource)
                .addPrefixPath("/airband", this::staticResource)
                .addExactPath("/", exchange -> redirect(exchange, "/airband/"));
        this.undertow = Undertow.builder()
                .addHttpListener(port, host)
                .setHandler(auth.wrap(routes))
                .build();
    }

    public void start() {
        undertow.start();
        sweeper.scheduleWithFixedDelay(this::sweepSockets, SWEEP_SECONDS, SWEEP_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * A WebSocket and its principal. Sockets live for hours, so they are re-checked here rather
     * than per request: once the key is rotated, disabled or its grants change, the socket is
     * closed and the page reconnects with whatever the key now allows.
     */
    private record Watched(WebSocketChannel channel, Principal principal, Runnable revoke) {
    }

    private static final long SWEEP_SECONDS = 2;

    private void watch(WebSocketChannel channel, Principal principal, Runnable revoke) {
        Watched watched = new Watched(channel, principal, revoke);
        sockets.add(watched);
        channel.addCloseTask(ch -> sockets.remove(watched));
    }

    private void sweepSockets() {
        try {
            for (Watched watched : sockets) {
                Principal now = auth.refresh(watched.principal());
                if (now == null || !now.grants().equals(watched.principal().grants())) {
                    sockets.remove(watched);
                    watched.revoke().run();
                    WebSockets.sendClose(CLOSE_GRANTS_CHANGED, "Access changed", watched.channel(), null);
                }
            }
        } catch (RuntimeException e) {
            System.err.println("Airband web: socket sweep failed: " + e);
        }
    }

    // A private-use close code: the page reconnects and finds out what it may still do.
    private static final int CLOSE_GRANTS_CHANGED = 4403;

    private HttpHandler spectrumUpgrade(HttpHandler upgrade) {
        return exchange -> {
            if (WebAuth.require(exchange, WebAuth.principal(exchange).grants().waterfall())) {
                upgrade.handleRequest(exchange);
            }
        };
    }

    /** A channel's last utterance, for replaying it; any key that can see the channel may ask. */
    private void lastUtteranceResource(HttpServerExchange exchange) {
        List<String> names = queryChannels(exchange.getQueryParameters());
        var channel = names.size() == 1 ? hub.channelByName(names.get(0)) : null;
        if (channel == null || !WebAuth.principal(exchange).grants().canSee(channel.name())) {
            writeError(exchange, StatusCodes.NOT_FOUND, "No such channel");
            return;
        }
        LiveAudioHub.LastUtterance last = hub.lastUtterance(channel.id());
        if (last == null) {
            writeError(exchange, StatusCodes.NOT_FOUND, "No recording yet");
            return;
        }
        writeJson(exchange, "{\"utterance\":" + LiveAudioHub.utteranceJson(channel, last) + "}");
    }

    /**
     * Whether a key without history may read these bytes: only from the channel's own Opus file,
     * and only within its last utterance.
     */
    private boolean withinLastUtterance(String channelName, String fileName, long start, long end) {
        var channel = hub.channelByName(channelName);
        LiveAudioHub.LastUtterance last = channel == null ? null : hub.lastUtterance(channel.id());
        return last != null && last.opusFileName().equals(fileName)
                && start >= last.startOffset() && end < last.endOffset();
    }

    private void meResource(HttpServerExchange exchange) {
        Principal principal = WebAuth.principal(exchange);
        Grants grants = principal.grants();
        StringBuilder json = new StringBuilder(256);
        json.append("{\"id\":\"").append(LiveAudioHub.escape(principal.userId())).append("\",\"channels\":[");
        List<String> channels = grants.channelList();
        for (int i = 0; i < channels.size(); i++) {
            if (i > 0) json.append(',');
            json.append('"').append(LiveAudioHub.escape(channels.get(i))).append('"');
        }
        json.append("],\"history\":").append(grants.history())
                .append(",\"waterfall\":").append(grants.waterfall())
                .append(",\"marks\":").append(grants.marks())
                .append(",\"delegate\":").append(grants.delegate())
                .append(",\"auth\":").append(auth.enabled())
                .append('}');
        writeJson(exchange, json.toString());
    }

    private void staticResource(HttpServerExchange exchange) throws IOException {
        String path = exchange.getRelativePath();
        if (path.isEmpty() || path.equals("/")) {
            writeResource(exchange, "airband/index.html", "text/html; charset=utf-8");
            return;
        }
        if (path.contains("..")) {
            exchange.setStatusCode(StatusCodes.NOT_FOUND);
            return;
        }
        writeResource(exchange, "airband" + path, contentType(path));
    }

    private void recordingFilesResource(HttpServerExchange exchange) throws IOException {
        Grants grants = WebAuth.principal(exchange).grants();
        if (!WebAuth.require(exchange, grants.history())) {
            return;
        }
        List<String> channelNames = queryChannels(exchange.getQueryParameters());
        StringBuilder json = new StringBuilder(4096);
        json.append("{\"files\":[");
        int count = 0;
        for (String channel : channelNames.isEmpty() ? allChannelNames() : channelNames) {
            if (!grants.canSee(channel) || hub.channelByName(channel) == null) {
                continue;
            }
            Path channelDir = outputDir.resolve(channel);
            if (!Files.isDirectory(channelDir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(channelDir)) {
                for (Path db : files
                        .filter(path -> path.getFileName().toString().endsWith(".udb"))
                        .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
                        .toList()) {
                    String base = db.getFileName().toString().replaceFirst("\\.udb$", "");
                    Path opus = channelDir.resolve(base + ".opus");
                    if (!Files.isRegularFile(opus)) {
                        continue;
                    }
                    if (count++ > 0) json.append(',');
                    json.append('{')
                            .append("\"channel\":\"").append(LiveAudioHub.escape(channel)).append("\",")
                            .append("\"dbUrl\":\"/airband/recordings/").append(LiveAudioHub.escape(channel))
                            .append('/').append(LiveAudioHub.escape(db.getFileName().toString())).append("\",")
                            .append("\"opusUrl\":\"/airband/recordings/").append(LiveAudioHub.escape(channel))
                            .append('/').append(LiveAudioHub.escape(opus.getFileName().toString())).append("\",")
                            .append("\"sampleRate\":").append(opusSampleRateHz).append(',')
                            .append("\"frameMillis\":").append(opusFrameMillis)
                            .append('}');
                }
            }
        }
        json.append("]}");
        writeJson(exchange, json.toString());
    }

    private void marksResource(HttpServerExchange exchange) {
        Principal principal = WebAuth.principal(exchange);
        if (!WebAuth.require(exchange, principal.grants().marks())) {
            return;
        }
        if (exchange.getRequestMethod().equals(Methods.GET)) {
            writeJson(exchange, marks.listJson(principal.grants()));
        } else if (exchange.getRequestMethod().equals(Methods.POST)) {
            exchange.getRequestReceiver().receiveFullString((ex, body) -> {
                try {
                    RecordingMarks.Mark mark = marks.add(body, principal);
                    auth.audit(ex, "mark_add", principal, AuditLog.details("mark", mark.id(),
                            "channels", String.join(",", mark.channels()), "at", java.time.Instant.ofEpochMilli(mark.millis())));
                    writeJson(ex, mark.clientJson(mark.channels()).toString());
                } catch (SecurityException e) {
                    writeError(ex, StatusCodes.FORBIDDEN, e.getMessage());
                } catch (IllegalArgumentException e) {
                    writeError(ex, StatusCodes.BAD_REQUEST, e.getMessage());
                } catch (IOException e) {
                    writeError(ex, StatusCodes.INTERNAL_SERVER_ERROR, "Failed to save the mark: " + e.getMessage());
                }
            }, StandardCharsets.UTF_8);
        } else if (exchange.getRequestMethod().equals(Methods.DELETE)) {
            Deque<String> ids = exchange.getQueryParameters().get("id");
            try {
                long id = Long.parseLong(ids == null ? "" : ids.getFirst());
                switch (marks.delete(id, principal)) {
                    case DELETED -> {
                        auth.audit(exchange, "mark_delete", principal, AuditLog.details("mark", id));
                        writeJson(exchange, "{\"deleted\":" + id + "}");
                    }
                    case NOT_FOUND -> writeError(exchange, StatusCodes.NOT_FOUND, "No mark " + id);
                    case FORBIDDEN -> writeError(exchange, StatusCodes.FORBIDDEN,
                            "No access to some channels");
                }
            } catch (NumberFormatException e) {
                writeError(exchange, StatusCodes.BAD_REQUEST, "A mark id is needed");
            } catch (IOException e) {
                writeError(exchange, StatusCodes.INTERNAL_SERVER_ERROR, "Failed to delete the mark: " + e.getMessage());
            }
        } else {
            exchange.setStatusCode(StatusCodes.METHOD_NOT_ALLOWED);
        }
    }

    private void recordingResource(HttpServerExchange exchange) throws IOException {
        if (exchange.isInIoThread()) {
            // The file is streamed with blocking reads, which must not run on an IO thread.
            exchange.dispatch(this::recordingResource);
            return;
        }
        String relative = exchange.getRelativePath();
        if (relative.startsWith("/")) {
            relative = relative.substring(1);
        }
        if (!isRecordingPath(relative)) {
            exchange.setStatusCode(StatusCodes.NOT_FOUND);
            return;
        }
        Grants grants = WebAuth.principal(exchange).grants();
        String channelName = relative.substring(0, relative.indexOf('/'));
        if (!WebAuth.require(exchange, grants.canSee(channelName))) {
            return;
        }
        Path file = outputDir.resolve(relative).normalize();
        if (!file.startsWith(outputDir.normalize()) || !Files.isRegularFile(file)) {
            exchange.setStatusCode(StatusCodes.NOT_FOUND);
            return;
        }

        long size = Files.size(file);
        long start = 0;
        long end = size - 1;
        boolean partial = false;
        String range = exchange.getRequestHeaders().getFirst(Headers.RANGE);
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring("bytes=".length());
            int dash = spec.indexOf('-');
            try {
                if (dash >= 0 && spec.indexOf(',') < 0) {
                    String startText = spec.substring(0, dash).strip();
                    String endText = spec.substring(dash + 1).strip();
                    if (startText.isEmpty() && !endText.isEmpty()) {
                        long suffixLength = Long.parseLong(endText);
                        start = Math.max(0, size - suffixLength);
                        end = size - 1;
                    } else {
                        if (!startText.isEmpty()) start = Long.parseLong(startText);
                        if (!endText.isEmpty()) end = Long.parseLong(endText);
                    }
                    partial = true;
                }
            } catch (NumberFormatException e) {
                start = -1;
            }
        }
        if (!grants.history() && (!partial || start < 0 || end < start || start >= size)) {
            // Answer before 416, which would give away the file's size.
            WebAuth.require(exchange, false);
            return;
        }
        if (size == 0 || start < 0 || end < start || start >= size) {
            exchange.setStatusCode(StatusCodes.REQUEST_RANGE_NOT_SATISFIABLE);
            exchange.getResponseHeaders().put(Headers.CONTENT_RANGE, "bytes */" + size);
            return;
        }
        end = Math.min(end, size - 1);
        // Without history, only a byte range inside the channel's last utterance.
        if (!grants.history() && !WebAuth.require(exchange, partial
                && withinLastUtterance(channelName, file.getFileName().toString(), start, end))) {
            return;
        }
        long length = end - start + 1;
        exchange.setStatusCode(partial ? StatusCodes.PARTIAL_CONTENT : StatusCodes.OK);
        exchange.getResponseHeaders().put(Headers.ACCEPT_RANGES, "bytes");
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, contentType(file.getFileName().toString()));
        exchange.getResponseHeaders().put(Headers.CONTENT_LENGTH, Long.toString(length));
        if (partial) {
            exchange.getResponseHeaders().put(Headers.CONTENT_RANGE,
                    "bytes " + start + "-" + end + "/" + size);
        }
        // Streamed in fixed-size chunks so a request never holds more than one chunk in memory.
        exchange.startBlocking();
        ByteBuffer chunk = ByteBuffer.allocate(64 * 1024);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
             OutputStream out = exchange.getOutputStream()) {
            channel.position(start);
            long remaining = length;
            while (remaining > 0) {
                chunk.clear().limit((int) Math.min(chunk.capacity(), remaining));
                int read = channel.read(chunk);
                if (read < 0) {
                    break;
                }
                out.write(chunk.array(), 0, read);
                remaining -= read;
            }
        }
    }

    /**
     * Only a channel's own recordings are served: {@code <channel>/<name>.udb} or {@code .opus}.
     * Everything else in the output directory, such as {@code marks.jsonl}, stays private.
     */
    private boolean isRecordingPath(String relative) {
        int slash = relative.indexOf('/');
        if (slash <= 0 || slash != relative.lastIndexOf('/')) {
            return false;
        }
        String channel = relative.substring(0, slash);
        String name = relative.substring(slash + 1);
        return hub.channelByName(channel) != null
                && !name.startsWith(".")
                && (name.endsWith(".udb") || name.endsWith(".opus"))
                && !relative.contains("..")
                && !relative.contains("\\");
    }

    private static void redirect(HttpServerExchange exchange, String location) {
        exchange.setStatusCode(StatusCodes.FOUND);
        exchange.getResponseHeaders().put(Headers.LOCATION, location);
    }

    private void writeResource(HttpServerExchange exchange, String name, String contentType) throws IOException {
        byte[] bytes = readResource(name);
        if (bytes == null) {
            exchange.setStatusCode(StatusCodes.NOT_FOUND);
            return;
        }
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, contentType);
        exchange.getResponseSender().send(ByteBuffer.wrap(bytes));
    }

    private byte[] readResource(String name) throws IOException {
        if (runtimeJar != null) {
            try (ZipFile jar = new ZipFile(runtimeJar.toFile())) {
                var entry = jar.getEntry(name);
                if (entry != null) {
                    try (InputStream in = jar.getInputStream(entry)) {
                        return in.readAllBytes();
                    }
                }
            } catch (IOException ignored) {
                // SFTP may briefly expose an incomplete JAR. Use the original
                // classpath resource until the next request retries the new one.
            }
        }
        try (InputStream in = AirbandWebServer.class.getClassLoader().getResourceAsStream(name)) {
            return in == null ? null : in.readAllBytes();
        }
    }

    private static Path runtimeJarPath() {
        try {
            Path location = Path.of(AirbandWebServer.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()).toAbsolutePath().normalize();
            return Files.isRegularFile(location) && location.getFileName().toString().endsWith(".jar")
                    ? location
                    : null;
        } catch (Exception ignored) {
            // Development runs load resources from target/classes instead.
            return null;
        }
    }

    private static void writeJson(HttpServerExchange exchange, String json) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json; charset=utf-8");
        exchange.getResponseSender().send(json);
    }

    private static void writeError(HttpServerExchange exchange, int status, String message) {
        exchange.setStatusCode(status);
        writeJson(exchange, "{\"error\":\"" + LiveAudioHub.escape(message == null ? "" : message) + "\"}");
    }

    private static String contentType(String path) {
        if (path.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".opus")) return "audio/ogg; codecs=opus";
        if (path.endsWith(".udb")) return "application/octet-stream";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }

    @Override
    public void close() {
        sweeper.shutdownNow();
        undertow.stop();
    }

    private final class Callback implements WebSocketConnectionCallback {
        @Override
        public void onConnect(WebSocketHttpExchange exchange, WebSocketChannel channel) {
            Principal principal = WebAuth.principal(exchange);
            LiveAudioHub.Client client = hub.register(channel, principal.grants());
            channel.getReceiveSetter().set(new Receiver(client));
            channel.addCloseTask(ch -> hub.unregister(client));
            watch(channel, principal, () -> hub.unregister(client));
            channel.resumeReceives();
            sendText(channel, hub.channelListJson(recentChannelLimit, client.grants()));
        }
    }

    private final class Receiver extends AbstractReceiveListener {
        private final LiveAudioHub.Client client;

        Receiver(LiveAudioHub.Client client) {
            this.client = client;
        }

        @Override
        protected void onFullTextMessage(WebSocketChannel channel, BufferedTextMessage message) {
            handle(channel, message.getData());
        }

        @Override
        protected void onError(WebSocketChannel channel, Throwable error) {
            hub.unregister(client);
        }

        @Override
        protected void onClose(WebSocketChannel webSocketChannel, StreamSourceFrameChannel channel) {
            hub.unregister(client);
        }

        private void handle(WebSocketChannel channel, String json) {
            try {
                switch (type(json)) {
                    case "list_channels" -> sendText(channel, hub.channelListJson(recentChannelLimit, client.grants()));
                    case "subscribe_live" -> {
                        List<String> refused = client.subscribe(channels(json));
                        sendText(channel, "{\"type\":\"subscribed\"}");
                        if (!refused.isEmpty()) {
                            error(channel, "No access to " + String.join(", ", refused));
                        }
                    }
                    case "unsubscribe_live" -> {
                        client.unsubscribe(channels(json));
                        sendText(channel, "{\"type\":\"unsubscribed\"}");
                    }
                    default -> error(channel, "Unknown command");
                }
            } catch (Exception e) {
                error(channel, e.getMessage());
            }
        }
    }

    /**
     * The waterfall's socket. It is separate from the audio socket so that a slow waterfall
     * cannot hold up audio, and a viewer watches one SDR at a time.
     */
    private final class SpectrumCallback implements WebSocketConnectionCallback {
        @Override
        public void onConnect(WebSocketHttpExchange exchange, WebSocketChannel channel) {
            Principal principal = WebAuth.principal(exchange);
            var receiver = new SpectrumReceiver();
            channel.getReceiveSetter().set(receiver);
            channel.addCloseTask(ch -> receiver.detach());
            watch(channel, principal, receiver::detach);
            channel.resumeReceives();
            sendText(channel, spectrumSourcesJson(principal.grants()));
        }
    }

    private final class SpectrumReceiver extends AbstractReceiveListener {
        private LiveSpectrum spectrum;
        private LiveSpectrum.Viewer viewer;

        @Override
        protected synchronized void onFullTextMessage(WebSocketChannel channel, BufferedTextMessage message) {
            String json = message.getData();
            try {
                switch (type(json)) {
                    case "view" -> {
                        int index = (int) number(json, "source");
                        if (index < 0 || index >= spectra.size()) {
                            throw new IllegalArgumentException("No such SDR: " + index);
                        }
                        LiveSpectrum wanted = spectra.get(index);
                        if (wanted != spectrum) {
                            detach();
                            spectrum = wanted;
                            viewer = wanted.addViewer(channel);
                        }
                        Matcher peak = PEAK.matcher(json);
                        viewer.setView(number(json, "startHz"), number(json, "endHz"),
                                (int) number(json, "bins"), peak.find() && peak.group(1).equals("true"));
                    }
                    case "stop" -> detach();
                    default -> error(channel, "Unknown command");
                }
            } catch (Exception e) {
                error(channel, e.getMessage());
            }
        }

        @Override
        protected void onError(WebSocketChannel channel, Throwable error) {
            detach();
        }

        @Override
        protected void onClose(WebSocketChannel webSocketChannel, StreamSourceFrameChannel channel) {
            detach();
        }

        synchronized void detach() {
            if (spectrum != null) {
                spectrum.removeViewer(viewer);
            }
            spectrum = null;
            viewer = null;
        }
    }

    /** The SDRs and the granted channels on them. The waterfall itself covers each SDR's whole span. */
    private String spectrumSourcesJson(Grants grants) {
        StringBuilder json = new StringBuilder(4096);
        json.append("{\"type\":\"spectrum_sources\",\"sources\":[");
        for (int i = 0; i < spectra.size(); i++) {
            LiveSpectrum spectrum = spectra.get(i);
            if (i > 0) json.append(',');
            json.append("{\"id\":").append(spectrum.index())
                    .append(",\"centerHz\":").append(Math.round(spectrum.centerHz()))
                    .append(",\"sampleRateHz\":").append(Math.round(spectrum.sampleRateHz()))
                    .append(",\"fftSize\":").append(spectrum.fftSize())
                    .append(",\"linesPerSecond\":")
                    .append(String.format(java.util.Locale.ROOT, "%.3f", spectrum.linesPerSecond()))
                    .append('}');
        }
        json.append("],\"maxBins\":").append(LiveSpectrum.MAX_BINS).append(",\"channels\":[");
        int count = 0;
        for (var channel : hub.channels()) {
            if (!grants.canSee(channel.name())) {
                continue;
            }
            if (count++ > 0) json.append(',');
            json.append("{\"name\":\"").append(LiveAudioHub.escape(channel.name()))
                    .append("\",\"frequencyHz\":").append(Math.round(channel.frequencyHz())).append('}');
        }
        json.append("]}");
        return json.toString();
    }

    private static double number(String json, String key) {
        Matcher matcher = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?[0-9.]+(?:[eE][-+]?[0-9]+)?)").matcher(json);
        if (!matcher.find()) {
            throw new IllegalArgumentException("Missing " + key);
        }
        return Double.parseDouble(matcher.group(1));
    }

    private static String type(String json) {
        Matcher matcher = TYPE.matcher(json);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static List<String> channels(String json) {
        Matcher array = CHANNELS.matcher(json);
        if (!array.find()) {
            return List.of();
        }
        var channels = new ArrayList<String>();
        Matcher strings = STRING.matcher(array.group(1));
        while (strings.find()) {
            channels.add(unescape(strings.group(1)));
        }
        return channels;
    }

    private static List<String> queryChannels(Map<String, Deque<String>> query) {
        Deque<String> values = query.get("channel");
        return values == null ? List.of() : List.copyOf(values);
    }

    private List<String> allChannelNames() {
        var names = new ArrayList<String>();
        for (var channel : hub.channels()) {
            names.add(channel.name());
        }
        return names;
    }

    private static String unescape(String input) {
        return input.replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static void sendText(WebSocketChannel channel, String text) {
        WebSockets.sendText(text, channel, null);
    }

    private static void error(WebSocketChannel channel, String message) {
        sendText(channel, "{\"type\":\"error\",\"message\":\"" + LiveAudioHub.escape(message == null ? "" : message) + "\"}");
    }
}

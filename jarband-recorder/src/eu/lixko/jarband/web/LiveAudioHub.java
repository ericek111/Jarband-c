package eu.lixko.jarband.web;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

import eu.lixko.jarband.app.StationDirectory;
import eu.lixko.jarband.dsp.channelizer.ChannelPlan;
import eu.lixko.jarband.dsp.channelizer.LogicalChannel;
import eu.lixko.jarband.recording.EncodedOpusFrame;
import eu.lixko.jarband.recording.OpusFrameSink;
import eu.lixko.jarband.web.auth.Grants;
import io.undertow.websockets.core.WebSocketChannel;
import io.undertow.websockets.core.WebSockets;

public final class LiveAudioHub implements OpusFrameSink {
    private static final long MIN_BROADCAST_UTTERANCE_MILLIS = 100;
    public static final int PACKET_MAGIC = 0x4a424f50; // JBOP
    public static final int RECORDING_MAGIC = 0x4a425243; // JBRC
    private static final int LIVE_BATCH_MILLIS = 200;

    private final List<LogicalChannel> channels;
    private final ChannelActivity[] activity;
    private final CopyOnWriteArraySet<Client> clients = new CopyOnWriteArraySet<>();
    /** Each channel's most recent closed utterance: the only recording keys without history may fetch. */
    private final LastUtterance[] lastUtterances;
    private final StationDirectory stations;

    public LiveAudioHub(ChannelPlan plan) {
        this(plan, StationDirectory.empty());
    }

    public LiveAudioHub(ChannelPlan plan, StationDirectory stations) {
        this.stations = stations;
        this.channels = List.copyOf(plan.channels());
        this.activity = new ChannelActivity[channels.size()];
        this.lastUtterances = new LastUtterance[channels.size()];
        for (LogicalChannel channel : channels) {
            activity[channel.id()] = new ChannelActivity();
        }
    }

    public Client register(WebSocketChannel channel, Grants grants) {
        Client client = new Client(channel, grants);
        clients.add(client);
        return client;
    }

    public void unregister(Client client) {
        clients.remove(client);
    }

    public List<LogicalChannel> channels() {
        return channels;
    }

    public LogicalChannel channelByName(String name) {
        for (LogicalChannel channel : channels) {
            if (channel.name().equals(name)) {
                return channel;
            }
        }
        return null;
    }

    /** Where a channel's last utterance sits in its Opus file: bytes {@code [startOffset, endOffset)}. */
    public record LastUtterance(String opusFileName, int startOffset, int endOffset, long startMillis,
                                long endMillis, long durationMillis, float averageSnrDb, int sampleRateHz,
                                int frameMillis) {
    }

    public LastUtterance lastUtterance(int channelId) {
        synchronized (lastUtterances) {
            return lastUtterances[channelId];
        }
    }

    /** From the recording files at startup; a live utterance that closes later wins. */
    void seedLastUtterance(int channelId, LastUtterance utterance) {
        synchronized (lastUtterances) {
            LastUtterance current = lastUtterances[channelId];
            if (current == null || current.startMillis() < utterance.startMillis()) {
                lastUtterances[channelId] = utterance;
            }
        }
    }

    void seedLastActivity(int channelId, long unixMillis) {
        if (unixMillis <= 0) {
            return;
        }
        ChannelActivity item = activity[channelId];
        item.lastActivityMillis = Math.max(item.lastActivityMillis, unixMillis);
    }

    /** The channels the grants reach, and the most recently active of them. */
    public String channelListJson(int recentLimit, Grants grants) {
        stations.refreshIfModified();
        List<LogicalChannel> visible = new ArrayList<>(channels.size());
        for (LogicalChannel channel : channels) {
            if (grants.canSee(channel.name())) {
                visible.add(channel);
            }
        }
        StringBuilder json = new StringBuilder(8192);
        json.append("{\"type\":\"channels\",\"channels\":[");
        for (int i = 0; i < visible.size(); i++) {
            if (i > 0) json.append(',');
            appendChannel(json, visible.get(i));
        }
        json.append("],\"recent\":[");
        List<LogicalChannel> recent = new ArrayList<>(visible);
        recent.sort(Comparator.comparingLong((LogicalChannel c) -> activity[c.id()].lastActivityMillis).reversed());
        int emitted = 0;
        for (LogicalChannel channel : recent) {
            if (activity[channel.id()].lastActivityMillis <= 0) {
                break;
            }
            if (emitted >= recentLimit) {
                break;
            }
            if (emitted++ > 0) json.append(',');
            appendChannel(json, channel);
        }
        json.append("]}");
        return json.toString();
    }

    private void appendChannel(StringBuilder json, LogicalChannel channel) {
        ChannelActivity item = activity[channel.id()];
        json.append('{')
                .append("\"id\":").append(channel.id()).append(',')
                .append("\"name\":\"").append(escape(channel.name())).append("\",")
                .append("\"frequencyHz\":").append(Math.round(channel.frequencyHz())).append(',')
                .append("\"lastActivityMillis\":").append(item.lastActivityMillis).append(',')
                .append("\"active\":").append(item.active);
        StationDirectory.Station station = stations.get(channel.name());
        if (station != null) {
            if (station.label() != null) {
                json.append(",\"label\":\"").append(escape(station.label())).append('"');
            }
            if (station.callsign() != null) {
                json.append(",\"callsign\":\"").append(escape(station.callsign())).append('"');
            }
            if (station.bot() != null) {
                json.append(",\"bot\":").append(station.bot());
            }
            if (station.top() != null) {
                json.append(",\"top\":").append(station.top());
            }
        }
        json.append('}');
    }

    private String activityJson(LogicalChannel channel) {
        stations.refreshIfModified();
        StringBuilder json = new StringBuilder(160);
        json.append("{\"type\":\"activity\",\"channel\":");
        appendChannel(json, channel);
        json.append('}');
        return json.toString();
    }

    @Override
    public void accept(EncodedOpusFrame frame) {
        ChannelActivity item = activity[frame.channelId()];
        boolean wasActive = item.active;
        if (!wasActive) {
            item.utteranceStartMillis = frame.unixMillis();
        }
        item.lastActivityMillis = frame.unixMillis();
        item.active = true;

        for (Client client : clients) {
            if (client.isSubscribed(frame.channelId())) {
                client.enqueueLive(frame);
            }
        }
        if (!wasActive) {
            broadcastActivity(channels.get(frame.channelId()));
        }
    }

    @Override
    public void recordingBytes(OpusFrameSink.RecordingBytes bytes) {
        for (Client client : clients) {
            // These are pieces of the recording files, so they are history.
            if (client.isSubscribed(bytes.channelId()) && client.canSeeHistory(bytes.channelId())) {
                client.sendRecordingBytes(bytes);
            }
        }
    }

    public void closeUtterance(int channelId, long unixMillis, OpusFrameSink.UtteranceClosed utterance) {
        ChannelActivity item = activity[channelId];
        item.active = false;
        item.lastActivityMillis = Math.max(item.lastActivityMillis, unixMillis);
        for (Client client : clients) {
            client.flushLiveBatch(channelId);
        }
        LogicalChannel channel = channels.get(channelId);
        broadcastActivity(channel);
        LastUtterance last = lastUtterance(utterance);
        if (last != null) {
            synchronized (lastUtterances) {
                lastUtterances[channelId] = last;
            }
            broadcastUtteranceClosed(channel, last);
        }
    }

    private static LastUtterance lastUtterance(OpusFrameSink.UtteranceClosed utterance) {
        if (utterance == null || utterance.startMillis() <= 0
                || utterance.endMillis() - utterance.startMillis() < MIN_BROADCAST_UTTERANCE_MILLIS) {
            return null;
        }
        return new LastUtterance(utterance.opusFileName(), utterance.startOffset(), utterance.endOffset(),
                utterance.startMillis(), utterance.endMillis(), utterance.durationMillis(),
                Float.isFinite(utterance.averageSnrDb()) ? utterance.averageSnrDb() : 0.0f,
                utterance.sampleRateHz(), utterance.frameMillis());
    }

    /** The utterance as the browser's history code reads it. */
    public static String utteranceJson(LogicalChannel channel, LastUtterance utterance) {
        StringBuilder json = new StringBuilder(320);
        json.append("{\"channel\":\"").append(escape(channel.name())).append("\",")
                .append("\"startMillis\":").append(utterance.startMillis()).append(',')
                .append("\"endMillis\":").append(utterance.endMillis()).append(',')
                .append("\"durationMillis\":").append(utterance.durationMillis()).append(',')
                .append("\"averageSnrDb\":")
                .append(String.format(java.util.Locale.ROOT, "%.3f", utterance.averageSnrDb())).append(',')
                .append("\"opusUrl\":\"/airband/recordings/").append(escape(channel.name()))
                .append('/').append(escape(utterance.opusFileName())).append("\",")
                .append("\"startOffset\":").append(utterance.startOffset()).append(',')
                .append("\"endOffset\":").append(utterance.endOffset()).append(',')
                .append("\"sampleRate\":").append(utterance.sampleRateHz()).append(',')
                .append("\"frameMillis\":").append(utterance.frameMillis())
                .append('}');
        return json.toString();
    }

    private void broadcastActivity(LogicalChannel channel) {
        String message = activityJson(channel);
        for (Client client : clients) {
            if (client.channel.isOpen() && client.canSee(channel.id())) {
                WebSockets.sendText(message, client.channel, null);
            }
        }
    }

    private void broadcastUtteranceClosed(LogicalChannel channel, LastUtterance utterance) {
        String message = "{\"type\":\"utterance_closed\",\"utterance\":" + utteranceJson(channel, utterance) + "}";
        for (Client client : clients) {
            // Clients without history use it only to replay this one utterance, which is all
            // the recordings route serves them.
            if (client.channel.isOpen() && client.canSee(channel.id())) {
                WebSockets.sendText(message, client.channel, null);
            }
        }
    }

    public static ByteBuffer packetMessage(EncodedOpusFrame frame) {
        return batchMessage(List.of(frame));
    }

    static String escape(String input) {
        StringBuilder out = new StringBuilder(input.length() + 8);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }

    public final class Client {
        private final WebSocketChannel channel;
        private final Set<Integer> subscriptions = new HashSet<>();
        private final ConcurrentHashMap<Integer, Batch> batches = new ConcurrentHashMap<>();
        private volatile Grants grants;

        private Client(WebSocketChannel channel, Grants grants) {
            this.channel = channel;
            this.grants = grants;
        }

        public Grants grants() {
            return grants;
        }

        /** Takes new grants and drops live subscriptions to channels they no longer reach. */
        public synchronized void setGrants(Grants grants) {
            this.grants = grants;
            subscriptions.removeIf(id -> !canSee(id));
        }

        public boolean canSee(int channelId) {
            return grants.canSee(channels.get(channelId).name());
        }

        public boolean canSeeHistory(int channelId) {
            return grants.history() && canSee(channelId);
        }

        /** Subscribes to the granted channels among {@code names} and returns the refused ones. */
        public synchronized List<String> subscribe(List<String> names) {
            var refused = new ArrayList<String>();
            for (String name : names) {
                LogicalChannel channel = channelByName(name);
                if (channel != null && canSee(channel.id())) {
                    subscriptions.add(channel.id());
                } else {
                    refused.add(name);
                }
            }
            return refused;
        }

        public synchronized void unsubscribe(List<String> names) {
            for (String name : names) {
                LogicalChannel channel = channelByName(name);
                if (channel != null) {
                    subscriptions.remove(channel.id());
                }
            }
        }

        public synchronized boolean isSubscribed(int channelId) {
            return subscriptions.contains(channelId);
        }

        void enqueueLive(EncodedOpusFrame frame) {
            batches.compute(frame.channelId(), (channelId, batch) -> {
                if (batch == null) {
                    batch = new Batch();
                }
                batch.add(frame);
                if (batch.durationMillis >= LIVE_BATCH_MILLIS) {
                    sendBatch(batch);
                    return null;
                }
                return batch;
            });
        }

        public void flushLiveBatches() {
            for (var entry : batches.entrySet()) {
                Batch batch = batches.remove(entry.getKey());
                if (batch != null && !batch.frames.isEmpty()) {
                    sendBatch(batch);
                }
            }
        }

        public void flushLiveBatch(int channelId) {
            Batch batch = batches.remove(channelId);
            if (batch != null && !batch.frames.isEmpty()) {
                sendBatch(batch);
            }
        }

        private void sendBatch(Batch batch) {
            if (!channel.isOpen() || batch.frames.isEmpty()) {
                return;
            }
            WebSockets.sendBinary(batchMessage(batch.frames), channel, null);
        }

        private void sendRecordingBytes(OpusFrameSink.RecordingBytes bytes) {
            if (!channel.isOpen()) {
                return;
            }
            WebSockets.sendBinary(recordingBytesMessage(bytes), channel, null);
        }

        public WebSocketChannel channel() {
            return channel;
        }

    }

    private static ByteBuffer recordingBytesMessage(OpusFrameSink.RecordingBytes bytes) {
        byte[] channelName = bytes.channelName().getBytes(StandardCharsets.UTF_8);
        byte[] fileName = bytes.fileName().getBytes(StandardCharsets.UTF_8);
        byte[] payload = bytes.bytes();
        int length = 4 + 2 + 2
                + 2 + 2 + 4 + 4 + 2 + 2
                + channelName.length + fileName.length + payload.length;
        ByteBuffer buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(RECORDING_MAGIC);
        buffer.putShort((short) 1);
        buffer.putShort((short) 1);
        buffer.putShort((short) 1);
        buffer.putShort((short) bytes.channelId());
        buffer.putInt(bytes.offset());
        buffer.putInt(payload.length);
        buffer.putShort((short) channelName.length);
        buffer.putShort((short) fileName.length);
        buffer.put(channelName);
        buffer.put(fileName);
        buffer.put(payload);
        buffer.flip();
        return buffer;
    }

    private static ByteBuffer batchMessage(List<EncodedOpusFrame> frames) {
        int bytes = 4 + 2 + 2;
        for (EncodedOpusFrame frame : frames) {
            byte[] name = frame.channelName().getBytes(StandardCharsets.UTF_8);
            byte[] streamKey = frame.streamKey().getBytes(StandardCharsets.UTF_8);
            bytes += 2 + 2 + 4 + 8 + 4 + 4 + 8 + 2 + name.length + 2 + streamKey.length
                    + frame.packet().length;
        }
        ByteBuffer buffer = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(PACKET_MAGIC);
        buffer.putShort((short) 2);
        buffer.putShort((short) frames.size());
        for (EncodedOpusFrame frame : frames) {
            byte[] name = frame.channelName().getBytes(StandardCharsets.UTF_8);
            byte[] streamKey = frame.streamKey().getBytes(StandardCharsets.UTF_8);
            byte[] packet = frame.packet();
            buffer.putShort((short) 2);
            buffer.putShort((short) frame.channelId());
            buffer.putInt(frame.sampleRateHz());
            buffer.putLong(frame.unixMillis());
            buffer.putInt(frame.durationMillis());
            buffer.putInt(packet.length);
            buffer.putLong(frame.sequence());
            buffer.putShort((short) name.length);
            buffer.put(name);
            buffer.putShort((short) streamKey.length);
            buffer.put(streamKey);
            buffer.put(packet);
        }
        buffer.flip();
        return buffer;
    }

    private static final class Batch {
        final ArrayList<EncodedOpusFrame> frames = new ArrayList<>();
        int durationMillis;

        void add(EncodedOpusFrame frame) {
            frames.add(frame);
            durationMillis += frame.durationMillis();
        }
    }

    private static final class ChannelActivity {
        volatile long lastActivityMillis;
        volatile long utteranceStartMillis;
        volatile boolean active;
    }
}

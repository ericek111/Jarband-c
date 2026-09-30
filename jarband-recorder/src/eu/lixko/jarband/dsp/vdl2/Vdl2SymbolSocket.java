package eu.lixko.jarband.dsp.vdl2;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

public final class Vdl2SymbolSocket implements Vdl2SymbolSink, Closeable {
    private static final int SYMBOL_BUFFER_CAPACITY = 512;
    public static final int DEFAULT_MAX_SYMBOLS_PER_BATCH = 1;
    public static final int DEFAULT_BURST_START_FLUSH_SYMBOLS = 9;
    public static final int DEFAULT_MAX_BATCH_MILLIS = 25;
    private static final int HEADER_BYTES = 30;
    private static final long RECONNECT_INTERVAL_NANOS = 2_000_000_000L;
    private static final int FLAG_BURST_START = 1;
    private static final int FEEDBACK_DECODER_IDLE = 'I';

    private final InetSocketAddress address;
    private final int maxSymbolsPerBatch;
    private final int burstStartFlushSymbols;
    private final int maxBatchMillis;
    private final Map<Integer, Batch> batches = new HashMap<>();
    private final Map<Integer, Runnable> idleHandlers = new HashMap<>();
    private Socket socket;
    private OutputStream output;
    private Thread feedbackThread;
    private long nextConnectAttemptNanos;
    private long batchesSent;
    private long symbolsSent;
    private long batchesDropped;
    private long symbolsDropped;
    private long reconnects;
    private long connectionFailures;
    private long decoderIdleFeedbacks;
    private boolean connectedLogged;

    public Vdl2SymbolSocket(InetSocketAddress address) {
        this(address, DEFAULT_MAX_SYMBOLS_PER_BATCH,
                DEFAULT_BURST_START_FLUSH_SYMBOLS, DEFAULT_MAX_BATCH_MILLIS);
    }

    public Vdl2SymbolSocket(InetSocketAddress address, int maxSymbolsPerBatch,
                            int burstStartFlushSymbols, int maxBatchMillis) {
        if (maxSymbolsPerBatch <= 0 || maxSymbolsPerBatch > SYMBOL_BUFFER_CAPACITY) {
            throw new IllegalArgumentException("maxSymbolsPerBatch must be 1.." + SYMBOL_BUFFER_CAPACITY);
        }
        if (burstStartFlushSymbols <= 0 || burstStartFlushSymbols > SYMBOL_BUFFER_CAPACITY) {
            throw new IllegalArgumentException("burstStartFlushSymbols must be 1.." + SYMBOL_BUFFER_CAPACITY);
        }
        if (maxBatchMillis <= 0) {
            throw new IllegalArgumentException("maxBatchMillis must be positive");
        }
        this.address = address;
        this.maxSymbolsPerBatch = maxSymbolsPerBatch;
        this.burstStartFlushSymbols = burstStartFlushSymbols;
        this.maxBatchMillis = maxBatchMillis;
        tryConnect(System.nanoTime());
    }

    @Override
    public synchronized void accept(int frequencyHz, long unixMillis, int symbolBits, int reliability,
                                    float framePowerDbfs, float noiseFloorDbfs, float ppmError, boolean burstStart) {
        Batch batch = batches.computeIfAbsent(frequencyHz, ignored -> new Batch());
        if (burstStart && batch.count > 0) {
            flush(frequencyHz, batch);
        }
        if (batch.count > 0 && unixMillis - batch.firstUnixMillis >= maxBatchMillis) {
            flush(frequencyHz, batch);
        }
        if (batch.count == 0) {
            batch.firstUnixMillis = unixMillis;
            batch.flags = 0;
        }
        if (burstStart) {
            batch.flags |= FLAG_BURST_START;
        }
        batch.framePowerDbfs = framePowerDbfs;
        batch.noiseFloorDbfs = noiseFloorDbfs;
        batch.ppmError = ppmError;
        if (true) {
            batch.packetBytes[HEADER_BYTES + batch.count++] = (byte) (symbolBits & 0x07);
        } else { // disabled the reliability reporting for now
            // JV2S v2 byte: reliability (5 bits) in the high bits, D8PSK symbol (3 bits) in the low
            batch.packetBytes[HEADER_BYTES + batch.count++] = (byte) (((reliability & 0x1f) << 3) | (symbolBits & 0x07));
        }

        int limit = (batch.flags & FLAG_BURST_START) != 0
                ? burstStartFlushSymbols : maxSymbolsPerBatch;
        if (batch.count >= limit) {
            flush(frequencyHz, batch);
        }
    }

    @Override
    public synchronized void endBurst(int frequencyHz) {
        Batch batch = batches.get(frequencyHz);
        if (batch != null) {
            flush(frequencyHz, batch);
        }
    }

    public synchronized void onDecoderIdle(int frequencyHz, Runnable handler) {
        idleHandlers.put(frequencyHz, handler);
    }

    public synchronized void discardBuffered(int frequencyHz) {
        Batch batch = batches.get(frequencyHz);
        if (batch != null) {
            batch.count = 0;
            batch.flags = 0;
        }
    }

    private void flush(int frequencyHz, Batch batch) {
        if (batch.count == 0) {
            return;
        }
        long now = System.nanoTime();
        if (!ensureConnected(now)) {
            drop(batch);
            return;
        }
        ByteBuffer header = batch.header;
        header.clear();
        header.putInt(frequencyHz);
        header.putLong(batch.firstUnixMillis);
        header.putFloat(batch.framePowerDbfs);
        header.putFloat(batch.noiseFloorDbfs);
        header.putFloat(batch.ppmError);
        header.putShort((short) batch.count);
        header.putInt(batch.flags);
        try {
            output.write(batch.packetBytes, 0, HEADER_BYTES + batch.count);
            batchesSent++;
            symbolsSent += batch.count;
        } catch (IOException e) {
            disconnect(e);
            drop(batch);
            return;
        }
        batch.count = 0;
    }

    synchronized Counters countersAndReset() {
        Counters counters = new Counters(batchesSent, symbolsSent, batchesDropped, symbolsDropped,
                reconnects, connectionFailures, decoderIdleFeedbacks,
                socket != null && socket.isConnected() && !socket.isClosed());
        batchesSent = 0;
        symbolsSent = 0;
        batchesDropped = 0;
        symbolsDropped = 0;
        reconnects = 0;
        connectionFailures = 0;
        decoderIdleFeedbacks = 0;
        return counters;
    }

    @Override
    public synchronized void close() {
        for (var entry : batches.entrySet()) {
            flush(entry.getKey(), entry.getValue());
        }
        closeSocket();
    }

    private boolean ensureConnected(long now) {
        if (socket != null && socket.isConnected() && !socket.isClosed()) {
            return true;
        }
        if (now < nextConnectAttemptNanos) {
            return false;
        }
        return tryConnect(now);
    }

    private boolean tryConnect(long now) {
        closeSocket();
        try {
            Socket candidate = new Socket();
            candidate.connect(address, 1000);
            OutputStream candidateOutput = candidate.getOutputStream();
            candidateOutput.write('J');
            candidateOutput.write('V');
            candidateOutput.write('2');
            candidateOutput.write('S');
            candidateOutput.write(1);
            // candidateOutput.write(2);   // JV2S v2: per-symbol reliability in the high 5 bits, disabled for now
            this.socket = candidate;
            this.output = candidateOutput;
            startFeedbackReader(candidate);
            reconnects++;
            if (!connectedLogged) {
                System.out.printf("VDL2 symbol stream connected to %s:%d%n",
                        address.getHostString(), address.getPort());
                connectedLogged = true;
            }
            return true;
        } catch (IOException e) {
            connectionFailures++;
            nextConnectAttemptNanos = now + RECONNECT_INTERVAL_NANOS;
            return false;
        }
    }

    private void disconnect(IOException e) {
        System.out.printf("VDL2 symbol stream disconnected: %s%n", e.getMessage());
        closeSocket();
        nextConnectAttemptNanos = System.nanoTime() + RECONNECT_INTERVAL_NANOS;
        connectedLogged = false;
    }

    private void closeSocket() {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        socket = null;
        output = null;
    }

    private void startFeedbackReader(Socket socket) {
        Thread reader = Thread.ofPlatform().name("jarband-vdl2-feedback").start(() -> {
            byte[] message = new byte[5];
            try {
                InputStream input = socket.getInputStream();
                while (!socket.isClosed() && readExact(input, message)) {
                    if ((message[0] & 0xff) != FEEDBACK_DECODER_IDLE) {
                        continue;
                    }
                    int frequencyHz = ((message[1] & 0xff) << 24)
                            | ((message[2] & 0xff) << 16)
                            | ((message[3] & 0xff) << 8)
                            | (message[4] & 0xff);
                    Runnable handler;
                    synchronized (this) {
                        decoderIdleFeedbacks++;
                        handler = idleHandlers.get(frequencyHz);
                    }
                    if (handler != null) {
                        handler.run();
                    }
                }
            } catch (IOException ignored) {
            }
        });
        feedbackThread = reader;
    }

    private static boolean readExact(InputStream input, byte[] buffer) throws IOException {
        int done = 0;
        while (done < buffer.length) {
            int n = input.read(buffer, done, buffer.length - done);
            if (n < 0) {
                return false;
            }
            done += n;
        }
        return true;
    }

    private void drop(Batch batch) {
        batchesDropped++;
        symbolsDropped += batch.count;
        batch.count = 0;
    }

    private static final class Batch {
        final byte[] packetBytes = new byte[HEADER_BYTES + SYMBOL_BUFFER_CAPACITY];
        final ByteBuffer header = ByteBuffer.wrap(packetBytes, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        long firstUnixMillis;
        float framePowerDbfs;
        float noiseFloorDbfs;
        float ppmError;
        int flags;
        int count;
    }

    record Counters(long batches, long symbols, long droppedBatches, long droppedSymbols,
                    long reconnects, long connectionFailures, long decoderIdleFeedbacks,
                    boolean connected) {
    }
}

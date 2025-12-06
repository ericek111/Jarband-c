package eu.lixko.jarband.channelizer;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Writes Opus-encoded audio to an Ogg container file.
 * Handles the Ogg page structure and Opus packet encapsulation.
 */
public class AudioFileWriter implements Closeable {

    private final BufferedOutputStream outputStream;
    private final int sampleRate;
    private final Path filePath;

    // Ogg stream state
    private int serialNumber;
    private int pageSequenceNumber;
    private long granulePosition;

    // Statistics
    private final AtomicLong totalPacketsWritten = new AtomicLong(0);
    private final AtomicLong totalBytesWritten = new AtomicLong(0);

    // Buffer for building Ogg pages
    private final ByteBuffer pageBuffer;
    private static final int MAX_PAGE_SIZE = 65307; // Max Ogg page size
    private static final byte[] OGG_MAGIC = {'O', 'g', 'g', 'S'};

    // Opus constants
    private static final int OPUS_FRAME_SAMPLES = 960; // 20ms at 48kHz

    /**
     * Create a new audio file writer.
     *
     * @param outputPath  Path to the output file
     * @param sampleRate  Audio sample rate (typically 48000)
     */
    public AudioFileWriter(Path outputPath, int sampleRate) throws IOException {
        this.filePath = outputPath;
        this.sampleRate = sampleRate;
        this.serialNumber = (int) (System.nanoTime() & 0xFFFFFFFF);
        this.pageSequenceNumber = 0;
        this.granulePosition = 0;
        this.pageBuffer = ByteBuffer.allocate(MAX_PAGE_SIZE).order(ByteOrder.LITTLE_ENDIAN);

        // Create parent directories if needed
        if (outputPath.getParent() != null) {
            Files.createDirectories(outputPath.getParent());
        }

        this.outputStream = new BufferedOutputStream(new FileOutputStream(outputPath.toFile(), true), 65536);

        // Write Ogg Opus headers if file is new/empty
        if (Files.size(outputPath) == 0) {
            writeOpusHeaders();
        }
    }

    /**
     * Write the Opus ID and Comment headers to start the stream.
     */
    private void writeOpusHeaders() throws IOException {
        // OpusHead header
        ByteBuffer opusHead = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
        opusHead.put("OpusHead".getBytes());     // Magic signature
        opusHead.put((byte) 1);                   // Version
        opusHead.put((byte) 1);                   // Channel count (mono)
        opusHead.putShort((short) 0);             // Pre-skip
        opusHead.putInt(sampleRate);              // Input sample rate (informational)
        opusHead.putShort((short) 0);             // Output gain
        opusHead.put((byte) 0);                   // Channel mapping family

        writeOggPage(opusHead.array(), 0, true, false, false);

        // OpusTags (comment) header
        String vendor = "Jarband VHF Channelizer";
        ByteBuffer opusTags = ByteBuffer.allocate(8 + 4 + vendor.length() + 4)
                                        .order(ByteOrder.LITTLE_ENDIAN);
        opusTags.put("OpusTags".getBytes());      // Magic signature
        opusTags.putInt(vendor.length());         // Vendor string length
        opusTags.put(vendor.getBytes());          // Vendor string
        opusTags.putInt(0);                       // User comment list length (none)

        writeOggPage(opusTags.array(), 0, false, false, false);
    }

    /**
     * Write an Opus packet to the Ogg stream.
     *
     * @param packet     Memory segment containing the Opus packet data
     * @param packetSize Size of the packet in bytes
     */
    public void writeOpusPacket(MemorySegment packet, int packetSize) throws IOException {
        if (packetSize <= 0 || packetSize > MAX_PAGE_SIZE - 100) {
            return;
        }

        // Copy packet data to byte array
        byte[] packetData = new byte[packetSize];
        for (int i = 0; i < packetSize; i++) {
            packetData[i] = packet.get(ValueLayout.JAVA_BYTE, i);
        }

        // Update granule position (samples processed)
        granulePosition += OPUS_FRAME_SAMPLES;

        // Write as Ogg page
        writeOggPage(packetData, granulePosition, false, false, false);

        totalPacketsWritten.incrementAndGet();
        totalBytesWritten.addAndGet(packetSize);
    }

    /**
     * Write an Ogg page containing the given data.
     */
    private void writeOggPage(byte[] data, long granule, boolean bos, boolean eos, boolean continued)
            throws IOException {
        pageBuffer.clear();

        // Calculate segment table
        int numSegments = (data.length + 254) / 255;
        if (numSegments == 0) numSegments = 1;
        byte[] segmentTable = new byte[numSegments];

        int remaining = data.length;
        for (int i = 0; i < numSegments; i++) {
            if (remaining >= 255) {
                segmentTable[i] = (byte) 255;
                remaining -= 255;
            } else {
                segmentTable[i] = (byte) remaining;
                remaining = 0;
            }
        }

        // Build page header
        pageBuffer.put(OGG_MAGIC);                            // Capture pattern
        pageBuffer.put((byte) 0);                              // Stream structure version

        // Header type flag
        byte headerType = 0;
        if (continued) headerType |= 0x01;
        if (bos) headerType |= 0x02;
        if (eos) headerType |= 0x04;
        pageBuffer.put(headerType);

        pageBuffer.putLong(granule);                           // Granule position
        pageBuffer.putInt(serialNumber);                       // Bitstream serial number
        pageBuffer.putInt(pageSequenceNumber++);               // Page sequence number
        pageBuffer.putInt(0);                                  // CRC (placeholder, filled later)
        pageBuffer.put((byte) numSegments);                    // Number of segments
        pageBuffer.put(segmentTable);                          // Segment table
        pageBuffer.put(data);                                  // Page data

        // Calculate and insert CRC
        int pageSize = pageBuffer.position();
        pageBuffer.flip();
        byte[] pageData = new byte[pageSize];
        pageBuffer.get(pageData);

        int crc = calculateCRC(pageData);
        pageData[22] = (byte) (crc & 0xFF);
        pageData[23] = (byte) ((crc >> 8) & 0xFF);
        pageData[24] = (byte) ((crc >> 16) & 0xFF);
        pageData[25] = (byte) ((crc >> 24) & 0xFF);

        outputStream.write(pageData);
    }

    /**
     * Calculate the CRC-32 checksum for an Ogg page.
     */
    private int calculateCRC(byte[] data) {
        int crc = 0;
        for (byte b : data) {
            crc = (crc << 8) ^ CRC_TABLE[((crc >>> 24) & 0xFF) ^ (b & 0xFF)];
        }
        return crc;
    }

    // CRC-32 lookup table for Ogg
    private static final int[] CRC_TABLE = new int[256];
    static {
        for (int i = 0; i < 256; i++) {
            int crc = i << 24;
            for (int j = 0; j < 8; j++) {
                if ((crc & 0x80000000) != 0) {
                    crc = (crc << 1) ^ 0x04C11DB7;
                } else {
                    crc <<= 1;
                }
            }
            CRC_TABLE[i] = crc;
        }
    }

    /**
     * Flush buffered data to disk.
     */
    public void flush() throws IOException {
        outputStream.flush();
    }

    /**
     * Write an end-of-stream page and close the file.
     */
    public void finalizeStream() throws IOException {
        // Write empty EOS page
        writeOggPage(new byte[0], granulePosition, false, true, false);
        flush();
    }

    public long getTotalPacketsWritten() {
        return totalPacketsWritten.get();
    }

    public long getTotalBytesWritten() {
        return totalBytesWritten.get();
    }

    public Path getFilePath() {
        return filePath;
    }

    @Override
    public void close() throws IOException {
        try {
            flush();
        } finally {
            outputStream.close();
        }
    }
}

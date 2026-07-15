package eu.lixko.jarband.dsp.vdl2;

final class Vdl2BurstLengthTracker {
    private static final int RS_K = 249;
    private static final int RS_N = 255;
    private static final int TRANSMISSION_LENGTH_BITS = 17;
    private static final int HEADER_FEC_BITS = 5;
    private static final int HEADER_BITS = 3 + TRANSMISSION_LENGTH_BITS + HEADER_FEC_BITS;
    private static final int MAX_FRAME_LENGTH = 0x3fff;
    private static final int MAX_FRAME_LENGTH_CORRECTED = 0x1fff;
    private static final int LFSR_INITIAL_VALUE = 0x6959;
    private static final int[] HEADER_ROWS = {
            0b0000000011111111111110000,
            0b0011111100001111111101000,
            0b1100011100110000111100100,
            0b1101101101010011001100010,
            0b0110100111100101010100001
    };
    private static final int[] SYNDROME_TABLE = {
            0b0000000000000000000000000,
            0b0000000000000000000000001,
            0b0000000000000000000000010,
            0b0100000000000000000000100,
            0b0000000000000000000000100,
            0b0100000000000000000000010,
            0b1000000000000000000000000,
            0b0100000000000000000000000,
            0b0000000000000000000001000,
            0b0010000000000000000000000,
            0b0001000000000000000000000,
            0b0000100000000000000000000,
            0b0000010000000000000000000,
            0b1000100000000000000000000,
            0b0000001000000000000000000,
            0b0000000100000000000000000,
            0b0000000000000000000010000,
            0b0000000010000000000000000,
            0b0100000000100000000000000,
            0b0000000001000000000000000,
            0b0100000001000000000000000,
            0b0000000000100000000000000,
            0b0000000000010000000000000,
            0b1000000010000000000000000,
            0b0000000000001000000000000,
            0b0000000000000100000000000,
            0b0000000000000010000000000,
            0b0000000000000001000000000,
            0b0000000000000000100000000,
            0b0000000000000000010000000,
            0b0000000000000000001000000,
            0b0000000000000000000100000
    };

    private int bitCount;
    private int descrambler = LFSR_INITIAL_VALUE;
    private int header;
    private int requestedPayloadBits = -1;
    private boolean idle;

    void reset() {
        bitCount = 0;
        descrambler = LFSR_INITIAL_VALUE;
        header = 0;
        requestedPayloadBits = -1;
        idle = false;
    }

    boolean acceptSymbol(int symbolBits) {
        if (idle) {
            return true;
        }
        for (int bit = 2; bit >= 0; bit--) {
            acceptBit((symbolBits >>> bit) & 1);
            if (idle) {
                return true;
            }
        }
        if (requestedPayloadBits >= 0 && bitCount - HEADER_BITS >= requestedPayloadBits) {
            idle = true;
        }
        return idle;
    }

    private void acceptBit(int scrambledBit) {
        int feedback = ((descrambler >>> 0) ^ (descrambler >>> 14)) & 1;
        descrambler = (descrambler >>> 1) | (feedback << 14);
        int bit = scrambledBit ^ feedback;
        if (bitCount < HEADER_BITS) {
            header = (header << 1) | bit;
        }
        bitCount++;
        if (bitCount == HEADER_BITS) {
            decodeHeader();
        }
    }

    private void decodeHeader() {
        int decodedHeader = header & ones(TRANSMISSION_LENGTH_BITS + HEADER_FEC_BITS);
        int syndrome = headerSyndrome(decodedHeader);
        decodedHeader ^= SYNDROME_TABLE[syndrome];
        if ((decodedHeader & ones(TRANSMISSION_LENGTH_BITS + HEADER_FEC_BITS)) != decodedHeader) {
            idle = true;
            return;
        }
        int datalen = reverse(decodedHeader >>> HEADER_FEC_BITS & ones(TRANSMISSION_LENGTH_BITS),
                TRANSMISSION_LENGTH_BITS);
        if ((syndrome != 0 && datalen > MAX_FRAME_LENGTH_CORRECTED) || datalen > MAX_FRAME_LENGTH) {
            idle = true;
            return;
        }
        int datalenOctets = (datalen + 7) / 8;
        int numBlocks = datalenOctets / RS_K;
        int fecOctets = numBlocks * (RS_N - RS_K);
        int lastBlockLenOctets = datalenOctets % RS_K;
        if (lastBlockLenOctets != 0) {
            numBlocks++;
        }
        fecOctets += fecOctetCount(lastBlockLenOctets);
        if (lastBlockLenOctets == 0) {
            lastBlockLenOctets = RS_K;
        }
        if (fecOctets == 0 || numBlocks == 0 || lastBlockLenOctets <= 0) {
            idle = true;
            return;
        }
        requestedPayloadBits = 8 * (datalenOctets + fecOctets);
    }

    private static int headerSyndrome(int value) {
        int syndrome = 0;
        for (int i = 0; i < HEADER_FEC_BITS; i++) {
            syndrome |= (Integer.bitCount(value & HEADER_ROWS[i]) & 1) << (HEADER_FEC_BITS - 1 - i);
        }
        return syndrome;
    }

    private static int fecOctetCount(int len) {
        if (len < 3) {
            return 0;
        }
        if (len < 31) {
            return 2;
        }
        if (len < 68) {
            return 4;
        }
        return 6;
    }

    private static int reverse(int value, int bits) {
        int result = 0;
        for (int i = 0; i < bits; i++) {
            result = (result << 1) | ((value >>> i) & 1);
        }
        return result;
    }

    private static int ones(int bits) {
        return (1 << bits) - 1;
    }
}

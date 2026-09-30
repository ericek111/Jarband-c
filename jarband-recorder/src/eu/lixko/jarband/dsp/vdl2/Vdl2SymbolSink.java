package eu.lixko.jarband.dsp.vdl2;

public interface Vdl2SymbolSink {
    /**
     * @param reliability soft-decision confidence of this D8PSK symbol, 0 (decision landed on a
     *                    constellation boundary) .. 31 (dead on a constellation point). Carried to
     *                    the decoder so it can erase the least reliable octets before RS decoding.
     */
    void accept(int frequencyHz, long unixMillis, int symbolBits, int reliability,
                float framePowerDbfs, float noiseFloorDbfs, float ppmError, boolean burstStart);

    /** Flushes all committed symbols when a burst completes or is abandoned. */
    default void endBurst(int frequencyHz) {
    }
}

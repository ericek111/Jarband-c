package eu.lixko.jarband.dsp;

/**
 * Enumeration of available demodulator types.
 */
public enum DemodulatorType {
    /** Amplitude Modulation - envelope detection */
    AM("AM", 10000, 6000, 100, 20000),

    /** Upper Sideband */
    USB("USB", 2700, 2400, 100, 6000),

    /** Lower Sideband */
    LSB("LSB", 2700, 2400, 100, 6000),

    /** Narrow FM - typical for voice/amateur radio */
    NFM("NFM", 12500, 10000, 5000, 25000),

    /** Wideband FM - broadcast stereo */
    WFM("WFM Stereo", 200000, 150000, 100000, 250000),

    /** VOR - VHF Omnidirectional Range navigation beacon */
    VOR("VOR", 25000, 20000, 15000, 30000);

    private final String displayName;
    private final int defaultBandwidth;
    private final int typicalBandwidth;
    private final int minBandwidth;
    private final int maxBandwidth;

    DemodulatorType(String displayName, int defaultBandwidth, int typicalBandwidth,
                    int minBandwidth, int maxBandwidth) {
        this.displayName = displayName;
        this.defaultBandwidth = defaultBandwidth;
        this.typicalBandwidth = typicalBandwidth;
        this.minBandwidth = minBandwidth;
        this.maxBandwidth = maxBandwidth;
    }

    public String getDisplayName() {
        return displayName;
    }

    public int getDefaultBandwidth() {
        return defaultBandwidth;
    }

    public int getTypicalBandwidth() {
        return typicalBandwidth;
    }

    public int getMinBandwidth() {
        return minBandwidth;
    }

    public int getMaxBandwidth() {
        return maxBandwidth;
    }

    /**
     * Returns true if this is a single-sideband mode.
     */
    public boolean isSSB() {
        return this == USB || this == LSB;
    }

    /**
     * Returns true if this is an FM mode.
     */
    public boolean isFM() {
        return this == NFM || this == WFM || this == VOR;
    }

    /**
     * Returns true if this demodulator outputs stereo audio.
     */
    public boolean isStereo() {
        return this == WFM;
    }
}

package eu.lixko.jarband.dsp.channelizer;

import java.util.Arrays;

/**
 * @param rasterIndex slot in the 25 kHz raster bank's voice group, or -1 when this channel is
 *                    taken from the airband bank's bins. Only 25 kHz channels on an SDR that has a
 *                    raster front end get one; everything else, including the same frequency seen
 *                    by a secondary SDR, stays on the bins.
 */
public record LogicalChannel(int id, double frequencyHz, int[] pfbBins, String name,
                             int rasterIndex) {
    public LogicalChannel {
        pfbBins = Arrays.copyOf(pfbBins, pfbBins.length);
    }

    public LogicalChannel(int id, double frequencyHz, int[] pfbBins, String name) {
        this(id, frequencyHz, pfbBins, name, -1);
    }

    /** Whether this channel's samples come from the raster bank rather than the airband bins. */
    public boolean fromRaster() {
        return rasterIndex >= 0;
    }

    @Override
    public int[] pfbBins() {
        // This is called for every logical channel on every channelized frame.
        // The constructor keeps ownership of the input array, and the recorder
        // treats the returned bins as immutable to avoid allocation in hot loops.
        return pfbBins;
    }

    public boolean merged25kHz() {
        return pfbBins.length == 3;
    }
}

package eu.lixko.jarband.dsp.stage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import eu.lixko.jarband.fft.Volk;

/**
 * Interleaves two mono channels into stereo output.
 *
 * This is a special stage that takes two separate input buffers
 * and combines them into interleaved stereo output.
 * Used at the end of stereo processing chains.
 */
public class StereoInterleave {

    private final Arena arena;

    public StereoInterleave(Arena arena) {
        this.arena = arena;
    }

    /**
     * Interleave left and right mono buffers into stereo output.
     *
     * @param left left channel samples
     * @param right right channel samples
     * @param numSamples number of mono samples per channel
     * @param output interleaved stereo output (must hold 2*numSamples)
     */
    public void interleave(MemorySegment left, MemorySegment right, int numSamples, MemorySegment output) {
        Volk.volk_32f_x2_interleave_32fc(output, left, right, numSamples);
    }
}

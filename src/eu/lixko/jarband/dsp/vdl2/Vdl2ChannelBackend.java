package eu.lixko.jarband.dsp.vdl2;

import java.lang.foreign.MemorySegment;

interface Vdl2ChannelBackend extends AutoCloseable {
    int frequencyHz();

    void process(MemorySegment samples, int sampleCount, long blockStartNanos);

    Vdl2Demodulator.Stats statusAndReset();

    @Override
    void close();
}

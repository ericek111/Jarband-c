package eu.lixko.jarband.dsp.acars;

/** Destination for interleaved ACARS channel audio at {@link AcarsChannelProcessor#AUDIO_RATE_HZ}. */
public interface AcarsAudioSink extends AutoCloseable {

    /**
     * @param channelSamples one buffer per channel, in configured channel order
     * @param count          samples per channel to take from each buffer
     */
    void accept(float[][] channelSamples, int count);
}

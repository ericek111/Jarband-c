package eu.lixko.jarband.dsp.acars;

import java.util.Locale;

/**
 * The ACARS receive channel filter: a linear-phase windowed-sinc low-pass on the complex channel
 * at 48 kHz, immediately before envelope detection and the drop to acarsdec's 12 kHz rate.
 *
 * <p>ACARS is 2400 Bd MSK on a 1800 Hz subcarrier, so the modulated audio reaches roughly 3.6 kHz
 * and the AM signal roughly +/-3.6 kHz about the carrier. The default cutoff (the -6 dB point) is
 * placed so the passband covers that and the stopband starts below 12 kHz - 3.6 kHz, keeping the
 * decimation free of in-band aliases; the 25 kHz-spaced neighbouring channel is far into the
 * stopband either way.
 *
 * <p>This is not a matched filter and must not become one -- see the VDL2 notes, where an RRC
 * receive filter more than halved decode yield against a Nyquist transmit pulse.
 *
 * <p>The cutoff below is measured, not assumed: on 20 minutes of real air (~315 messages) the
 * optimum is a flat 3600-4500 Hz plateau, and as in VDL2 it sits inside the nominal signal band.
 * Decode counts cannot resolve it -- sane settings differ by a handful of messages -- so the
 * ranking is by the paired change in acarsdec's own per-message level minus noise floor, which
 * has a standard error of 0.03 dB over that many messages. See the [acars] notes in
 * airband-recorder.toml for the curve and for why the tap count is not worth raising.
 */
public record AcarsChannelFilter(float cutoffHz, int taps) {

    public static final float DEFAULT_CUTOFF_HZ = 4_000.0f;
    public static final int DEFAULT_TAPS = 63;

    public AcarsChannelFilter {
        if (taps < 3 || (taps & 1) == 0) {
            throw new IllegalArgumentException("taps must be an odd number >= 3");
        }
        if (!(cutoffHz > 0.0f)) {
            throw new IllegalArgumentException("cutoffHz must be positive");
        }
    }

    public static AcarsChannelFilter defaults() {
        return new AcarsChannelFilter(DEFAULT_CUTOFF_HZ, DEFAULT_TAPS);
    }

    public String describe() {
        return String.format(Locale.ROOT, "%.0f Hz, %d taps", cutoffHz, taps);
    }
}

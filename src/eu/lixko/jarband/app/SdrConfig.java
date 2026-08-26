package eu.lixko.jarband.app;

import java.util.Map;

/**
 * Configuration for a single SDR device: one {@code [[sdr]]} entry in the TOML.
 * Multiple devices may be configured; overlapping channels are merged downstream
 * by keeping the higher-SNR copy of each transmission.
 */
public record SdrConfig(
        String args,
        double sampleRateHz,
        double centerFrequencyHz,
        Map<String, Double> gains,
        // Extra key/value pairs passed to SoapySDRDevice_setupStream (getStreamArgsInfo() keys).
        Map<String, String> streamArgs,
        // Device settings applied via SoapySDRDevice_writeSetting (getSettingInfo() keys).
        Map<String, String> deviceSettings) {
}

package eu.lixko.jarband.dsp.airband;

public final class LinearAudioResampler {
    private final float[] previous;
    private final double[] phase;
    private final boolean[] primed;
    /**
     * Per channel, because they no longer share one input rate: an airband-bin channel arrives at
     * the 8333.33 Hz frame rate and a 25 kHz channel taken from the raster bank arrives at 25 kHz.
     */
    private final double[] inputSamplesPerOutput;

    public LinearAudioResampler(int channels, double inputRate, int outputRate) {
        this(uniform(inputRate, channels), outputRate);
    }

    public LinearAudioResampler(double[] inputRates, int outputRate) {
        int channels = inputRates.length;
        this.previous = new float[channels];
        this.phase = new double[channels];
        this.primed = new boolean[channels];
        this.inputSamplesPerOutput = new double[channels];
        for (int c = 0; c < channels; c++) {
            this.inputSamplesPerOutput[c] = inputRates[c] / outputRate;
        }
    }

    private static double[] uniform(double rate, int channels) {
        double[] rates = new double[channels];
        java.util.Arrays.fill(rates, rate);
        return rates;
    }

    public int process(int channel, float[] input, int count, float[] output) {
        int produced = 0;
        for (int n = 0; n < count; n++) {
            float current = input[n];
            if (!primed[channel]) {
                previous[channel] = current;
                phase[channel] = 0.0;
                primed[channel] = true;
                continue;
            }

            // phase is measured in input-sample intervals. For 8333.333 -> 8000 Hz,
            // inputSamplesPerOutput is just over 1, so this usually emits one output
            // sample per input sample and occasionally skips one.
            while (phase[channel] <= 1.0 && produced < output.length) {
                float t = (float) phase[channel];
                output[produced++] = previous[channel] + (current - previous[channel]) * t;
                phase[channel] += inputSamplesPerOutput[channel];
            }
            phase[channel] -= 1.0;
            previous[channel] = current;
        }
        return produced;
    }

    public void reset(int channel) {
        previous[channel] = 0.0f;
        phase[channel] = 0.0;
        primed[channel] = false;
    }
}

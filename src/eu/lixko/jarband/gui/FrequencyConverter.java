package eu.lixko.jarband.gui;

import java.util.ArrayList;
import java.util.List;

/**
 * Single source of truth for frequency/pixel coordinate transformations.
 *
 * This class owns:
 * - Sample rate
 * - Center frequency (for display)
 * - Zoom factor and offset factor
 * - Display width
 *
 * All components that need frequency/pixel conversions should share
 * a single instance of this class.
 */
public class FrequencyConverter {

    private double sampleRate;
    private double centerFrequency;
    private int displayWidth;
    private double zoomFactor = 1.0;
    private double offsetFactor = 0.0;

    private final List<Listener> listeners = new ArrayList<>();

    public FrequencyConverter(double sampleRate, double centerFrequency, int displayWidth) {
        this.sampleRate = sampleRate;
        this.centerFrequency = centerFrequency;
        this.displayWidth = displayWidth;
    }

    // ========== Getters/Setters with change notification ==========

    public void setSampleRate(double sampleRate) {
        if (this.sampleRate != sampleRate) {
            this.sampleRate = sampleRate;
            notifyListeners();
        }
    }

    public double getSampleRate() {
        return sampleRate;
    }

    public void setCenterFrequency(double centerFrequency) {
        if (this.centerFrequency != centerFrequency) {
            this.centerFrequency = centerFrequency;
            notifyListeners();
        }
    }

    public double getCenterFrequency() {
        return centerFrequency;
    }

    public void setDisplayWidth(int width) {
        if (this.displayWidth != width) {
            this.displayWidth = width;
            notifyListeners();
        }
    }

    public int getDisplayWidth() {
        return displayWidth;
    }

    public double getZoomFactor() {
        return zoomFactor;
    }

    public double getOffsetFactor() {
        return offsetFactor;
    }

    /**
     * Set zoom and offset together (used by waterfall for atomic updates).
     */
    public void setView(double zoomFactor, double offsetFactor) {
        // Clamp offset to valid range
        if (offsetFactor + zoomFactor > 1.0) {
            offsetFactor = 1.0 - zoomFactor;
        }
        if (offsetFactor - zoomFactor < -1.0) {
            offsetFactor = -1.0 + zoomFactor;
        }

        boolean changed = this.zoomFactor != zoomFactor || this.offsetFactor != offsetFactor;
        this.zoomFactor = zoomFactor;
        this.offsetFactor = offsetFactor;

        if (changed) {
            notifyListeners();
        }
    }

    // ========== Conversion Methods ==========

    public double pixelToFrequencyOffset(int pixelX) {
        if (displayWidth <= 0) return 0.0;

        double normalizedX = (double) pixelX / displayWidth;
        double viewLeft = offsetFactor - zoomFactor;
        double normalizedFreq = viewLeft + normalizedX * 2.0 * zoomFactor;

        return normalizedFreq * (sampleRate / 2.0);
    }

    public int frequencyOffsetToPixel(double frequencyOffset) {
        if (displayWidth <= 0 || zoomFactor == 0) return 0;

        double normalizedFreq = frequencyOffset / (sampleRate / 2.0);
        double viewLeft = offsetFactor - zoomFactor;
        double normalizedX = (normalizedFreq - viewLeft) / (2.0 * zoomFactor);

        return (int) (normalizedX * displayWidth);
    }

    public double pixelDeltaToFrequency(int deltaPixels) {
        if (displayWidth <= 0) return 0.0;
        double viewWidth = 2.0 * zoomFactor * (sampleRate / 2.0);
        return (deltaPixels / (double) displayWidth) * viewWidth;
    }

    // ========== Listener support ==========

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    private void notifyListeners() {
        for (Listener l : listeners) {
            l.onFrequencyConverterChanged();
        }
    }

    public interface Listener {
        void onFrequencyConverterChanged();
    }
}

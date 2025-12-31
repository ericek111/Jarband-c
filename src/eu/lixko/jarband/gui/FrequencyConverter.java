package eu.lixko.jarband.gui;

/**
 * Converts between frequency offsets and pixel positions on the waterfall display.
 *
 * This class provides a clean separation between the coordinate system logic
 * and the waterfall/VFO rendering. It handles zoom and pan transformations.
 *
 * Frequency space: normalized [-1, 1] maps to [-sampleRate/2, +sampleRate/2]
 * Pixel space: [0, width] maps to the visible portion of frequency space
 */
public class FrequencyConverter {

    /** Sample rate in Hz */
    private double sampleRate;

    /** Width of the display in pixels */
    private int displayWidth;

    /** Current zoom factor (0.0 = fully zoomed in, 1.0 = fully zoomed out) */
    private double zoomFactor;

    /** Current offset factor (-1.0 to 1.0) */
    private double offsetFactor;

    /**
     * Create a new FrequencyConverter.
     *
     * @param sampleRate the sample rate in Hz
     * @param displayWidth the display width in pixels
     */
    public FrequencyConverter(double sampleRate, int displayWidth) {
        this.sampleRate = sampleRate;
        this.displayWidth = displayWidth;
        this.zoomFactor = 1.0;
        this.offsetFactor = 0.0;
    }

    /**
     * Update the display width (called on resize).
     */
    public void setDisplayWidth(int width) {
        this.displayWidth = width;
    }

    /**
     * Get the current display width.
     */
    public int getDisplayWidth() {
        return displayWidth;
    }

    /**
     * Set the sample rate.
     */
    public void setSampleRate(double sampleRate) {
        this.sampleRate = sampleRate;
    }

    /**
     * Get the sample rate.
     */
    public double getSampleRate() {
        return sampleRate;
    }

    /**
     * Set the zoom factor.
     */
    public void setZoomFactor(double zoomFactor) {
        this.zoomFactor = zoomFactor;
    }

    /**
     * Get the zoom factor.
     */
    public double getZoomFactor() {
        return zoomFactor;
    }

    /**
     * Set the offset factor.
     */
    public void setOffsetFactor(double offsetFactor) {
        this.offsetFactor = offsetFactor;
    }

    /**
     * Get the offset factor.
     */
    public double getOffsetFactor() {
        return offsetFactor;
    }

    /**
     * Convert a pixel X position to a frequency offset from center.
     *
     * @param pixelX the pixel X position (0 = left edge of display)
     * @return frequency offset in Hz
     */
    public double pixelToFrequencyOffset(int pixelX) {
        if (displayWidth <= 0) return 0.0;

        // Calculate the normalized position (0-1) within the visible view
        double normalizedX = (double) pixelX / displayWidth;

        // Calculate the left edge of the view in normalized frequency space (-1 to 1)
        double viewLeft = offsetFactor - zoomFactor;

        // Calculate the frequency position in normalized space
        double normalizedFreq = viewLeft + normalizedX * 2.0 * zoomFactor;

        // Convert to actual frequency offset
        return normalizedFreq * (sampleRate / 2.0);
    }

    /**
     * Convert a frequency offset to a pixel X position.
     *
     * @param frequencyOffset frequency offset in Hz
     * @return pixel X position
     */
    public int frequencyOffsetToPixel(double frequencyOffset) {
        if (displayWidth <= 0 || zoomFactor == 0) return 0;

        // Convert to normalized frequency space (-1 to 1)
        double normalizedFreq = frequencyOffset / (sampleRate / 2.0);

        // Calculate the left edge of the view
        double viewLeft = offsetFactor - zoomFactor;

        // Calculate the normalized position within the view
        double normalizedX = (normalizedFreq - viewLeft) / (2.0 * zoomFactor);

        // Convert to pixel position
        return (int) (normalizedX * displayWidth);
    }

    /**
     * Convert a pixel delta to a frequency delta.
     *
     * @param deltaPixels number of pixels
     * @return frequency delta in Hz
     */
    public double pixelDeltaToFrequency(int deltaPixels) {
        if (displayWidth <= 0) return 0.0;

        double viewWidth = 2.0 * zoomFactor * (sampleRate / 2.0);
        return (deltaPixels / (double) displayWidth) * viewWidth;
    }

    /**
     * Convert a frequency delta to a pixel delta.
     *
     * @param deltaFrequency frequency delta in Hz
     * @return number of pixels
     */
    public int frequencyDeltaToPixel(double deltaFrequency) {
        if (sampleRate <= 0 || zoomFactor == 0) return 0;

        double viewWidth = 2.0 * zoomFactor * (sampleRate / 2.0);
        return (int) ((deltaFrequency / viewWidth) * displayWidth);
    }

    /**
     * Get the frequency offset at the left edge of the visible area.
     */
    public double getLeftEdgeFrequency() {
        return (offsetFactor - zoomFactor) * (sampleRate / 2.0);
    }

    /**
     * Get the frequency offset at the right edge of the visible area.
     */
    public double getRightEdgeFrequency() {
        return (offsetFactor + zoomFactor) * (sampleRate / 2.0);
    }

    /**
     * Get the visible bandwidth (frequency span).
     */
    public double getVisibleBandwidth() {
        return 2.0 * zoomFactor * (sampleRate / 2.0);
    }

    /**
     * Check if a frequency offset is visible on the display.
     */
    public boolean isFrequencyVisible(double frequencyOffset) {
        return frequencyOffset >= getLeftEdgeFrequency() &&
               frequencyOffset <= getRightEdgeFrequency();
    }
}

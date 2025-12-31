package eu.lixko.jarband.gui;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;

import eu.lixko.jarband.dsp.VFO;
import eu.lixko.jarband.dsp.VFOManager;

/**
 * Renders VFO overlays on top of the waterfall display.
 *
 * This class is responsible for:
 * - Drawing VFO passband indicators
 * - Drawing VFO labels (mode, frequency)
 * - Caching the overlay image for performance
 * - Invalidating the cache when VFOs change
 *
 * The overlay is drawn to a cached ARGB image and composited
 * on top of the waterfall during painting.
 */
public class VFOOverlay {

    /** Height of VFO overlay header in pixels */
    public static final int VFO_HEADER_HEIGHT = 60;

    /** Font for VFO labels */
    private static final Font VFO_FONT = new Font("SansSerif", Font.PLAIN, 11);

    /** Pre-allocated strokes for VFO rendering */
    private static final BasicStroke VFO_STROKE_THIN = new BasicStroke(1.0f);
    private static final BasicStroke VFO_STROKE_MEDIUM = new BasicStroke(2.0f);

    /** Cached VFO overlay image (ARGB with transparency) */
    private BufferedImage overlayImage;

    /** Flag indicating the overlay needs to be redrawn */
    private volatile boolean dirty = true;

    /** The VFO manager to render VFOs from */
    private VFOManager vfoManager;

    /** The frequency converter for coordinate transformations */
    private final FrequencyConverter frequencyConverter;

    /** Center frequency in Hz (for display purposes) */
    private double centerFrequency;

    /** Current overlay dimensions */
    private int width;
    private int height;

    /**
     * Create a new VFO overlay.
     *
     * @param frequencyConverter the frequency converter for coordinate transformations
     */
    public VFOOverlay(FrequencyConverter frequencyConverter) {
        this.frequencyConverter = frequencyConverter;
    }

    /**
     * Set the VFO manager to render VFOs from.
     */
    public void setVFOManager(VFOManager manager) {
        this.vfoManager = manager;
        invalidate();
    }

    /**
     * Get the VFO manager.
     */
    public VFOManager getVFOManager() {
        return vfoManager;
    }

    /**
     * Set the center frequency (for display purposes).
     */
    public void setCenterFrequency(double frequency) {
        if (this.centerFrequency != frequency) {
            this.centerFrequency = frequency;
            invalidate();
        }
    }

    /**
     * Get the center frequency.
     */
    public double getCenterFrequency() {
        return centerFrequency;
    }

    /**
     * Mark the overlay as dirty, requiring a redraw.
     */
    public void invalidate() {
        dirty = true;
    }

    /**
     * Check if the overlay needs to be redrawn.
     */
    public boolean isDirty() {
        return dirty;
    }

    /**
     * Render the VFO overlay to the given graphics context.
     * This should be called during paintComponent.
     *
     * @param g the graphics context to draw on
     * @param width the width of the display
     * @param height the height of the display
     */
    public void render(Graphics2D g, int width, int height) {
        if (vfoManager == null) return;

        // Check if we need to recreate the overlay image
        if (overlayImage == null || this.width != width || this.height != height) {
            this.width = width;
            this.height = height;
            if (width > 0 && height > 0) {
                overlayImage = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE);
                dirty = true;
            }
        }

        if (width <= 0 || height <= 0) return;

        // Redraw if dirty
        if (dirty) {
            redraw();
        }

        // Draw the cached overlay
        if (overlayImage != null) {
            g.drawImage(overlayImage, 0, 0, null);
        }
    }

    /**
     * Redraw the VFO overlay into the cached image.
     */
    private void redraw() {
        if (overlayImage == null) return;

        // Clear the overlay (fully transparent)
        Graphics2D g2d = overlayImage.createGraphics();
        g2d.setComposite(java.awt.AlphaComposite.Clear);
        g2d.fillRect(0, 0, width, height);
        g2d.setComposite(java.awt.AlphaComposite.SrcOver);

        // Draw VFOs with antialiasing
        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        if (vfoManager != null) {
            for (VFO vfo : vfoManager.getVFOs()) {
                drawVFO(g2d, vfo);
            }
        }

        g2d.dispose();
        dirty = false;
    }

    /**
     * Draw a single VFO overlay.
     */
    private void drawVFO(Graphics2D g, VFO vfo) {
        // Calculate pixel positions for VFO edges
        int leftPx = frequencyConverter.frequencyOffsetToPixel(vfo.getLeftEdge());
        int rightPx = frequencyConverter.frequencyOffsetToPixel(vfo.getRightEdge());
        int centerPx = frequencyConverter.frequencyOffsetToPixel(vfo.getFrequencyOffset());

        // Check if VFO is outside visible area
        if (rightPx < 0 || leftPx > width) {
            return;
        }

        // Clamp to visible area
        int clampedLeft = Math.max(0, leftPx);
        int clampedRight = Math.min(width, rightPx);

        // Get VFO color
        Color baseColor = vfo.getColor();
        Color fillColor = new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), vfo.isSelected() ? 80 : 50);
        Color borderColor = new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), vfo.isSelected() ? 255 : 180);

        // Draw filled header region
        g.setColor(fillColor);
        g.fillRect(clampedLeft, 0, clampedRight - clampedLeft, VFO_HEADER_HEIGHT);

        // Draw passband overlay on waterfall (semi-transparent)
        Color waterfallFill = new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), 30);
        g.setColor(waterfallFill);
        g.fillRect(clampedLeft, VFO_HEADER_HEIGHT, clampedRight - clampedLeft, height - VFO_HEADER_HEIGHT);

        // Draw border
        g.setColor(borderColor);
        g.setStroke(vfo.isSelected() ? VFO_STROKE_MEDIUM : VFO_STROKE_THIN);
        g.drawRect(clampedLeft, 0, clampedRight - clampedLeft, VFO_HEADER_HEIGHT);

        // Draw center line
        if (centerPx >= 0 && centerPx <= width) {
            g.setStroke(VFO_STROKE_THIN);
            g.drawLine(centerPx, 0, centerPx, height);
        }

        // Draw edge lines (for dragging)
        g.setStroke(VFO_STROKE_MEDIUM);
        if (leftPx >= 0 && leftPx <= width) {
            g.drawLine(leftPx, 0, leftPx, VFO_HEADER_HEIGHT);
        }
        if (rightPx >= 0 && rightPx <= width) {
            g.drawLine(rightPx, 0, rightPx, VFO_HEADER_HEIGHT);
        }

        // Draw label (only if header is visible)
        if (clampedLeft < width) {
            g.setFont(VFO_FONT);
            String label = vfo.getDemodulatorType().getDisplayName();
            double freqMHz = (centerFrequency + vfo.getFrequencyOffset()) / 1_000_000.0;
            String freqStr = String.format("%.4f MHz", freqMHz);

            int labelX = clampedLeft + 4;
            int labelY = 14;

            // Background for label
            g.setColor(new Color(0, 0, 0, 150));
            g.fillRect(labelX - 2, labelY - 11, g.getFontMetrics().stringWidth(label) + 4, 14);
            g.fillRect(labelX - 2, labelY + 3, g.getFontMetrics().stringWidth(freqStr) + 4, 14);

            g.setColor(Color.WHITE);
            g.drawString(label, labelX, labelY);
            g.drawString(freqStr, labelX, labelY + 14);
        }
    }

    /**
     * Get the header height where VFO interactions occur.
     */
    public int getHeaderHeight() {
        return VFO_HEADER_HEIGHT;
    }
}

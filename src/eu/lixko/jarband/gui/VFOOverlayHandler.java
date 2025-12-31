package eu.lixko.jarband.gui;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;

import javax.swing.JComponent;
import javax.swing.SwingUtilities;

import eu.lixko.jarband.dsp.VFO;
import eu.lixko.jarband.dsp.VFOManager;

/**
 * Handles VFO overlay rendering and mouse interactions.
 *
 * This class is responsible for:
 * - Rendering VFO overlays on top of a waterfall display
 * - Handling mouse interactions for VFO manipulation (drag, select, delete)
 * - Managing the overlay cache for efficient rendering
 *
 * It requires a FrequencyConverter to translate between pixel positions and frequencies.
 */
public class VFOOverlayHandler implements VFOManager.VFOManagerListener {

    /** Height of VFO overlay area in pixels */
    public static final int VFO_OVERLAY_HEIGHT = 60;

    /** Tolerance in pixels for edge detection */
    private static final int EDGE_TOLERANCE_PX = 8;

    /** Font for VFO labels */
    private static final Font VFO_FONT = new Font("SansSerif", Font.PLAIN, 11);

    /** Pre-allocated strokes for VFO rendering */
    private static final BasicStroke VFO_STROKE_THIN = new BasicStroke(1.0f);
    private static final BasicStroke VFO_STROKE_MEDIUM = new BasicStroke(2.0f);

    private final VFOManager vfoManager;
    private final FrequencyConverter frequencyConverter;
    private final JComponent parentComponent;

    /** Cached VFO overlay image */
    private BufferedImage overlayImage;

    /** Flag indicating the overlay needs to be redrawn */
    private volatile boolean overlayDirty = true;

    /** VFO currently being dragged */
    private VFO dragVfo = null;

    /** Drag mode: -1 = left edge, 0 = center, 1 = right edge */
    private int dragMode = 0;

    /** Starting frequency offset when drag began */
    private double dragStartOffset = 0;

    /** Starting bandwidth when drag began */
    private int dragStartBandwidth = 0;

    /** X position when drag began */
    private int dragStartX = 0;

    /** Listener for VFO creation requests */
    private VFOCreationListener creationListener;

    /**
     * Interface for converting between pixel positions and frequencies.
     */
    public interface FrequencyConverter {
        double pixelToFrequencyOffset(int pixelX);
        int frequencyOffsetToPixel(double frequencyOffset);
        double pixelDeltaToFrequency(int deltaPixels);
    }

    /**
     * Listener for VFO creation requests.
     */
    public interface VFOCreationListener {
        void onVFOCreationRequested(double frequencyOffset);
    }

    public VFOOverlayHandler(VFOManager vfoManager, FrequencyConverter converter, JComponent parent) {
        this.vfoManager = vfoManager;
        this.frequencyConverter = converter;
        this.parentComponent = parent;
        this.vfoManager.addListener(this);
    }

    /**
     * Invalidate the overlay cache, forcing a redraw on next paint.
     */
    public void invalidateOverlay() {
        overlayDirty = true;
    }

    /**
     * Draw the VFO overlay.
     * Call this from the parent component's paintComponent method.
     */
    public void drawOverlay(Graphics2D g, int width, int height) {
        if (overlayDirty || overlayImage == null ||
            overlayImage.getWidth() != width || overlayImage.getHeight() != height) {
            redrawOverlay(width, height);
        }

        if (overlayImage != null) {
            g.drawImage(overlayImage, 0, 0, null);
        }
    }

    private void redrawOverlay(int width, int height) {
        if (width <= 0 || height <= 0) return;

        if (overlayImage == null || overlayImage.getWidth() != width || overlayImage.getHeight() != height) {
            overlayImage = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE);
        }

        Graphics2D g2d = overlayImage.createGraphics();
        g2d.setComposite(java.awt.AlphaComposite.Clear);
        g2d.fillRect(0, 0, width, height);
        g2d.setComposite(java.awt.AlphaComposite.SrcOver);
        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        for (VFO vfo : vfoManager.getVFOs()) {
            drawVFO(g2d, vfo, width, height);
        }

        g2d.dispose();
        overlayDirty = false;
    }

    private void drawVFO(Graphics2D g, VFO vfo, int panelWidth, int panelHeight) {
        int leftPx = frequencyConverter.frequencyOffsetToPixel(vfo.getLeftEdge());
        int rightPx = frequencyConverter.frequencyOffsetToPixel(vfo.getRightEdge());
        int centerPx = frequencyConverter.frequencyOffsetToPixel(vfo.getFrequencyOffset());

        if (rightPx < 0 || leftPx > panelWidth) {
            return;
        }

        leftPx = Math.max(0, leftPx);
        rightPx = Math.min(panelWidth, rightPx);

        Color baseColor = vfo.getColor();
        Color fillColor = new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), vfo.isSelected() ? 80 : 50);
        Color borderColor = new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), vfo.isSelected() ? 255 : 180);

        // Draw filled region
        g.setColor(fillColor);
        g.fillRect(leftPx, 0, rightPx - leftPx, VFO_OVERLAY_HEIGHT);

        // Draw passband overlay on waterfall
        Color waterfallFill = new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), 30);
        g.setColor(waterfallFill);
        g.fillRect(leftPx, VFO_OVERLAY_HEIGHT, rightPx - leftPx, panelHeight - VFO_OVERLAY_HEIGHT);

        // Draw border
        g.setColor(borderColor);
        g.setStroke(vfo.isSelected() ? VFO_STROKE_MEDIUM : VFO_STROKE_THIN);
        g.drawRect(leftPx, 0, rightPx - leftPx, VFO_OVERLAY_HEIGHT);

        // Draw center line
        if (centerPx >= 0 && centerPx <= panelWidth) {
            g.setStroke(VFO_STROKE_THIN);
            g.drawLine(centerPx, 0, centerPx, panelHeight);
        }

        // Draw edge lines
        g.setStroke(VFO_STROKE_MEDIUM);
        if (leftPx >= 0) {
            g.drawLine(leftPx, 0, leftPx, VFO_OVERLAY_HEIGHT);
        }
        if (rightPx <= panelWidth) {
            g.drawLine(rightPx, 0, rightPx, VFO_OVERLAY_HEIGHT);
        }

        // Draw label
        g.setFont(VFO_FONT);
        String label = vfo.getDemodulatorType().getDisplayName();
        String bwStr = formatBandwidth(vfo.getBandwidth());

        int labelX = leftPx + 4;
        int labelY = 14;

        g.setColor(new Color(0, 0, 0, 150));
        g.fillRect(labelX - 2, labelY - 11, g.getFontMetrics().stringWidth(label) + 4, 14);
        g.fillRect(labelX - 2, labelY + 3, g.getFontMetrics().stringWidth(bwStr) + 4, 14);

        g.setColor(Color.WHITE);
        g.drawString(label, labelX, labelY);
        g.drawString(bwStr, labelX, labelY + 14);
    }

    private static String formatBandwidth(int bandwidthHz) {
        if (bandwidthHz >= 1000) {
            return String.format("%.1f kHz", bandwidthHz / 1000.0);
        }
        return bandwidthHz + " Hz";
    }

    // ========== Mouse Event Handlers ==========

    public void handleMouseMoved(MouseEvent e) {
        if (e.getY() < VFO_OVERLAY_HEIGHT) {
            double freqOffset = frequencyConverter.pixelToFrequencyOffset(e.getX());
            double tolerance = frequencyConverter.pixelDeltaToFrequency(EDGE_TOLERANCE_PX);

            Object[] hit = vfoManager.findVFONearEdge(freqOffset, tolerance);
            if (hit != null) {
                int edge = (int) hit[1];
                if (edge == 0) {
                    parentComponent.setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
                } else {
                    parentComponent.setCursor(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR));
                }
            } else {
                parentComponent.setCursor(Cursor.getDefaultCursor());
            }
        } else {
            parentComponent.setCursor(Cursor.getDefaultCursor());
        }
    }

    public void handleMousePressed(MouseEvent e) {
        if (SwingUtilities.isLeftMouseButton(e) && e.getY() < VFO_OVERLAY_HEIGHT) {
            double freqOffset = frequencyConverter.pixelToFrequencyOffset(e.getX());
            double tolerance = frequencyConverter.pixelDeltaToFrequency(EDGE_TOLERANCE_PX);

            Object[] hit = vfoManager.findVFONearEdge(freqOffset, tolerance);
            if (hit != null) {
                dragVfo = (VFO) hit[0];
                dragMode = (int) hit[1];
                dragStartX = e.getX();
                dragStartOffset = dragVfo.getFrequencyOffset();
                dragStartBandwidth = dragVfo.getBandwidth();
                vfoManager.setSelectedVFO(dragVfo);
            }
        }
    }

    public void handleMouseDragged(MouseEvent e) {
        if (dragVfo != null && SwingUtilities.isLeftMouseButton(e)) {
            int deltaX = e.getX() - dragStartX;
            double deltaFreq = frequencyConverter.pixelDeltaToFrequency(deltaX);

            if (dragMode == 0) {
                dragVfo.setFrequencyOffset(dragStartOffset + deltaFreq);
            } else if (dragMode == -1) {
                if (dragVfo.getDemodulatorType().isSSB()) {
                    if (dragVfo.getDemodulatorType() == eu.lixko.jarband.dsp.DemodulatorType.LSB) {
                        dragVfo.setBandwidth((int) (dragStartBandwidth - deltaFreq));
                    }
                } else {
                    dragVfo.setBandwidth((int) (dragStartBandwidth - 2 * deltaFreq));
                }
            } else if (dragMode == 1) {
                if (dragVfo.getDemodulatorType().isSSB()) {
                    if (dragVfo.getDemodulatorType() == eu.lixko.jarband.dsp.DemodulatorType.USB) {
                        dragVfo.setBandwidth((int) (dragStartBandwidth + deltaFreq));
                    }
                } else {
                    dragVfo.setBandwidth((int) (dragStartBandwidth + 2 * deltaFreq));
                }
            }
            parentComponent.repaint();
        }
    }

    public void handleMouseReleased(MouseEvent e) {
        dragVfo = null;
        dragMode = 0;
        parentComponent.setCursor(Cursor.getDefaultCursor());
    }

    public void handleMouseClicked(MouseEvent e) {
        if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
            double freqOffset = frequencyConverter.pixelToFrequencyOffset(e.getX());
            if (creationListener != null) {
                creationListener.onVFOCreationRequested(freqOffset);
            }
        }

        if (e.getClickCount() == 1 && SwingUtilities.isLeftMouseButton(e)) {
            if (e.getY() < VFO_OVERLAY_HEIGHT) {
                double freqOffset = frequencyConverter.pixelToFrequencyOffset(e.getX());
                VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
                if (vfo != null) {
                    vfoManager.setSelectedVFO(vfo);
                    parentComponent.repaint();
                }
            }
        }

        if (SwingUtilities.isRightMouseButton(e)) {
            if (e.getY() < VFO_OVERLAY_HEIGHT) {
                double freqOffset = frequencyConverter.pixelToFrequencyOffset(e.getX());
                VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
                if (vfo != null) {
                    vfoManager.removeVFO(vfo);
                    parentComponent.repaint();
                }
            }
        }
    }

    /**
     * Check if a VFO drag is in progress.
     */
    public boolean isDragging() {
        return dragVfo != null;
    }

    public void setCreationListener(VFOCreationListener listener) {
        this.creationListener = listener;
    }

    // ========== VFOManager Listener ==========

    @Override
    public void onVFOAdded(VFO vfo) {
        invalidateOverlay();
        parentComponent.repaint();
    }

    @Override
    public void onVFORemoved(VFO vfo) {
        invalidateOverlay();
        parentComponent.repaint();
    }

    @Override
    public void onVFOChanged(VFO vfo) {
        invalidateOverlay();
        parentComponent.repaint();
    }

    @Override
    public void onVFOSelectionChanged(VFO selectedVfo) {
        invalidateOverlay();
        parentComponent.repaint();
    }
}

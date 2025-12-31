package eu.lixko.jarband.gui;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;

import javax.swing.JPanel;

import eu.lixko.jarband.dsp.DemodulatorType;
import eu.lixko.jarband.dsp.VFO;
import eu.lixko.jarband.dsp.VFOManager;

/**
 * Transparent overlay panel for VFO display and interaction.
 *
 * This panel sits on top of the waterfall and handles:
 * - VFO passband rendering (with caching)
 * - Mouse interaction (create, select, delete, drag VFOs)
 *
 * It has NO knowledge of waterfall rendering - only uses FrequencyConverter
 * to translate between pixels and frequencies.
 */
@SuppressWarnings("serial")
public class VFOOverlayPanel extends JPanel implements
        FrequencyConverter.Listener, VFOManager.VFOManagerListener {

    private static final int HEADER_HEIGHT = 60;
    private static final int EDGE_TOLERANCE_PX = 8;
    private static final Font VFO_FONT = new Font("SansSerif", Font.PLAIN, 11);
    private static final BasicStroke STROKE_THIN = new BasicStroke(1.0f);
    private static final BasicStroke STROKE_MEDIUM = new BasicStroke(2.0f);

    private final FrequencyConverter freqConverter;
    private VFOManager vfoManager;
    private DemodulatorType defaultDemodType = DemodulatorType.NFM;

    // Cached overlay
    private BufferedImage overlayCache;
    private boolean cacheDirty = true;

    // Drag state
    private VFO dragVfo;
    private int dragMode; // -1 = left edge, 0 = center, 1 = right edge
    private int dragStartX;
    private double dragStartOffset;
    private int dragStartBandwidth;

    public VFOOverlayPanel(FrequencyConverter freqConverter) {
        this.freqConverter = freqConverter;
        this.freqConverter.addListener(this);

        setOpaque(false);
        setupMouseHandling();
    }

    public void setVFOManager(VFOManager manager) {
        if (this.vfoManager != null) {
            this.vfoManager.removeListener(this);
        }
        this.vfoManager = manager;
        if (manager != null) {
            manager.addListener(this);
        }
        invalidateCache();
    }

    public VFOManager getVFOManager() {
        return vfoManager;
    }

    public void setDefaultDemodType(DemodulatorType type) {
        this.defaultDemodType = type;
    }

    public DemodulatorType getDefaultDemodType() {
        return defaultDemodType;
    }

    private void invalidateCache() {
        cacheDirty = true;
        repaint();
    }

    // ========== FrequencyConverter.Listener ==========

    @Override
    public void onFrequencyConverterChanged() {
        invalidateCache();
    }

    // ========== VFOManager.VFOManagerListener ==========

    @Override
    public void onVFOAdded(VFO vfo) {
        invalidateCache();
    }

    @Override
    public void onVFORemoved(VFO vfo) {
        invalidateCache();
    }

    @Override
    public void onVFOChanged(VFO vfo) {
        invalidateCache();
    }

    @Override
    public void onVFOSelectionChanged(VFO selectedVfo) {
        invalidateCache();
    }

    // ========== Rendering ==========

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);

        if (vfoManager == null || getWidth() <= 0 || getHeight() <= 0) {
            return;
        }

        // Recreate cache if needed
        if (overlayCache == null ||
                overlayCache.getWidth() != getWidth() ||
                overlayCache.getHeight() != getHeight()) {
            overlayCache = new BufferedImage(getWidth(), getHeight(), BufferedImage.TYPE_INT_ARGB_PRE);
            cacheDirty = true;
        }

        if (cacheDirty) {
            redrawCache();
        }

        g.drawImage(overlayCache, 0, 0, null);
    }

    private void redrawCache() {
        Graphics2D g = overlayCache.createGraphics();

        // Clear
        g.setComposite(java.awt.AlphaComposite.Clear);
        g.fillRect(0, 0, getWidth(), getHeight());
        g.setComposite(java.awt.AlphaComposite.SrcOver);

        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        for (VFO vfo : vfoManager.getVFOs()) {
            drawVFO(g, vfo);
        }

        g.dispose();
        cacheDirty = false;
    }

    private void drawVFO(Graphics2D g, VFO vfo) {
        int leftPx = freqConverter.frequencyOffsetToPixel(vfo.getLeftEdge());
        int rightPx = freqConverter.frequencyOffsetToPixel(vfo.getRightEdge());
        int centerPx = freqConverter.frequencyOffsetToPixel(vfo.getFrequencyOffset());

        if (rightPx < 0 || leftPx > getWidth()) {
            return;
        }

        int clampedLeft = Math.max(0, leftPx);
        int clampedRight = Math.min(getWidth(), rightPx);

        Color baseColor = vfo.getColor();
        boolean selected = vfo.isSelected();

        // Header fill
        g.setColor(new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), selected ? 80 : 50));
        g.fillRect(clampedLeft, 0, clampedRight - clampedLeft, HEADER_HEIGHT);

        // Waterfall fill
        g.setColor(new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), 30));
        g.fillRect(clampedLeft, HEADER_HEIGHT, clampedRight - clampedLeft, getHeight() - HEADER_HEIGHT);

        // Border
        g.setColor(new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), selected ? 255 : 180));
        g.setStroke(selected ? STROKE_MEDIUM : STROKE_THIN);
        g.drawRect(clampedLeft, 0, clampedRight - clampedLeft, HEADER_HEIGHT);

        // Center line
        if (centerPx >= 0 && centerPx <= getWidth()) {
            g.setStroke(STROKE_THIN);
            g.drawLine(centerPx, 0, centerPx, getHeight());
        }

        // Edge lines
        g.setStroke(STROKE_MEDIUM);
        if (leftPx >= 0 && leftPx <= getWidth()) {
            g.drawLine(leftPx, 0, leftPx, HEADER_HEIGHT);
        }
        if (rightPx >= 0 && rightPx <= getWidth()) {
            g.drawLine(rightPx, 0, rightPx, HEADER_HEIGHT);
        }

        // Label
        if (clampedLeft < getWidth()) {
            g.setFont(VFO_FONT);
            String mode = vfo.getDemodulatorType().getDisplayName();
            double freqMHz = (freqConverter.getCenterFrequency() + vfo.getFrequencyOffset()) / 1_000_000.0;
            String freq = String.format("%.4f MHz", freqMHz);

            int labelX = clampedLeft + 4;
            int labelY = 14;

            g.setColor(new Color(0, 0, 0, 150));
            g.fillRect(labelX - 2, labelY - 11, g.getFontMetrics().stringWidth(mode) + 4, 14);
            g.fillRect(labelX - 2, labelY + 3, g.getFontMetrics().stringWidth(freq) + 4, 14);

            g.setColor(Color.WHITE);
            g.drawString(mode, labelX, labelY);
            g.drawString(freq, labelX, labelY + 14);
        }
    }

    // ========== Mouse Handling ==========

    private void setupMouseHandling() {
        MouseAdapter adapter = new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                handleClick(e);
            }

            @Override
            public void mousePressed(MouseEvent e) {
                handlePress(e);
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                handleDrag(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                handleRelease(e);
            }

            @Override
            public void mouseMoved(MouseEvent e) {
                updateCursor(e);
            }
        };

        addMouseListener(adapter);
        addMouseMotionListener(adapter);
    }

    private void handleClick(MouseEvent e) {
        if (vfoManager == null) return;

        double freqOffset = freqConverter.pixelToFrequencyOffset(e.getX());

        // Double-click: create VFO
        if (e.getClickCount() == 2 && e.getButton() == MouseEvent.BUTTON1) {
            VFO vfo = vfoManager.createVFO(freqOffset, defaultDemodType);
            if (vfo != null) {
                vfoManager.setSelectedVFO(vfo);
            }
            return;
        }

        // Single click in header: select VFO
        if (e.getClickCount() == 1 && e.getButton() == MouseEvent.BUTTON1 && e.getY() < HEADER_HEIGHT) {
            VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
            if (vfo != null) {
                vfoManager.setSelectedVFO(vfo);
            }
            return;
        }

        // Right-click in header: delete VFO
        if (e.getButton() == MouseEvent.BUTTON3 && e.getY() < HEADER_HEIGHT) {
            VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
            if (vfo != null) {
                vfoManager.removeVFO(vfo);
            }
        }
    }

    private void handlePress(MouseEvent e) {
        if (vfoManager == null || e.getButton() != MouseEvent.BUTTON1 || e.getY() >= HEADER_HEIGHT) {
            return;
        }

        double freqOffset = freqConverter.pixelToFrequencyOffset(e.getX());
        double tolerance = freqConverter.pixelDeltaToFrequency(EDGE_TOLERANCE_PX);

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

    private void handleDrag(MouseEvent e) {
        if (dragVfo == null) return;

        int deltaX = e.getX() - dragStartX;
        double deltaFreq = freqConverter.pixelDeltaToFrequency(deltaX);

        if (dragMode == 0) {
            // Center drag - retune
            dragVfo.setFrequencyOffset(dragStartOffset + deltaFreq);
        } else if (dragMode == -1) {
            // Left edge
            if (dragVfo.getDemodulatorType().isSSB()) {
                if (dragVfo.getDemodulatorType() == DemodulatorType.LSB) {
                    dragVfo.setBandwidth((int) (dragStartBandwidth - deltaFreq));
                }
            } else {
                dragVfo.setBandwidth((int) (dragStartBandwidth - 2 * deltaFreq));
            }
        } else if (dragMode == 1) {
            // Right edge
            if (dragVfo.getDemodulatorType().isSSB()) {
                if (dragVfo.getDemodulatorType() == DemodulatorType.USB) {
                    dragVfo.setBandwidth((int) (dragStartBandwidth + deltaFreq));
                }
            } else {
                dragVfo.setBandwidth((int) (dragStartBandwidth + 2 * deltaFreq));
            }
        }
    }

    private void handleRelease(MouseEvent e) {
        dragVfo = null;
        setCursor(Cursor.getDefaultCursor());
    }

    private void updateCursor(MouseEvent e) {
        if (vfoManager == null || e.getY() >= HEADER_HEIGHT) {
            setCursor(Cursor.getDefaultCursor());
            return;
        }

        double freqOffset = freqConverter.pixelToFrequencyOffset(e.getX());
        double tolerance = freqConverter.pixelDeltaToFrequency(EDGE_TOLERANCE_PX);

        Object[] hit = vfoManager.findVFONearEdge(freqOffset, tolerance);
        if (hit != null) {
            int edge = (int) hit[1];
            setCursor(Cursor.getPredefinedCursor(edge == 0 ? Cursor.MOVE_CURSOR : Cursor.E_RESIZE_CURSOR));
        } else {
            setCursor(Cursor.getDefaultCursor());
        }
    }

    public int getHeaderHeight() {
        return HEADER_HEIGHT;
    }
}

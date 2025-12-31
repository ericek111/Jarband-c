package eu.lixko.jarband.gui;

import java.awt.Component;
import java.awt.Cursor;
import java.awt.event.MouseEvent;

import eu.lixko.jarband.dsp.DemodulatorType;
import eu.lixko.jarband.dsp.VFO;
import eu.lixko.jarband.dsp.VFOManager;

/**
 * Handles mouse interactions for VFO manipulation on the waterfall display.
 *
 * Responsibilities:
 * - VFO selection (single click)
 * - VFO creation (double click)
 * - VFO deletion (right click)
 * - VFO dragging (center for retuning, edges for bandwidth)
 * - Cursor updates based on hover position
 *
 * This class processes mouse events and modifies VFO state accordingly.
 * It does not handle rendering - that's the job of VFOOverlay.
 */
public class VFOInteractionHandler {

    /** Tolerance in pixels for edge detection */
    private static final int EDGE_TOLERANCE_PX = 8;

    /** The VFO manager */
    private VFOManager vfoManager;

    /** The frequency converter for coordinate transformations */
    private final FrequencyConverter frequencyConverter;

    /** The VFO overlay (for getting header height) */
    private final VFOOverlay vfoOverlay;

    /** Default demodulator type for new VFOs */
    private DemodulatorType defaultDemodType = DemodulatorType.NFM;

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

    /** Listener for interaction events */
    private InteractionListener listener;

    /**
     * Create a new VFO interaction handler.
     *
     * @param frequencyConverter the frequency converter for coordinate transformations
     * @param vfoOverlay the VFO overlay (for header height)
     */
    public VFOInteractionHandler(FrequencyConverter frequencyConverter, VFOOverlay vfoOverlay) {
        this.frequencyConverter = frequencyConverter;
        this.vfoOverlay = vfoOverlay;
    }

    /**
     * Set the VFO manager.
     */
    public void setVFOManager(VFOManager manager) {
        this.vfoManager = manager;
    }

    /**
     * Get the VFO manager.
     */
    public VFOManager getVFOManager() {
        return vfoManager;
    }

    /**
     * Set the default demodulator type for new VFOs.
     */
    public void setDefaultDemodType(DemodulatorType type) {
        this.defaultDemodType = type;
    }

    /**
     * Get the default demodulator type.
     */
    public DemodulatorType getDefaultDemodType() {
        return defaultDemodType;
    }

    /**
     * Set the interaction listener.
     */
    public void setInteractionListener(InteractionListener listener) {
        this.listener = listener;
    }

    /**
     * Handle mouse click events.
     *
     * @param e the mouse event
     * @return true if the event was consumed
     */
    public boolean handleMouseClicked(MouseEvent e) {
        if (vfoManager == null) return false;

        // Double-click to create a new VFO
        if (e.getClickCount() == 2 && e.getButton() == MouseEvent.BUTTON1) {
            double freqOffset = frequencyConverter.pixelToFrequencyOffset(e.getX());
            VFO newVfo = vfoManager.createVFO(freqOffset, defaultDemodType);
            if (newVfo != null) {
                vfoManager.setSelectedVFO(newVfo);
                notifyRepaint();
                return true;
            }
        }

        // Single click to select a VFO
        if (e.getClickCount() == 1 && e.getButton() == MouseEvent.BUTTON1) {
            if (e.getY() < vfoOverlay.getHeaderHeight()) {
                double freqOffset = frequencyConverter.pixelToFrequencyOffset(e.getX());
                VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
                if (vfo != null) {
                    vfoManager.setSelectedVFO(vfo);
                    notifyRepaint();
                    return true;
                }
            }
        }

        // Right-click to remove a VFO
        if (e.getButton() == MouseEvent.BUTTON3) {
            if (e.getY() < vfoOverlay.getHeaderHeight()) {
                double freqOffset = frequencyConverter.pixelToFrequencyOffset(e.getX());
                VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
                if (vfo != null) {
                    vfoManager.removeVFO(vfo);
                    notifyRepaint();
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Handle mouse press events.
     *
     * @param e the mouse event
     * @return true if a VFO drag was started
     */
    public boolean handleMousePressed(MouseEvent e) {
        if (vfoManager == null) return false;

        // Check if we're starting a VFO drag
        if (e.getButton() == MouseEvent.BUTTON1 && e.getY() < vfoOverlay.getHeaderHeight()) {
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
                return true;
            }
        }

        return false;
    }

    /**
     * Handle mouse drag events.
     *
     * @param e the mouse event
     * @return true if a VFO drag is in progress
     */
    public boolean handleMouseDragged(MouseEvent e) {
        if (dragVfo == null || e.getButton() != MouseEvent.BUTTON1) {
            return false;
        }

        int deltaX = e.getX() - dragStartX;
        double deltaFreq = frequencyConverter.pixelDeltaToFrequency(deltaX);

        if (dragMode == 0) {
            // Dragging center - retune
            dragVfo.setFrequencyOffset(dragStartOffset + deltaFreq);
        } else if (dragMode == -1) {
            // Dragging left edge - adjust bandwidth
            if (dragVfo.getDemodulatorType().isSSB()) {
                if (dragVfo.getDemodulatorType() == DemodulatorType.LSB) {
                    int newBw = (int) (dragStartBandwidth - deltaFreq);
                    dragVfo.setBandwidth(newBw);
                }
            } else {
                int newBw = (int) (dragStartBandwidth - 2 * deltaFreq);
                dragVfo.setBandwidth(newBw);
            }
        } else if (dragMode == 1) {
            // Dragging right edge - adjust bandwidth
            if (dragVfo.getDemodulatorType().isSSB()) {
                if (dragVfo.getDemodulatorType() == DemodulatorType.USB) {
                    int newBw = (int) (dragStartBandwidth + deltaFreq);
                    dragVfo.setBandwidth(newBw);
                }
            } else {
                int newBw = (int) (dragStartBandwidth + 2 * deltaFreq);
                dragVfo.setBandwidth(newBw);
            }
        }

        notifyRepaint();
        return true;
    }

    /**
     * Handle mouse release events.
     *
     * @param e the mouse event
     * @param component the component to reset cursor on
     */
    public void handleMouseReleased(MouseEvent e, Component component) {
        dragVfo = null;
        dragMode = 0;
        if (component != null) {
            component.setCursor(Cursor.getDefaultCursor());
        }
    }

    /**
     * Handle mouse move events (for cursor updates).
     *
     * @param e the mouse event
     * @param component the component to set cursor on
     */
    public void handleMouseMoved(MouseEvent e, Component component) {
        if (vfoManager == null || component == null) return;

        if (e.getY() < vfoOverlay.getHeaderHeight()) {
            double freqOffset = frequencyConverter.pixelToFrequencyOffset(e.getX());
            double tolerance = frequencyConverter.pixelDeltaToFrequency(EDGE_TOLERANCE_PX);

            Object[] hit = vfoManager.findVFONearEdge(freqOffset, tolerance);
            if (hit != null) {
                int edge = (int) hit[1];
                if (edge == 0) {
                    component.setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
                } else {
                    component.setCursor(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR));
                }
                return;
            }
        }

        component.setCursor(Cursor.getDefaultCursor());
    }

    /**
     * Check if a VFO drag is currently in progress.
     */
    public boolean isDragging() {
        return dragVfo != null;
    }

    /**
     * Get the currently selected VFO.
     */
    public VFO getSelectedVFO() {
        return vfoManager != null ? vfoManager.getSelectedVFO() : null;
    }

    private void notifyRepaint() {
        if (listener != null) {
            listener.onRepaintRequested();
        }
    }

    /**
     * Listener interface for interaction events.
     */
    public interface InteractionListener {
        /**
         * Called when a repaint is needed after VFO state changes.
         */
        void onRepaintRequested();
    }
}

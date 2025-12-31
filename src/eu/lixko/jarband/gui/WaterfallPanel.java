package eu.lixko.jarband.gui;

import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.ComponentEvent;
import java.awt.event.ComponentListener;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.awt.event.MouseMotionListener;
import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferInt;
import java.awt.image.WritableRaster;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import javax.swing.JPanel;
import javax.swing.SwingUtilities;

import eu.lixko.jarband.FFT;
import eu.lixko.jarband.dsp.DemodulatorType;
import eu.lixko.jarband.dsp.VFO;
import eu.lixko.jarband.dsp.VFOManager;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Panel for displaying FFT waterfall spectrogram.
 *
 * This class is responsible for:
 * - Rendering the waterfall display from FFT data
 * - Handling zoom and pan controls
 * - Delegating VFO overlay rendering to VFOOverlay
 * - Delegating VFO interactions to VFOInteractionHandler
 *
 * The VFO logic has been separated into dedicated classes:
 * - FrequencyConverter: coordinate transformations
 * - VFOOverlay: VFO overlay rendering
 * - VFOInteractionHandler: VFO mouse interactions
 */
@SuppressWarnings("serial")
public class WaterfallPanel extends JPanel implements ComponentListener, MouseMotionListener, MouseListener, MouseWheelListener {

    private BufferedImage waterfallImage;
    private final int WATERFALL_RESOLUTION = 1000000;
    private int[] palette = new int[WATERFALL_RESOLUTION];

    private Object waterfallSyncObj = new Object();
    private float waterfallMin = 0.0f;
    private float waterfallMax = 1.0f;
    private float fftData[][];
    private int fftSizes[];
    private int currentLine = 0;
    private Thread zoomWorker;
    protected final AtomicBoolean zoomWorkAvailable = new AtomicBoolean(false);
    protected final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private ReentrantReadWriteLock resizingLock = new ReentrantReadWriteLock();

    private int lastX = -1;

    protected double offsetFactor = 0.0;
    protected double viewBandwidth = 0.0;
    protected double viewZoom;
    private double zoomFactor;
    private double rawZoomLevel;

    // ========== VFO Support (Delegated) ==========

    /** Frequency converter for coordinate transformations */
    private final FrequencyConverter frequencyConverter;

    /** VFO overlay renderer */
    private final VFOOverlay vfoOverlay;

    /** VFO interaction handler */
    private final VFOInteractionHandler vfoInteractionHandler;

    public WaterfallPanel(int width, int height) {
        this.addComponentListener(this);

        this.waterfallImage = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);

        setPreferredSize(new Dimension(width, height));
        setDoubleBuffered(false);

        fftData = new float[height][4096];
        fftSizes = new int[fftData.length];

        // Initialize VFO support classes
        this.frequencyConverter = new FrequencyConverter(10_000_000.0, width);
        this.vfoOverlay = new VFOOverlay(frequencyConverter);
        this.vfoInteractionHandler = new VFOInteractionHandler(frequencyConverter, vfoOverlay);

        // Set up interaction listener
        vfoInteractionHandler.setInteractionListener(() -> {
            vfoOverlay.invalidate();
            repaint();
        });

        this.updatePalette(new int[] {
            0x000020,
            0x000030,
            0x000050,
            0x000091,
            0x1E90FF,
            0xFFFFFF,
            0xFFFF00,
            0xFE6D16,
            0xFE6D16,
            0xFF0000,
            0xFF0000,
            0xC60000,
            0x9F0000,
            0x750000,
            0x4A0000
        });

        zoomWorker = new Thread(() -> {
            while (!shuttingDown.get()) {
                synchronized (zoomWorkAvailable) {
                    try {
                        zoomWorkAvailable.wait();
                    } catch (InterruptedException e) {
                        e.printStackTrace();
                    }
                }
                while (zoomWorkAvailable.get()) {
                    zoomWorkAvailable.set(false);

                    resizingLock.readLock().lock();
                    try {
                        doFullUpdateWork();
                    } finally {
                        resizingLock.readLock().unlock();
                    }
                }
            }
        });
        zoomWorker.start();
    }

    public void addLine(FFT fftGen) {
        resizingLock.readLock().lock();
        try {
            WritableRaster raster = waterfallImage.getRaster();
            DataBuffer rasterBuf = raster.getDataBuffer();
            int[] imageData = ((DataBufferInt) rasterBuf).getData();

            if (false) {
                System.arraycopy(imageData, raster.getWidth(), imageData, 0, raster.getWidth() * (raster.getHeight() - 1));
            } else {
                System.arraycopy(imageData, 0, imageData, raster.getWidth(), raster.getWidth() * (raster.getHeight() - 1));
            }

            final int fftSize = (int) fftGen.getSize();
            currentLine %= this.fftData.length;

            if (this.fftData[currentLine].length != fftSize) {
                this.fftData[currentLine] = new float[fftSize];
            }

            MemorySegment.copy(fftGen.fft_out, ValueLayout.JAVA_FLOAT, 0, this.fftData[currentLine], fftSize / 2, fftSize / 2);
            MemorySegment.copy(fftGen.fft_out, ValueLayout.JAVA_FLOAT, fftSize * Float.BYTES / 2, this.fftData[currentLine], 0, fftSize / 2);
            fftSizes[currentLine] = fftSize;
            drawFftLine(imageData, currentLine, 0, 0, waterfallImage.getWidth());

            currentLine = (currentLine + 1) % this.fftData.length;

            repaint();
        } finally {
            resizingLock.readLock().unlock();
        }
    }

    private void drawFftLine(int imageData[], int fftIdx, int yPos, int startPx, int endPx) {
        float dataRange = waterfallMax - waterfallMin;

        int waterfallWidth = waterfallImage.getWidth();
        int yIdx = waterfallImage.getWidth() * yPos;
        if (waterfallWidth == 0 || startPx >= endPx)
            return;

        float[] fftLineBuf = this.fftData[fftIdx];
        int fftSize = fftSizes[fftIdx];

        int drawDataSize, drawDataStart;
        synchronized(waterfallSyncObj) {
            drawDataSize = (int) (fftSize * zoomFactor);
            drawDataStart = (int) (((double) fftSize / 2.0) * (offsetFactor + 1) - (drawDataSize / 2));
        }

        final VectorSpecies<Float> species = FloatVector.SPECIES_PREFERRED;

        double searchStep = ((double) drawDataSize / waterfallWidth);
        double searchCursor = (double) drawDataStart + startPx * searchStep;

        for (int px = startPx; px < endPx; px++) {
            float maxVal = -Float.MAX_VALUE;
            int searchStart = (int) (searchCursor);
            searchCursor += searchStep;
            int searchEnd = Math.min(fftSize - 1, (int) Math.ceil(searchCursor));

            int simdDiff = searchEnd - searchStart;
            int simdCount = simdDiff - simdDiff % species.length();

            if (simdCount > 0 && simdDiff >= species.length()) {
                int simdEnd = searchStart + simdCount;

                FloatVector vr = FloatVector.fromArray(species, fftLineBuf, searchStart);
                searchStart += species.length();
                for (; searchStart < simdEnd; searchStart += species.length()) {
                    var vi = FloatVector.fromArray(species, fftLineBuf, searchStart);
                    vr = vr.max(vi);
                }
                maxVal = vr.reduceLanes(VectorOperators.MAX);
            }

            for (; searchStart < searchEnd; searchStart++) {
                float curVal = fftLineBuf[searchStart];
                if (curVal > maxVal) {
                    maxVal = curVal;
                }
            }

            float ampl = maxVal;
            float pixel = (Math.clamp(ampl, waterfallMin, waterfallMax) - waterfallMin) / dataRange;

            int paletteIdx = Math.clamp((int) (pixel * palette.length), 0, palette.length - 1);
            imageData[yIdx + px] = palette[paletteIdx];
        }
    }

    private void doIncrementalUpdateWork(int pixelDelta) {
        if (pixelDelta == 0)
            return;

        WritableRaster raster = waterfallImage.getRaster();
        int[] imageData = ((DataBufferInt) raster.getDataBuffer()).getData();

        int width = raster.getWidth();
        int height = raster.getHeight();

        int shift = Math.abs(pixelDelta);
        if (shift >= (width * 0.9f)) {
            doFullUpdateWork();
            return;
        }

        int srcOffset = pixelDelta > 0 ? pixelDelta : 0;
        int dstOffset = pixelDelta > 0 ? 0 : shift;
        int stripStart = pixelDelta > 0 ? width - shift : 0;
        int stripEnd = pixelDelta > 0 ? width : shift;

        for (int y = 0; y < height; y++) {
            int rowStart = y * width;
            System.arraycopy(imageData, rowStart + srcOffset, imageData, rowStart + dstOffset, width - shift);
        }

        for (int i = this.fftData.length - 1; i > 0; i--) {
            if (zoomWorkAvailable.get())
                return;

            int fftIdx = (currentLine + i) % this.fftData.length;
            int yPos = height - 1 - i;
            if (yPos >= 0 && yPos < height) {
                drawFftLine(imageData, fftIdx, yPos, stripStart, stripEnd);
            }
        }
    }

    public void doFullUpdate() {
        zoomWorkAvailable.set(true);
        synchronized (zoomWorkAvailable) {
            zoomWorkAvailable.notify();
        }
    }

    private void doFullUpdateWork() {
        WritableRaster raster = waterfallImage.getRaster();
        DataBuffer rasterBuf = raster.getDataBuffer();
        int[] imageData = ((DataBufferInt) rasterBuf).getData();

        for (int i = this.fftData.length - 1; i > 0; i--) {
            if (zoomWorkAvailable.get())
                return;

            drawFftLine(imageData, (currentLine + i) % this.fftData.length, raster.getHeight() - 1 - i, 0, waterfallImage.getWidth());
        }
    }

    public void setViewOffset(double offset, boolean incrementalPan) {
        int pixelDelta = 0;
        int waterfallWidth = waterfallImage != null ? waterfallImage.getWidth() : 0;
        if (waterfallWidth == 0)
            return;

        synchronized(waterfallSyncObj) {
            double oldOffset = this.offsetFactor;
            this.offsetFactor = offset;
            if (this.offsetFactor + this.zoomFactor > 1.0) {
                this.offsetFactor = 1.0 - this.zoomFactor;
            }

            if (this.offsetFactor - this.zoomFactor < -1.0) {
                this.offsetFactor = -1.0 + this.zoomFactor;
            }

            // Update frequency converter
            frequencyConverter.setOffsetFactor(this.offsetFactor);

            if (incrementalPan) {
                double offsetDelta = this.offsetFactor - oldOffset;
                pixelDelta = (int) Math.round(offsetDelta * waterfallWidth / (2.0 * this.zoomFactor));
            }
        }

        vfoOverlay.invalidate();

        if (incrementalPan && pixelDelta != 0 && Math.abs(pixelDelta) < (waterfallWidth * 0.9f)) {
            resizingLock.readLock().lock();
            try {
                doIncrementalUpdateWork(pixelDelta);
            } finally {
                resizingLock.readLock().unlock();
            }
        } else {
            doFullUpdate();
        }
        repaint();
    }

    public double getViewOffset() {
        synchronized(waterfallSyncObj) {
            return this.offsetFactor;
        }
    }

    public void setZoomLevel(double zoomLevel) {
        this.setZoomLevel(zoomLevel, 0.5);
    }

    public void setZoomLevel(double zoomLevel, double targetPoint) {
        synchronized(waterfallSyncObj) {
            zoomLevel = Math.clamp(zoomLevel, 0.0, 1.0);

            double left = this.offsetFactor - this.zoomFactor;
            double target = left + 2.0 * this.zoomFactor * targetPoint;

            double newZoom = Math.pow(zoomLevel, 3);
            double newViewOffset = target - 2.0 * newZoom * targetPoint + newZoom;

            this.rawZoomLevel = zoomLevel;
            this.zoomFactor = newZoom;

            // Update frequency converter
            frequencyConverter.setZoomFactor(this.zoomFactor);

            this.setViewOffset(newViewOffset, false);
        }

        doFullUpdate();
        repaint();
    }

    public double getRawZoomLevel() {
        return this.rawZoomLevel;
    }

    public double getRealZoomFactor() {
        synchronized(waterfallSyncObj) {
            return this.zoomFactor;
        }
    }

    public void setMinValue(float minValue) {
        this.waterfallMin = Math.min(minValue, this.waterfallMax);
        doFullUpdate();
        repaint();
    }

    public void setMaxValue(float maxValue) {
        this.waterfallMax = Math.max(maxValue, this.waterfallMin);
        doFullUpdate();
        repaint();
    }

    public float getMinValue() {
        return this.waterfallMin;
    }

    public float getMaxValue() {
        return this.waterfallMax;
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);

        // Draw the waterfall image
        g.drawImage(waterfallImage, 0, 0, null);

        // Draw VFO overlays
        vfoOverlay.render((Graphics2D) g, getWidth(), getHeight());
    }

    public void updatePalette(int[] colors) {
        float[][] frac = new float[colors.length][3];
        for (int i = 0; i < colors.length; i++) {
            frac[i][0] = (colors[i] & 0xFF);
            frac[i][1] = ((colors[i] >> 8) & 0xFF);
            frac[i][2] = ((colors[i] >> 16) & 0xFF);
        }

        for (int i = 0; i < palette.length; i++) {
            int lowerId = (int) Math.floor(((float) i / palette.length) * colors.length);
            int upperId = (int) Math.ceil(((float) i / palette.length) * colors.length);
            lowerId = Math.clamp(lowerId, 0, colors.length - 1);
            upperId = Math.clamp(upperId, 0, colors.length - 1);
            float ratio = (((float) i / palette.length) * colors.length) - lowerId;
            float r = (frac[lowerId][0] * (1.0f - ratio)) + (frac[upperId][0] * ratio);
            float g = (frac[lowerId][1] * (1.0f - ratio)) + (frac[upperId][1] * ratio);
            float b = (frac[lowerId][2] * (1.0f - ratio)) + (frac[upperId][2] * ratio);
            palette[i] = ((int) b << 16) | ((int) g << 8) | ((int) r);
        }
    }

    @Override
    public void componentResized(ComponentEvent e) {
        float[][] newData = Arrays.copyOf(this.fftData, this.getHeight());
        for (int i = this.fftData.length; i < newData.length; i++) {
            newData[i] = new float[fftSizes[currentLine]];
        }

        resizingLock.writeLock().lock();
        try {
            this.waterfallImage = new BufferedImage(this.getWidth(), this.getHeight(), this.waterfallImage.getType());
            this.fftData = newData;
            this.fftSizes = Arrays.copyOf(this.fftSizes, this.getHeight());
            currentLine = Math.min(currentLine, this.fftData.length);
        } finally {
            resizingLock.writeLock().unlock();
        }

        // Update frequency converter width
        frequencyConverter.setDisplayWidth(getWidth());

        vfoOverlay.invalidate();
        doFullUpdate();
    }

    @Override
    public void componentMoved(ComponentEvent e) {
    }

    @Override
    public void componentShown(ComponentEvent e) {
    }

    @Override
    public void componentHidden(ComponentEvent e) {
    }

    public void enableMouse() {
        this.addMouseWheelListener(this);
        this.addMouseMotionListener(this);
        this.addMouseListener(this);
    }

    @Override
    public void mouseDragged(MouseEvent e) {
        // Check if VFO interaction handler handles this drag
        if (SwingUtilities.isLeftMouseButton(e) && vfoInteractionHandler.handleMouseDragged(e)) {
            return;
        }

        // Handle waterfall panning
        if (!SwingUtilities.isMiddleMouseButton(e))
            return;

        int deltaX = lastX - e.getX();
        lastX = e.getX();

        double newOffset;
        synchronized (waterfallSyncObj) {
            double viewShift = deltaX * (2.0 * this.zoomFactor) / e.getComponent().getWidth();
            newOffset = this.offsetFactor + viewShift;
        }
        this.setViewOffset(newOffset, true);
    }

    @Override
    public void mouseReleased(MouseEvent e) {
        lastX = -1;
        vfoInteractionHandler.handleMouseReleased(e, this);
    }

    @Override
    public void mouseMoved(MouseEvent e) {
        vfoInteractionHandler.handleMouseMoved(e, this);
    }

    @Override
    public void mouseClicked(MouseEvent e) {
        vfoInteractionHandler.handleMouseClicked(e);
    }

    @Override
    public void mousePressed(MouseEvent e) {
        lastX = e.getX();
        vfoInteractionHandler.handleMousePressed(e);
    }

    @Override
    public void mouseEntered(MouseEvent e) {
    }

    @Override
    public void mouseExited(MouseEvent e) {
    }

    @Override
    public void mouseWheelMoved(MouseWheelEvent e) {
        boolean isWheelDown = SwingUtilities.isMiddleMouseButton(e);
        if (e.isControlDown() || isWheelDown) {
            int zoomDirection = e.getWheelRotation() > 0 ? 1 : -1;
            double targetPoint = (double) e.getX() / e.getComponent().getWidth();
            synchronized (waterfallSyncObj) {
                double newRawZoomLevel = this.rawZoomLevel + zoomDirection * (isWheelDown ? 0.1 : 0.05);
                this.setZoomLevel(newRawZoomLevel, targetPoint);
            }
        } else {
            var parent = this.getParent();
            if (parent != null)
                parent.dispatchEvent(e);
        }
    }

    // ========== VFO Manager Methods (Delegated) ==========

    /**
     * Set the VFO manager for this waterfall.
     */
    public void setVFOManager(VFOManager manager) {
        vfoOverlay.setVFOManager(manager);
        vfoInteractionHandler.setVFOManager(manager);

        if (manager != null) {
            // Register for VFO changes to invalidate overlay
            manager.addListener(new VFOManager.VFOManagerListener() {
                @Override
                public void onVFOAdded(VFO vfo) {
                    vfoOverlay.invalidate();
                    repaint();
                }

                @Override
                public void onVFORemoved(VFO vfo) {
                    vfoOverlay.invalidate();
                    repaint();
                }

                @Override
                public void onVFOChanged(VFO vfo) {
                    vfoOverlay.invalidate();
                    repaint();
                }

                @Override
                public void onVFOSelectionChanged(VFO selectedVfo) {
                    vfoOverlay.invalidate();
                    repaint();
                }
            });
        }
        vfoOverlay.invalidate();
    }

    /**
     * Get the VFO manager.
     */
    public VFOManager getVFOManager() {
        return vfoOverlay.getVFOManager();
    }

    /**
     * Set the sample rate in Hz.
     */
    public void setSampleRate(double sampleRate) {
        frequencyConverter.setSampleRate(sampleRate);
        VFOManager manager = vfoOverlay.getVFOManager();
        if (manager != null) {
            manager.setInputSampleRate(sampleRate);
        }
        vfoOverlay.invalidate();
    }

    /**
     * Get the sample rate in Hz.
     */
    public double getSampleRate() {
        return frequencyConverter.getSampleRate();
    }

    /**
     * Set the center frequency in Hz.
     */
    public void setCenterFrequency(double frequency) {
        vfoOverlay.setCenterFrequency(frequency);
        repaint();
    }

    /**
     * Get the center frequency in Hz.
     */
    public double getCenterFrequency() {
        return vfoOverlay.getCenterFrequency();
    }

    /**
     * Set the default demodulator type for new VFOs.
     */
    public void setDefaultDemodType(DemodulatorType type) {
        vfoInteractionHandler.setDefaultDemodType(type);
    }

    /**
     * Get the default demodulator type.
     */
    public DemodulatorType getDefaultDemodType() {
        return vfoInteractionHandler.getDefaultDemodType();
    }

    /**
     * Get the currently selected VFO.
     */
    public VFO getSelectedVFO() {
        return vfoInteractionHandler.getSelectedVFO();
    }

    /**
     * Get the frequency converter (for external use).
     */
    public FrequencyConverter getFrequencyConverter() {
        return frequencyConverter;
    }

    /**
     * Get the VFO overlay (for external use).
     */
    public VFOOverlay getVFOOverlay() {
        return vfoOverlay;
    }

    /**
     * Get the VFO interaction handler (for external use).
     */
    public VFOInteractionHandler getVFOInteractionHandler() {
        return vfoInteractionHandler;
    }
}

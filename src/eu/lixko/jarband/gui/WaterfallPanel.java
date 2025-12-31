package eu.lixko.jarband.gui;

import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.image.BufferedImage;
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
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Waterfall display panel - ONLY renders the FFT waterfall.
 *
 * This class has NO knowledge of VFOs. It uses FrequencyConverter
 * for zoom/pan state, which is shared with other components.
 *
 * To overlay VFOs on the waterfall, use a JLayeredPane with
 * VFOOverlayPanel on top.
 */
@SuppressWarnings("serial")
public class WaterfallPanel extends JPanel {

    private static final int PALETTE_SIZE = 1000000;

    private final FrequencyConverter freqConverter;

    private BufferedImage waterfallImage;
    private int[] palette = new int[PALETTE_SIZE];

    private float waterfallMin = 0.0f;
    private float waterfallMax = 1.0f;
    private float[][] fftData;
    private int[] fftSizes;
    private int currentLine = 0;

    private double rawZoomLevel = 1.0;

    private Thread zoomWorker;
    private final AtomicBoolean zoomWorkAvailable = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final ReentrantReadWriteLock resizingLock = new ReentrantReadWriteLock();

    private int lastDragX = -1;

    public WaterfallPanel(FrequencyConverter freqConverter, int width, int height) {
        this.freqConverter = freqConverter;

        waterfallImage = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        fftData = new float[height][4096];
        fftSizes = new int[fftData.length];

        setPreferredSize(new Dimension(width, height));
        setDoubleBuffered(false);

        initPalette();
        setupResizeHandler();
        setupMouseHandlers();
        startZoomWorker();
    }

    private void initPalette() {
        int[] colors = {
            0x000020, 0x000030, 0x000050, 0x000091, 0x1E90FF,
            0xFFFFFF, 0xFFFF00, 0xFE6D16, 0xFE6D16, 0xFF0000,
            0xFF0000, 0xC60000, 0x9F0000, 0x750000, 0x4A0000
        };

        float[][] frac = new float[colors.length][3];
        for (int i = 0; i < colors.length; i++) {
            frac[i][0] = colors[i] & 0xFF;
            frac[i][1] = (colors[i] >> 8) & 0xFF;
            frac[i][2] = (colors[i] >> 16) & 0xFF;
        }

        for (int i = 0; i < palette.length; i++) {
            int lower = (int) Math.floor(((float) i / palette.length) * colors.length);
            int upper = (int) Math.ceil(((float) i / palette.length) * colors.length);
            lower = Math.clamp(lower, 0, colors.length - 1);
            upper = Math.clamp(upper, 0, colors.length - 1);
            float ratio = (((float) i / palette.length) * colors.length) - lower;
            float r = frac[lower][0] * (1f - ratio) + frac[upper][0] * ratio;
            float g = frac[lower][1] * (1f - ratio) + frac[upper][1] * ratio;
            float b = frac[lower][2] * (1f - ratio) + frac[upper][2] * ratio;
            palette[i] = ((int) b << 16) | ((int) g << 8) | (int) r;
        }
    }

    private void setupResizeHandler() {
        addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                handleResize();
            }
        });
    }

    private void setupMouseHandlers() {
        MouseAdapter adapter = new MouseAdapter() {
            @Override
            public void mouseDragged(MouseEvent e) {
                if (SwingUtilities.isMiddleMouseButton(e)) {
                    handlePanDrag(e);
                }
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                lastDragX = -1;
            }

            @Override
            public void mousePressed(MouseEvent e) {
                lastDragX = e.getX();
            }

            @Override
            public void mouseWheelMoved(MouseWheelEvent e) {
                if (e.isControlDown() || SwingUtilities.isMiddleMouseButton(e)) {
                    handleZoomWheel(e);
                } else {
                    var parent = getParent();
                    if (parent != null) parent.dispatchEvent(e);
                }
            }
        };

        addMouseListener(adapter);
        addMouseMotionListener(adapter);
        addMouseWheelListener(adapter);
    }

    private void handlePanDrag(MouseEvent e) {
        if (lastDragX < 0) {
            lastDragX = e.getX();
            return;
        }

        int deltaX = lastDragX - e.getX();
        lastDragX = e.getX();

        double zoom = freqConverter.getZoomFactor();
        double offset = freqConverter.getOffsetFactor();
        double viewShift = deltaX * (2.0 * zoom) / getWidth();

        freqConverter.setView(zoom, offset + viewShift);
        doIncrementalPan(deltaX);
        repaint();
    }

    private void handleZoomWheel(MouseWheelEvent e) {
        int dir = e.getWheelRotation() > 0 ? 1 : -1;
        double targetPoint = (double) e.getX() / getWidth();
        boolean aggressive = SwingUtilities.isMiddleMouseButton(e);

        double newRaw = rawZoomLevel + dir * (aggressive ? 0.1 : 0.05);
        setZoomLevel(newRaw, targetPoint);
    }

    private void startZoomWorker() {
        zoomWorker = new Thread(() -> {
            while (!shuttingDown.get()) {
                synchronized (zoomWorkAvailable) {
                    try {
                        zoomWorkAvailable.wait();
                    } catch (InterruptedException e) {
                        break;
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

    // ========== Public API ==========

    public void addLine(FFT fftGen) {
        resizingLock.readLock().lock();
        try {
            WritableRaster raster = waterfallImage.getRaster();
            int[] imageData = ((DataBufferInt) raster.getDataBuffer()).getData();

            // Scroll down
            System.arraycopy(imageData, 0, imageData, raster.getWidth(),
                    raster.getWidth() * (raster.getHeight() - 1));

            int fftSize = (int) fftGen.getSize();
            currentLine %= fftData.length;

            if (fftData[currentLine].length != fftSize) {
                fftData[currentLine] = new float[fftSize];
            }

            MemorySegment.copy(fftGen.fft_out, ValueLayout.JAVA_FLOAT, 0,
                    fftData[currentLine], fftSize / 2, fftSize / 2);
            MemorySegment.copy(fftGen.fft_out, ValueLayout.JAVA_FLOAT, fftSize * Float.BYTES / 2,
                    fftData[currentLine], 0, fftSize / 2);
            fftSizes[currentLine] = fftSize;

            drawFftLine(imageData, currentLine, 0, 0, waterfallImage.getWidth());
            currentLine = (currentLine + 1) % fftData.length;

            repaint();
        } finally {
            resizingLock.readLock().unlock();
        }
    }

    public void setZoomLevel(double zoomLevel) {
        setZoomLevel(zoomLevel, 0.5);
    }

    public void setZoomLevel(double zoomLevel, double targetPoint) {
        zoomLevel = Math.clamp(zoomLevel, 0.0, 1.0);

        double oldZoom = freqConverter.getZoomFactor();
        double oldOffset = freqConverter.getOffsetFactor();

        double left = oldOffset - oldZoom;
        double target = left + 2.0 * oldZoom * targetPoint;

        double newZoom = Math.pow(zoomLevel, 3);
        double newOffset = target - 2.0 * newZoom * targetPoint + newZoom;

        rawZoomLevel = zoomLevel;
        freqConverter.setView(newZoom, newOffset);

        doFullUpdate();
        repaint();
    }

    public double getRawZoomLevel() {
        return rawZoomLevel;
    }

    public void setViewOffset(double offset) {
        freqConverter.setView(freqConverter.getZoomFactor(), offset);
        doFullUpdate();
        repaint();
    }

    public double getViewOffset() {
        return freqConverter.getOffsetFactor();
    }

    public void setMinValue(float min) {
        waterfallMin = Math.min(min, waterfallMax);
        doFullUpdate();
        repaint();
    }

    public void setMaxValue(float max) {
        waterfallMax = Math.max(max, waterfallMin);
        doFullUpdate();
        repaint();
    }

    public float getMinValue() { return waterfallMin; }
    public float getMaxValue() { return waterfallMax; }

    // ========== Rendering ==========

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        g.drawImage(waterfallImage, 0, 0, null);
    }

    private void drawFftLine(int[] imageData, int fftIdx, int yPos, int startPx, int endPx) {
        float dataRange = waterfallMax - waterfallMin;
        int width = waterfallImage.getWidth();
        int yIdx = width * yPos;

        if (width == 0 || startPx >= endPx) return;

        float[] fftBuf = fftData[fftIdx];
        int fftSize = fftSizes[fftIdx];

        double zoom = freqConverter.getZoomFactor();
        double offset = freqConverter.getOffsetFactor();
        int drawSize = (int) (fftSize * zoom);
        int drawStart = (int) (((double) fftSize / 2.0) * (offset + 1) - (drawSize / 2));

        VectorSpecies<Float> species = FloatVector.SPECIES_PREFERRED;
        double step = (double) drawSize / width;
        double cursor = drawStart + startPx * step;

        for (int px = startPx; px < endPx; px++) {
            float maxVal = -Float.MAX_VALUE;
            int searchStart = (int) cursor;
            cursor += step;
            int searchEnd = Math.min(fftSize - 1, (int) Math.ceil(cursor));

            int diff = searchEnd - searchStart;
            int simdCount = diff - diff % species.length();

            if (simdCount > 0 && diff >= species.length()) {
                int simdEnd = searchStart + simdCount;
                FloatVector vr = FloatVector.fromArray(species, fftBuf, searchStart);
                searchStart += species.length();
                for (; searchStart < simdEnd; searchStart += species.length()) {
                    vr = vr.max(FloatVector.fromArray(species, fftBuf, searchStart));
                }
                maxVal = vr.reduceLanes(VectorOperators.MAX);
            }

            for (; searchStart < searchEnd; searchStart++) {
                if (fftBuf[searchStart] > maxVal) maxVal = fftBuf[searchStart];
            }

            float pixel = (Math.clamp(maxVal, waterfallMin, waterfallMax) - waterfallMin) / dataRange;
            int idx = Math.clamp((int) (pixel * palette.length), 0, palette.length - 1);
            imageData[yIdx + px] = palette[idx];
        }
    }

    private void doFullUpdate() {
        zoomWorkAvailable.set(true);
        synchronized (zoomWorkAvailable) {
            zoomWorkAvailable.notify();
        }
    }

    private void doFullUpdateWork() {
        WritableRaster raster = waterfallImage.getRaster();
        int[] imageData = ((DataBufferInt) raster.getDataBuffer()).getData();

        for (int i = fftData.length - 1; i > 0; i--) {
            if (zoomWorkAvailable.get()) return;
            drawFftLine(imageData, (currentLine + i) % fftData.length,
                    raster.getHeight() - 1 - i, 0, waterfallImage.getWidth());
        }
    }

    private void doIncrementalPan(int pixelDelta) {
        if (pixelDelta == 0) return;

        WritableRaster raster = waterfallImage.getRaster();
        int[] imageData = ((DataBufferInt) raster.getDataBuffer()).getData();
        int width = raster.getWidth();
        int height = raster.getHeight();

        int shift = Math.abs(pixelDelta);
        if (shift >= width * 0.9f) {
            doFullUpdate();
            return;
        }

        int srcOffset = pixelDelta > 0 ? pixelDelta : 0;
        int dstOffset = pixelDelta > 0 ? 0 : shift;
        int stripStart = pixelDelta > 0 ? width - shift : 0;
        int stripEnd = pixelDelta > 0 ? width : shift;

        for (int y = 0; y < height; y++) {
            int row = y * width;
            System.arraycopy(imageData, row + srcOffset, imageData, row + dstOffset, width - shift);
        }

        resizingLock.readLock().lock();
        try {
            for (int i = fftData.length - 1; i > 0; i--) {
                int fftIdx = (currentLine + i) % fftData.length;
                int yPos = height - 1 - i;
                if (yPos >= 0 && yPos < height) {
                    drawFftLine(imageData, fftIdx, yPos, stripStart, stripEnd);
                }
            }
        } finally {
            resizingLock.readLock().unlock();
        }
    }

    private void handleResize() {
        int newHeight = getHeight();
        float[][] newData = Arrays.copyOf(fftData, newHeight);
        for (int i = fftData.length; i < newData.length; i++) {
            newData[i] = new float[fftSizes[currentLine]];
        }

        resizingLock.writeLock().lock();
        try {
            waterfallImage = new BufferedImage(getWidth(), getHeight(), BufferedImage.TYPE_INT_RGB);
            fftData = newData;
            fftSizes = Arrays.copyOf(fftSizes, newHeight);
            currentLine = Math.min(currentLine, fftData.length - 1);
        } finally {
            resizingLock.writeLock().unlock();
        }

        freqConverter.setDisplayWidth(getWidth());
        doFullUpdate();
    }

    public void shutdown() {
        shuttingDown.set(true);
        synchronized (zoomWorkAvailable) {
            zoomWorkAvailable.notify();
        }
    }
}

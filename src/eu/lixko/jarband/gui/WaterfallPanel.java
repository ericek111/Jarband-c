package eu.lixko.jarband.gui;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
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

@SuppressWarnings("serial")
public class WaterfallPanel extends JPanel implements ComponentListener, MouseMotionListener, MouseListener, MouseWheelListener {
    
	private BufferedImage waterfallImage; // BufferedImage to hold the waterfall data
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
    protected double viewBandwidth = 0.0; // actual bandwidth displayed
	protected double viewZoom; // linearized representation of the current zoom (e. g. percentage on a slider)
	private double zoomFactor;

	private double rawZoomLevel;

    // ========== VFO Support ==========

    /** VFO manager for managing virtual receivers */
    private VFOManager vfoManager;

    /** Cached VFO overlay image (ARGB with transparency) */
    private BufferedImage vfoOverlayImage;

    /** Flag indicating the VFO overlay needs to be redrawn */
    private volatile boolean vfoOverlayDirty = true;

    /** Sample rate in Hz (for frequency calculations) */
    private double sampleRate = 10_000_000.0;

    /** Center frequency in Hz */
    private double centerFrequency = 100_000_000.0;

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

    /** Tolerance in pixels for edge detection */
    private static final int EDGE_TOLERANCE_PX = 8;

    /** Height of VFO overlay in pixels */
    private static final int VFO_OVERLAY_HEIGHT = 60;

    /** Font for VFO labels */
    private static final Font VFO_FONT = new Font("SansSerif", Font.PLAIN, 11);

    /** Pre-allocated strokes for VFO rendering */
    private static final BasicStroke VFO_STROKE_THIN = new BasicStroke(1.0f);
    private static final BasicStroke VFO_STROKE_MEDIUM = new BasicStroke(2.0f);

    public WaterfallPanel(int width, int height) {
    	this.addComponentListener(this);
    	
        this.waterfallImage = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);

        // Set the preferred size of the panel
        setPreferredSize(new Dimension(width, height));

        // Enable double buffering
        setDoubleBuffered(false);
        
        fftData = new float[height][4096];
        fftSizes = new int[fftData.length];
        
        this.updatePalette(new int[] { // classic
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
	
	    	// raster.setPixels(0, 0, raster.getWidth(), raster.getHeight() - 1, raster.getPixels(0, 1, raster.getWidth(), raster.getHeight() - 1, (int[]) null));
	    	
	    	if (false) {
	    		// scroll upwards: 
	        	System.arraycopy(imageData, raster.getWidth(), imageData, 0, raster.getWidth() * (raster.getHeight() - 1));
	    	} else {
	    		// scroll downwards
	        	System.arraycopy(imageData, 0, imageData, raster.getWidth(), raster.getWidth() * (raster.getHeight() - 1));
	    	}
	    	
	    	final int fftSize = (int) fftGen.getSize();
	    	currentLine %= this.fftData.length;
	    	
	    	// saving memory at the cost of extra allocations when changing the FFT size often.
	    	if (this.fftData[currentLine].length != fftSize) {
	    		this.fftData[currentLine] = new float[fftSize];
	    	}
	    	
	    	MemorySegment.copy(fftGen.fft_out, ValueLayout.JAVA_FLOAT, 0, this.fftData[currentLine], fftSize / 2, fftSize / 2);
	    	MemorySegment.copy(fftGen.fft_out, ValueLayout.JAVA_FLOAT, fftSize * Float.BYTES / 2, this.fftData[currentLine], 0, fftSize / 2);
	    	fftSizes[currentLine] = fftSize;
	    	drawFftLine(imageData, currentLine, 0);
	    	
	    	currentLine = (currentLine + 1) % this.fftData.length;
	    	
	    	repaint();
		} finally {
			resizingLock.readLock().unlock();
		}
	}
    
    private void drawFftLine(int imageData[], int fftIdx, int yPos) {
    	float dataRange = waterfallMax - waterfallMin;
    	    	
    	int waterfallWidth = waterfallImage.getWidth();
    	int yIdx = waterfallImage.getWidth() * yPos;
    	if (waterfallWidth == 0)
    		return;
    	
    	float[] fftLineBuf = this.fftData[fftIdx];
    	int fftSize = fftSizes[fftIdx]; // fftLineBuf.length;
    	
    	int drawDataSize, drawDataStart;
    	synchronized(waterfallSyncObj) {
	    	drawDataSize = (int) (fftSize * zoomFactor);
	    	drawDataStart = (int) (((double) fftSize / 2.0) * (offsetFactor + 1) - (drawDataSize / 2));
    	}
    	
    	final VectorSpecies<Float> species = FloatVector.SPECIES_PREFERRED;
    	
    	double searchCursor = (double) drawDataStart;
    	double searchStep = ((double) drawDataSize / waterfallWidth);
    	
    	for (int px = 0; px < waterfallWidth; px++) {
    		float maxVal = -Float.MAX_VALUE;
    		int searchStart = (int) (searchCursor);
    		searchCursor += searchStep;
    		int searchEnd = Math.min(fftSize - 1, (int) Math.ceil(searchCursor));
    		
			// int simdEnd = species.loopBound(searchEnd); // this would need aligned searchStart
			int simdDiff = searchEnd - searchStart;
			int simdCount = simdDiff - simdDiff % species.length();
						
			// FloatVector vr = FloatVector.broadcast(species, maxVal);
			if (simdCount > 0 && simdDiff >= species.length()) { // don't vectorize if it's not worth it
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

    /**
     * Draw a partial FFT line, only rendering pixels in the range [startPx, endPx).
     * This is used for incremental pan updates to "in-paint" newly visible areas.
     */
    private void drawFftLinePartial(int imageData[], int fftIdx, int yPos, int startPx, int endPx) {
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

    /**
     * Perform an incremental horizontal pan update by shifting existing pixels
     * and only rendering the newly visible strip.
     *
     * @param pixelDelta Number of pixels to shift (positive = panning right, negative = panning left)
     */
    private void doIncrementalPanUpdate(int pixelDelta) {
        if (pixelDelta == 0) return;

        WritableRaster raster = waterfallImage.getRaster();
        int[] imageData = ((DataBufferInt) raster.getDataBuffer()).getData();

        int width = raster.getWidth();
        int height = raster.getHeight();

        if (Math.abs(pixelDelta) >= width) {
            // Shift is larger than the image width, fall back to full update
            doFullUpdateWork();
            return;
        }

        // Shift existing pixels horizontally
        if (pixelDelta > 0) {
            // Panning right: shift pixels left, new content appears on the right
            for (int y = 0; y < height; y++) {
                int rowStart = y * width;
                // Shift pixels to the left by pixelDelta
                System.arraycopy(imageData, rowStart + pixelDelta, imageData, rowStart, width - pixelDelta);
            }

            // Render only the new right strip for all FFT lines
            int stripStart = width - pixelDelta;
            int stripEnd = width;
            for (int i = this.fftData.length - 1; i > 0; i--) {
                if (zoomWorkAvailable.get()) return;
                int fftIdx = (currentLine + i) % this.fftData.length;
                int yPos = height - 1 - i;
                if (yPos >= 0 && yPos < height) {
                    drawFftLinePartial(imageData, fftIdx, yPos, stripStart, stripEnd);
                }
            }
        } else {
            // Panning left: shift pixels right, new content appears on the left
            int shift = -pixelDelta;
            for (int y = 0; y < height; y++) {
                int rowStart = y * width;
                // Shift pixels to the right by shift amount
                System.arraycopy(imageData, rowStart, imageData, rowStart + shift, width - shift);
            }

            // Render only the new left strip for all FFT lines
            int stripStart = 0;
            int stripEnd = shift;
            for (int i = this.fftData.length - 1; i > 0; i--) {
                if (zoomWorkAvailable.get()) return;
                int fftIdx = (currentLine + i) % this.fftData.length;
                int yPos = height - 1 - i;
                if (yPos >= 0 && yPos < height) {
                    drawFftLinePartial(imageData, fftIdx, yPos, stripStart, stripEnd);
                }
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
    	
    	long t1 = System.nanoTime();
    	for (int i = this.fftData.length - 1; i > 0; i--) {
    		if (zoomWorkAvailable.get()) {
    			// System.out.println("Bailing");
    			return;
    		}
    		drawFftLine(imageData, (currentLine + i) % this.fftData.length, raster.getHeight() - 1 - i);    		
    	}
    	long took = System.nanoTime() - t1;
    	// System.out.println("Full update took: " + (took / 1000000) + " ms");
    	//repaint();
    }
    
    public void setViewOffset(double offset) {
        setViewOffset(offset, false);
    }

    /**
     * Set the view offset with optional incremental pan update.
     *
     * @param offset The new offset factor
     * @param incrementalPan If true, use fast incremental pan (shift pixels + in-paint edges)
     */
    public void setViewOffset(double offset, boolean incrementalPan) {
        int pixelDelta = 0;
        int waterfallWidth = waterfallImage != null ? waterfallImage.getWidth() : 0;

        synchronized(waterfallSyncObj) {
            double oldOffset = this.offsetFactor;
            this.offsetFactor = offset;
            if (this.offsetFactor + this.zoomFactor > 1.0) {
                this.offsetFactor = 1.0 - this.zoomFactor;
            }

            if (this.offsetFactor - this.zoomFactor < -1.0) {
                this.offsetFactor = -1.0 + this.zoomFactor;
            }

            // Calculate pixel delta for incremental pan
            if (incrementalPan && waterfallWidth > 0) {
                double offsetDelta = this.offsetFactor - oldOffset;
                // Convert offset delta to pixels:
                // The full view spans 2 * zoomFactor in offset space
                // This corresponds to waterfallWidth pixels
                pixelDelta = (int) Math.round(offsetDelta * waterfallWidth / (2.0 * this.zoomFactor));
            }
        }

        invalidateVfoOverlay();

        if (incrementalPan && pixelDelta != 0 && waterfallWidth > 0 && Math.abs(pixelDelta) < waterfallWidth) {
            // Use fast incremental pan update
            resizingLock.readLock().lock();
            try {
                doIncrementalPanUpdate(pixelDelta);
            } finally {
                resizingLock.readLock().unlock();
            }
        } else {
            // Fall back to full update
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
	        this.setViewOffset(newViewOffset);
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

    /**
     * Mark the VFO overlay as dirty, requiring a redraw on next paint.
     * Call this when VFO state, zoom, pan, or center frequency changes.
     */
    private void invalidateVfoOverlay() {
        vfoOverlayDirty = true;
    }

    /**
     * Redraw the VFO overlay into the cached image.
     */
    private void redrawVfoOverlay() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        // Create or recreate the overlay image if size changed
        if (vfoOverlayImage == null || vfoOverlayImage.getWidth() != w || vfoOverlayImage.getHeight() != h) {
            vfoOverlayImage = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB_PRE);
        }

        // Clear the overlay (fully transparent)
        Graphics2D g2d = vfoOverlayImage.createGraphics();
        g2d.setComposite(java.awt.AlphaComposite.Clear);
        g2d.fillRect(0, 0, w, h);
        g2d.setComposite(java.awt.AlphaComposite.SrcOver);

        // Draw VFOs with antialiasing
        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        drawVFOs(g2d);
        g2d.dispose();

        vfoOverlayDirty = false;
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);

        // Draw the buffered image
        g.drawImage(waterfallImage, 0, 0, null);

        // Draw VFO overlays from cache
        if (vfoManager != null) {
            if (vfoOverlayDirty || vfoOverlayImage == null) {
                redrawVfoOverlay();
            }
            if (vfoOverlayImage != null) {
                g.drawImage(vfoOverlayImage, 0, 0, null);
            }
        }
    }

    /**
     * Draw all VFO overlays on the waterfall.
     */
    private void drawVFOs(Graphics2D g) {
        if (vfoManager == null) return;

        for (VFO vfo : vfoManager.getVFOs()) {
            drawVFO(g, vfo);
        }
    }

    /**
     * Draw a single VFO overlay.
     */
    private void drawVFO(Graphics2D g, VFO vfo) {
        // Calculate pixel positions for VFO edges
        int leftPx = frequencyOffsetToPixel(vfo.getLeftEdge());
        int rightPx = frequencyOffsetToPixel(vfo.getRightEdge());
        int centerPx = frequencyOffsetToPixel(vfo.getFrequencyOffset());

        // Clamp to visible area
        if (rightPx < 0 || leftPx > getWidth()) {
            return; // VFO is outside visible area
        }

        leftPx = Math.max(0, leftPx);
        rightPx = Math.min(getWidth(), rightPx);

        // Get VFO color
        Color baseColor = vfo.getColor();
        Color fillColor = new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), vfo.isSelected() ? 80 : 50);
        Color borderColor = new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), vfo.isSelected() ? 255 : 180);

        // Draw filled region
        g.setColor(fillColor);
        g.fillRect(leftPx, 0, rightPx - leftPx, VFO_OVERLAY_HEIGHT);

        // Draw passband overlay on waterfall (semi-transparent)
        Color waterfallFill = new Color(baseColor.getRed(), baseColor.getGreen(),
                baseColor.getBlue(), 30);
        g.setColor(waterfallFill);
        g.fillRect(leftPx, VFO_OVERLAY_HEIGHT, rightPx - leftPx, getHeight() - VFO_OVERLAY_HEIGHT);

        // Draw border
        g.setColor(borderColor);
        g.setStroke(vfo.isSelected() ? VFO_STROKE_MEDIUM : VFO_STROKE_THIN);
        g.drawRect(leftPx, 0, rightPx - leftPx, VFO_OVERLAY_HEIGHT);

        // Draw center line
        if (centerPx >= 0 && centerPx <= getWidth()) {
            g.setStroke(VFO_STROKE_THIN);
            g.drawLine(centerPx, 0, centerPx, getHeight());
        }

        // Draw edge lines (for dragging)
        g.setStroke(VFO_STROKE_MEDIUM);
        if (leftPx >= 0) {
            g.drawLine(leftPx, 0, leftPx, VFO_OVERLAY_HEIGHT);
        }
        if (rightPx <= getWidth()) {
            g.drawLine(rightPx, 0, rightPx, VFO_OVERLAY_HEIGHT);
        }

        // Draw label
        g.setFont(VFO_FONT);
        String label = vfo.getDemodulatorType().getDisplayName();
        double freqMHz = (centerFrequency + vfo.getFrequencyOffset()) / 1_000_000.0;
        String freqStr = String.format("%.4f MHz", freqMHz);

        int labelX = leftPx + 4;
        int labelY = 14;

        // Background for label
        g.setColor(new Color(0, 0, 0, 150));
        g.fillRect(labelX - 2, labelY - 11, g.getFontMetrics().stringWidth(label) + 4, 14);
        g.fillRect(labelX - 2, labelY + 3, g.getFontMetrics().stringWidth(freqStr) + 4, 14);

        g.setColor(Color.WHITE);
        g.drawString(label, labelX, labelY);
        g.drawString(freqStr, labelX, labelY + 14);
    }
    
    public void updatePalette(int[] colors) {
    	float[][] frac = new float[colors.length][3];
    	for (int i = 0; i < colors.length; i++) {
    		frac[i][0] = (colors[i] & 0xFF);
    		frac[i][1] = ((colors[i] >> 8) & 0xFF);
    		frac[i][2] = ((colors[i] >> 16) & 0xFF);
    	}
    	
    	// System.out.println(" ==== ");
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
            if (i % 10000 == 0) {
            	// System.out.println(i + ": lowerId: " + lowerId + " upperId: " + upperId + " ratio: " + ratio + " / " + r + " / " + g + " / " + b);
            }
    	}
    }

	@Override
	public void componentResized(ComponentEvent e) {
		float[][] newData = Arrays.copyOf(this.fftData, this.getHeight());
		for (int i = this.fftData.length; i < newData.length; i++) { // fill the new empty slots with float buffers
			newData[i] = new float[fftSizes[currentLine]]; // the current line seems like a good starting point for the buffer size
		}

		resizingLock.writeLock().lock();
		try {
			// TODO: We should shuffle the data in the buffers around according to currentLine, else there's initially a moving gap in the waterfall.
			this.waterfallImage = new BufferedImage(this.getWidth(), this.getHeight(), this.waterfallImage.getType());
			this.fftData = newData;
			this.fftSizes = Arrays.copyOf(this.fftSizes, this.getHeight());
			currentLine = Math.min(currentLine, this.fftData.length);
		} finally {
			resizingLock.writeLock().unlock();
		}

		invalidateVfoOverlay();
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
        // Handle VFO dragging
        if (dragVfo != null && SwingUtilities.isLeftMouseButton(e)) {
            int deltaX = e.getX() - dragStartX;
            double deltaFreq = pixelDeltaToFrequency(deltaX);

            if (dragMode == 0) {
                // Dragging center - retune
                dragVfo.setFrequencyOffset(dragStartOffset + deltaFreq);
            } else if (dragMode == -1) {
                // Dragging left edge - adjust bandwidth
                // For symmetric modes, adjust bandwidth by 2x the delta
                // For SSB, adjust differently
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
            repaint();
            return;
        }

		if (!SwingUtilities.isMiddleMouseButton(e))
			return;

        int deltaX = lastX - e.getX();
        lastX = e.getX();

        double newOffset;
        synchronized (waterfallSyncObj) {
            double viewShift = deltaX * (2.0 * this.zoomFactor) / e.getComponent().getWidth();
            newOffset = this.offsetFactor + viewShift;
		}
        // Use incremental pan for smooth dragging (shift pixels + in-paint edges)
        this.setViewOffset(newOffset, true);
	}

	@Override
	public void mouseReleased(MouseEvent e) {
	    lastX = -1;
        dragVfo = null;
        dragMode = 0;
        setCursor(Cursor.getDefaultCursor());
	}

	@Override
	public void mouseMoved(MouseEvent e) {
        // Update cursor based on what's under the mouse
        if (vfoManager != null && e.getY() < VFO_OVERLAY_HEIGHT) {
            double freqOffset = pixelToFrequencyOffset(e.getX());
            double tolerance = pixelDeltaToFrequency(EDGE_TOLERANCE_PX);

            Object[] hit = vfoManager.findVFONearEdge(freqOffset, tolerance);
            if (hit != null) {
                int edge = (int) hit[1];
                if (edge == 0) {
                    setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
                } else {
                    setCursor(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR));
                }
            } else {
                setCursor(Cursor.getDefaultCursor());
            }
        } else {
            setCursor(Cursor.getDefaultCursor());
        }
	}

	@Override
	public void mouseClicked(MouseEvent e) {
        // Double-click to create a new VFO
        if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e) && vfoManager != null) {
            double freqOffset = pixelToFrequencyOffset(e.getX());
            VFO newVfo = vfoManager.createVFO(freqOffset, defaultDemodType);
            if (newVfo != null) {
                vfoManager.setSelectedVFO(newVfo);
                repaint();
            }
        }

        // Single click to select a VFO
        if (e.getClickCount() == 1 && SwingUtilities.isLeftMouseButton(e) && vfoManager != null) {
            if (e.getY() < VFO_OVERLAY_HEIGHT) {
                double freqOffset = pixelToFrequencyOffset(e.getX());
                VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
                if (vfo != null) {
                    vfoManager.setSelectedVFO(vfo);
                    repaint();
                }
            }
        }

        // Right-click to remove a VFO
        if (SwingUtilities.isRightMouseButton(e) && vfoManager != null) {
            if (e.getY() < VFO_OVERLAY_HEIGHT) {
                double freqOffset = pixelToFrequencyOffset(e.getX());
                VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
                if (vfo != null) {
                    vfoManager.removeVFO(vfo);
                    repaint();
                }
            }
        }
	}

	@Override
	public void mousePressed(MouseEvent e) {
		lastX = e.getX();

        // Check if we're starting a VFO drag
        if (SwingUtilities.isLeftMouseButton(e) && vfoManager != null && e.getY() < VFO_OVERLAY_HEIGHT) {
            double freqOffset = pixelToFrequencyOffset(e.getX());
            double tolerance = pixelDeltaToFrequency(EDGE_TOLERANCE_PX);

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
            	// be a bit more aggressive with the zooming if we're using the mouse wheel
            	double newRawZoomLevel = this.rawZoomLevel + zoomDirection * (isWheelDown ? 0.1 : 0.05);
                this.setZoomLevel(newRawZoomLevel, targetPoint);
			}
        } else {
            // pass the event on to the scroll pane
        	var parent = this.getParent();
        	if (parent != null)
        		parent.dispatchEvent(e);
        }
	}

    // ========== Frequency/Pixel Conversion Methods ==========

    /**
     * Convert a pixel X position to a frequency offset from center.
     */
    public double pixelToFrequencyOffset(int pixelX) {
        synchronized (waterfallSyncObj) {
            // Calculate the normalized position (0-1) within the visible view
            double normalizedX = (double) pixelX / getWidth();

            // Calculate the left edge of the view in normalized frequency space (-1 to 1)
            double viewLeft = offsetFactor - zoomFactor;

            // Calculate the frequency position in normalized space
            double normalizedFreq = viewLeft + normalizedX * 2.0 * zoomFactor;

            // Convert to actual frequency offset
            return normalizedFreq * (sampleRate / 2.0);
        }
    }

    /**
     * Convert a frequency offset to a pixel X position.
     */
    public int frequencyOffsetToPixel(double frequencyOffset) {
        synchronized (waterfallSyncObj) {
            // Convert to normalized frequency space (-1 to 1)
            double normalizedFreq = frequencyOffset / (sampleRate / 2.0);

            // Calculate the left edge of the view
            double viewLeft = offsetFactor - zoomFactor;

            // Calculate the normalized position within the view
            double normalizedX = (normalizedFreq - viewLeft) / (2.0 * zoomFactor);

            // Convert to pixel position
            return (int) (normalizedX * getWidth());
        }
    }

    /**
     * Convert a pixel delta to a frequency delta.
     */
    public double pixelDeltaToFrequency(int deltaPixels) {
        synchronized (waterfallSyncObj) {
            double viewWidth = 2.0 * zoomFactor * (sampleRate / 2.0);
            return (deltaPixels / (double) getWidth()) * viewWidth;
        }
    }

    // ========== VFO Manager Methods ==========

    /**
     * Set the VFO manager for this waterfall.
     */
    public void setVFOManager(VFOManager manager) {
        this.vfoManager = manager;
        if (manager != null) {
            // Register for VFO changes to invalidate overlay and trigger repaints
            manager.addListener(new VFOManager.VFOManagerListener() {
                @Override
                public void onVFOAdded(VFO vfo) {
                    invalidateVfoOverlay();
                    repaint();
                }

                @Override
                public void onVFORemoved(VFO vfo) {
                    invalidateVfoOverlay();
                    repaint();
                }

                @Override
                public void onVFOChanged(VFO vfo) {
                    invalidateVfoOverlay();
                    repaint();
                }

                @Override
                public void onVFOSelectionChanged(VFO selectedVfo) {
                    invalidateVfoOverlay();
                    repaint();
                }
            });
        }
        invalidateVfoOverlay();
    }

    /**
     * Get the VFO manager.
     */
    public VFOManager getVFOManager() {
        return vfoManager;
    }

    /**
     * Set the sample rate in Hz.
     */
    public void setSampleRate(double sampleRate) {
        this.sampleRate = sampleRate;
        if (vfoManager != null) {
            vfoManager.setInputSampleRate(sampleRate);
        }
    }

    /**
     * Get the sample rate in Hz.
     */
    public double getSampleRate() {
        return sampleRate;
    }

    /**
     * Set the center frequency in Hz.
     */
    public void setCenterFrequency(double frequency) {
        this.centerFrequency = frequency;
        invalidateVfoOverlay();
        repaint();
    }

    /**
     * Get the center frequency in Hz.
     */
    public double getCenterFrequency() {
        return centerFrequency;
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
     * Get the currently selected VFO.
     */
    public VFO getSelectedVFO() {
        return vfoManager != null ? vfoManager.getSelectedVFO() : null;
    }
}

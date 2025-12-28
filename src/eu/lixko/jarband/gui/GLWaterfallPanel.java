package eu.lixko.jarband.gui;

import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.event.ComponentEvent;
import java.awt.event.ComponentListener;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.awt.event.MouseMotionListener;
import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import javax.swing.JPanel;
import javax.swing.SwingUtilities;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL43;

import static org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE;
import org.lwjgl.opengl.awt.AWTGLCanvas;
import org.lwjgl.opengl.awt.GLData;

import eu.lixko.jarband.FFT;
import eu.lixko.jarband.dsp.DemodulatorType;
import eu.lixko.jarband.dsp.VFO;
import eu.lixko.jarband.dsp.VFOManager;

/**
 * GPU-accelerated waterfall display using OpenGL shaders.
 *
 * All FFT processing (zoom, decimation, max-finding) is performed on the GPU.
 * The color palette is also applied via shader for maximum performance.
 */
@SuppressWarnings("serial")
public class GLWaterfallPanel extends JPanel implements ComponentListener, MouseMotionListener, MouseListener, MouseWheelListener {

    // Maximum FFT size we support (262144 samples)
    private static final int MAX_FFT_SIZE = 262144;

    // Maximum number of waterfall lines (matches typical screen heights)
    private static final int MAX_WATERFALL_HEIGHT = 1200;

    // Palette resolution
    private static final int PALETTE_SIZE = 1024;

    // Mipmap levels: store progressively downsampled max-reduced versions
    // Level 0 = full resolution, Level N = 1/2^N resolution
    // This dramatically reduces GPU memory reads by selecting appropriate level based on zoom
    private static final int NUM_MIP_LEVELS = 9; // 262144 -> 512 bins at lowest level
    private static final int MIN_MIP_SIZE = MAX_FFT_SIZE >> (NUM_MIP_LEVELS - 1); // 512

    // Total storage per line including all mip levels: sum of 2^0 + 2^1 + ... = 2 * MAX_FFT_SIZE
    private static final int TOTAL_LINE_SIZE = MAX_FFT_SIZE * 2;

    // OpenGL resources
    private AWTGLCanvas glCanvas;
    private int shaderProgram;
    private int vao, vbo;
    private int fftSsbo;         // SSBO for FFT data with mipmaps (packed half-floats)
    private int fftSizesSsbo;    // SSBO for FFT sizes per line
    private int mipOffsetsSsbo;  // SSBO for mipmap level offsets
    private int paletteTexture;

    // Uniform locations
    private int uWaterfallMinLoc;
    private int uWaterfallMaxLoc;
    private int uZoomFactorLoc;
    private int uOffsetFactorLoc;
    private int uCurrentLineLoc;
    private int uNumLinesLoc;
    private int uTotalLineSizeLoc;
    private int uWaterfallWidthLoc;
    private int uNumMipLevelsLoc;

    // FFT data storage (CPU side for upload) - using half-floats (fp16) for memory efficiency
    // Each line contains full FFT + all mipmap levels, stored as shorts (packed to uints on GPU)
    private short[] fftDataBuffer;
    private int[] fftSizesBuffer;
    private int[] mipOffsetsBuffer; // Precomputed offsets for each mip level within a line
    private int currentLine = 0;
    private int numLines = 0;
    private int waterfallHeight = 800;
    private int waterfallWidth = 1800;

    // Synchronization
    private Object syncObj = new Object();
    private ReentrantReadWriteLock resizingLock = new ReentrantReadWriteLock();
    private AtomicBoolean needsUpload = new AtomicBoolean(false);
    private AtomicBoolean glInitialized = new AtomicBoolean(false);
    private static final boolean RENDER_CONTINUOUSLY = false;

    // Waterfall parameters
    private float waterfallMin = 0.0f;
    private float waterfallMax = 1.0f;
    protected double offsetFactor = 0.0;
    protected double zoomFactor = 1.0;
    private double rawZoomLevel = 0.0;

    // Mouse handling
    private int lastX = -1;

    // ========== VFO Support (kept but not drawn) ==========
    private VFOManager vfoManager;
    private double sampleRate = 10_000_000.0;
    private double centerFrequency = 100_000_000.0;
    private DemodulatorType defaultDemodType = DemodulatorType.NFM;
    private VFO dragVfo = null;
    private int dragMode = 0;
    private double dragStartOffset = 0;
    private int dragStartBandwidth = 0;
    private int dragStartX = 0;
    private static final int EDGE_TOLERANCE_PX = 8;
    private static final int VFO_OVERLAY_HEIGHT = 60;

    // Palette colors (same as original)
    private int[] paletteColors = new int[] {
        0x000020, 0x000030, 0x000050, 0x000091,
        0x1E90FF, 0xFFFFFF, 0xFFFF00, 0xFE6D16,
        0xFE6D16, 0xFF0000, 0xFF0000, 0xC60000,
        0x9F0000, 0x750000, 0x4A0000
    };

    // Vertex shader source
    private static final String VERTEX_SHADER = """
        #version 430 core
        layout (location = 0) in vec2 aPos;
        layout (location = 1) in vec2 aTexCoord;

        out vec2 TexCoord;

        void main() {
            gl_Position = vec4(aPos, 0.0, 1.0);
            TexCoord = aTexCoord;
        }
        """;

    // Fragment shader source - performs zoom, max-finding, and color mapping
    // Uses SSBO with pre-computed mipmap levels for fast max-finding
    private static final String FRAGMENT_SHADER = """
        #version 430 core

        in vec2 TexCoord;
        out vec4 FragColor;

        // FFT data with mipmaps - packed half-floats (2 per uint)
        layout(std430, binding = 0) readonly buffer FftData {
            uint fftData[];
        };

        // FFT sizes per line
        layout(std430, binding = 1) readonly buffer FftSizes {
            int fftSizes[];
        };

        // Mipmap level offsets within each line's data
        layout(std430, binding = 2) readonly buffer MipOffsets {
            int mipOffsets[];
        };

        // Palette texture
        uniform sampler1D uPalette;

        // Uniforms
        uniform float uWaterfallMin;
        uniform float uWaterfallMax;
        uniform float uZoomFactor;
        uniform float uOffsetFactor;
        uniform int uCurrentLine;
        uniform int uNumLines;
        uniform int uTotalLineSize;
        uniform int uWaterfallWidth;
        uniform int uNumMipLevels;

        // Unpack a half-float from a uint (index 0 = lower 16 bits, index 1 = upper 16 bits)
        float unpackHalf(uint packedVal, int idx) {
            uint bits = (idx == 0) ? (packedVal & 0xFFFFu) : (packedVal >> 16);
            return unpackHalf2x16(bits | (bits << 16)).x;
        }

        void main() {
            // Calculate which FFT line this fragment corresponds to
            int lineOffset = int(TexCoord.y * float(uNumLines));
            int lineIdx = (uCurrentLine - 1 - lineOffset + uNumLines * 2) % uNumLines;

            // Get the FFT size for this line
            int fftSize = fftSizes[lineIdx];
            if (fftSize == 0) {
                FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                return;
            }

            // Calculate the range of FFT bins to search for this pixel (in full resolution)
            int drawDataSize = int(float(fftSize) * uZoomFactor);
            int drawDataStart = int((float(fftSize) / 2.0) * (uOffsetFactor + 1.0) - float(drawDataSize) / 2.0);

            // Calculate how many full-resolution bins map to this pixel
            float binsPerPixel = float(drawDataSize) / float(uWaterfallWidth);

            // Select appropriate mip level: we want binsPerPixel / 2^mipLevel <= 4
            // mipLevel = max(0, floor(log2(binsPerPixel / 4)))
            int mipLevel = 0;
            if (binsPerPixel > 4.0) {
                mipLevel = int(log2(binsPerPixel / 4.0));
            }
            mipLevel = clamp(mipLevel, 0, uNumMipLevels - 1);

            // Calculate the scaling factor for this mip level
            int mipScale = 1 << mipLevel;
            int mipFftSize = fftSize >> mipLevel;

            // Map pixel position to mip-level bin range
            float mipFactor = float(drawDataSize >> mipLevel) / float(uWaterfallWidth);
            float mipId = float(drawDataStart >> mipLevel) + TexCoord.x * float(drawDataSize >> mipLevel);
            int searchStart = int(mipId);
            int searchEnd = searchStart + max(1, int(ceil(mipFactor)));

            // Clamp to valid range for this mip level
            searchStart = clamp(searchStart, 0, mipFftSize - 1);
            searchEnd = clamp(searchEnd, searchStart + 1, mipFftSize);

            // Calculate base index: line offset + mip level offset
            int lineBase = lineIdx * (uTotalLineSize / 2); // /2 because we pack 2 shorts per uint
            int mipOffset = mipOffsets[mipLevel] / 2; // /2 for same reason
            int baseIdx = lineBase + mipOffset;

            float maxVal = -1e30;

            // Read from the mip level (now at most ~4-8 iterations per pixel)
            for (int i = searchStart; i < searchEnd; i++) {
                int idx = baseIdx + (i >> 1);
                float val = unpackHalf(fftData[idx], i & 1);
                maxVal = max(maxVal, val);
            }

            // Normalize and lookup color
            float dataRange = uWaterfallMax - uWaterfallMin;
            float normalized = clamp((maxVal - uWaterfallMin) / dataRange, 0.0, 1.0);
            FragColor = vec4(texture(uPalette, normalized).rgb, 1.0);
        }
        """;

    public GLWaterfallPanel(int width, int height) {
        this.waterfallWidth = width;
        this.waterfallHeight = height;
        this.numLines = height;

        setLayout(new BorderLayout());
        setPreferredSize(new Dimension(width, height));
        addComponentListener(this);

        // Allocate CPU-side buffers (using short for half-float storage)
        // TOTAL_LINE_SIZE includes all mip levels (2x original size)
        fftDataBuffer = new short[MAX_WATERFALL_HEIGHT * TOTAL_LINE_SIZE];
        fftSizesBuffer = new int[MAX_WATERFALL_HEIGHT];

        // Precompute mip level offsets within a line's data
        // Layout: [level0: size N] [level1: size N/2] [level2: size N/4] ...
        mipOffsetsBuffer = new int[NUM_MIP_LEVELS];
        int offset = 0;
        for (int level = 0; level < NUM_MIP_LEVELS; level++) {
            mipOffsetsBuffer[level] = offset;
            offset += MAX_FFT_SIZE >> level;
        }
    }
    
    public void start() {
    	if (glCanvas != null)
    		return;
    	
        // Create OpenGL canvas
        GLData glData = new GLData();
        glData.majorVersion = 4;
        glData.minorVersion = 3;
        glData.profile = GLData.Profile.CORE;
        glData.swapInterval = 0; // No vsync for maximum update rate
        
        glCanvas = new AWTGLCanvas(glData) {
            @Override
            public void initGL() {
                GL.createCapabilities();
                initializeGL();
            }

            @Override
            public void paintGL() {
                renderWaterfall();
                swapBuffers();
            }
        };

        add(glCanvas, BorderLayout.CENTER);
        glCanvas.addMouseWheelListener(this);
        glCanvas.addMouseMotionListener(this);
        glCanvas.addMouseListener(this);
        this.getParent().validate();
        
        if (!RENDER_CONTINUOUSLY)
        	return;
        
        Runnable renderLoop = new Runnable() {
        	
            long lastMs = System.currentTimeMillis();
            long frames = 0;
            
			@Override
            public void run() {
				if (!glCanvas.isValid()) {
                    GL.setCapabilities(null);
                    return;
                }
				
                frames++;
                if (System.currentTimeMillis() - lastMs >= 1000) {
                    System.out.println("fps: " + frames);
                    frames = 0;
                    lastMs = System.currentTimeMillis();
                }
				
                glCanvas.render();

				SwingUtilities.invokeLater(this);
			}
		};
		SwingUtilities.invokeLater(renderLoop);
    }
    
    private void doRender() {
        this.doRender(false);
    }
    
    private void doRender(boolean bench) {
    	if (RENDER_CONTINUOUSLY)
        	return;
    	
        Runnable renderLoop = new Runnable() {
			@Override
            public void run() {
				if (glCanvas == null)
					return;
				
				if (!glCanvas.isValid()) {
                    GL.setCapabilities(null);
                    return;
                }
				
				if (bench) {
					long t1 = System.nanoTime();
	                glCanvas.render();
	                long t2 = System.nanoTime() - t1;
	                System.out.println("Rendered in: " + (t2 / 1_000_000d) + " ms");
				} else {
	                glCanvas.render();
				}

			}
		};
		
		SwingUtilities.invokeLater(renderLoop);
    }

    private void initializeGL() {
        // Create shader program
        shaderProgram = createShaderProgram(VERTEX_SHADER, FRAGMENT_SHADER);

        // Get uniform locations
        uWaterfallMinLoc = GL20.glGetUniformLocation(shaderProgram, "uWaterfallMin");
        uWaterfallMaxLoc = GL20.glGetUniformLocation(shaderProgram, "uWaterfallMax");
        uZoomFactorLoc = GL20.glGetUniformLocation(shaderProgram, "uZoomFactor");
        uOffsetFactorLoc = GL20.glGetUniformLocation(shaderProgram, "uOffsetFactor");
        uCurrentLineLoc = GL20.glGetUniformLocation(shaderProgram, "uCurrentLine");
        uNumLinesLoc = GL20.glGetUniformLocation(shaderProgram, "uNumLines");
        uTotalLineSizeLoc = GL20.glGetUniformLocation(shaderProgram, "uTotalLineSize");
        uWaterfallWidthLoc = GL20.glGetUniformLocation(shaderProgram, "uWaterfallWidth");
        uNumMipLevelsLoc = GL20.glGetUniformLocation(shaderProgram, "uNumMipLevels");

        // Create fullscreen quad VAO/VBO
        float[] quadVertices = {
            // positions   // texture coords
            -1.0f,  1.0f,  0.0f, 0.0f,  // top-left
            -1.0f, -1.0f,  0.0f, 1.0f,  // bottom-left
             1.0f, -1.0f,  1.0f, 1.0f,  // bottom-right

            -1.0f,  1.0f,  0.0f, 0.0f,  // top-left
             1.0f, -1.0f,  1.0f, 1.0f,  // bottom-right
             1.0f,  1.0f,  1.0f, 0.0f   // top-right
        };

        vao = GL30.glGenVertexArrays();
        vbo = GL15.glGenBuffers();

        GL30.glBindVertexArray(vao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);

        FloatBuffer vertexBuffer = ByteBuffer.allocateDirect(quadVertices.length * Float.BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(quadVertices)
            .flip();
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, vertexBuffer, GL15.GL_STATIC_DRAW);

        // Position attribute
        GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 4 * Float.BYTES, 0);
        GL20.glEnableVertexAttribArray(0);

        // Texture coord attribute
        GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 4 * Float.BYTES, 2 * Float.BYTES);
        GL20.glEnableVertexAttribArray(1);

        GL30.glBindVertexArray(0);

        // Create FFT data SSBO (includes all mipmap levels, packed as shorts -> uints on GPU)
        fftSsbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, fftSsbo);
        GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER,
            (long) MAX_WATERFALL_HEIGHT * TOTAL_LINE_SIZE * Short.BYTES, GL15.GL_DYNAMIC_DRAW);
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, fftSsbo);

        // Create FFT sizes SSBO
        fftSizesSsbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, fftSizesSsbo);
        GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER,
            (long) MAX_WATERFALL_HEIGHT * Integer.BYTES, GL15.GL_DYNAMIC_DRAW);
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, fftSizesSsbo);

        // Create mip offsets SSBO (static data)
        mipOffsetsSsbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, mipOffsetsSsbo);
        IntBuffer mipOffsetsBuf = ByteBuffer.allocateDirect(NUM_MIP_LEVELS * Integer.BYTES)
            .order(ByteOrder.nativeOrder())
            .asIntBuffer();
        for (int i = 0; i < NUM_MIP_LEVELS; i++) {
            mipOffsetsBuf.put(mipOffsetsBuffer[i]);
        }
        mipOffsetsBuf.flip();
        GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER, mipOffsetsBuf, GL15.GL_STATIC_DRAW);
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, mipOffsetsSsbo);

        // Create palette texture
        createPaletteTexture();

        glInitialized.set(true);
    }

    private void createPaletteTexture() {
        paletteTexture = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_1D, paletteTexture);

        // Generate interpolated palette
        float[] paletteData = new float[PALETTE_SIZE * 3];
        float[][] frac = new float[paletteColors.length][3];

        for (int i = 0; i < paletteColors.length; i++) {
            frac[i][0] = ((paletteColors[i] >> 16) & 0xFF) / 255.0f;  // R
            frac[i][1] = ((paletteColors[i] >> 8) & 0xFF) / 255.0f;   // G
            frac[i][2] = (paletteColors[i] & 0xFF) / 255.0f;          // B
        }

        for (int i = 0; i < PALETTE_SIZE; i++) {
            int lowerId = (int) Math.floor(((float) i / PALETTE_SIZE) * paletteColors.length);
            int upperId = (int) Math.ceil(((float) i / PALETTE_SIZE) * paletteColors.length);
            lowerId = Math.clamp(lowerId, 0, paletteColors.length - 1);
            upperId = Math.clamp(upperId, 0, paletteColors.length - 1);
            float ratio = (((float) i / PALETTE_SIZE) * paletteColors.length) - lowerId;

            paletteData[i * 3 + 0] = frac[lowerId][0] * (1.0f - ratio) + frac[upperId][0] * ratio;
            paletteData[i * 3 + 1] = frac[lowerId][1] * (1.0f - ratio) + frac[upperId][1] * ratio;
            paletteData[i * 3 + 2] = frac[lowerId][2] * (1.0f - ratio) + frac[upperId][2] * ratio;
        }

        FloatBuffer paletteBuf = ByteBuffer.allocateDirect(paletteData.length * Float.BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(paletteData)
            .flip();

        GL11.glTexImage1D(GL11.GL_TEXTURE_1D, 0, GL30.GL_RGB32F, PALETTE_SIZE, 0,
            GL11.GL_RGB, GL11.GL_FLOAT, paletteBuf);
        GL11.glTexParameteri(GL11.GL_TEXTURE_1D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_1D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_1D, GL11.GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    }

    private int createShaderProgram(String vertexSource, String fragmentSource) {
        int vertexShader = GL20.glCreateShader(GL20.GL_VERTEX_SHADER);
        GL20.glShaderSource(vertexShader, vertexSource);
        GL20.glCompileShader(vertexShader);
        checkShaderError(vertexShader, "VERTEX");

        int fragmentShader = GL20.glCreateShader(GL20.GL_FRAGMENT_SHADER);
        GL20.glShaderSource(fragmentShader, fragmentSource);
        GL20.glCompileShader(fragmentShader);
        checkShaderError(fragmentShader, "FRAGMENT");

        int program = GL20.glCreateProgram();
        GL20.glAttachShader(program, vertexShader);
        GL20.glAttachShader(program, fragmentShader);
        GL20.glLinkProgram(program);
        checkProgramError(program);

        GL20.glDeleteShader(vertexShader);
        GL20.glDeleteShader(fragmentShader);

        return program;
    }

    private void checkShaderError(int shader, String type) {
        int success = GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS);
        if (success == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(shader);
            System.err.println(type + " shader compilation failed: " + log);
            throw new RuntimeException(type + " shader compilation failed: " + log);
        }
    }

    private void checkProgramError(int program) {
        int success = GL20.glGetProgrami(program, GL20.GL_LINK_STATUS);
        if (success == GL11.GL_FALSE) {
            String log = GL20.glGetProgramInfoLog(program);
            System.err.println("Shader program linking failed: " + log);
            throw new RuntimeException("Shader program linking failed: " + log);
        }
    }

    private void renderWaterfall() {
        if (!glInitialized.get()) return;

        int w = glCanvas.getWidth();
        int h = glCanvas.getHeight();
        if (w <= 0 || h <= 0) return;

        GL11.glViewport(0, 0, w, h);
        GL11.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);

        // Upload FFT data if needed
        if (needsUpload.compareAndSet(true, false)) {
            uploadFftData();
        }

        // Use shader program
        GL20.glUseProgram(shaderProgram);

        // Set uniforms
        synchronized (syncObj) {
            GL20.glUniform1f(uWaterfallMinLoc, waterfallMin);
            GL20.glUniform1f(uWaterfallMaxLoc, waterfallMax);
            GL20.glUniform1f(uZoomFactorLoc, (float) zoomFactor);
            GL20.glUniform1f(uOffsetFactorLoc, (float) offsetFactor);
            GL20.glUniform1i(uCurrentLineLoc, currentLine);
            GL20.glUniform1i(uNumLinesLoc, numLines);
            GL20.glUniform1i(uTotalLineSizeLoc, TOTAL_LINE_SIZE);
            GL20.glUniform1i(uWaterfallWidthLoc, w);
            GL20.glUniform1i(uNumMipLevelsLoc, NUM_MIP_LEVELS);
        }

        // Bind palette texture to unit 0
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_1D, paletteTexture);
        GL20.glUniform1i(GL20.glGetUniformLocation(shaderProgram, "uPalette"), 0);

        // Draw fullscreen quad
        GL30.glBindVertexArray(vao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 6);
        GL30.glBindVertexArray(0);

        GL20.glUseProgram(0);
    }

    private void uploadFftData() {
        resizingLock.readLock().lock();
        try {
            // Upload the FFT line that was just added (including all mip levels)
            int lineToUpload = (currentLine - 1 + numLines) % numLines;
            int fftSize = fftSizesBuffer[lineToUpload];

            if (fftSize > 0) {
                // Calculate total data size for this line (all mip levels)
                int totalDataSize = 0;
                for (int level = 0; level < NUM_MIP_LEVELS; level++) {
                    int mipSize = fftSize >> level;
                    if (mipSize < 1) break;
                    totalDataSize += mipSize;
                }

                // Upload this line's FFT data + all mip levels to SSBO
                long offset = (long) lineToUpload * TOTAL_LINE_SIZE * Short.BYTES;
                ShortBuffer lineData = ByteBuffer.allocateDirect(totalDataSize * Short.BYTES)
                    .order(ByteOrder.nativeOrder())
                    .asShortBuffer();

                int baseIdx = lineToUpload * TOTAL_LINE_SIZE;
                for (int i = 0; i < totalDataSize; i++) {
                    lineData.put(fftDataBuffer[baseIdx + i]);
                }
                lineData.flip();

                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, fftSsbo);
                GL15.glBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER, offset, lineData);

                // Upload this line's FFT size
                IntBuffer sizeBuf = ByteBuffer.allocateDirect(Integer.BYTES)
                    .order(ByteOrder.nativeOrder())
                    .asIntBuffer()
                    .put(fftSize)
                    .flip();
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, fftSizesSsbo);
                GL15.glBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER,
                    (long) lineToUpload * Integer.BYTES, sizeBuf);
            }
        } finally {
            resizingLock.readLock().unlock();
        }
    }

    /**
     * Add a new FFT line to the waterfall.
     * FFT data is rearranged (DC in center), converted to half-float, and mipmap levels are generated.
     */
    public void addLine(FFT fftGen) {
        resizingLock.readLock().lock();
        try {
            final int fftSize = (int) fftGen.getSize();
            int lineIdx = currentLine % numLines;
            int baseIdx = lineIdx * TOTAL_LINE_SIZE;

            // Copy FFT data with DC-center rearrangement and convert to half-float
            // Source: [0..fftSize/2) = positive frequencies, [fftSize/2..fftSize) = negative frequencies
            // Destination: [0..fftSize/2) = negative frequencies, [fftSize/2..fftSize) = positive frequencies

            // Copy positive frequencies (source first half) to destination second half
            for (int i = 0; i < fftSize / 2; i++) {
                float val = fftGen.fft_out.getAtIndex(ValueLayout.JAVA_FLOAT, i);
                fftDataBuffer[baseIdx + fftSize / 2 + i] = Float.floatToFloat16(val);
            }

            // Copy negative frequencies (source second half) to destination first half
            for (int i = 0; i < fftSize / 2; i++) {
                float val = fftGen.fft_out.getAtIndex(ValueLayout.JAVA_FLOAT, fftSize / 2 + i);
                fftDataBuffer[baseIdx + i] = Float.floatToFloat16(val);
            }

            // Generate mipmap levels: each level is max of 2 adjacent values from previous level
            int prevLevelOffset = 0;
            int prevLevelSize = fftSize;

            for (int level = 1; level < NUM_MIP_LEVELS; level++) {
                int mipSize = prevLevelSize >> 1;
                if (mipSize < 1) break;

                int mipOffset = mipOffsetsBuffer[level];

                for (int i = 0; i < mipSize; i++) {
                    // Get two adjacent values from previous level
                    short h1 = fftDataBuffer[baseIdx + prevLevelOffset + i * 2];
                    short h2 = fftDataBuffer[baseIdx + prevLevelOffset + i * 2 + 1];

                    // Convert to float, take max, convert back to half
                    float v1 = Float.float16ToFloat(h1);
                    float v2 = Float.float16ToFloat(h2);
                    float maxV = Math.max(v1, v2);

                    fftDataBuffer[baseIdx + mipOffset + i] = Float.floatToFloat16(maxV);
                }

                prevLevelOffset = mipOffset;
                prevLevelSize = mipSize;
            }

            fftSizesBuffer[lineIdx] = fftSize;

            synchronized (syncObj) {
                currentLine = (currentLine + 1) % numLines;
            }

            needsUpload.set(true);

            this.doRender();
        } finally {
            resizingLock.readLock().unlock();
        }
    }

    public void setViewOffset(double offset) {
        synchronized (syncObj) {
            this.offsetFactor = offset;
            if (this.offsetFactor + this.zoomFactor > 1.0) {
                this.offsetFactor = 1.0 - this.zoomFactor;
            }
            if (this.offsetFactor - this.zoomFactor < -1.0) {
                this.offsetFactor = -1.0 + this.zoomFactor;
            }
        }
        this.doRender();
    }

    public double getViewOffset() {
        synchronized (syncObj) {
            return this.offsetFactor;
        }
    }

    public void setZoomLevel(double zoomLevel) {
        this.setZoomLevel(zoomLevel, 0.5);
    }

    public void setZoomLevel(double zoomLevel, double targetPoint) {
        synchronized (syncObj) {
            zoomLevel = Math.clamp(zoomLevel, 0.0, 1.0);

            double left = this.offsetFactor - this.zoomFactor;
            double target = left + 2.0 * this.zoomFactor * targetPoint;

            double newZoom = Math.pow(zoomLevel, 3);
            double newViewOffset = target - 2.0 * newZoom * targetPoint + newZoom;

            this.rawZoomLevel = zoomLevel;
            this.zoomFactor = newZoom;
            this.setViewOffset(newViewOffset);
        }
        this.doRender();
    }

    public double getRawZoomLevel() {
        return this.rawZoomLevel;
    }

    public double getRealZoomFactor() {
        synchronized (syncObj) {
            return this.zoomFactor;
        }
    }

    public void setMinValue(float minValue) {
        this.waterfallMin = Math.min(minValue, this.waterfallMax);
        this.doRender(true);
    }

    public void setMaxValue(float maxValue) {
        this.waterfallMax = Math.max(maxValue, this.waterfallMin);
        this.doRender();
    }

    public float getMinValue() {
        return this.waterfallMin;
    }

    public float getMaxValue() {
        return this.waterfallMax;
    }

    public void updatePalette(int[] colors) {
        this.paletteColors = colors;
        // If GL is initialized, recreate the palette texture
        if (glInitialized.get() && glCanvas != null) {
            // This needs to run on the GL thread
            SwingUtilities.invokeLater(() -> {
                glCanvas.runInContext(() -> {
                    GL11.glDeleteTextures(paletteTexture);
                    createPaletteTexture();
                });
                this.doRender();
            });
        }
    }

    // ========== Component Listener ==========

    @Override
    public void componentResized(ComponentEvent e) {
        resizingLock.writeLock().lock();
        try {
            int newHeight = Math.min(getHeight(), MAX_WATERFALL_HEIGHT);
            if (newHeight > 0 && newHeight != numLines) {
                numLines = newHeight;
                currentLine = currentLine % numLines;
            }
            waterfallWidth = getWidth();
            waterfallHeight = getHeight();
        } finally {
            resizingLock.writeLock().unlock();
        }
        this.doRender();
    }

    @Override
    public void componentMoved(ComponentEvent e) {}

    @Override
    public void componentShown(ComponentEvent e) {}

    @Override
    public void componentHidden(ComponentEvent e) {}

    // ========== Mouse Handling ==========

    @Override
    public void mouseDragged(MouseEvent e) {
        // Handle VFO dragging (kept for later use)
        if (dragVfo != null && SwingUtilities.isLeftMouseButton(e)) {
            int deltaX = e.getX() - dragStartX;
            double deltaFreq = pixelDeltaToFrequency(deltaX);

            if (dragMode == 0) {
                dragVfo.setFrequencyOffset(dragStartOffset + deltaFreq);
            } else if (dragMode == -1) {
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
            this.doRender();
            return;
        }

        if (!SwingUtilities.isMiddleMouseButton(e))
            return;

        int deltaX = lastX - e.getX();
        lastX = e.getX();

        synchronized (syncObj) {
            double viewShift = deltaX * (2.0 * this.zoomFactor) / e.getComponent().getWidth();
            this.setViewOffset(this.offsetFactor + viewShift);
        }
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
        if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e) && vfoManager != null) {
            double freqOffset = pixelToFrequencyOffset(e.getX());
            VFO newVfo = vfoManager.createVFO(freqOffset, defaultDemodType);
            if (newVfo != null) {
                vfoManager.setSelectedVFO(newVfo);
                this.doRender();
            }
        }

        if (e.getClickCount() == 1 && SwingUtilities.isLeftMouseButton(e) && vfoManager != null) {
            if (e.getY() < VFO_OVERLAY_HEIGHT) {
                double freqOffset = pixelToFrequencyOffset(e.getX());
                VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
                if (vfo != null) {
                    vfoManager.setSelectedVFO(vfo);
                    this.doRender();
                }
            }
        }

        if (SwingUtilities.isRightMouseButton(e) && vfoManager != null) {
            if (e.getY() < VFO_OVERLAY_HEIGHT) {
                double freqOffset = pixelToFrequencyOffset(e.getX());
                VFO vfo = vfoManager.findVFOAtFrequency(freqOffset);
                if (vfo != null) {
                    vfoManager.removeVFO(vfo);
                    this.doRender();
                }
            }
        }
    }

    @Override
    public void mousePressed(MouseEvent e) {
        lastX = e.getX();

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
    public void mouseEntered(MouseEvent e) {}

    @Override
    public void mouseExited(MouseEvent e) {}

    @Override
    public void mouseWheelMoved(MouseWheelEvent e) {
        boolean isWheelDown = SwingUtilities.isMiddleMouseButton(e);
        if (e.isControlDown() || isWheelDown) {
            int zoomDirection = e.getWheelRotation() > 0 ? 1 : -1;
            double targetPoint = (double) e.getX() / e.getComponent().getWidth();
            synchronized (syncObj) {
                double newRawZoomLevel = this.rawZoomLevel + zoomDirection * (isWheelDown ? 0.1 : 0.05);
                this.setZoomLevel(newRawZoomLevel, targetPoint);
            }
        } else {
            var parent = this.getParent();
            if (parent != null)
                parent.dispatchEvent(e);
        }
    }

    // ========== Frequency/Pixel Conversion ==========

    public double pixelToFrequencyOffset(int pixelX) {
        synchronized (syncObj) {
            double normalizedX = (double) pixelX / getWidth();
            double viewLeft = offsetFactor - zoomFactor;
            double normalizedFreq = viewLeft + normalizedX * 2.0 * zoomFactor;
            return normalizedFreq * (sampleRate / 2.0);
        }
    }

    public int frequencyOffsetToPixel(double frequencyOffset) {
        synchronized (syncObj) {
            double normalizedFreq = frequencyOffset / (sampleRate / 2.0);
            double viewLeft = offsetFactor - zoomFactor;
            double normalizedX = (normalizedFreq - viewLeft) / (2.0 * zoomFactor);
            return (int) (normalizedX * getWidth());
        }
    }

    public double pixelDeltaToFrequency(int deltaPixels) {
        synchronized (syncObj) {
            double viewWidth = 2.0 * zoomFactor * (sampleRate / 2.0);
            return (deltaPixels / (double) getWidth()) * viewWidth;
        }
    }

    // ========== VFO Manager ==========

    public void setVFOManager(VFOManager manager) {
        this.vfoManager = manager;
        // VFO overlay drawing is disabled for now but VFO interaction still works
    }

    public VFOManager getVFOManager() {
        return vfoManager;
    }

    public void setSampleRate(double sampleRate) {
        this.sampleRate = sampleRate;
        if (vfoManager != null) {
            vfoManager.setInputSampleRate(sampleRate);
        }
    }

    public double getSampleRate() {
        return sampleRate;
    }

    public void setCenterFrequency(double frequency) {
        this.centerFrequency = frequency;
        this.doRender();
    }

    public double getCenterFrequency() {
        return centerFrequency;
    }

    public void setDefaultDemodType(DemodulatorType type) {
        this.defaultDemodType = type;
    }

    public DemodulatorType getDefaultDemodType() {
        return defaultDemodType;
    }

    public VFO getSelectedVFO() {
        return vfoManager != null ? vfoManager.getSelectedVFO() : null;
    }

    /**
     * Clean up OpenGL resources.
     */
    public void dispose() {
        if (glInitialized.get() && glCanvas != null) {
            glCanvas.runInContext(() -> {
                GL20.glDeleteProgram(shaderProgram);
                GL30.glDeleteVertexArrays(vao);
                GL15.glDeleteBuffers(vbo);
                GL15.glDeleteBuffers(fftSsbo);
                GL15.glDeleteBuffers(fftSizesSsbo);
                GL15.glDeleteBuffers(mipOffsetsSsbo);
                GL11.glDeleteTextures(paletteTexture);
            });
        }
    }
}

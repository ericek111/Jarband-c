package eu.lixko.jarband.dsp;

import java.awt.Color;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import eu.lixko.jarband.fft.LiquidDsp;

/**
 * Virtual Frequency Oscillator (VFO) - represents a tunable receiver channel.
 *
 * Each VFO has:
 * - A frequency offset from the SDR center frequency
 * - A filter bandwidth
 * - A demodulator for the selected mode
 * - An NCO for frequency translation to baseband
 *
 * The VFO can be controlled by dragging on the waterfall:
 * - Drag center to retune
 * - Drag edges to change filter width
 *
 * Buffer management:
 * - Uses BufferPool for zero-allocation DSP processing
 * - Pre-allocated output buffer reused across calls
 */
public class VFO implements AutoCloseable {

    /** Counter for generating unique VFO IDs */
    private static final AtomicInteger idCounter = new AtomicInteger(0);

    /** Unique identifier for this VFO */
    private final int id;

    /** Display name for the VFO */
    private String name;

    /** Frequency offset from SDR center in Hz (can be negative) */
    private double frequencyOffset;

    /** Current bandwidth in Hz */
    private int bandwidth;

    /** The demodulator for this VFO */
    private Demodulator demodulator;

    /** Current demodulator type */
    private DemodulatorType demodulatorType;

    /** NCO for frequency translation */
    private MemorySegment nco;

    /** Low-pass filter for channel isolation before demod */
    private MemorySegment channelFilter;

    /** Resampler to reduce sample rate before demodulation (saves CPU) */
    private MemorySegment decimator;

    /** Current input sample rate */
    private double inputSampleRate;

    /** Sample rate after decimation (input to demodulator) */
    private double decimatedSampleRate;

    /** Audio output sample rate */
    private double outputSampleRate;

    /** Memory arena for native allocations */
    private final Arena arena;

    /** Buffer pool for DSP processing */
    private final BufferPool bufferPool;

    /** Float array pool for output audio */
    private final FloatArrayPool outputPool;

    /** Whether this VFO is enabled (processing audio) */
    private boolean enabled = true;

    /** Whether this VFO is selected (for UI highlighting) */
    private boolean selected = false;

    /** Whether this VFO is muted */
    private boolean muted = false;

    /** Audio gain (linear) */
    private float gain = 1.0f;

    /** Display color for waterfall overlay */
    private Color color;

    /** Buffer indices */
    private static final int BUF_TRANSLATED = 0;
    private static final int BUF_FILTERED = 1;
    private static final int BUF_DECIMATED = 2;

    /** Output array index */
    private static final int OUT_AUDIO = 0;

    /** Buffer to hold number of output samples from decimator */
    private MemorySegment numDecimatedSamples;

    /** Decimation ratio */
    private float decimationRatio;

    /** Whether the VFO has been initialized */
    private volatile boolean initialized = false;

    /** Lock for thread-safe access to DSP objects */
    private final ReentrantLock processLock = new ReentrantLock();

    /** Listener for VFO changes */
    private VFOChangeListener changeListener;

    /** Predefined colors for VFOs */
    private static final Color[] VFO_COLORS = {
        new Color(255, 100, 100, 180),  // Red
        new Color(100, 255, 100, 180),  // Green
        new Color(100, 100, 255, 180),  // Blue
        new Color(255, 255, 100, 180),  // Yellow
        new Color(255, 100, 255, 180),  // Magenta
        new Color(100, 255, 255, 180),  // Cyan
        new Color(255, 180, 100, 180),  // Orange
        new Color(180, 100, 255, 180),  // Purple
    };

    /**
     * Create a new VFO.
     *
     * @param frequencyOffset offset from center frequency in Hz
     * @param demodulatorType the type of demodulator to use
     * @param inputSampleRate the input sample rate from the SDR
     * @param outputSampleRate the audio output sample rate
     */
    public VFO(double frequencyOffset, DemodulatorType demodulatorType,
               double inputSampleRate, double outputSampleRate) {
        this.id = idCounter.getAndIncrement();
        this.name = "VFO " + id;
        this.frequencyOffset = frequencyOffset;
        this.demodulatorType = demodulatorType;
        this.bandwidth = demodulatorType.getDefaultBandwidth();
        this.inputSampleRate = inputSampleRate;
        this.outputSampleRate = outputSampleRate;
        this.arena = Arena.ofShared();
        this.bufferPool = new BufferPool(arena, 8);
        this.outputPool = new FloatArrayPool(4);
        this.color = VFO_COLORS[id % VFO_COLORS.length];
    }

    /**
     * Initialize the VFO processing chain.
     * Thread-safe: acquires lock to prevent concurrent access during reinitialization.
     */
    public void initialize() {
        processLock.lock();
        try {
            initializeInternal();
        } finally {
            processLock.unlock();
        }
    }

    /**
     * Internal initialization - must be called with lock held.
     */
    private void initializeInternal() {
        cleanup();

        // Calculate decimation to reduce CPU load
        // Target decimated rate should be at least 2x the bandwidth
        double minDecimatedRate = bandwidth * 2.5;
        decimationRatio = (float) Math.max(1.0, inputSampleRate / minDecimatedRate);

        // Limit decimation to reasonable values
        decimationRatio = Math.min(decimationRatio, 100.0f);
        decimatedSampleRate = inputSampleRate / decimationRatio;

        // Ensure decimated rate is at least 2x bandwidth
        if (decimatedSampleRate < bandwidth * 2) {
            decimationRatio = (float) (inputSampleRate / (bandwidth * 2.5));
            decimatedSampleRate = inputSampleRate / decimationRatio;
        }

        // Create NCO for frequency translation
        nco = LiquidDsp.nco_crcf_create(0);
        float ncoFreq = (float) (2.0 * Math.PI * frequencyOffset / inputSampleRate);
        LiquidDsp.nco_crcf_set_frequency(nco, ncoFreq);

        // Create channel filter (low-pass before decimation)
        float filterCutoff = (float) ((bandwidth / 2.0) / inputSampleRate);
        filterCutoff = Math.min(filterCutoff, 0.45f);
        channelFilter = LiquidDsp.firfilt_crcf_create_kaiser(65, filterCutoff, 60.0f, 0.0f);

        // Create decimator
        if (decimationRatio > 1.0f) {
            decimator = LiquidDsp.msresamp_crcf_create(1.0f / decimationRatio, 60.0f);
            numDecimatedSamples = arena.allocate(ValueLayout.JAVA_INT);
        }

        // Create demodulator
        demodulator = Demodulator.create(demodulatorType, decimatedSampleRate, outputSampleRate);
        demodulator.setBandwidth(bandwidth);
        demodulator.initialize();
        cachedIsStereo = demodulator.isStereo();

        initialized = true;
    }

    /**
     * Process IQ samples through this VFO.
     * Thread-safe: uses lock to prevent concurrent access during reinitialization.
     *
     * @param iqSamples input IQ samples (interleaved I, Q floats)
     * @param numSamples number of complex samples
     * @return demodulated audio samples, or null if muted/disabled
     */
    public float[] process(MemorySegment iqSamples, int numSamples) {
        if (!enabled || muted) {
            return null;
        }

        processLock.lock();
        try {
            // Check again after acquiring lock (state may have changed)
            if (!enabled || muted) {
                return null;
            }

            if (!initialized) {
                initializeInternal();
            }

            // Get buffers from pool (no allocation if already large enough)
            MemorySegment translatedBuffer = bufferPool.getComplexBuffer(BUF_TRANSLATED, numSamples);
            MemorySegment filteredBuffer = bufferPool.getComplexBuffer(BUF_FILTERED, numSamples);

            // Step 1: Frequency translation (mix down to baseband)
            LiquidDsp.nco_crcf_mix_block_down(nco, iqSamples, translatedBuffer, numSamples);

            // Step 2: Channel filter
            LiquidDsp.firfilt_crcf_execute_block(channelFilter, translatedBuffer, numSamples, filteredBuffer);

            // Step 3: Decimation (if applicable)
            MemorySegment demodInput;
            int demodInputSamples;

            if (decimator != null) {
                int maxDecimatedSize = (int) (numSamples / decimationRatio) + 64;
                MemorySegment decimatedBuffer = bufferPool.getComplexBuffer(BUF_DECIMATED, maxDecimatedSize);

                LiquidDsp.msresamp_crcf_execute(decimator, filteredBuffer, numSamples,
                        decimatedBuffer, numDecimatedSamples);
                demodInputSamples = numDecimatedSamples.get(ValueLayout.JAVA_INT, 0);
                demodInput = decimatedBuffer;
            } else {
                demodInput = filteredBuffer;
                demodInputSamples = numSamples;
            }

            // Step 4: Demodulate
            float[] audio = demodulator.demodulate(demodInput, demodInputSamples);

            // Step 5: Apply VFO gain
            if (gain != 1.0f && audio != null) {
                for (int i = 0; i < audio.length; i++) {
                    audio[i] *= gain;
                }
            }

            // Cache stereo flag while we hold the lock
            cachedIsStereo = demodulator.isStereo();

            return audio;
        } finally {
            processLock.unlock();
        }
    }

    /**
     * Process IQ samples and write directly to an output buffer.
     * This is the zero-allocation version for hot paths.
     *
     * @param iqSamples input IQ samples
     * @param numSamples number of complex samples
     * @param output pre-allocated output buffer
     * @return number of audio samples written, or -1 if muted/disabled
     */
    public int processInto(MemorySegment iqSamples, int numSamples, float[] output) {
        if (!enabled || muted) {
            return -1;
        }

        processLock.lock();
        try {
            if (!enabled || muted) {
                return -1;
            }

            if (!initialized) {
                initializeInternal();
            }

            // Get buffers from pool
            MemorySegment translatedBuffer = bufferPool.getComplexBuffer(BUF_TRANSLATED, numSamples);
            MemorySegment filteredBuffer = bufferPool.getComplexBuffer(BUF_FILTERED, numSamples);

            // Step 1: Frequency translation
            LiquidDsp.nco_crcf_mix_block_down(nco, iqSamples, translatedBuffer, numSamples);

            // Step 2: Channel filter
            LiquidDsp.firfilt_crcf_execute_block(channelFilter, translatedBuffer, numSamples, filteredBuffer);

            // Step 3: Decimation
            MemorySegment demodInput;
            int demodInputSamples;

            if (decimator != null) {
                int maxDecimatedSize = (int) (numSamples / decimationRatio) + 64;
                MemorySegment decimatedBuffer = bufferPool.getComplexBuffer(BUF_DECIMATED, maxDecimatedSize);

                LiquidDsp.msresamp_crcf_execute(decimator, filteredBuffer, numSamples,
                        decimatedBuffer, numDecimatedSamples);
                demodInputSamples = numDecimatedSamples.get(ValueLayout.JAVA_INT, 0);
                demodInput = decimatedBuffer;
            } else {
                demodInput = filteredBuffer;
                demodInputSamples = numSamples;
            }

            // Step 4: Demodulate into output buffer
            int audioSamples = demodulator.demodulateInto(demodInput, demodInputSamples, output);

            // Step 5: Apply VFO gain
            if (gain != 1.0f && audioSamples > 0) {
                for (int i = 0; i < audioSamples; i++) {
                    output[i] *= gain;
                }
            }

            // Cache stereo flag
            cachedIsStereo = demodulator.isStereo();

            return audioSamples;
        } finally {
            processLock.unlock();
        }
    }

    /** Cached stereo flag, updated during process() while holding lock */
    private volatile boolean cachedIsStereo = false;

    // ========== Getters and Setters ==========

    public int getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
        notifyChange();
    }

    public double getFrequencyOffset() {
        return frequencyOffset;
    }

    /**
     * Set the frequency offset from center.
     */
    public void setFrequencyOffset(double offset) {
        if (this.frequencyOffset != offset) {
            this.frequencyOffset = offset;

            // Update NCO frequency
            if (nco != null) {
                float ncoFreq = (float) (2.0 * Math.PI * offset / inputSampleRate);
                LiquidDsp.nco_crcf_set_frequency(nco, ncoFreq);
            }

            notifyChange();
        }
    }

    public int getBandwidth() {
        return bandwidth;
    }

    /**
     * Set the filter bandwidth.
     * Thread-safe: acquires lock before modifying state.
     */
    public void setBandwidth(int bandwidth) {
        int clampedBw = Math.clamp(bandwidth,
                demodulatorType.getMinBandwidth(),
                demodulatorType.getMaxBandwidth());

        if (this.bandwidth != clampedBw) {
            processLock.lock();
            try {
                this.bandwidth = clampedBw;

                // Reinitialize to apply new bandwidth
                if (initialized) {
                    initializeInternal();
                }
            } finally {
                processLock.unlock();
            }

            notifyChange();
        }
    }

    public DemodulatorType getDemodulatorType() {
        return demodulatorType;
    }

    /**
     * Change the demodulator type.
     * Thread-safe: acquires lock before modifying state.
     */
    public void setDemodulatorType(DemodulatorType type) {
        if (this.demodulatorType != type) {
            processLock.lock();
            try {
                this.demodulatorType = type;
                this.bandwidth = type.getDefaultBandwidth();

                if (initialized) {
                    initializeInternal();
                }
            } finally {
                processLock.unlock();
            }

            notifyChange();
        }
    }

    public Demodulator getDemodulator() {
        return demodulator;
    }

    /**
     * Returns true if this VFO outputs stereo audio.
     * This uses a cached value updated during process() for thread-safety.
     */
    public boolean isStereoOutput() {
        return cachedIsStereo;
    }

    /**
     * Get the expected number of output samples for a given input size.
     */
    public int getExpectedOutputSamples(int inputSamples) {
        if (demodulator == null) return 0;
        int decimatedSamples = decimator != null
            ? (int) (inputSamples / decimationRatio) + 64
            : inputSamples;
        return demodulator.getExpectedOutputSamples(decimatedSamples);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        if (this.enabled != enabled) {
            this.enabled = enabled;
            notifyChange();
        }
    }

    public boolean isSelected() {
        return selected;
    }

    public void setSelected(boolean selected) {
        if (this.selected != selected) {
            this.selected = selected;
            notifyChange();
        }
    }

    public boolean isMuted() {
        return muted;
    }

    public void setMuted(boolean muted) {
        if (this.muted != muted) {
            this.muted = muted;
            notifyChange();
        }
    }

    public float getGain() {
        return gain;
    }

    public void setGain(float gain) {
        this.gain = Math.max(0.0f, gain);
    }

    public Color getColor() {
        return color;
    }

    public void setColor(Color color) {
        this.color = color;
        notifyChange();
    }

    public double getInputSampleRate() {
        return inputSampleRate;
    }

    /**
     * Set the input sample rate.
     * Thread-safe: acquires lock before modifying state.
     */
    public void setInputSampleRate(double sampleRate) {
        if (this.inputSampleRate != sampleRate) {
            processLock.lock();
            try {
                this.inputSampleRate = sampleRate;
                if (initialized) {
                    initializeInternal();
                }
            } finally {
                processLock.unlock();
            }
        }
    }

    public double getOutputSampleRate() {
        return outputSampleRate;
    }

    /**
     * Get the left edge frequency offset.
     */
    public double getLeftEdge() {
        if (demodulatorType.isSSB()) {
            // For SSB, bandwidth is one-sided
            if (demodulatorType == DemodulatorType.USB) {
                return frequencyOffset;
            } else {
                return frequencyOffset - bandwidth;
            }
        }
        return frequencyOffset - bandwidth / 2.0;
    }

    /**
     * Get the right edge frequency offset.
     */
    public double getRightEdge() {
        if (demodulatorType.isSSB()) {
            if (demodulatorType == DemodulatorType.USB) {
                return frequencyOffset + bandwidth;
            } else {
                return frequencyOffset;
            }
        }
        return frequencyOffset + bandwidth / 2.0;
    }

    /**
     * Check if a frequency offset is within this VFO's passband.
     */
    public boolean containsFrequency(double freqOffset) {
        return freqOffset >= getLeftEdge() && freqOffset <= getRightEdge();
    }

    /**
     * Check if a frequency offset is near the left edge (for dragging).
     */
    public boolean isNearLeftEdge(double freqOffset, double tolerance) {
        return Math.abs(freqOffset - getLeftEdge()) < tolerance;
    }

    /**
     * Check if a frequency offset is near the right edge (for dragging).
     */
    public boolean isNearRightEdge(double freqOffset, double tolerance) {
        return Math.abs(freqOffset - getRightEdge()) < tolerance;
    }

    /**
     * Check if a frequency offset is near the center (for dragging).
     */
    public boolean isNearCenter(double freqOffset, double tolerance) {
        return Math.abs(freqOffset - frequencyOffset) < tolerance;
    }

    // ========== Listener ==========

    public void setChangeListener(VFOChangeListener listener) {
        this.changeListener = listener;
    }

    private void notifyChange() {
        if (changeListener != null) {
            changeListener.onVFOChanged(this);
        }
    }

    /**
     * Listener interface for VFO changes.
     */
    public interface VFOChangeListener {
        void onVFOChanged(VFO vfo);
    }

    // ========== Cleanup ==========

    private void cleanup() {
        if (nco != null) {
            LiquidDsp.nco_crcf_destroy(nco);
            nco = null;
        }
        if (channelFilter != null) {
            LiquidDsp.firfilt_crcf_destroy(channelFilter);
            channelFilter = null;
        }
        if (decimator != null) {
            LiquidDsp.msresamp_crcf_destroy(decimator);
            decimator = null;
        }
        if (demodulator != null) {
            demodulator.close();
            demodulator = null;
        }
        initialized = false;
    }

    @Override
    public void close() {
        processLock.lock();
        try {
            cleanup();
            arena.close();
        } finally {
            processLock.unlock();
        }
    }

    @Override
    public String toString() {
        return String.format("VFO[%d] %s: %.3f kHz, %s, BW=%d Hz",
                id, name, frequencyOffset / 1000.0, demodulatorType.getDisplayName(), bandwidth);
    }
}

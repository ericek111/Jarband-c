package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages multiple VFOs (Virtual Frequency Oscillators).
 *
 * Responsibilities:
 * - Create, add, remove VFOs
 * - Track the selected VFO
 * - Process audio from all active VFOs
 * - Mix audio from multiple VFOs
 * - Notify listeners of VFO changes
 *
 * Buffer management:
 * - Uses pre-allocated mixing buffer to avoid allocations in hot path
 * - Reuses VFO output buffers when possible
 */
public class VFOManager implements VFO.VFOChangeListener, AutoCloseable {

    /** List of all VFOs */
    private final List<VFO> vfos = new CopyOnWriteArrayList<>();

    /** Currently selected VFO (for UI interaction) */
    private VFO selectedVfo = null;

    /** Input sample rate from SDR */
    private double inputSampleRate;

    /** Audio output sample rate */
    private double outputSampleRate;

    /** Master gain for mixed audio */
    private float masterGain = 1.0f;

    /** Listeners for VFO manager events */
    private final List<VFOManagerListener> listeners = new CopyOnWriteArrayList<>();

    /** Maximum number of VFOs allowed */
    private static final int MAX_VFOS = 16;

    /** Pre-allocated mixing buffer for stereo output */
    private float[] mixingBuffer;
    private int mixingBufferCapacity;

    /** Pre-allocated per-VFO audio buffers */
    private final float[][] vfoAudioBuffers = new float[MAX_VFOS][];
    private final int[] vfoAudioLengths = new int[MAX_VFOS];
    private final boolean[] vfoStereoFlags = new boolean[MAX_VFOS];

    /**
     * Create a VFO manager.
     *
     * @param inputSampleRate sample rate from SDR
     * @param outputSampleRate audio output sample rate
     */
    public VFOManager(double inputSampleRate, double outputSampleRate) {
        this.inputSampleRate = inputSampleRate;
        this.outputSampleRate = outputSampleRate;
        // Initial mixing buffer size (will grow as needed)
        this.mixingBufferCapacity = 8192;
        this.mixingBuffer = new float[mixingBufferCapacity];
    }

    /**
     * Create a new VFO at the specified frequency offset.
     *
     * @param frequencyOffset offset from center frequency in Hz
     * @param type demodulator type
     * @return the created VFO, or null if max VFOs reached
     */
    public VFO createVFO(double frequencyOffset, DemodulatorType type) {
        if (vfos.size() >= MAX_VFOS) {
            return null;
        }

        VFO vfo = new VFO(frequencyOffset, type, inputSampleRate, outputSampleRate);
        vfo.setChangeListener(this);
        vfo.initialize();

        vfos.add(vfo);

        // Auto-select if this is the only VFO
        if (vfos.size() == 1) {
            setSelectedVFO(vfo);
        }

        notifyVFOAdded(vfo);
        return vfo;
    }

    /**
     * Remove a VFO.
     */
    public void removeVFO(VFO vfo) {
        if (vfos.remove(vfo)) {
            // Update selection if needed
            if (selectedVfo == vfo) {
                selectedVfo = vfos.isEmpty() ? null : vfos.get(0);
                if (selectedVfo != null) {
                    selectedVfo.setSelected(true);
                }
            }

            notifyVFORemoved(vfo);
            vfo.close();
        }
    }

    /**
     * Remove VFO by ID.
     */
    public void removeVFO(int vfoId) {
        VFO vfo = getVFO(vfoId);
        if (vfo != null) {
            removeVFO(vfo);
        }
    }

    /**
     * Get a VFO by ID.
     */
    public VFO getVFO(int vfoId) {
        for (VFO vfo : vfos) {
            if (vfo.getId() == vfoId) {
                return vfo;
            }
        }
        return null;
    }

    /**
     * Get all VFOs (unmodifiable).
     */
    public List<VFO> getVFOs() {
        return Collections.unmodifiableList(vfos);
    }

    /**
     * Get the number of VFOs.
     */
    public int getVFOCount() {
        return vfos.size();
    }

    /**
     * Get the currently selected VFO.
     */
    public VFO getSelectedVFO() {
        return selectedVfo;
    }

    /**
     * Set the selected VFO.
     */
    public void setSelectedVFO(VFO vfo) {
        if (selectedVfo != null) {
            selectedVfo.setSelected(false);
        }

        selectedVfo = vfo;

        if (selectedVfo != null) {
            selectedVfo.setSelected(true);
        }

        notifySelectionChanged(selectedVfo);
    }

    /**
     * Select VFO by ID.
     */
    public void setSelectedVFO(int vfoId) {
        setSelectedVFO(getVFO(vfoId));
    }

    /**
     * Find a VFO at the given frequency offset.
     *
     * @param frequencyOffset frequency offset to check
     * @return the VFO containing this frequency, or null
     */
    public VFO findVFOAtFrequency(double frequencyOffset) {
        for (VFO vfo : vfos) {
            if (vfo.containsFrequency(frequencyOffset)) {
                return vfo;
            }
        }
        return null;
    }

    /**
     * Find the VFO whose edge is nearest to the given frequency.
     *
     * @param frequencyOffset frequency offset to check
     * @param tolerance tolerance in Hz for edge detection
     * @return array of [VFO, edge] where edge is -1 for left, 0 for center, 1 for right, or null
     */
    public Object[] findVFONearEdge(double frequencyOffset, double tolerance) {
        for (VFO vfo : vfos) {
            if (vfo.isNearLeftEdge(frequencyOffset, tolerance)) {
                return new Object[]{vfo, -1};
            }
            if (vfo.isNearRightEdge(frequencyOffset, tolerance)) {
                return new Object[]{vfo, 1};
            }
            if (vfo.isNearCenter(frequencyOffset, tolerance)) {
                return new Object[]{vfo, 0};
            }
        }
        return null;
    }

    /**
     * Process IQ samples through all VFOs and mix the audio.
     * Always outputs stereo interleaved audio for consistent AudioOutput interface.
     *
     * This implementation uses pre-allocated buffers to minimize allocations.
     *
     * @param iqSamples input IQ samples
     * @param numSamples number of complex samples
     * @return mixed stereo audio (interleaved L/R samples)
     */
    public float[] processAll(MemorySegment iqSamples, int numSamples) {
        if (vfos.isEmpty()) {
            return new float[0];
        }

        // Process each VFO and collect audio
        int activeVfoCount = 0;
        int maxMonoLength = 0;

        for (int i = 0; i < vfos.size() && i < MAX_VFOS; i++) {
            VFO vfo = vfos.get(i);
            if (vfo.isEnabled() && !vfo.isMuted()) {
                // Ensure we have a buffer for this VFO
                int expectedSamples = vfo.getExpectedOutputSamples(numSamples);
                if (vfoAudioBuffers[activeVfoCount] == null ||
                    vfoAudioBuffers[activeVfoCount].length < expectedSamples) {
                    vfoAudioBuffers[activeVfoCount] = new float[roundUpToPowerOf2(expectedSamples)];
                }

                // Process VFO into pre-allocated buffer
                float[] audio = vfo.process(iqSamples, numSamples);
                if (audio != null && audio.length > 0) {
                    // Copy to our buffer if needed (demodulator may have returned pooled array)
                    if (audio.length > vfoAudioBuffers[activeVfoCount].length) {
                        vfoAudioBuffers[activeVfoCount] = new float[roundUpToPowerOf2(audio.length)];
                    }
                    System.arraycopy(audio, 0, vfoAudioBuffers[activeVfoCount], 0, audio.length);
                    vfoAudioLengths[activeVfoCount] = audio.length;
                    vfoStereoFlags[activeVfoCount] = vfo.isStereoOutput();

                    // Calculate equivalent mono length
                    int monoEquivalent = vfo.isStereoOutput() ? audio.length / 2 : audio.length;
                    maxMonoLength = Math.max(maxMonoLength, monoEquivalent);
                    activeVfoCount++;
                }
            }
        }

        if (activeVfoCount == 0) {
            return new float[0];
        }

        // Ensure mixing buffer is large enough (stereo = 2x mono)
        int stereoLength = maxMonoLength * 2;
        if (stereoLength > mixingBufferCapacity) {
            mixingBufferCapacity = roundUpToPowerOf2(stereoLength);
            mixingBuffer = new float[mixingBufferCapacity];
        }

        // Clear mixing buffer
        java.util.Arrays.fill(mixingBuffer, 0, stereoLength, 0.0f);

        // Mix all VFO outputs to stereo
        float scale = 1.0f / Math.max(1, activeVfoCount);

        for (int v = 0; v < activeVfoCount; v++) {
            float[] buffer = vfoAudioBuffers[v];
            int length = vfoAudioLengths[v];
            boolean isStereo = vfoStereoFlags[v];

            if (isStereo) {
                // Already stereo interleaved
                for (int i = 0; i < length && i < stereoLength; i++) {
                    mixingBuffer[i] += buffer[i] * scale;
                }
            } else {
                // Mono - duplicate to both channels
                for (int i = 0; i < length && i * 2 + 1 < stereoLength; i++) {
                    float sample = buffer[i] * scale;
                    mixingBuffer[i * 2] += sample;
                    mixingBuffer[i * 2 + 1] += sample;
                }
            }
        }

        // Apply master gain
        if (masterGain != 1.0f) {
            for (int i = 0; i < stereoLength; i++) {
                mixingBuffer[i] *= masterGain;
            }
        }

        // Return correctly sized array (unfortunately requires copy for API compatibility)
        float[] result = new float[stereoLength];
        System.arraycopy(mixingBuffer, 0, result, 0, stereoLength);
        return result;
    }

    /**
     * Round up to the next power of 2.
     */
    private static int roundUpToPowerOf2(int n) {
        if (n <= 0) return 1;
        n--;
        n |= n >> 1;
        n |= n >> 2;
        n |= n >> 4;
        n |= n >> 8;
        n |= n >> 16;
        return n + 1;
    }

    /**
     * Update the input sample rate for all VFOs.
     */
    public void setInputSampleRate(double sampleRate) {
        if (this.inputSampleRate != sampleRate) {
            this.inputSampleRate = sampleRate;
            for (VFO vfo : vfos) {
                vfo.setInputSampleRate(sampleRate);
            }
        }
    }

    public double getInputSampleRate() {
        return inputSampleRate;
    }

    public double getOutputSampleRate() {
        return outputSampleRate;
    }

    public float getMasterGain() {
        return masterGain;
    }

    public void setMasterGain(float gain) {
        this.masterGain = Math.max(0.0f, gain);
    }

    // ========== VFO Change Listener ==========

    @Override
    public void onVFOChanged(VFO vfo) {
        notifyVFOChanged(vfo);
    }

    // ========== Manager Listeners ==========

    public void addListener(VFOManagerListener listener) {
        listeners.add(listener);
    }

    public void removeListener(VFOManagerListener listener) {
        listeners.remove(listener);
    }

    private void notifyVFOAdded(VFO vfo) {
        for (VFOManagerListener listener : listeners) {
            listener.onVFOAdded(vfo);
        }
    }

    private void notifyVFORemoved(VFO vfo) {
        for (VFOManagerListener listener : listeners) {
            listener.onVFORemoved(vfo);
        }
    }

    private void notifyVFOChanged(VFO vfo) {
        for (VFOManagerListener listener : listeners) {
            listener.onVFOChanged(vfo);
        }
    }

    private void notifySelectionChanged(VFO vfo) {
        for (VFOManagerListener listener : listeners) {
            listener.onVFOSelectionChanged(vfo);
        }
    }

    /**
     * Listener interface for VFO manager events.
     */
    public interface VFOManagerListener {
        default void onVFOAdded(VFO vfo) {}
        default void onVFORemoved(VFO vfo) {}
        default void onVFOChanged(VFO vfo) {}
        default void onVFOSelectionChanged(VFO selectedVfo) {}
    }

    @Override
    public void close() {
        for (VFO vfo : vfos) {
            vfo.close();
        }
        vfos.clear();
        selectedVfo = null;
    }
}

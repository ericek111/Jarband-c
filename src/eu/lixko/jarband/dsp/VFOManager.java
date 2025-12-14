package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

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
 * - Zero-allocation during normal operation
 * - Pre-allocated buffers grow on demand but are never shrunk
 * - Output is written directly to internal buffer, returned as slice
 */
public class VFOManager implements VFO.VFOChangeListener, AutoCloseable {

    /** Maximum number of VFOs allowed */
    private static final int MAX_VFOS = 16;

    /** List of all VFOs - use indexed access to avoid iterator allocation */
    private final List<VFO> vfos = Collections.synchronizedList(new ArrayList<>());

    /** Currently selected VFO (for UI interaction) */
    private VFO selectedVfo = null;

    /** Input sample rate from SDR */
    private double inputSampleRate;

    /** Audio output sample rate */
    private double outputSampleRate;

    /** Master gain for mixed audio */
    private float masterGain = 1.0f;

    /** Listeners for VFO manager events - use indexed access to avoid iterator allocation */
    private final List<VFOManagerListener> listeners = Collections.synchronizedList(new ArrayList<>());

    /** Pre-allocated output buffer for stereo audio (also used for mixing) */
    private float[] outputBuffer;
    private int outputBufferCapacity;

    /** Pre-allocated per-VFO audio buffers */
    private final float[][] vfoAudioBuffers = new float[MAX_VFOS][];
    private final int[] vfoBufferCapacities = new int[MAX_VFOS];

    /** Pre-allocated arrays for processAll() - avoid hot path allocation */
    private final int[] vfoLengths = new int[MAX_VFOS];
    private final boolean[] vfoStereo = new boolean[MAX_VFOS];

    /** Result of last processAll() - contains buffer and valid length */
    private final AudioBuffer lastResult = new AudioBuffer();

    /**
     * Create a VFO manager.
     *
     * @param inputSampleRate sample rate from SDR
     * @param outputSampleRate audio output sample rate
     */
    public VFOManager(double inputSampleRate, double outputSampleRate) {
        this.inputSampleRate = inputSampleRate;
        this.outputSampleRate = outputSampleRate;
        // Initial buffer size (will grow as needed)
        this.outputBufferCapacity = 8192;
        this.outputBuffer = new float[outputBufferCapacity];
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
        int size = vfos.size();
        for (int i = 0; i < size; i++) {
            VFO vfo = vfos.get(i);
            if (vfo.getId() == vfoId) {
                return vfo;
            }
        }
        return null;
    }

    /**
     * Get all VFOs (unmodifiable view).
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
        int size = vfos.size();
        for (int i = 0; i < size; i++) {
            VFO vfo = vfos.get(i);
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
        int size = vfos.size();
        for (int i = 0; i < size; i++) {
            VFO vfo = vfos.get(i);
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
     * Zero-allocation: returns a reference to an internal buffer with valid length.
     *
     * IMPORTANT: The returned AudioBuffer is reused on the next call.
     * Process or copy the data before calling processAll() again.
     *
     * @param iqSamples input IQ samples
     * @param numSamples number of complex samples
     * @return AudioBuffer containing stereo interleaved audio (L/R samples)
     */
    public AudioBuffer processAll(MemorySegment iqSamples, int numSamples) {
        int size = vfos.size();
        if (size == 0) {
            lastResult.samples = outputBuffer;
            lastResult.length = 0;
            return lastResult;
        }

        // Calculate max expected output size and ensure buffers are large enough
        int maxExpectedStereo = 0;
        for (int i = 0; i < size; i++) {
            VFO vfo = vfos.get(i);
            if (vfo.isEnabled() && !vfo.isMuted()) {
                int expected = vfo.getExpectedOutputSamples(numSamples);
                // Convert to stereo equivalent
                int stereoExpected = vfo.isStereoOutput() ? expected : expected * 2;
                maxExpectedStereo = Math.max(maxExpectedStereo, stereoExpected);
            }
        }

        // Ensure output buffer is large enough
        ensureOutputCapacity(maxExpectedStereo);

        // Process each VFO
        int activeVfoCount = 0;
        int maxMonoLength = 0;

        for (int i = 0; i < size && activeVfoCount < MAX_VFOS; i++) {
            VFO vfo = vfos.get(i);
            if (!vfo.isEnabled() || vfo.isMuted()) {
                continue;
            }

            // Ensure VFO buffer is large enough
            int expectedSamples = vfo.getExpectedOutputSamples(numSamples);
            ensureVfoBufferCapacity(activeVfoCount, expectedSamples);

            // Process directly into pre-allocated buffer
            int audioSamples = vfo.processInto(iqSamples, numSamples, vfoAudioBuffers[activeVfoCount]);

            if (audioSamples > 0) {
                vfoLengths[activeVfoCount] = audioSamples;
                vfoStereo[activeVfoCount] = vfo.isStereoOutput();

                int monoEquivalent = vfoStereo[activeVfoCount] ? audioSamples / 2 : audioSamples;
                maxMonoLength = Math.max(maxMonoLength, monoEquivalent);
                activeVfoCount++;
            }
        }

        if (activeVfoCount == 0) {
            lastResult.samples = outputBuffer;
            lastResult.length = 0;
            return lastResult;
        }

        // Mix to stereo output
        int stereoLength = maxMonoLength * 2;
        float scale = 1.0f / activeVfoCount;

        // Clear output buffer
        java.util.Arrays.fill(outputBuffer, 0, stereoLength, 0.0f);

        // Mix all VFO outputs
        for (int v = 0; v < activeVfoCount; v++) {
            float[] buffer = vfoAudioBuffers[v];
            int length = vfoLengths[v];
            boolean isStereo = vfoStereo[v];

            if (isStereo) {
                // Already stereo interleaved
                for (int i = 0; i < length && i < stereoLength; i++) {
                    outputBuffer[i] += buffer[i] * scale;
                }
            } else {
                // Mono - duplicate to both channels
                for (int i = 0; i < length && i * 2 + 1 < stereoLength; i++) {
                    float sample = buffer[i] * scale;
                    outputBuffer[i * 2] += sample;
                    outputBuffer[i * 2 + 1] += sample;
                }
            }
        }

        // Apply master gain
        if (masterGain != 1.0f) {
            for (int i = 0; i < stereoLength; i++) {
                outputBuffer[i] *= masterGain;
            }
        }

        lastResult.samples = outputBuffer;
        lastResult.length = stereoLength;
        return lastResult;
    }

    /**
     * Ensure output buffer has sufficient capacity.
     */
    private void ensureOutputCapacity(int required) {
        if (required > outputBufferCapacity) {
            outputBufferCapacity = roundUpToPowerOf2(required);
            outputBuffer = new float[outputBufferCapacity];
        }
    }

    /**
     * Ensure VFO buffer at index has sufficient capacity.
     */
    private void ensureVfoBufferCapacity(int index, int required) {
        if (vfoAudioBuffers[index] == null || vfoBufferCapacities[index] < required) {
            int newCapacity = roundUpToPowerOf2(required);
            vfoAudioBuffers[index] = new float[newCapacity];
            vfoBufferCapacities[index] = newCapacity;
        }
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
            int size = vfos.size();
            for (int i = 0; i < size; i++) {
                vfos.get(i).setInputSampleRate(sampleRate);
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
        int size = listeners.size();
        for (int i = 0; i < size; i++) {
            listeners.get(i).onVFOAdded(vfo);
        }
    }

    private void notifyVFORemoved(VFO vfo) {
        int size = listeners.size();
        for (int i = 0; i < size; i++) {
            listeners.get(i).onVFORemoved(vfo);
        }
    }

    private void notifyVFOChanged(VFO vfo) {
        int size = listeners.size();
        for (int i = 0; i < size; i++) {
            listeners.get(i).onVFOChanged(vfo);
        }
    }

    private void notifySelectionChanged(VFO vfo) {
        int size = listeners.size();
        for (int i = 0; i < size; i++) {
            listeners.get(i).onVFOSelectionChanged(vfo);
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

    /**
     * Audio buffer result - contains a reference to internal buffer and valid length.
     * Reused across calls to avoid allocation.
     */
    public static class AudioBuffer {
        /** The sample buffer (may be larger than length) */
        public float[] samples;
        /** Number of valid samples in the buffer */
        public int length;
    }

    @Override
    public void close() {
        int size = vfos.size();
        for (int i = 0; i < size; i++) {
            vfos.get(i).close();
        }
        vfos.clear();
        selectedVfo = null;
    }
}

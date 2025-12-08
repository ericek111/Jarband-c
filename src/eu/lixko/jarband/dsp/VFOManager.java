package eu.lixko.jarband.dsp;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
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

    /**
     * Create a VFO manager.
     *
     * @param inputSampleRate sample rate from SDR
     * @param outputSampleRate audio output sample rate
     */
    public VFOManager(double inputSampleRate, double outputSampleRate) {
        this.inputSampleRate = inputSampleRate;
        this.outputSampleRate = outputSampleRate;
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
     * @param iqSamples input IQ samples
     * @param numSamples number of complex samples
     * @return mixed stereo audio (interleaved L/R samples)
     */
    public float[] processAll(MemorySegment iqSamples, int numSamples) {
        if (vfos.isEmpty()) {
            return new float[0];
        }

        // Collect audio from all VFOs, tracking which are stereo
        List<float[]> audioBuffers = new ArrayList<>();
        List<Boolean> stereoFlags = new ArrayList<>();
        int maxMonoLength = 0; // Track max length as if all were mono

        for (VFO vfo : vfos) {
            if (vfo.isEnabled() && !vfo.isMuted()) {
                float[] audio = vfo.process(iqSamples, numSamples);
                if (audio != null && audio.length > 0) {
                    // Use cached stereo flag (updated atomically during process())
                    boolean isStereo = vfo.isStereoOutput();
                    audioBuffers.add(audio);
                    stereoFlags.add(isStereo);
                    // Calculate equivalent mono length
                    int monoEquivalent = isStereo ? audio.length / 2 : audio.length;
                    maxMonoLength = Math.max(maxMonoLength, monoEquivalent);
                }
            }
        }

        if (audioBuffers.isEmpty()) {
            return new float[0];
        }

        // Always output stereo
        return mixToStereo(audioBuffers, stereoFlags, maxMonoLength);
    }

    /**
     * Mix all audio buffers to stereo output.
     * Mono sources are duplicated to both channels.
     */
    private float[] mixToStereo(List<float[]> buffers, List<Boolean> stereoFlags, int maxMonoLength) {
        int stereoLength = maxMonoLength * 2;
        float[] mixed = new float[stereoLength];
        float scale = 1.0f / Math.max(1, buffers.size());

        for (int b = 0; b < buffers.size(); b++) {
            float[] buffer = buffers.get(b);
            boolean isStereo = stereoFlags.get(b);

            if (isStereo) {
                // Already stereo interleaved
                for (int i = 0; i < buffer.length && i < stereoLength; i++) {
                    mixed[i] += buffer[i] * scale;
                }
            } else {
                // Mono - duplicate to both channels
                for (int i = 0; i < buffer.length && i * 2 + 1 < stereoLength; i++) {
                    float sample = buffer[i] * scale;
                    mixed[i * 2] += sample;
                    mixed[i * 2 + 1] += sample;
                }
            }
        }

        // Apply master gain
        if (masterGain != 1.0f) {
            for (int i = 0; i < mixed.length; i++) {
                mixed[i] *= masterGain;
            }
        }

        return mixed;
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

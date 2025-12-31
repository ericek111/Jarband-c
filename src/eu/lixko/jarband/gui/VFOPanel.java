package eu.lixko.jarband.gui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JSpinner;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingConstants;
import javax.swing.border.TitledBorder;

import eu.lixko.jarband.dsp.DemodulatorType;
import eu.lixko.jarband.dsp.VFO;
import eu.lixko.jarband.dsp.VFOManager;

/**
 * SDR++ style panel for managing VFOs.
 *
 * This panel provides:
 * - A list of all VFOs with selection
 * - Controls for the selected VFO (mode, bandwidth, gain)
 * - Add/Remove VFO buttons
 * - Frequency display for selected VFO
 *
 * The panel updates automatically when VFOs change via the VFOManager listener.
 */
@SuppressWarnings("serial")
public class VFOPanel extends JPanel implements VFOManager.VFOManagerListener {

    private static final int PANEL_WIDTH = 250;

    /** The VFO manager */
    private VFOManager vfoManager;

    /** Center frequency (for display) */
    private double centerFrequency = 100_000_000.0;

    // UI Components
    private DefaultListModel<VFO> vfoListModel;
    private JList<VFO> vfoList;
    private JLabel frequencyLabel;
    private JComboBox<DemodulatorType> modeSelector;
    private JSpinner bandwidthSpinner;
    private JSlider gainSlider;
    private JCheckBox muteCheckbox;
    private JCheckBox enableCheckbox;
    private JButton addButton;
    private JButton removeButton;

    /** Default demodulator type for new VFOs */
    private DemodulatorType defaultDemodType = DemodulatorType.NFM;

    /** Flag to prevent feedback loops during updates */
    private boolean updatingUI = false;

    public VFOPanel() {
        setLayout(new BorderLayout(5, 5));
        setBorder(BorderFactory.createEmptyBorder(5, 5, 5, 5));
        setPreferredSize(new Dimension(PANEL_WIDTH, 400));

        // Create the main content panel
        JPanel contentPanel = new JPanel();
        contentPanel.setLayout(new BoxLayout(contentPanel, BoxLayout.Y_AXIS));

        // VFO List section
        contentPanel.add(createVFOListPanel());
        contentPanel.add(Box.createVerticalStrut(10));

        // Selected VFO controls section
        contentPanel.add(createVFOControlsPanel());
        contentPanel.add(Box.createVerticalGlue());

        add(contentPanel, BorderLayout.CENTER);
    }

    private JPanel createVFOListPanel() {
        JPanel panel = new JPanel(new BorderLayout(5, 5));
        panel.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createEtchedBorder(),
                "VFOs",
                TitledBorder.LEFT,
                TitledBorder.TOP));

        // VFO list
        vfoListModel = new DefaultListModel<>();
        vfoList = new JList<>(vfoListModel);
        vfoList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        vfoList.setCellRenderer(new VFOListCellRenderer());
        vfoList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting() && !updatingUI) {
                VFO selected = vfoList.getSelectedValue();
                if (selected != null && vfoManager != null) {
                    vfoManager.setSelectedVFO(selected);
                }
                updateControlsFromSelectedVFO();
            }
        });

        JScrollPane scrollPane = new JScrollPane(vfoList);
        scrollPane.setPreferredSize(new Dimension(PANEL_WIDTH - 20, 100));
        panel.add(scrollPane, BorderLayout.CENTER);

        // Add/Remove buttons
        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 5, 0));
        addButton = new JButton("+");
        addButton.setToolTipText("Add new VFO");
        addButton.addActionListener(e -> addNewVFO());

        removeButton = new JButton("-");
        removeButton.setToolTipText("Remove selected VFO");
        removeButton.addActionListener(e -> removeSelectedVFO());

        buttonPanel.add(addButton);
        buttonPanel.add(removeButton);
        panel.add(buttonPanel, BorderLayout.SOUTH);

        return panel;
    }

    private JPanel createVFOControlsPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createEtchedBorder(),
                "VFO Settings",
                TitledBorder.LEFT,
                TitledBorder.TOP));

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 5, 2, 5);
        gbc.fill = GridBagConstraints.HORIZONTAL;

        // Frequency display
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.gridwidth = 2;
        frequencyLabel = new JLabel("--- MHz");
        frequencyLabel.setFont(new Font("Monospaced", Font.BOLD, 16));
        frequencyLabel.setHorizontalAlignment(SwingConstants.CENTER);
        panel.add(frequencyLabel, gbc);

        // Mode selector
        gbc.gridy = 1;
        gbc.gridwidth = 1;
        gbc.gridx = 0;
        panel.add(new JLabel("Mode:"), gbc);
        gbc.gridx = 1;
        gbc.weightx = 1.0;
        modeSelector = new JComboBox<>(DemodulatorType.values());
        modeSelector.addActionListener(e -> {
            if (!updatingUI) {
                applyModeChange();
            }
        });
        panel.add(modeSelector, gbc);

        // Bandwidth spinner
        gbc.gridy = 2;
        gbc.gridx = 0;
        gbc.weightx = 0;
        panel.add(new JLabel("Bandwidth:"), gbc);
        gbc.gridx = 1;
        gbc.weightx = 1.0;
        bandwidthSpinner = new JSpinner(new SpinnerNumberModel(10000, 100, 250000, 100));
        bandwidthSpinner.addChangeListener(e -> {
            if (!updatingUI) {
                applyBandwidthChange();
            }
        });
        panel.add(bandwidthSpinner, gbc);

        // Gain slider
        gbc.gridy = 3;
        gbc.gridx = 0;
        gbc.weightx = 0;
        panel.add(new JLabel("Gain:"), gbc);
        gbc.gridx = 1;
        gbc.weightx = 1.0;
        gainSlider = new JSlider(0, 200, 100);
        gainSlider.setToolTipText("VFO gain (100 = unity)");
        gainSlider.addChangeListener(e -> {
            if (!updatingUI) {
                applyGainChange();
            }
        });
        panel.add(gainSlider, gbc);

        // Mute checkbox
        gbc.gridy = 4;
        gbc.gridx = 0;
        gbc.gridwidth = 1;
        muteCheckbox = new JCheckBox("Mute");
        muteCheckbox.addActionListener(e -> {
            if (!updatingUI) {
                applyMuteChange();
            }
        });
        panel.add(muteCheckbox, gbc);

        // Enable checkbox
        gbc.gridx = 1;
        enableCheckbox = new JCheckBox("Enabled");
        enableCheckbox.setSelected(true);
        enableCheckbox.addActionListener(e -> {
            if (!updatingUI) {
                applyEnableChange();
            }
        });
        panel.add(enableCheckbox, gbc);

        return panel;
    }

    /**
     * Set the VFO manager to manage.
     */
    public void setVFOManager(VFOManager manager) {
        // Remove listener from old manager
        if (this.vfoManager != null) {
            this.vfoManager.removeListener(this);
        }

        this.vfoManager = manager;

        // Add listener to new manager
        if (manager != null) {
            manager.addListener(this);
            refreshVFOList();
        }
    }

    /**
     * Get the VFO manager.
     */
    public VFOManager getVFOManager() {
        return vfoManager;
    }

    /**
     * Set the center frequency (for display purposes).
     */
    public void setCenterFrequency(double frequency) {
        this.centerFrequency = frequency;
        updateControlsFromSelectedVFO();
    }

    /**
     * Get the center frequency.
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

    private void addNewVFO() {
        if (vfoManager == null) return;

        // Create VFO at center frequency
        VFO vfo = vfoManager.createVFO(0, defaultDemodType);
        if (vfo != null) {
            vfoManager.setSelectedVFO(vfo);
        }
    }

    private void removeSelectedVFO() {
        if (vfoManager == null) return;

        VFO selected = vfoManager.getSelectedVFO();
        if (selected != null) {
            vfoManager.removeVFO(selected);
        }
    }

    private void applyModeChange() {
        VFO vfo = getSelectedVFO();
        if (vfo != null) {
            DemodulatorType type = (DemodulatorType) modeSelector.getSelectedItem();
            if (type != null) {
                vfo.setDemodulatorType(type);
                // Update bandwidth spinner limits
                updateBandwidthSpinnerLimits(type);
            }
        }
    }

    private void applyBandwidthChange() {
        VFO vfo = getSelectedVFO();
        if (vfo != null) {
            int bandwidth = (Integer) bandwidthSpinner.getValue();
            vfo.setBandwidth(bandwidth);
        }
    }

    private void applyGainChange() {
        VFO vfo = getSelectedVFO();
        if (vfo != null) {
            float gain = gainSlider.getValue() / 100.0f;
            vfo.setGain(gain);
        }
    }

    private void applyMuteChange() {
        VFO vfo = getSelectedVFO();
        if (vfo != null) {
            vfo.setMuted(muteCheckbox.isSelected());
        }
    }

    private void applyEnableChange() {
        VFO vfo = getSelectedVFO();
        if (vfo != null) {
            vfo.setEnabled(enableCheckbox.isSelected());
        }
    }

    private VFO getSelectedVFO() {
        return vfoManager != null ? vfoManager.getSelectedVFO() : null;
    }

    private void refreshVFOList() {
        updatingUI = true;
        try {
            vfoListModel.clear();
            if (vfoManager != null) {
                for (VFO vfo : vfoManager.getVFOs()) {
                    vfoListModel.addElement(vfo);
                }

                // Restore selection
                VFO selected = vfoManager.getSelectedVFO();
                if (selected != null) {
                    vfoList.setSelectedValue(selected, true);
                }
            }
            updateControlsFromSelectedVFO();
        } finally {
            updatingUI = false;
        }
    }

    private void updateControlsFromSelectedVFO() {
        updatingUI = true;
        try {
            VFO vfo = getSelectedVFO();
            boolean hasSelection = vfo != null;

            // Enable/disable controls
            modeSelector.setEnabled(hasSelection);
            bandwidthSpinner.setEnabled(hasSelection);
            gainSlider.setEnabled(hasSelection);
            muteCheckbox.setEnabled(hasSelection);
            enableCheckbox.setEnabled(hasSelection);
            removeButton.setEnabled(hasSelection);

            if (hasSelection) {
                // Update frequency display
                double freqMHz = (centerFrequency + vfo.getFrequencyOffset()) / 1_000_000.0;
                frequencyLabel.setText(String.format("%.4f MHz", freqMHz));

                // Update mode selector
                modeSelector.setSelectedItem(vfo.getDemodulatorType());

                // Update bandwidth spinner
                updateBandwidthSpinnerLimits(vfo.getDemodulatorType());
                bandwidthSpinner.setValue(vfo.getBandwidth());

                // Update gain slider
                gainSlider.setValue((int) (vfo.getGain() * 100));

                // Update checkboxes
                muteCheckbox.setSelected(vfo.isMuted());
                enableCheckbox.setSelected(vfo.isEnabled());
            } else {
                frequencyLabel.setText("--- MHz");
            }
        } finally {
            updatingUI = false;
        }
    }

    private void updateBandwidthSpinnerLimits(DemodulatorType type) {
        SpinnerNumberModel model = (SpinnerNumberModel) bandwidthSpinner.getModel();
        model.setMinimum(type.getMinBandwidth());
        model.setMaximum(type.getMaxBandwidth());
    }

    // ========== VFOManagerListener Implementation ==========

    @Override
    public void onVFOAdded(VFO vfo) {
        refreshVFOList();
    }

    @Override
    public void onVFORemoved(VFO vfo) {
        refreshVFOList();
    }

    @Override
    public void onVFOChanged(VFO vfo) {
        // Update the list to refresh display
        vfoList.repaint();
        // Update controls if this is the selected VFO
        if (vfo == getSelectedVFO()) {
            updateControlsFromSelectedVFO();
        }
    }

    @Override
    public void onVFOSelectionChanged(VFO selectedVfo) {
        updatingUI = true;
        try {
            if (selectedVfo != null) {
                vfoList.setSelectedValue(selectedVfo, true);
            } else {
                vfoList.clearSelection();
            }
            updateControlsFromSelectedVFO();
        } finally {
            updatingUI = false;
        }
    }

    /**
     * Custom cell renderer for VFO list items.
     */
    private class VFOListCellRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value,
                int index, boolean isSelected, boolean cellHasFocus) {

            super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);

            if (value instanceof VFO vfo) {
                double freqMHz = (centerFrequency + vfo.getFrequencyOffset()) / 1_000_000.0;
                String text = String.format("%s - %.3f MHz [%s]",
                        vfo.getName(),
                        freqMHz,
                        vfo.getDemodulatorType().getDisplayName());
                setText(text);

                // Show VFO color indicator
                if (!isSelected) {
                    Color c = vfo.getColor();
                    setBackground(new Color(c.getRed(), c.getGreen(), c.getBlue(), 50));
                }

                // Dim if muted or disabled
                if (vfo.isMuted() || !vfo.isEnabled()) {
                    setForeground(Color.GRAY);
                }
            }

            return this;
        }
    }
}

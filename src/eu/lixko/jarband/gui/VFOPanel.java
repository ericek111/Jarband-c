package eu.lixko.jarband.gui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingConstants;
import javax.swing.border.TitledBorder;

import eu.lixko.jarband.dsp.DemodulatorType;
import eu.lixko.jarband.dsp.VFO;
import eu.lixko.jarband.dsp.VFOManager;

/**
 * Panel for managing VFO settings, inspired by SDR++ style.
 *
 * Displays a list of VFOs with their individual settings:
 * - Demodulator type selection
 * - Bandwidth control
 * - Gain control
 * - Mute/Enable toggles
 * - Frequency display
 */
@SuppressWarnings("serial")
public class VFOPanel extends JPanel implements VFOManager.VFOManagerListener {

    private final VFOManager vfoManager;
    private final JPanel vfoListPanel;
    private final JComboBox<DemodulatorType> newVfoModeSelector;

    /** Center frequency in Hz (for display purposes only) */
    private double centerFrequency = 100_000_000.0;

    /** Default demodulator type for new VFOs */
    private DemodulatorType defaultDemodType = DemodulatorType.NFM;

    private static final Font TITLE_FONT = new Font("SansSerif", Font.BOLD, 12);
    private static final Font FREQ_FONT = new Font("Monospaced", Font.BOLD, 14);
    private static final int PANEL_WIDTH = 280;

    public VFOPanel(VFOManager vfoManager) {
        this.vfoManager = vfoManager;
        this.vfoManager.addListener(this);

        setLayout(new BorderLayout(5, 5));
        setBorder(BorderFactory.createEmptyBorder(5, 5, 5, 5));
        setPreferredSize(new Dimension(PANEL_WIDTH, 400));

        // Header with "Add VFO" controls
        JPanel headerPanel = createHeaderPanel();
        add(headerPanel, BorderLayout.NORTH);

        // Scrollable list of VFO panels
        vfoListPanel = new JPanel();
        vfoListPanel.setLayout(new BoxLayout(vfoListPanel, BoxLayout.Y_AXIS));

        JScrollPane scrollPane = new JScrollPane(vfoListPanel);
        scrollPane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
        scrollPane.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scrollPane.getVerticalScrollBar().setUnitIncrement(16);
        add(scrollPane, BorderLayout.CENTER);

        // Initialize mode selector
        newVfoModeSelector = new JComboBox<>(DemodulatorType.values());
        newVfoModeSelector.setSelectedItem(defaultDemodType);

        // Rebuild VFO list
        rebuildVfoList();
    }

    private JPanel createHeaderPanel() {
        JPanel header = new JPanel(new BorderLayout(5, 5));
        header.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, Color.GRAY),
            BorderFactory.createEmptyBorder(0, 0, 5, 0)
        ));

        JLabel title = new JLabel("VFO & Demodulator");
        title.setFont(TITLE_FONT);
        header.add(title, BorderLayout.NORTH);

        // New VFO controls
        JPanel addPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        addPanel.add(new JLabel("Mode:"));

        JComboBox<DemodulatorType> modeSelector = new JComboBox<>(DemodulatorType.values());
        modeSelector.setSelectedItem(defaultDemodType);
        modeSelector.addActionListener(e -> {
            defaultDemodType = (DemodulatorType) modeSelector.getSelectedItem();
        });
        addPanel.add(modeSelector);

        JButton addButton = new JButton("+ Add VFO");
        addButton.setToolTipText("Add a new VFO at center frequency");
        addButton.addActionListener(e -> {
            vfoManager.createVFO(0, defaultDemodType);
        });
        addPanel.add(addButton);

        header.add(addPanel, BorderLayout.CENTER);

        return header;
    }

    private void rebuildVfoList() {
        vfoListPanel.removeAll();

        for (VFO vfo : vfoManager.getVFOs()) {
            vfoListPanel.add(createVfoItemPanel(vfo));
            vfoListPanel.add(Box.createVerticalStrut(5));
        }

        // Add filler to push content to top
        vfoListPanel.add(Box.createVerticalGlue());

        revalidate();
        repaint();
    }

    private JPanel createVfoItemPanel(VFO vfo) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setMaximumSize(new Dimension(PANEL_WIDTH - 20, 200));

        Color borderColor = vfo.isSelected() ? vfo.getColor() : Color.GRAY;
        TitledBorder border = BorderFactory.createTitledBorder(
            BorderFactory.createLineBorder(borderColor, vfo.isSelected() ? 2 : 1),
            vfo.getName()
        );
        border.setTitleFont(TITLE_FONT);
        panel.setBorder(border);

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 4, 2, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;

        int row = 0;

        // Frequency display
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.weightx = 1.0;
        double freqMHz = (centerFrequency + vfo.getFrequencyOffset()) / 1_000_000.0;
        JLabel freqLabel = new JLabel(String.format("%.6f MHz", freqMHz));
        freqLabel.setFont(FREQ_FONT);
        freqLabel.setForeground(vfo.getColor().darker());
        freqLabel.setHorizontalAlignment(SwingConstants.CENTER);
        panel.add(freqLabel, gbc);
        row++;

        // Demodulator type
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1; gbc.weightx = 0.3;
        panel.add(new JLabel("Mode:"), gbc);

        gbc.gridx = 1; gbc.weightx = 0.7;
        JComboBox<DemodulatorType> modeBox = new JComboBox<>(DemodulatorType.values());
        modeBox.setSelectedItem(vfo.getDemodulatorType());
        modeBox.addActionListener(e -> {
            vfo.setDemodulatorType((DemodulatorType) modeBox.getSelectedItem());
        });
        panel.add(modeBox, gbc);
        row++;

        // Bandwidth
        gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0.3;
        panel.add(new JLabel("BW:"), gbc);

        gbc.gridx = 1; gbc.weightx = 0.7;
        DemodulatorType demodType = vfo.getDemodulatorType();
        SpinnerNumberModel bwModel = new SpinnerNumberModel(
            vfo.getBandwidth(),
            demodType.getMinBandwidth(),
            demodType.getMaxBandwidth(),
            100
        );
        JSpinner bwSpinner = new JSpinner(bwModel);
        bwSpinner.addChangeListener(e -> {
            vfo.setBandwidth((Integer) bwSpinner.getValue());
        });
        JPanel bwPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 2, 0));
        bwPanel.add(bwSpinner);
        bwPanel.add(new JLabel("Hz"));
        panel.add(bwPanel, gbc);
        row++;

        // Gain slider
        gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0.3;
        panel.add(new JLabel("Gain:"), gbc);

        gbc.gridx = 1; gbc.weightx = 0.7;
        JSlider gainSlider = new JSlider(0, 200, (int)(vfo.getGain() * 100));
        gainSlider.setPreferredSize(new Dimension(100, 20));
        gainSlider.addChangeListener(e -> {
            vfo.setGain(gainSlider.getValue() / 100.0f);
        });
        JLabel gainValueLabel = new JLabel(String.format("%.0f%%", vfo.getGain() * 100));
        gainSlider.addChangeListener(e -> {
            gainValueLabel.setText(String.format("%.0f%%", gainSlider.getValue() * 1.0));
        });
        JPanel gainPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 2, 0));
        gainPanel.add(gainSlider);
        gainPanel.add(gainValueLabel);
        panel.add(gainPanel, gbc);
        row++;

        // Enable/Mute checkboxes and Delete button
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.weightx = 1.0;
        JPanel controlPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));

        JCheckBox enableBox = new JCheckBox("Enable", vfo.isEnabled());
        enableBox.addActionListener(e -> vfo.setEnabled(enableBox.isSelected()));
        controlPanel.add(enableBox);

        JCheckBox muteBox = new JCheckBox("Mute", vfo.isMuted());
        muteBox.addActionListener(e -> vfo.setMuted(muteBox.isSelected()));
        controlPanel.add(muteBox);

        JButton deleteBtn = new JButton("×");
        deleteBtn.setToolTipText("Delete this VFO");
        deleteBtn.setMargin(new Insets(0, 4, 0, 4));
        deleteBtn.addActionListener(e -> vfoManager.removeVFO(vfo));
        controlPanel.add(deleteBtn);

        JButton selectBtn = new JButton("Select");
        selectBtn.setMargin(new Insets(0, 4, 0, 4));
        selectBtn.addActionListener(e -> vfoManager.setSelectedVFO(vfo));
        if (!vfo.isSelected()) {
            controlPanel.add(selectBtn);
        }

        panel.add(controlPanel, gbc);

        // Make panel clickable to select
        panel.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(java.awt.event.MouseEvent e) {
                vfoManager.setSelectedVFO(vfo);
            }
        });

        return panel;
    }

    // ========== VFOManager Listener Methods ==========

    @Override
    public void onVFOAdded(VFO vfo) {
        rebuildVfoList();
    }

    @Override
    public void onVFORemoved(VFO vfo) {
        rebuildVfoList();
    }

    @Override
    public void onVFOChanged(VFO vfo) {
        rebuildVfoList();
    }

    @Override
    public void onVFOSelectionChanged(VFO selectedVfo) {
        rebuildVfoList();
    }

    // ========== Public Methods ==========

    /**
     * Set the center frequency for display purposes.
     */
    public void setCenterFrequency(double frequency) {
        this.centerFrequency = frequency;
        rebuildVfoList();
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

    /**
     * Get the VFO manager.
     */
    public VFOManager getVFOManager() {
        return vfoManager;
    }
}

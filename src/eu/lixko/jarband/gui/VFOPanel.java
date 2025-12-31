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
 * Side panel for VFO settings (SDR++ style).
 *
 * Shows:
 * - List of VFOs
 * - Selected VFO settings (mode, bandwidth, gain, mute)
 * - Add/remove buttons
 */
@SuppressWarnings("serial")
public class VFOPanel extends JPanel implements VFOManager.VFOManagerListener {

    private static final int PANEL_WIDTH = 250;

    private final FrequencyConverter freqConverter;
    private VFOManager vfoManager;

    private DefaultListModel<VFO> listModel;
    private JList<VFO> vfoList;
    private JLabel freqLabel;
    private JComboBox<DemodulatorType> modeCombo;
    private JSpinner bwSpinner;
    private JSlider gainSlider;
    private JCheckBox muteBox;
    private JCheckBox enableBox;
    private JButton removeBtn;

    private boolean updating = false;

    public VFOPanel(FrequencyConverter freqConverter) {
        this.freqConverter = freqConverter;

        setLayout(new BorderLayout(5, 5));
        setBorder(BorderFactory.createEmptyBorder(5, 5, 5, 5));
        setPreferredSize(new Dimension(PANEL_WIDTH, 400));

        JPanel content = new JPanel();
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
        content.add(createListPanel());
        content.add(Box.createVerticalStrut(10));
        content.add(createSettingsPanel());
        content.add(Box.createVerticalGlue());

        add(content, BorderLayout.CENTER);
    }

    private JPanel createListPanel() {
        JPanel panel = new JPanel(new BorderLayout(5, 5));
        panel.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createEtchedBorder(), "VFOs",
                TitledBorder.LEFT, TitledBorder.TOP));

        listModel = new DefaultListModel<>();
        vfoList = new JList<>(listModel);
        vfoList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        vfoList.setCellRenderer(new VFOCellRenderer());
        vfoList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting() && !updating) {
                VFO sel = vfoList.getSelectedValue();
                if (sel != null && vfoManager != null) {
                    vfoManager.setSelectedVFO(sel);
                }
                updateSettings();
            }
        });

        JScrollPane scroll = new JScrollPane(vfoList);
        scroll.setPreferredSize(new Dimension(PANEL_WIDTH - 20, 100));
        panel.add(scroll, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.CENTER, 5, 0));
        JButton addBtn = new JButton("+");
        addBtn.setToolTipText("Add VFO at center");
        addBtn.addActionListener(e -> {
            if (vfoManager != null) {
                VFO vfo = vfoManager.createVFO(0, DemodulatorType.NFM);
                if (vfo != null) vfoManager.setSelectedVFO(vfo);
            }
        });

        removeBtn = new JButton("-");
        removeBtn.setToolTipText("Remove selected VFO");
        removeBtn.addActionListener(e -> {
            if (vfoManager != null) {
                VFO sel = vfoManager.getSelectedVFO();
                if (sel != null) vfoManager.removeVFO(sel);
            }
        });

        buttons.add(addBtn);
        buttons.add(removeBtn);
        panel.add(buttons, BorderLayout.SOUTH);

        return panel;
    }

    private JPanel createSettingsPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createEtchedBorder(), "Settings",
                TitledBorder.LEFT, TitledBorder.TOP));

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 5, 2, 5);
        gbc.fill = GridBagConstraints.HORIZONTAL;

        // Frequency
        gbc.gridx = 0; gbc.gridy = 0; gbc.gridwidth = 2;
        freqLabel = new JLabel("--- MHz");
        freqLabel.setFont(new Font("Monospaced", Font.BOLD, 16));
        freqLabel.setHorizontalAlignment(SwingConstants.CENTER);
        panel.add(freqLabel, gbc);

        // Mode
        gbc.gridy = 1; gbc.gridwidth = 1; gbc.gridx = 0;
        panel.add(new JLabel("Mode:"), gbc);
        gbc.gridx = 1; gbc.weightx = 1.0;
        modeCombo = new JComboBox<>(DemodulatorType.values());
        modeCombo.addActionListener(e -> {
            if (!updating) applyMode();
        });
        panel.add(modeCombo, gbc);

        // Bandwidth
        gbc.gridy = 2; gbc.gridx = 0; gbc.weightx = 0;
        panel.add(new JLabel("BW:"), gbc);
        gbc.gridx = 1; gbc.weightx = 1.0;
        bwSpinner = new JSpinner(new SpinnerNumberModel(10000, 100, 250000, 100));
        bwSpinner.addChangeListener(e -> {
            if (!updating) applyBandwidth();
        });
        panel.add(bwSpinner, gbc);

        // Gain
        gbc.gridy = 3; gbc.gridx = 0; gbc.weightx = 0;
        panel.add(new JLabel("Gain:"), gbc);
        gbc.gridx = 1; gbc.weightx = 1.0;
        gainSlider = new JSlider(0, 200, 100);
        gainSlider.addChangeListener(e -> {
            if (!updating) applyGain();
        });
        panel.add(gainSlider, gbc);

        // Mute / Enable
        gbc.gridy = 4; gbc.gridx = 0; gbc.gridwidth = 1;
        muteBox = new JCheckBox("Mute");
        muteBox.addActionListener(e -> {
            if (!updating) applyMute();
        });
        panel.add(muteBox, gbc);

        gbc.gridx = 1;
        enableBox = new JCheckBox("Enabled");
        enableBox.setSelected(true);
        enableBox.addActionListener(e -> {
            if (!updating) applyEnable();
        });
        panel.add(enableBox, gbc);

        return panel;
    }

    public void setVFOManager(VFOManager manager) {
        if (this.vfoManager != null) {
            this.vfoManager.removeListener(this);
        }
        this.vfoManager = manager;
        if (manager != null) {
            manager.addListener(this);
        }
        refreshList();
    }

    private void refreshList() {
        updating = true;
        try {
            listModel.clear();
            if (vfoManager != null) {
                for (VFO vfo : vfoManager.getVFOs()) {
                    listModel.addElement(vfo);
                }
                VFO sel = vfoManager.getSelectedVFO();
                if (sel != null) {
                    vfoList.setSelectedValue(sel, true);
                }
            }
            updateSettings();
        } finally {
            updating = false;
        }
    }

    private void updateSettings() {
        updating = true;
        try {
            VFO vfo = vfoManager != null ? vfoManager.getSelectedVFO() : null;
            boolean hasVfo = vfo != null;

            modeCombo.setEnabled(hasVfo);
            bwSpinner.setEnabled(hasVfo);
            gainSlider.setEnabled(hasVfo);
            muteBox.setEnabled(hasVfo);
            enableBox.setEnabled(hasVfo);
            removeBtn.setEnabled(hasVfo);

            if (hasVfo) {
                double freqMHz = (freqConverter.getCenterFrequency() + vfo.getFrequencyOffset()) / 1_000_000.0;
                freqLabel.setText(String.format("%.4f MHz", freqMHz));
                modeCombo.setSelectedItem(vfo.getDemodulatorType());

                SpinnerNumberModel model = (SpinnerNumberModel) bwSpinner.getModel();
                model.setMinimum(vfo.getDemodulatorType().getMinBandwidth());
                model.setMaximum(vfo.getDemodulatorType().getMaxBandwidth());
                bwSpinner.setValue(vfo.getBandwidth());

                gainSlider.setValue((int) (vfo.getGain() * 100));
                muteBox.setSelected(vfo.isMuted());
                enableBox.setSelected(vfo.isEnabled());
            } else {
                freqLabel.setText("--- MHz");
            }
        } finally {
            updating = false;
        }
    }

    private VFO selected() {
        return vfoManager != null ? vfoManager.getSelectedVFO() : null;
    }

    private void applyMode() {
        VFO vfo = selected();
        if (vfo != null) {
            vfo.setDemodulatorType((DemodulatorType) modeCombo.getSelectedItem());
        }
    }

    private void applyBandwidth() {
        VFO vfo = selected();
        if (vfo != null) {
            vfo.setBandwidth((Integer) bwSpinner.getValue());
        }
    }

    private void applyGain() {
        VFO vfo = selected();
        if (vfo != null) {
            vfo.setGain(gainSlider.getValue() / 100.0f);
        }
    }

    private void applyMute() {
        VFO vfo = selected();
        if (vfo != null) {
            vfo.setMuted(muteBox.isSelected());
        }
    }

    private void applyEnable() {
        VFO vfo = selected();
        if (vfo != null) {
            vfo.setEnabled(enableBox.isSelected());
        }
    }

    // ========== VFOManagerListener ==========

    @Override
    public void onVFOAdded(VFO vfo) {
        refreshList();
    }

    @Override
    public void onVFORemoved(VFO vfo) {
        refreshList();
    }

    @Override
    public void onVFOChanged(VFO vfo) {
        vfoList.repaint();
        if (vfo == selected()) {
            updateSettings();
        }
    }

    @Override
    public void onVFOSelectionChanged(VFO selectedVfo) {
        updating = true;
        try {
            if (selectedVfo != null) {
                vfoList.setSelectedValue(selectedVfo, true);
            } else {
                vfoList.clearSelection();
            }
            updateSettings();
        } finally {
            updating = false;
        }
    }

    private class VFOCellRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value,
                int index, boolean isSelected, boolean cellHasFocus) {
            super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);

            if (value instanceof VFO vfo) {
                double freqMHz = (freqConverter.getCenterFrequency() + vfo.getFrequencyOffset()) / 1_000_000.0;
                setText(String.format("%s %.3f [%s]", vfo.getName(), freqMHz,
                        vfo.getDemodulatorType().getDisplayName()));

                if (!isSelected) {
                    Color c = vfo.getColor();
                    setBackground(new Color(c.getRed(), c.getGreen(), c.getBlue(), 50));
                }

                if (vfo.isMuted() || !vfo.isEnabled()) {
                    setForeground(Color.GRAY);
                }
            }

            return this;
        }
    }
}

package eu.lixko.jarband.gui;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Arc2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import eu.lixko.jarband.dsp.VORDemodulator;
import eu.lixko.jarband.dsp.VORDemodulator.VORData;

/**
 * Display panel for VOR navigation beacon data.
 * Shows a compass display with the current bearing (radial) from the station,
 * along with signal quality indicators.
 */
public class VORDisplayPanel extends JFrame {

    private static final long serialVersionUID = 1L;

    private final CompassPanel compassPanel;
    private final JLabel bearingLabel;
    private final JLabel signalLabel;
    private final JLabel statusLabel;

    private VORDemodulator demodulator;
    private volatile float currentBearing = 0.0f;
    private volatile float signalStrength = -100.0f;
    private volatile boolean signalValid = false;

    public VORDisplayPanel() {
        super("VOR Display");
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout(10, 10));
        getContentPane().setBackground(new Color(30, 30, 35));

        // Create compass panel
        compassPanel = new CompassPanel();
        compassPanel.setPreferredSize(new Dimension(350, 350));

        // Create info panel
        JPanel infoPanel = new JPanel();
        infoPanel.setLayout(new BoxLayout(infoPanel, BoxLayout.Y_AXIS));
        infoPanel.setBackground(new Color(30, 30, 35));
        infoPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        bearingLabel = createInfoLabel("---°");
        bearingLabel.setFont(new Font("Monospaced", Font.BOLD, 48));

        signalLabel = createInfoLabel("Signal: ---");
        signalLabel.setFont(new Font("Monospaced", Font.PLAIN, 14));

        statusLabel = createInfoLabel("No Signal");
        statusLabel.setFont(new Font("Monospaced", Font.BOLD, 16));
        statusLabel.setForeground(Color.RED);

        infoPanel.add(Box.createVerticalGlue());
        infoPanel.add(bearingLabel);
        infoPanel.add(Box.createVerticalStrut(10));
        infoPanel.add(signalLabel);
        infoPanel.add(Box.createVerticalStrut(5));
        infoPanel.add(statusLabel);
        infoPanel.add(Box.createVerticalGlue());

        // Layout
        add(compassPanel, BorderLayout.CENTER);
        add(infoPanel, BorderLayout.EAST);

        // Update timer
        Timer updateTimer = new Timer(50, e -> {
            compassPanel.repaint();
            updateLabels();
        });
        updateTimer.start();

        pack();
        setMinimumSize(new Dimension(500, 400));
        setLocationRelativeTo(null);
    }

    private JLabel createInfoLabel(String text) {
        JLabel label = new JLabel(text);
        label.setForeground(new Color(0, 255, 100));
        label.setAlignmentX(JLabel.CENTER_ALIGNMENT);
        return label;
    }

    /**
     * Set the VOR demodulator to display data from.
     */
    public void setDemodulator(VORDemodulator demodulator) {
        if (this.demodulator != null) {
            this.demodulator.removeVORListener(this::onVORData);
        }
        this.demodulator = demodulator;
        if (demodulator != null) {
            demodulator.addVORListener(this::onVORData);
        }
    }

    /**
     * Callback for VOR data updates.
     */
    private void onVORData(VORData data) {
        this.currentBearing = data.bearing;
        this.signalStrength = data.signalStrength;
        this.signalValid = data.valid;
    }

    private void updateLabels() {
        if (signalValid) {
            bearingLabel.setText(String.format("%03.0f°", currentBearing));
            bearingLabel.setForeground(new Color(0, 255, 100));
            statusLabel.setText("VALID");
            statusLabel.setForeground(new Color(0, 255, 100));
        } else {
            bearingLabel.setText("---°");
            bearingLabel.setForeground(new Color(100, 100, 100));
            statusLabel.setText("NO SIGNAL");
            statusLabel.setForeground(Color.RED);
        }
        signalLabel.setText(String.format("Signal: %.1f dB", signalStrength));
    }

    @Override
    public void dispose() {
        if (demodulator != null) {
            demodulator.removeVORListener(this::onVORData);
        }
        super.dispose();
    }

    /**
     * Compass display panel with VOR bearing indicator.
     */
    private class CompassPanel extends JPanel {

        private static final long serialVersionUID = 1L;

        private static final Color BACKGROUND = new Color(20, 25, 30);
        private static final Color COMPASS_RING = new Color(60, 70, 80);
        private static final Color COMPASS_TEXT = new Color(200, 200, 200);
        private static final Color TICK_MAJOR = new Color(150, 150, 150);
        private static final Color TICK_MINOR = new Color(80, 80, 80);
        private static final Color NEEDLE_COLOR = new Color(255, 100, 50);
        private static final Color NEEDLE_VALID = new Color(0, 255, 100);
        private static final Color CENTER_DOT = new Color(255, 255, 255);

        public CompassPanel() {
            setBackground(BACKGROUND);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            int w = getWidth();
            int h = getHeight();
            int cx = w / 2;
            int cy = h / 2;
            int radius = Math.min(cx, cy) - 20;

            // Draw compass ring
            g2.setColor(COMPASS_RING);
            g2.setStroke(new BasicStroke(3.0f));
            g2.draw(new Arc2D.Double(cx - radius, cy - radius, radius * 2, radius * 2, 0, 360, Arc2D.OPEN));

            // Draw tick marks and labels
            drawCompassTicks(g2, cx, cy, radius);

            // Draw bearing needle
            drawBearingNeedle(g2, cx, cy, radius - 30);

            // Draw center dot
            g2.setColor(CENTER_DOT);
            g2.fillOval(cx - 5, cy - 5, 10, 10);

            // Draw signal strength arc
            drawSignalArc(g2, cx, cy, radius + 10);

            g2.dispose();
        }

        private void drawCompassTicks(Graphics2D g2, int cx, int cy, int radius) {
            Font majorFont = new Font("Monospaced", Font.BOLD, 14);
            Font minorFont = new Font("Monospaced", Font.PLAIN, 10);
            FontMetrics fmMajor = g2.getFontMetrics(majorFont);
            FontMetrics fmMinor = g2.getFontMetrics(minorFont);

            String[] cardinals = {"N", "E", "S", "W"};
            int[] cardinalAngles = {0, 90, 180, 270};

            for (int deg = 0; deg < 360; deg += 5) {
                double angle = Math.toRadians(deg - 90); // 0 degrees at top
                float cos = (float) Math.cos(angle);
                float sin = (float) Math.sin(angle);

                int tickLen;
                if (deg % 30 == 0) {
                    tickLen = 15;
                    g2.setColor(TICK_MAJOR);
                    g2.setStroke(new BasicStroke(2.0f));
                } else if (deg % 10 == 0) {
                    tickLen = 10;
                    g2.setColor(TICK_MAJOR);
                    g2.setStroke(new BasicStroke(1.5f));
                } else {
                    tickLen = 5;
                    g2.setColor(TICK_MINOR);
                    g2.setStroke(new BasicStroke(1.0f));
                }

                float x1 = cx + cos * (radius - tickLen);
                float y1 = cy + sin * (radius - tickLen);
                float x2 = cx + cos * radius;
                float y2 = cy + sin * radius;
                g2.draw(new Line2D.Float(x1, y1, x2, y2));

                // Draw labels for major ticks
                if (deg % 30 == 0) {
                    String label;
                    boolean isCardinal = false;

                    for (int i = 0; i < cardinalAngles.length; i++) {
                        if (deg == cardinalAngles[i]) {
                            label = cardinals[i];
                            isCardinal = true;
                            g2.setFont(majorFont);
                            g2.setColor(COMPASS_TEXT);
                            int labelW = fmMajor.stringWidth(label);
                            int labelH = fmMajor.getAscent();
                            float lx = cx + cos * (radius - 30) - labelW / 2.0f;
                            float ly = cy + sin * (radius - 30) + labelH / 3.0f;
                            g2.drawString(label, lx, ly);
                            break;
                        }
                    }

                    if (!isCardinal) {
                        label = String.valueOf(deg);
                        g2.setFont(minorFont);
                        g2.setColor(new Color(150, 150, 150));
                        int labelW = fmMinor.stringWidth(label);
                        int labelH = fmMinor.getAscent();
                        float lx = cx + cos * (radius - 28) - labelW / 2.0f;
                        float ly = cy + sin * (radius - 28) + labelH / 3.0f;
                        g2.drawString(label, lx, ly);
                    }
                }
            }
        }

        private void drawBearingNeedle(Graphics2D g2, int cx, int cy, int length) {
            AffineTransform oldTransform = g2.getTransform();

            // Rotate to bearing angle (0 = North = top)
            double angle = Math.toRadians(currentBearing);
            g2.translate(cx, cy);
            g2.rotate(angle);

            // Draw needle
            Path2D needle = new Path2D.Double();
            needle.moveTo(0, -length);           // Tip pointing outward
            needle.lineTo(-8, 20);               // Left base
            needle.lineTo(0, 10);                // Center notch
            needle.lineTo(8, 20);                // Right base
            needle.closePath();

            // Fill with gradient based on validity
            if (signalValid) {
                g2.setColor(NEEDLE_VALID);
            } else {
                g2.setColor(NEEDLE_COLOR.darker());
            }
            g2.fill(needle);

            // Draw outline
            g2.setColor(signalValid ? NEEDLE_VALID.brighter() : NEEDLE_COLOR);
            g2.setStroke(new BasicStroke(1.5f));
            g2.draw(needle);

            // Draw tail
            Path2D tail = new Path2D.Double();
            tail.moveTo(0, length * 0.3);
            tail.lineTo(-5, 15);
            tail.lineTo(5, 15);
            tail.closePath();
            g2.setColor(new Color(100, 100, 120));
            g2.fill(tail);

            g2.setTransform(oldTransform);
        }

        private void drawSignalArc(Graphics2D g2, int cx, int cy, int radius) {
            // Draw signal strength as an arc around the compass
            float normalizedSignal = Math.max(0, Math.min(1, (signalStrength + 80) / 60)); // -80 to -20 dB range
            int arcAngle = (int) (normalizedSignal * 180);

            // Background arc
            g2.setColor(new Color(40, 40, 45));
            g2.setStroke(new BasicStroke(6.0f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.draw(new Arc2D.Double(cx - radius, cy - radius, radius * 2, radius * 2, 180, 180, Arc2D.OPEN));

            // Signal arc
            Color signalColor;
            if (normalizedSignal > 0.6) {
                signalColor = new Color(0, 200, 100);
            } else if (normalizedSignal > 0.3) {
                signalColor = new Color(200, 200, 0);
            } else {
                signalColor = new Color(200, 50, 50);
            }
            g2.setColor(signalColor);
            g2.draw(new Arc2D.Double(cx - radius, cy - radius, radius * 2, radius * 2, 180, arcAngle, Arc2D.OPEN));
        }
    }

    /**
     * Create and show a VOR display window for the given demodulator.
     */
    public static VORDisplayPanel showForDemodulator(VORDemodulator demodulator) {
        VORDisplayPanel panel = new VORDisplayPanel();
        panel.setDemodulator(demodulator);
        SwingUtilities.invokeLater(() -> panel.setVisible(true));
        return panel;
    }
}

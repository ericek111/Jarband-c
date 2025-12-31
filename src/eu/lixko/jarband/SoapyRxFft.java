package eu.lixko.jarband;

import java.awt.BorderLayout;
import java.awt.GridLayout;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;

import javax.sound.sampled.LineUnavailableException;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JLayeredPane;
import javax.swing.JPanel;
import javax.swing.JSlider;
import javax.swing.JSpinner;
import javax.swing.OverlayLayout;
import javax.swing.SpinnerListModel;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;

import eu.lixko.jarband.audio.AudioOutput;
import eu.lixko.jarband.dsp.ComplexSampleBlock;
import eu.lixko.jarband.dsp.VFOManager;
import eu.lixko.jarband.gui.FrequencyConverter;
import eu.lixko.jarband.gui.SettingsPanel;
import eu.lixko.jarband.gui.VFOOverlayPanel;
import eu.lixko.jarband.gui.VFOPanel;
import eu.lixko.jarband.gui.WaterfallPanel;
import eu.lixko.jarband.swing.RangeSlider;
import eu.lixko.jsoapy.soapy.Converters_h;
import eu.lixko.jsoapy.soapy.Errors_h;
import eu.lixko.jsoapy.soapy.SoapySDRConverterFunction;
import eu.lixko.jsoapy.soapy.SoapySDRDevice;
import eu.lixko.jsoapy.soapy.SoapySDRDeviceDirection;
import eu.lixko.jsoapy.soapy.SoapySDRStream;
import eu.lixko.jsoapy.soapy.StreamFormat;
import eu.lixko.jsoapy.util.NativeUtils;

/**
 * Main application window for Jarband SDR.
 *
 * Architecture:
 * - FrequencyConverter: Single source of truth for frequency/zoom/pan
 * - WaterfallPanel: FFT waterfall display (no VFO knowledge)
 * - VFOOverlayPanel: Transparent overlay for VFO display/interaction
 * - VFOPanel: Side panel for VFO settings (SDR++ style)
 * - VFOManager: Manages VFO collection and audio processing
 */
@SuppressWarnings("serial")
public class SoapyRxFft extends JFrame {

    public static final int MAX_FFT_SIZE = 65536 * 2 * 2;
    public static final int AUDIO_SAMPLE_RATE = 48000;

    private final FrequencyConverter freqConverter;
    private final WaterfallPanel waterfall;
    private final VFOOverlayPanel vfoOverlay;
    private final VFOPanel vfoPanel;
    private final VFOManager vfoManager;
    private final AudioOutput audioOutput;

    private final double sampleRate = 10_000_000.0;
    private final double centerFrequency = 100_000_000.0;

    public SoapyRxFft(FFT fftGen) {
        setTitle("Jarband SDR");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

        // Create shared frequency converter
        freqConverter = new FrequencyConverter(sampleRate, centerFrequency, 1800);

        // Create waterfall (no VFO knowledge)
        waterfall = new WaterfallPanel(freqConverter, 1800, 960);

        // Create VFO overlay (transparent, on top of waterfall)
        vfoOverlay = new VFOOverlayPanel(freqConverter);

        // Create VFO manager and connect to overlay
        vfoManager = new VFOManager(sampleRate, AUDIO_SAMPLE_RATE);
        vfoOverlay.setVFOManager(vfoManager);

        // Create VFO panel (side panel)
        vfoPanel = new VFOPanel(freqConverter);
        vfoPanel.setVFOManager(vfoManager);

        // Create audio output
        audioOutput = new AudioOutput(AUDIO_SAMPLE_RATE, true);

        // Layout: Overlay waterfall and VFO overlay using JLayeredPane
        JPanel waterfallContainer = new JPanel();
        waterfallContainer.setLayout(new OverlayLayout(waterfallContainer));
        vfoOverlay.setAlignmentX(0.0f);
        vfoOverlay.setAlignmentY(0.0f);
        waterfall.setAlignmentX(0.0f);
        waterfall.setAlignmentY(0.0f);
        waterfallContainer.add(vfoOverlay);  // On top
        waterfallContainer.add(waterfall);   // Below

        add(waterfallContainer, BorderLayout.CENTER);
        add(vfoPanel, BorderLayout.EAST);
        add(createControlPanel(fftGen), BorderLayout.SOUTH);

        pack();
        startAudio();
    }

    private JPanel createControlPanel(FFT fftGen) {
        // FFT size selector
        ArrayList<Integer> sizes = new ArrayList<>();
        for (int i = 4096; i <= MAX_FFT_SIZE; i *= 2) {
            sizes.add(i);
        }
        JSpinner sizeSpinner = new JSpinner(new SpinnerListModel(sizes));
        sizeSpinner.setValue(MAX_FFT_SIZE);
        sizeSpinner.addChangeListener(e -> fftGen.setFftSize((Integer) sizeSpinner.getValue()));

        // Offset slider
        JSlider offsetSlider = new JSlider(-1000, 1000, 0);
        offsetSlider.addChangeListener(e -> {
            waterfall.setViewOffset(offsetSlider.getValue() / 1000d);
            offsetSlider.setValue((int) (waterfall.getViewOffset() * 1000));
        });

        // Zoom slider
        JSlider zoomSlider = new JSlider(0, 1000, 1000);
        zoomSlider.addChangeListener(e -> {
            waterfall.setZoomLevel(zoomSlider.getValue() / 1000d);
            offsetSlider.setValue((int) (waterfall.getViewOffset() * 1000));
        });
        waterfall.setZoomLevel(1.0);

        // Min/Max range slider
        RangeSlider rangeSlider = new RangeSlider(JSlider.HORIZONTAL, -160, 10, -110);
        rangeSlider.setUpperValue(-60);
        JLabel minLabel = new JLabel("");
        JLabel maxLabel = new JLabel("");

        ChangeListener rangeListener = e -> {
            waterfall.setMinValue(rangeSlider.getValue());
            waterfall.setMaxValue(rangeSlider.getUpperValue());
            minLabel.setText("   " + rangeSlider.getValue());
            maxLabel.setText(rangeSlider.getUpperValue() + "   ");
        };
        rangeListener.stateChanged(null);
        rangeSlider.addChangeListener(rangeListener);

        JPanel rangePanel = new JPanel(new BorderLayout(40, 0));
        rangePanel.add(minLabel, BorderLayout.WEST);
        rangePanel.add(rangeSlider, BorderLayout.CENTER);
        rangePanel.add(maxLabel, BorderLayout.EAST);

        JPanel controls = new JPanel(new GridLayout(4, 2));
        controls.add(new JLabel("Size:"));
        controls.add(sizeSpinner);
        controls.add(new JLabel("Offset:"));
        controls.add(offsetSlider);
        controls.add(new JLabel("Zoom:"));
        controls.add(zoomSlider);
        controls.add(rangePanel);

        JLabel help = new JLabel("  Double-click: Create VFO | Drag center: Retune | Drag edges: Resize | Right-click: Delete");

        JPanel panel = new JPanel(new BorderLayout());
        panel.add(controls, BorderLayout.CENTER);
        panel.add(help, BorderLayout.SOUTH);

        return panel;
    }

    private void startAudio() {
        try {
            audioOutput.start();
            System.out.println("Audio: " + AUDIO_SAMPLE_RATE + " Hz stereo");
        } catch (LineUnavailableException e) {
            System.err.println("Audio failed: " + e.getMessage());
        }
    }

    public WaterfallPanel getWaterfall() { return waterfall; }
    public VFOManager getVFOManager() { return vfoManager; }
    public AudioOutput getAudioOutput() { return audioOutput; }
    public FrequencyConverter getFrequencyConverter() { return freqConverter; }

    public static void main(String[] args) {
        NativeUtils.loadLibrary();

        FFT fftGen = new FFT(MAX_FFT_SIZE);
        SoapyRxFft frame = new SoapyRxFft(fftGen);
        frame.setVisible(true);

        Thread.ofVirtual().start(() -> runSdrLoop(frame, fftGen));
    }

    private static void runSdrLoop(SoapyRxFft frame, FFT fftGen) {
        SoapySDRDevice device = SoapySDRDevice.makeStrArgs("");

        JFrame settingsFrame = new JFrame("SDR Settings");
        settingsFrame.add(new SettingsPanel(device));
        settingsFrame.pack();
        settingsFrame.setVisible(true);

        double sampleRate = frame.sampleRate;
        double centerFrequency = frame.centerFrequency;

        System.out.println(device.listSampleRates(SoapySDRDeviceDirection.RX, 0));
        device.setSampleRate(SoapySDRDeviceDirection.RX, 0, sampleRate);
        device.setFrequency(SoapySDRDeviceDirection.RX, 0, centerFrequency);
        System.out.println("Sample rate: " + device.getSampleRate(SoapySDRDeviceDirection.RX, 0));
        System.out.println("Center frequency: " + device.getFrequency(SoapySDRDeviceDirection.RX, 0));

        SoapySDRStream stream = device.setupStream(SoapySDRDeviceDirection.RX, StreamFormat.CS16, null, null);
        System.out.println("Block size: " + stream.getBlockSize());
        stream.activateStream();

        boolean DMA = true;
        MemorySegment convFunc = Converters_h.SoapySDRConverter_getFunction(
                (DMA ? stream.getNativeFormat(0).format() : stream.getFormat()).addr(),
                StreamFormat.CF32.addr());

        int streamSampleSize = (DMA ? stream.getNativeFormat(0).format() : stream.getFormat()).byteSize();

        // VFO processing buffer
        int vfoBufferSize = 4096;
        Arena vfoArena = Arena.ofShared();
        MemorySegment vfoStorage = vfoArena.allocate((long) vfoBufferSize * Float.BYTES * 2);
        ComplexSampleBlock vfoBlock = new ComplexSampleBlock(vfoStorage);
        int vfoBufferPos = 0;

        VFOManager vfoManager = frame.getVFOManager();
        AudioOutput audioOutput = frame.getAudioOutput();
        WaterfallPanel waterfall = frame.getWaterfall();

        long t1 = System.nanoTime();
        long totalBytes = 0;
        long batches = 0;
        int lines = 0;
        long fftInPos = 0;

        while (true) {
            int readElems = DMA ? stream.acquireReadBuffer(1000000) : stream.readStream(1000000);
            if (readElems < 0) {
                System.out.println("Read error: " + Errors_h.fromCode(readElems).name());
                continue;
            }

            MemorySegment inSamples = DMA ? stream.getDirectBuffer(0) : stream.getNormalBuffer(0);
            long inOffset = 0;

            totalBytes += inSamples.byteSize();
            batches++;

            if (System.nanoTime() - t1 > 1_000_000_000) {
                t1 = System.nanoTime();
                System.out.println("Rate: " + totalBytes + " B/s, " + batches + " pkts, " + lines + " lines, " + vfoManager.getVFOCount() + " VFOs");
                totalBytes = 0;
                batches = 0;
                lines = 0;
            }

            int fftSize = (int) fftGen.getSize();

            while (inOffset < inSamples.byteSize()) {
                long leftSamples = (inSamples.byteSize() - inOffset) / streamSampleSize;
                long copyCount = Math.max(0, Math.min(fftSize - fftInPos, leftSamples));

                SoapySDRConverterFunction.invokeLongs(convFunc,
                        inSamples.address() + inOffset,
                        fftGen.fft_in.address() + fftInPos * Float.BYTES * 2,
                        copyCount, 1.0);

                // VFO processing
                if (vfoManager.getVFOCount() > 0) {
                    long vfoLeft = copyCount;
                    long vfoInOffset = inOffset;

                    while (vfoLeft > 0) {
                        int toCopy = (int) Math.min(vfoLeft, vfoBufferSize - vfoBufferPos);
                        if (toCopy > 0) {
                            SoapySDRConverterFunction.invokeLongs(convFunc,
                                    inSamples.address() + vfoInOffset,
                                    vfoStorage.address() + (long) vfoBufferPos * Float.BYTES * 2,
                                    toCopy, 1.0);
                            vfoBufferPos += toCopy;
                            vfoLeft -= toCopy;
                            vfoInOffset += (long) toCopy * streamSampleSize;
                        }

                        if (vfoBufferPos >= vfoBufferSize) {
                            vfoBlock.setSampleCount(vfoBufferPos);
                            var audio = vfoManager.processAll(vfoBlock);
                            if (audio.length > 0) {
                                audioOutput.write(audio.samples, audio.length);
                            }
                            vfoBufferPos = 0;
                        }
                    }
                }

                fftInPos += copyCount;
                inOffset += copyCount * streamSampleSize;

                if (fftInPos >= fftSize) {
                    fftInPos = 0;
                    fftGen.execute();
                    waterfall.addLine(fftGen);
                    lines++;
                }
            }

            if (DMA) stream.releaseReadBuffer();
        }
    }
}

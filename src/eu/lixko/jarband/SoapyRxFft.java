package eu.lixko.jarband;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;

import javax.sound.sampled.LineUnavailableException;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JSlider;
import javax.swing.JSpinner;
import javax.swing.SpinnerListModel;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;

import eu.lixko.jarband.audio.AudioOutput;
import eu.lixko.jarband.dsp.ComplexSampleBlock;
import eu.lixko.jarband.dsp.VFO;
import eu.lixko.jarband.dsp.VFOManager;
import eu.lixko.jarband.gui.SettingsPanel;
import eu.lixko.jarband.gui.VFOOverlayHandler;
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

@SuppressWarnings("serial")
public class SoapyRxFft extends JFrame {

	public final static int MAX_FFT_SIZE = 65536 * 2 * 2;// * 2 * 2; // * 2 * 2;
	public final static int AUDIO_SAMPLE_RATE = 48000;

	WaterfallPanel waterfall;
	VFOManager vfoManager;
	VFOPanel vfoPanel;
	AudioOutput audioOutput;
	double sampleRate = 10_000_000.0;
	double centerFrequency = 100_000_000.0;

	public SoapyRxFft(FFT fftGen) {
		setTitle("Jarband SDR - FFT Waterfall");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        waterfall = new WaterfallPanel(1800, 960);
        waterfall.enableMouse();

        // Initialize VFO manager and audio output
        vfoManager = new VFOManager(sampleRate, AUDIO_SAMPLE_RATE);
        audioOutput = new AudioOutput(AUDIO_SAMPLE_RATE, true); // Stereo output

        // Initialize VFO panel
        vfoPanel = new VFOPanel(vfoManager);
        vfoPanel.setCenterFrequency(centerFrequency);

        // Create VFO overlay handler - connects waterfall display with VFO interaction
        VFOOverlayHandler overlayHandler = new VFOOverlayHandler(
            vfoManager,
            new VFOOverlayHandler.FrequencyConverter() {
                @Override
                public double pixelToFrequencyOffset(int pixelX) {
                    return WaterfallPanel.calculateFrequencyOffset(
                        pixelX, waterfall.getWidth(), sampleRate,
                        waterfall.getOffsetFactor(), waterfall.getZoomFactor());
                }
                @Override
                public int frequencyOffsetToPixel(double frequencyOffset) {
                    double normalizedFreq = frequencyOffset / (sampleRate / 2.0);
                    double viewLeft = waterfall.getOffsetFactor() - waterfall.getZoomFactor();
                    double normalizedX = (normalizedFreq - viewLeft) / (2.0 * waterfall.getZoomFactor());
                    return (int) (normalizedX * waterfall.getWidth());
                }
                @Override
                public double pixelDeltaToFrequency(int deltaPixels) {
                    double viewWidth = 2.0 * waterfall.getZoomFactor() * (sampleRate / 2.0);
                    return (deltaPixels / (double) waterfall.getWidth()) * viewWidth;
                }
            },
            waterfall
        );

        // Set up VFO creation listener
        overlayHandler.setCreationListener(frequencyOffset -> {
            VFO newVfo = vfoManager.createVFO(frequencyOffset, vfoPanel.getDefaultDemodType());
            if (newVfo != null) {
                vfoManager.setSelectedVFO(newVfo);
            }
        });

        waterfall.setOverlayHandler(overlayHandler);

        add(waterfall, BorderLayout.CENTER);
        add(vfoPanel, BorderLayout.EAST);

        // ========== FFT Controls ==========
        JLabel sizeLabel = new JLabel("Size: ");
        ArrayList<Integer> spinnerSizes = new ArrayList<>();
        for (int i = 4096; i <= MAX_FFT_SIZE; i *= 2) {
        	spinnerSizes.add(i);
        }
        var sizeSpinnerModel = new SpinnerListModel(spinnerSizes);

        JSpinner sizeSelector = new JSpinner(sizeSpinnerModel);
        sizeSelector.setValue(MAX_FFT_SIZE);
        JSlider offsetSlider = new JSlider(JSlider.HORIZONTAL, -1000, 1000, 0);
        JLabel offsetLabel = new JLabel("Offset: ");
        JSlider zoomSlider = new JSlider(JSlider.HORIZONTAL, 0, 1000, 1000);
        JLabel zoomLabel = new JLabel("Zoom: ");

        JPanel minmaxPanel = new JPanel(new BorderLayout(40, 0));
        JLabel minLabel = new JLabel("");
        JLabel maxLabel = new JLabel("");
        RangeSlider rangeSlider = new RangeSlider(JSlider.HORIZONTAL, -160, 10, -110);
        rangeSlider.setUpperValue(-60);
        minmaxPanel.add(minLabel, BorderLayout.WEST);
        minmaxPanel.add(rangeSlider, BorderLayout.CENTER);
        minmaxPanel.add(maxLabel, BorderLayout.EAST);
        waterfall.setZoomLevel(1.0);
        ChangeListener rangeChangeListener = (ChangeEvent e) -> {
            waterfall.setMinValue(rangeSlider.getValue());
            waterfall.setMaxValue(rangeSlider.getUpperValue());
            minLabel.setText("   " + rangeSlider.getValue());
            maxLabel.setText(rangeSlider.getUpperValue() + "   ");
        };
        rangeChangeListener.stateChanged(null);
        rangeSlider.addChangeListener(rangeChangeListener);

        sizeSelector.addChangeListener((ChangeEvent e) -> {
        	fftGen.setFftSize((Integer) sizeSelector.getValue());
        });

        offsetSlider.addChangeListener((ChangeEvent e) -> {
            waterfall.setViewOffset(offsetSlider.getValue() / 1000d, true);
            offsetSlider.setValue((int) (waterfall.getViewOffset() * 1000d));
        });

        zoomSlider.addChangeListener((ChangeEvent e) -> {
            waterfall.setZoomLevel(zoomSlider.getValue() / 1000d);
            offsetSlider.setValue((int) (waterfall.getViewOffset() * 1000d));
        });

        JPanel fftControls = new JPanel();
        fftControls.setLayout(new GridLayout(5, 2));
        fftControls.add(sizeLabel);
        fftControls.add(sizeSelector);

        fftControls.add(offsetLabel);
        fftControls.add(offsetSlider);
        fftControls.add(zoomLabel);
        fftControls.add(zoomSlider);
        fftControls.add(minmaxPanel);

        // ========== Audio Controls ==========
        JPanel audioControls = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 5));

        // Master volume slider
        JLabel volumeLabel = new JLabel("Master Volume:");
        JSlider volumeSlider = new JSlider(JSlider.HORIZONTAL, 0, 100, 50);
        volumeSlider.addChangeListener(e -> {
            float volume = volumeSlider.getValue() / 100.0f;
            audioOutput.setVolume(volume);
        });

        // Mute button
        JButton muteButton = new JButton("Mute");
        muteButton.addActionListener(e -> {
            audioOutput.toggleMute();
            muteButton.setText(audioOutput.isMuted() ? "Unmute" : "Mute");
        });

        audioControls.add(volumeLabel);
        audioControls.add(volumeSlider);
        audioControls.add(muteButton);

        // ========== Help Label ==========
        JLabel helpLabel = new JLabel("  Double-click: Create VFO | Drag center: Retune | Drag edges: Resize | Right-click: Delete");

        // ========== Bottom Panel ==========
        JPanel bottomPanel = new JPanel(new BorderLayout());
        bottomPanel.add(audioControls, BorderLayout.NORTH);
        bottomPanel.add(fftControls, BorderLayout.CENTER);
        bottomPanel.add(helpLabel, BorderLayout.SOUTH);

        add(bottomPanel, BorderLayout.SOUTH);

        pack();

        // Start audio output
        try {
            audioOutput.start();
            System.out.println("Audio output started: " + AUDIO_SAMPLE_RATE + " Hz stereo");
        } catch (LineUnavailableException e) {
            System.err.println("Failed to start audio output: " + e.getMessage());
        }
	}
	
	public WaterfallPanel getWaterfall() {
		return this.waterfall;
	}

	public VFOManager getVFOManager() {
		return this.vfoManager;
	}

	public AudioOutput getAudioOutput() {
		return this.audioOutput;
	}

	public VFOPanel getVFOPanel() {
		return this.vfoPanel;
	}

	public static void main(String[] args) {
		NativeUtils.loadLibrary();

		FFT fftGen = new FFT(MAX_FFT_SIZE);
		SoapyRxFft frame = new SoapyRxFft(fftGen);
        frame.setVisible(true);

        // Start SDR processing thread
    	Thread.ofVirtual().start(() -> {
    		SoapySDRDevice device = SoapySDRDevice.makeStrArgs("");

    		JFrame settingsFrame = new JFrame("SDR Settings");
            settingsFrame.add(new SettingsPanel(device));
            settingsFrame.pack();
            settingsFrame.setVisible(true);

    		System.out.println(device.listSampleRates(SoapySDRDeviceDirection.RX, 0));
    		device.setSampleRate(SoapySDRDeviceDirection.RX, 0, frame.sampleRate);
    		device.setFrequency(SoapySDRDeviceDirection.RX, 0, frame.centerFrequency);
			System.out.println("Sample rate: " + device.getSampleRate(SoapySDRDeviceDirection.RX, 0));
			System.out.println("Center frequency: " + device.getFrequency(SoapySDRDeviceDirection.RX, 0));

			SoapySDRStream stream = device.setupStream(SoapySDRDeviceDirection.RX, StreamFormat.CS16, null, null);
			System.out.println("Block size: " + stream.getBlockSize() + ", native sample size: " + stream.getNativeFormat(0).format().byteSize() + ", stream sample size: " + stream.getFormat().byteSize());
			stream.activateStream();
			boolean DMA = true;
			MemorySegment convFunction = Converters_h.SoapySDRConverter_getFunction((DMA ? stream.getNativeFormat(0).format() : stream.getFormat()).addr(), StreamFormat.CF32.addr());

			long t1 = System.nanoTime();
			long totalFetched = 0;
			long fftInPos = 0; // samples
			long totalBatches = 0;
			int linesRolled = 0;

			int streamSampleSize = (DMA ? stream.getNativeFormat(0).format().byteSize() : stream.getFormat().byteSize());

			// Buffer for VFO processing - accumulate samples between FFT frames
			int vfoBufferSize = 4096; // Process VFOs in smaller chunks for lower latency
			Arena vfoArena = Arena.ofShared();
			MemorySegment vfoBufferStorage = vfoArena.allocate((long) vfoBufferSize * Float.BYTES * 2);
			ComplexSampleBlock vfoBlock = new ComplexSampleBlock(vfoBufferStorage);
			int vfoBufferPos = 0;

			VFOManager vfoManager = frame.getVFOManager();
			AudioOutput audioOutput = frame.getAudioOutput();

			while (true) {
				int readElems = DMA ? stream.acquireReadBuffer(1000000) : stream.readStream(1000000);
				if (readElems < 0) {
					System.out.println("Error reading: " + Errors_h.fromCode(readElems).name());
					continue;
				}

				MemorySegment inSamples = DMA ? stream.getDirectBuffer(0) : stream.getNormalBuffer(0);
				long inSamplesOffset = 0;

				totalFetched += inSamples.byteSize();
				totalBatches++;

				if (System.nanoTime() - t1 > 1000000000) {
					t1 = System.nanoTime();
					System.out.println("Rate: " + totalFetched + " B / s in " + totalBatches + " packets, lines: " + linesRolled + ", VFOs: " + vfoManager.getVFOCount());
					totalFetched = 0;
					totalBatches = 0;
					linesRolled = 0;
				}

				int fftSize = (int) fftGen.getSize(); // samples
				while (inSamplesOffset < inSamples.byteSize()) {
					long leftSamplesInBuf = (inSamples.byteSize() - inSamplesOffset) / streamSampleSize;
					long shouldCopySamples = Math.max(0, Math.min(fftSize - fftInPos, leftSamplesInBuf));
					SoapySDRConverterFunction.invokeLongs(convFunction, inSamples.address() + inSamplesOffset, fftGen.fft_in.address() + fftInPos * Float.BYTES * 2, shouldCopySamples, 1.0);

					// Also copy to VFO buffer for demodulation
					// Process ALL samples - use separate loop to handle buffer wraparound
					if (vfoManager.getVFOCount() > 0) {
						long vfoSamplesLeft = shouldCopySamples;
						long vfoInOffset = inSamplesOffset;

						while (vfoSamplesLeft > 0) {
							int samplesToCopy = (int) Math.min(vfoSamplesLeft, vfoBufferSize - vfoBufferPos);
							if (samplesToCopy > 0) {
								// Convert and copy to VFO buffer
								SoapySDRConverterFunction.invokeLongs(convFunction,
										inSamples.address() + vfoInOffset,
										vfoBufferStorage.address() + (long) vfoBufferPos * Float.BYTES * 2,
										samplesToCopy, 1.0);
								vfoBufferPos += samplesToCopy;
								vfoSamplesLeft -= samplesToCopy;
								vfoInOffset += (long) samplesToCopy * streamSampleSize;
							}

							// Process VFO buffer when full
							if (vfoBufferPos >= vfoBufferSize) {
								// Process all VFOs and mix audio
								vfoBlock.setSampleCount(vfoBufferPos);
								var audioResult = vfoManager.processAll(vfoBlock);
								if (audioResult.length > 0) {
									audioOutput.write(audioResult.samples, audioResult.length);
								}
								vfoBufferPos = 0;
							}
						}
					}

					fftInPos += shouldCopySamples;
					inSamplesOffset += shouldCopySamples * streamSampleSize;

					if (fftInPos >= fftSize) { // we have filled the FFT input buffer
						fftInPos = 0;
						fftGen.execute();

						frame.getWaterfall().addLine(fftGen);
						linesRolled++;
					}
				}
				if (DMA)
					stream.releaseReadBuffer();
			}
    	});
    }
}


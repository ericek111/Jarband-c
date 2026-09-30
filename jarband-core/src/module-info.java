/** What another SDR program can build on: capture, native bindings, FIR design, Swing views. */
open module JarbandCore {
	requires transitive java.desktop;
	requires transitive jdk.incubator.vector;
	requires JSoapy;
	requires transitive org.tomlj;
	exports eu.lixko.jarband.capture;
	exports eu.lixko.jarband.dsp.fir;
	exports eu.lixko.jarband.fft;
	exports eu.lixko.jarband.swing;
}

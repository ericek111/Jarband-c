package eu.lixko.jarband.fft;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jsoapy.util.NativeUtils;
import eu.lixko.jsoapy.util.NativeUtils.ApiMethod;

public class LiquidDsp {
	static {
		System.loadLibrary("liquid");
	}
	
    private static ApiMethod liquid_firdes_kaiser = new ApiMethod("liquid_firdes_kaiser", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_FLOAT,
        ValueLayout.JAVA_FLOAT,
        ValueLayout.JAVA_FLOAT,
        ValueLayout.ADDRESS
    ));
    public static int liquid_firdes_kaiser(MemorySegment coeffs, float _fc, float _as, float _mu) {
        return (int) NativeUtils.call(liquid_firdes_kaiser, (int) (coeffs.byteSize() / Float.BYTES), _fc, _as, _mu, coeffs);
    }
    
    private static ApiMethod firpfbch_crcf_create = new ApiMethod("firpfbch_crcf_create", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static MemorySegment firpfbch_crcf_create(int _type, int _M, int _p, MemorySegment _h) {
        return (MemorySegment) NativeUtils.call(firpfbch_crcf_create, _type, _M, _p, _h);
    }
    
    private static ApiMethod firpfbch_crcf_create_kaiser = new ApiMethod("firpfbch_crcf_create_kaiser", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_FLOAT
    ));
    public static MemorySegment firpfbch_crcf_create_kaiser(int _type, int _M, int _m, float _As) {
        return (MemorySegment) NativeUtils.call(firpfbch_crcf_create_kaiser, _type, _M, _m, _As);
    }
    
    private static ApiMethod firpfbch_crcf_synthesizer_execute = new ApiMethod("firpfbch_crcf_synthesizer_execute", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS
    ));
    public static int firpfbch_crcf_synthesizer_execute(MemorySegment _q, MemorySegment _x, MemorySegment _y) {
        return (int) NativeUtils.call(firpfbch_crcf_synthesizer_execute, _q, _x, _y);
    }

    private static ApiMethod firpfbch_crcf_analyzer_execute = new ApiMethod("firpfbch_crcf_analyzer_execute", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS
    ));
    public static int firpfbch_crcf_analyzer_execute(MemorySegment _q, MemorySegment _x, MemorySegment _y) {
        return (int) NativeUtils.call(firpfbch_crcf_analyzer_execute, _q, _x, _y);
    }
    
    private static ApiMethod firpfbch2_crcf_create = new ApiMethod("firpfbch2_crcf_create", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static MemorySegment firpfbch2_crcf_create(int _type, int _M, int _m, MemorySegment _h) {
        return (MemorySegment) NativeUtils.call(firpfbch2_crcf_create, _type, _M, _m, _h);
    }

    private static ApiMethod firpfbch2_crcf_create_kaiser = new ApiMethod("firpfbch2_crcf_create_kaiser", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_FLOAT
    ));
    public static MemorySegment firpfbch2_crcf_create_kaiser(int _type, int _M, int _m, float _As) {
        return (MemorySegment) NativeUtils.call(firpfbch2_crcf_create_kaiser, _type, _M, _m, _As);
    }

    private static ApiMethod firpfbch2_crcf_copy = new ApiMethod("firpfbch2_crcf_copy", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS
    ));
    public static MemorySegment firpfbch2_crcf_copy(MemorySegment _q) {
        return (MemorySegment) NativeUtils.call(firpfbch2_crcf_copy, _q);
    }

    private static ApiMethod firpfbch2_crcf_destroy = new ApiMethod("firpfbch2_crcf_destroy", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int firpfbch2_crcf_destroy(MemorySegment _q) {
        return (int) NativeUtils.call(firpfbch2_crcf_destroy, _q);
    }

    private static ApiMethod firpfbch2_crcf_reset = new ApiMethod("firpfbch2_crcf_reset", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int firpfbch2_crcf_reset(MemorySegment _q) {
        return (int) NativeUtils.call(firpfbch2_crcf_reset, _q);
    }

    private static ApiMethod firpfbch2_crcf_print = new ApiMethod("firpfbch2_crcf_print", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int firpfbch2_crcf_print(MemorySegment _q) {
        return (int) NativeUtils.call(firpfbch2_crcf_print, _q);
    }

    private static ApiMethod firpfbch2_crcf_get_type = new ApiMethod("firpfbch2_crcf_get_type", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int firpfbch2_crcf_get_type(MemorySegment _q) {
        return (int) NativeUtils.call(firpfbch2_crcf_get_type, _q);
    }

    private static ApiMethod firpfbch2_crcf_get_M = new ApiMethod("firpfbch2_crcf_get_M", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int firpfbch2_crcf_get_M(MemorySegment _q) {
        return (int) NativeUtils.call(firpfbch2_crcf_get_M, _q);
    }

    private static ApiMethod firpfbch2_crcf_get_m = new ApiMethod("firpfbch2_crcf_get_m", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int firpfbch2_crcf_get_m(MemorySegment _q) {
        return (int) NativeUtils.call(firpfbch2_crcf_get_m, _q);
    }

    private static ApiMethod firpfbch2_crcf_execute = new ApiMethod("firpfbch2_crcf_execute", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS
    ));
    public static int firpfbch2_crcf_execute(MemorySegment _q, MemorySegment _x, MemorySegment _y) {
        return (int) NativeUtils.call(firpfbch2_crcf_execute, _q, _x, _y);
    }

    // ========================================================================
    // Amplitude Modulator/Demodulator (ampmodem) bindings for AM demodulation
    // ========================================================================

    // AM modulation types
    public static final int LIQUID_AMPMODEM_DSB = 0;  // Double side-band (full carrier)
    public static final int LIQUID_AMPMODEM_USB = 1;  // Upper side-band
    public static final int LIQUID_AMPMODEM_LSB = 2;  // Lower side-band

    // ampmodem_create
    private static ApiMethod ampmodem_create = new ApiMethod("ampmodem_create", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_FLOAT,  // modulation index
        ValueLayout.JAVA_INT,    // type (DSB, USB, LSB)
        ValueLayout.JAVA_INT     // suppressed carrier flag
    ));
    public static MemorySegment ampmodem_create(float mod_index, int type, int suppressed_carrier) {
        return (MemorySegment) NativeUtils.call(ampmodem_create, mod_index, type, suppressed_carrier);
    }

    // ampmodem_destroy
    private static ApiMethod ampmodem_destroy = new ApiMethod("ampmodem_destroy", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int ampmodem_destroy(MemorySegment _q) {
        return (int) NativeUtils.call(ampmodem_destroy, _q);
    }

    // ampmodem_reset
    private static ApiMethod ampmodem_reset = new ApiMethod("ampmodem_reset", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int ampmodem_reset(MemorySegment _q) {
        return (int) NativeUtils.call(ampmodem_reset, _q);
    }

    // ampmodem_demodulate - demodulate single sample
    private static ApiMethod ampmodem_demodulate = new ApiMethod("ampmodem_demodulate", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_FLOAT,   // real part of complex input
        ValueLayout.JAVA_FLOAT,   // imag part of complex input
        ValueLayout.ADDRESS       // output float pointer
    ));
    public static int ampmodem_demodulate(MemorySegment _q, float real, float imag, MemorySegment _m) {
        return (int) NativeUtils.call(ampmodem_demodulate, _q, real, imag, _m);
    }

    // ampmodem_demodulate_block - demodulate block of samples
    private static ApiMethod ampmodem_demodulate_block = new ApiMethod("ampmodem_demodulate_block", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,      // complex input array
        ValueLayout.JAVA_INT,     // number of samples
        ValueLayout.ADDRESS       // output float array
    ));
    public static int ampmodem_demodulate_block(MemorySegment _q, MemorySegment _r, int _n, MemorySegment _m) {
        return (int) NativeUtils.call(ampmodem_demodulate_block, _q, _r, _n, _m);
    }

    // ========================================================================
    // Resampler bindings for sample rate conversion
    // ========================================================================

    // msresamp_crcf_create - create arbitrary-rate resampler (complex)
    private static ApiMethod msresamp_crcf_create = new ApiMethod("msresamp_crcf_create", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_FLOAT,   // resampling rate (output/input)
        ValueLayout.JAVA_FLOAT    // filter stop-band attenuation (dB)
    ));
    public static MemorySegment msresamp_crcf_create(float rate, float As) {
        return (MemorySegment) NativeUtils.call(msresamp_crcf_create, rate, As);
    }

    // msresamp_crcf_destroy
    private static ApiMethod msresamp_crcf_destroy = new ApiMethod("msresamp_crcf_destroy", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS
    ));
    public static void msresamp_crcf_destroy(MemorySegment _q) {
        NativeUtils.call(msresamp_crcf_destroy, _q);
    }

    // msresamp_crcf_reset
    private static ApiMethod msresamp_crcf_reset = new ApiMethod("msresamp_crcf_reset", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int msresamp_crcf_reset(MemorySegment _q) {
        return (int) NativeUtils.call(msresamp_crcf_reset, _q);
    }

    // msresamp_crcf_execute - execute resampler on block of samples
    private static ApiMethod msresamp_crcf_execute = new ApiMethod("msresamp_crcf_execute", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,      // input samples (complex float)
        ValueLayout.JAVA_INT,     // number of input samples
        ValueLayout.ADDRESS,      // output samples (complex float)
        ValueLayout.ADDRESS       // pointer to number of output samples written
    ));
    public static void msresamp_crcf_execute(MemorySegment _q, MemorySegment _x, int _nx, MemorySegment _y, MemorySegment _ny) {
        NativeUtils.call(msresamp_crcf_execute, _q, _x, _nx, _y, _ny);
    }

    // msresamp_rrrf_create - create arbitrary-rate resampler (real)
    private static ApiMethod msresamp_rrrf_create = new ApiMethod("msresamp_rrrf_create", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_FLOAT,   // resampling rate (output/input)
        ValueLayout.JAVA_FLOAT    // filter stop-band attenuation (dB)
    ));
    public static MemorySegment msresamp_rrrf_create(float rate, float As) {
        return (MemorySegment) NativeUtils.call(msresamp_rrrf_create, rate, As);
    }

    // msresamp_rrrf_destroy
    private static ApiMethod msresamp_rrrf_destroy = new ApiMethod("msresamp_rrrf_destroy", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS
    ));
    public static void msresamp_rrrf_destroy(MemorySegment _q) {
        NativeUtils.call(msresamp_rrrf_destroy, _q);
    }

    // msresamp_rrrf_execute
    private static ApiMethod msresamp_rrrf_execute = new ApiMethod("msresamp_rrrf_execute", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,      // input samples (real float)
        ValueLayout.JAVA_INT,     // number of input samples
        ValueLayout.ADDRESS,      // output samples (real float)
        ValueLayout.ADDRESS       // pointer to number of output samples written
    ));
    public static void msresamp_rrrf_execute(MemorySegment _q, MemorySegment _x, int _nx, MemorySegment _y, MemorySegment _ny) {
        NativeUtils.call(msresamp_rrrf_execute, _q, _x, _nx, _y, _ny);
    }

    // msresamp_rrrf_reset
    private static ApiMethod msresamp_rrrf_reset = new ApiMethod("msresamp_rrrf_reset", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int msresamp_rrrf_reset(MemorySegment _q) {
        return (int) NativeUtils.call(msresamp_rrrf_reset, _q);
    }

    // ========================================================================
    // AGC (Automatic Gain Control) bindings
    // ========================================================================

    // agc_crcf_create - create AGC object (complex)
    private static ApiMethod agc_crcf_create = new ApiMethod("agc_crcf_create", FunctionDescriptor.of(
        ValueLayout.ADDRESS
    ));
    public static MemorySegment agc_crcf_create() {
        return (MemorySegment) NativeUtils.call(agc_crcf_create);
    }

    // agc_crcf_destroy
    private static ApiMethod agc_crcf_destroy = new ApiMethod("agc_crcf_destroy", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int agc_crcf_destroy(MemorySegment _q) {
        return (int) NativeUtils.call(agc_crcf_destroy, _q);
    }

    // agc_crcf_reset
    private static ApiMethod agc_crcf_reset = new ApiMethod("agc_crcf_reset", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static int agc_crcf_reset(MemorySegment _q) {
        return (int) NativeUtils.call(agc_crcf_reset, _q);
    }

    // agc_crcf_set_bandwidth
    private static ApiMethod agc_crcf_set_bandwidth = new ApiMethod("agc_crcf_set_bandwidth", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_FLOAT
    ));
    public static int agc_crcf_set_bandwidth(MemorySegment _q, float _bt) {
        return (int) NativeUtils.call(agc_crcf_set_bandwidth, _q, _bt);
    }

    // agc_crcf_execute - execute AGC on single sample
    private static ApiMethod agc_crcf_execute = new ApiMethod("agc_crcf_execute", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_FLOAT,   // input real
        ValueLayout.JAVA_FLOAT,   // input imag
        ValueLayout.ADDRESS       // output complex float pointer
    ));
    public static int agc_crcf_execute(MemorySegment _q, float real, float imag, MemorySegment _y) {
        return (int) NativeUtils.call(agc_crcf_execute, _q, real, imag, _y);
    }

    // agc_crcf_execute_block - execute AGC on block of samples
    private static ApiMethod agc_crcf_execute_block = new ApiMethod("agc_crcf_execute_block", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,      // input complex array
        ValueLayout.JAVA_INT,     // number of samples
        ValueLayout.ADDRESS       // output complex array
    ));
    public static int agc_crcf_execute_block(MemorySegment _q, MemorySegment _x, int _n, MemorySegment _y) {
        return (int) NativeUtils.call(agc_crcf_execute_block, _q, _x, _n, _y);
    }

    // agc_crcf_get_rssi - get received signal strength indicator
    private static ApiMethod agc_crcf_get_rssi = new ApiMethod("agc_crcf_get_rssi", FunctionDescriptor.of(
        ValueLayout.JAVA_FLOAT,
        ValueLayout.ADDRESS
    ));
    public static float agc_crcf_get_rssi(MemorySegment _q) {
        return (float) NativeUtils.call(agc_crcf_get_rssi, _q);
    }

    // agc_crcf_get_gain - get current gain value
    private static ApiMethod agc_crcf_get_gain = new ApiMethod("agc_crcf_get_gain", FunctionDescriptor.of(
        ValueLayout.JAVA_FLOAT,
        ValueLayout.ADDRESS
    ));
    public static float agc_crcf_get_gain(MemorySegment _q) {
        return (float) NativeUtils.call(agc_crcf_get_gain, _q);
    }
}

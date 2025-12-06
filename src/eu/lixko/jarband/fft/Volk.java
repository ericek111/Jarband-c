package eu.lixko.jarband.fft;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import eu.lixko.jsoapy.util.NativeUtils;
import eu.lixko.jsoapy.util.NativeUtils.ApiMethod;


public class Volk {
	

	
	
	static {
		System.loadLibrary("volk");
	}
	
	public static ApiMethod volk_32fc_32f_multiply_32fc = new ApiMethod(1, "volk_32fc_32f_multiply_32fc", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT
    ));
    public static void volk_32fc_32f_multiply_32fc(MemorySegment cVector, MemorySegment aVector, MemorySegment bVector, int num_points) {
    	NativeUtils.call(volk_32fc_32f_multiply_32fc, cVector, aVector, bVector, num_points);	
    }
    
	public static ApiMethod volk_32fc_s32f_power_spectrum_32f = new ApiMethod(1, "volk_32fc_s32f_power_spectrum_32f", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_FLOAT,
        ValueLayout.JAVA_INT
    ));
    public static void volk_32fc_s32f_power_spectrum_32f(MemorySegment logPowerOutput, MemorySegment complexFFTInput, float normalizationFactor, int num_points) {
    	NativeUtils.call(volk_32fc_s32f_power_spectrum_32f, logPowerOutput, complexFFTInput, normalizationFactor, num_points);
    }
    
	public static ApiMethod volk_16u_byteswap_get_func_desc = new ApiMethod(1, "volk_16u_byteswap_get_func_desc", FunctionDescriptor.of(
        ValueLayout.ADDRESS
    ));
    public static void volk_16u_byteswap_get_func_desc(MemorySegment logPowerOutput, MemorySegment complexFFTInput, float normalizationFactor, int num_points) {
    	NativeUtils.call(volk_16u_byteswap_get_func_desc, logPowerOutput, complexFFTInput, normalizationFactor, num_points);
    }
    
	public static ApiMethod volk_16u_byteswap = new ApiMethod(1, "volk_16u_byteswap", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT
    ));
    public static void volk_16u_byteswap(MemorySegment intsToSwap, int num_points) {
    	NativeUtils.call(volk_16u_byteswap, intsToSwap, num_points);
    }
    
	public static ApiMethod volk_32fc_s32fc_x2_rotator2_32fc = new ApiMethod(1, "volk_32fc_s32fc_x2_rotator2_32fc", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT
        
    ));
    public static void volk_32fc_s32fc_x2_rotator2_32fc(MemorySegment outVector, MemorySegment inVector, MemorySegment phase_inc, MemorySegment phase, int num_points) {
    	NativeUtils.call(volk_32fc_s32fc_x2_rotator2_32fc, outVector, inVector, phase_inc, phase, num_points);
    }

    // ========================================================================
    // Magnitude functions for AM demodulation and power measurement
    // ========================================================================

    // volk_32fc_magnitude_32f - compute magnitude of complex vector
    public static ApiMethod volk_32fc_magnitude_32f = new ApiMethod(1, "volk_32fc_magnitude_32f", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,  // magnitudeVector (output)
        ValueLayout.ADDRESS,  // complexVector (input)
        ValueLayout.JAVA_INT  // num_points
    ));
    public static void volk_32fc_magnitude_32f(MemorySegment magnitudeVector, MemorySegment complexVector, int num_points) {
        NativeUtils.call(volk_32fc_magnitude_32f, magnitudeVector, complexVector, num_points);
    }

    // volk_32fc_magnitude_squared_32f - compute magnitude squared of complex vector (faster, no sqrt)
    public static ApiMethod volk_32fc_magnitude_squared_32f = new ApiMethod(1, "volk_32fc_magnitude_squared_32f", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,  // magnitudeVector (output)
        ValueLayout.ADDRESS,  // complexVector (input)
        ValueLayout.JAVA_INT  // num_points
    ));
    public static void volk_32fc_magnitude_squared_32f(MemorySegment magnitudeVector, MemorySegment complexVector, int num_points) {
        NativeUtils.call(volk_32fc_magnitude_squared_32f, magnitudeVector, complexVector, num_points);
    }

    // volk_32f_accumulator_s32f - sum all elements in a vector
    public static ApiMethod volk_32f_accumulator_s32f = new ApiMethod(1, "volk_32f_accumulator_s32f", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,  // result (pointer to float output)
        ValueLayout.ADDRESS,  // inputBuffer
        ValueLayout.JAVA_INT  // num_points
    ));
    public static void volk_32f_accumulator_s32f(MemorySegment result, MemorySegment inputBuffer, int num_points) {
        NativeUtils.call(volk_32f_accumulator_s32f, result, inputBuffer, num_points);
    }

    // volk_32f_x2_max_32f - element-wise max of two vectors
    public static ApiMethod volk_32f_x2_max_32f = new ApiMethod(1, "volk_32f_x2_max_32f", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,  // cVector (output)
        ValueLayout.ADDRESS,  // aVector (input)
        ValueLayout.ADDRESS,  // bVector (input)
        ValueLayout.JAVA_INT  // num_points
    ));
    public static void volk_32f_x2_max_32f(MemorySegment cVector, MemorySegment aVector, MemorySegment bVector, int num_points) {
        NativeUtils.call(volk_32f_x2_max_32f, cVector, aVector, bVector, num_points);
    }

    // volk_32f_index_max_32u - find index of maximum value
    public static ApiMethod volk_32f_index_max_32u = new ApiMethod(1, "volk_32f_index_max_32u", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,  // target (pointer to uint32 output)
        ValueLayout.ADDRESS,  // src (input buffer)
        ValueLayout.JAVA_INT  // num_points
    ));
    public static void volk_32f_index_max_32u(MemorySegment target, MemorySegment src, int num_points) {
        NativeUtils.call(volk_32f_index_max_32u, target, src, num_points);
    }

    // volk_32f_s32f_multiply_32f - multiply vector by scalar
    public static ApiMethod volk_32f_s32f_multiply_32f = new ApiMethod(1, "volk_32f_s32f_multiply_32f", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,  // cVector (output)
        ValueLayout.ADDRESS,  // aVector (input)
        ValueLayout.JAVA_FLOAT,  // scalar
        ValueLayout.JAVA_INT  // num_points
    ));
    public static void volk_32f_s32f_multiply_32f(MemorySegment cVector, MemorySegment aVector, float scalar, int num_points) {
        NativeUtils.call(volk_32f_s32f_multiply_32f, cVector, aVector, scalar, num_points);
    }

    // volk_32f_stddev_and_mean_32f_x2 - compute standard deviation and mean
    public static ApiMethod volk_32f_stddev_and_mean_32f_x2 = new ApiMethod(1, "volk_32f_stddev_and_mean_32f_x2", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS,  // stddev (output pointer)
        ValueLayout.ADDRESS,  // mean (output pointer)
        ValueLayout.ADDRESS,  // inputBuffer
        ValueLayout.JAVA_INT  // num_points
    ));
    public static void volk_32f_stddev_and_mean_32f_x2(MemorySegment stddev, MemorySegment mean, MemorySegment inputBuffer, int num_points) {
        NativeUtils.call(volk_32f_stddev_and_mean_32f_x2, stddev, mean, inputBuffer, num_points);
    }

	/**
	VOLK's lv_32fc_t type should be, according to LuaRadio, binary compatible with this (which would imply that its typedef origin `std::complex<float>`, is also this):
	
		typedef struct complex_float32 {
		    float real;
		    float imag;
		} complex_float32_t;
	*/
    public static class lv_32fc_t {
    	public final MemorySegment data;
    	
    	public lv_32fc_t(float real, float imag) {
    		// data = Arena.ofAuto().allocate(ValueLayout.JAVA_FLOAT, (int) 2); // NoSuchMethodError ?????????
    		data = Arena.ofAuto().allocate(Float.BYTES * 2);
    		data.setAtIndex(ValueLayout.JAVA_FLOAT, 0, real);
    		data.setAtIndex(ValueLayout.JAVA_FLOAT, 1, imag);
    	}
    	
    	public float real() {
    		return this.data.getAtIndex(ValueLayout.JAVA_FLOAT, 0);
    	}
    	
    	public float imag() {
    		return this.data.getAtIndex(ValueLayout.JAVA_FLOAT, 1);
    	}
    	
    	public MemorySegment address() {
    		return this.data;
    	}
    }
    
    
	    
}

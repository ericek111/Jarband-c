package eu.lixko.jarband.fft;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;

import eu.lixko.jsoapy.util.NativeUtils;
import eu.lixko.jsoapy.util.NativeUtils.ApiMethod;

/**
 * Java bindings for the Opus audio codec library.
 * Used for encoding demodulated AM audio from VHF airband channels.
 */
public class Opus {

    static {
        System.loadLibrary("opus");
    }

    // Opus application types
    public static final int OPUS_APPLICATION_VOIP = 2048;
    public static final int OPUS_APPLICATION_AUDIO = 2049;
    public static final int OPUS_APPLICATION_RESTRICTED_LOWDELAY = 2051;

    // Opus error codes
    public static final int OPUS_OK = 0;
    public static final int OPUS_BAD_ARG = -1;
    public static final int OPUS_BUFFER_TOO_SMALL = -2;
    public static final int OPUS_INTERNAL_ERROR = -3;
    public static final int OPUS_INVALID_PACKET = -4;
    public static final int OPUS_UNIMPLEMENTED = -5;
    public static final int OPUS_INVALID_STATE = -6;
    public static final int OPUS_ALLOC_FAIL = -7;

    // Opus encoder CTL requests
    public static final int OPUS_SET_BITRATE_REQUEST = 4002;
    public static final int OPUS_GET_BITRATE_REQUEST = 4003;
    public static final int OPUS_SET_COMPLEXITY_REQUEST = 4010;
    public static final int OPUS_SET_VBR_REQUEST = 4006;
    public static final int OPUS_SET_SIGNAL_REQUEST = 4024;
    public static final int OPUS_SIGNAL_VOICE = 3001;
    public static final int OPUS_SIGNAL_MUSIC = 3002;

    // opus_encoder_get_size
    private static ApiMethod opus_encoder_get_size = new ApiMethod("opus_encoder_get_size", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT
    ));
    public static int opus_encoder_get_size(int channels) {
        return (int) NativeUtils.call(opus_encoder_get_size, channels);
    }

    // opus_encoder_create
    private static ApiMethod opus_encoder_create = new ApiMethod("opus_encoder_create", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS
    ));
    public static MemorySegment opus_encoder_create(int Fs, int channels, int application, MemorySegment error) {
        return (MemorySegment) NativeUtils.call(opus_encoder_create, Fs, channels, application, error);
    }

    // opus_encoder_init
    private static ApiMethod opus_encoder_init = new ApiMethod("opus_encoder_init", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT
    ));
    public static int opus_encoder_init(MemorySegment st, int Fs, int channels, int application) {
        return (int) NativeUtils.call(opus_encoder_init, st, Fs, channels, application);
    }

    // opus_encode_float
    private static ApiMethod opus_encode_float = new ApiMethod("opus_encode_float", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT
    ));
    public static int opus_encode_float(MemorySegment st, MemorySegment pcm, int frame_size, MemorySegment data, int max_data_bytes) {
        return (int) NativeUtils.call(opus_encode_float, st, pcm, frame_size, data, max_data_bytes);
    }

    // opus_encode (for 16-bit PCM)
    private static ApiMethod opus_encode = new ApiMethod("opus_encode", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT
    ));
    public static int opus_encode(MemorySegment st, MemorySegment pcm, int frame_size, MemorySegment data, int max_data_bytes) {
        return (int) NativeUtils.call(opus_encode, st, pcm, frame_size, data, max_data_bytes);
    }

    // opus_encoder_destroy
    private static ApiMethod opus_encoder_destroy = new ApiMethod("opus_encoder_destroy", FunctionDescriptor.ofVoid(
        ValueLayout.ADDRESS
    ));
    public static void opus_encoder_destroy(MemorySegment st) {
        NativeUtils.call(opus_encoder_destroy, st);
    }

    // opus_encoder_ctl - generic CTL interface (for setting bitrate, complexity, etc.)
    private static ApiMethod opus_encoder_ctl_int = new ApiMethod("opus_encoder_ctl", FunctionDescriptor.of(
        ValueLayout.JAVA_INT,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT,
        ValueLayout.JAVA_INT
    ));
    public static int opus_encoder_ctl_set(MemorySegment st, int request, int value) {
        return (int) NativeUtils.call(opus_encoder_ctl_int, st, request, value);
    }

    // opus_strerror
    private static ApiMethod opus_strerror = new ApiMethod("opus_strerror", FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_INT
    ));
    public static String opus_strerror(int error) {
        MemorySegment str = (MemorySegment) NativeUtils.call(opus_strerror, error);
        return NativeUtils.segmentToString(str, 256);
    }

    // opus_get_version_string
    private static ApiMethod opus_get_version_string = new ApiMethod("opus_get_version_string", FunctionDescriptor.of(
        ValueLayout.ADDRESS
    ));
    public static String opus_get_version_string() {
        MemorySegment str = (MemorySegment) NativeUtils.call(opus_get_version_string);
        return NativeUtils.segmentToString(str, 256);
    }

    /**
     * Helper class for managing an Opus encoder instance.
     */
    public static class Encoder implements AutoCloseable {
        private MemorySegment encoder;
        private final int sampleRate;
        private final int channels;
        private final Arena arena;

        public Encoder(int sampleRate, int channels, int application) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.arena = Arena.ofConfined();

            MemorySegment error = arena.allocate(ValueLayout.JAVA_INT);
            this.encoder = opus_encoder_create(sampleRate, channels, application, error);

            int errorCode = error.get(ValueLayout.JAVA_INT, 0);
            if (errorCode != OPUS_OK) {
                throw new RuntimeException("Failed to create Opus encoder: " + opus_strerror(errorCode));
            }
        }

        public void setBitrate(int bitrate) {
            int result = opus_encoder_ctl_set(encoder, OPUS_SET_BITRATE_REQUEST, bitrate);
            if (result != OPUS_OK) {
                throw new RuntimeException("Failed to set bitrate: " + opus_strerror(result));
            }
        }

        public void setComplexity(int complexity) {
            int result = opus_encoder_ctl_set(encoder, OPUS_SET_COMPLEXITY_REQUEST, complexity);
            if (result != OPUS_OK) {
                throw new RuntimeException("Failed to set complexity: " + opus_strerror(result));
            }
        }

        public void setVBR(boolean enabled) {
            int result = opus_encoder_ctl_set(encoder, OPUS_SET_VBR_REQUEST, enabled ? 1 : 0);
            if (result != OPUS_OK) {
                throw new RuntimeException("Failed to set VBR: " + opus_strerror(result));
            }
        }

        public void setSignal(int signal) {
            int result = opus_encoder_ctl_set(encoder, OPUS_SET_SIGNAL_REQUEST, signal);
            if (result != OPUS_OK) {
                throw new RuntimeException("Failed to set signal type: " + opus_strerror(result));
            }
        }

        public int encode(MemorySegment pcmFloat, int frameSamples, MemorySegment output, int maxBytes) {
            return opus_encode_float(encoder, pcmFloat, frameSamples, output, maxBytes);
        }

        public MemorySegment getEncoder() {
            return encoder;
        }

        public int getSampleRate() {
            return sampleRate;
        }

        public int getChannels() {
            return channels;
        }

        @Override
        public void close() {
            if (encoder != null && !encoder.equals(MemorySegment.NULL)) {
                opus_encoder_destroy(encoder);
                encoder = null;
            }
            arena.close();
        }
    }
}

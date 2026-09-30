interface EncodedAudioChunkInit {
  type: 'key' | 'delta';
  timestamp: number;
  duration?: number;
  data: BufferSource;
}

declare class EncodedAudioChunk {
  constructor(init: EncodedAudioChunkInit);
  readonly byteLength: number;
  readonly timestamp: number;
  readonly duration: number | null;
  copyTo(destination: BufferSource): void;
}

interface AudioDecoderInit {
  output: (frame: AudioData) => void;
  error: (error: DOMException) => void;
}

interface AudioDecoderConfig {
  codec: string;
  sampleRate: number;
  numberOfChannels: number;
}

type CodecState = 'unconfigured' | 'configured' | 'closed';

declare class AudioDecoder {
  readonly state: CodecState;
  readonly decodeQueueSize: number;
  constructor(init: AudioDecoderInit);
  configure(config: AudioDecoderConfig): void;
  decode(chunk: EncodedAudioChunk): void;
  flush(): Promise<void>;
  close(): void;
}

interface AudioDataCopyToOptions {
  planeIndex: number;
}

interface AudioDataInit {
  format: 'f32';
  sampleRate: number;
  numberOfFrames: number;
  numberOfChannels: number;
  timestamp: number;
  data: BufferSource;
}

declare class AudioData {
  constructor(init: AudioDataInit);
  readonly numberOfFrames: number;
  readonly sampleRate: number;
  readonly timestamp: number;
  readonly duration: number | null;
  copyTo(destination: Float32Array, options: AudioDataCopyToOptions): void;
  close(): void;
}

interface AudioEncoderConfig {
  codec: string;
  sampleRate: number;
  numberOfChannels: number;
  bitrate?: number;
}

interface AudioEncoderInit {
  output: (chunk: EncodedAudioChunk, metadata?: EncodedAudioChunkMetadata) => void;
  error: (error: DOMException) => void;
}

declare class AudioEncoder {
  static isConfigSupported(config: AudioEncoderConfig): Promise<{ supported?: boolean }>;
  readonly state: CodecState;
  readonly encodeQueueSize: number;
  constructor(init: AudioEncoderInit);
  configure(config: AudioEncoderConfig): void;
  encode(data: AudioData): void;
  flush(): Promise<void>;
  close(): void;
}

interface Window {
  AudioDecoder?: typeof AudioDecoder;
  EncodedAudioChunk?: typeof EncodedAudioChunk;
}

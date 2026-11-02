import { stillSignedIn } from '../lib/session';
const LINE_MAGIC = 0x4a425350; // JBSP
const HEADER_BYTES = 48;

export type SpectrumSource = {
  id: number;
  centerHz: number;
  sampleRateHz: number;
  fftSize: number;
  linesPerSecond: number;
};

export type SpectrumChannel = {
  name: string;
  frequencyHz: number;
};

export type SourcesMessage = {
  type: 'spectrum_sources';
  sources: SpectrumSource[];
  maxBins: number;
  channels: SpectrumChannel[];
};

export type SpectrumLine = {
  source: number;
  unixMillis: number;
  /** The low edge of the first bin and the high edge of the last one. */
  startHz: number;
  endHz: number;
  dbOffset: number;
  dbStep: number;
  peak: boolean;
  ffts: number;
  /** One byte per bin: dbOffset + value * dbStep. */
  levels: Uint8Array;
};

export type SpectrumView = {
  source: number;
  startHz: number;
  endHz: number;
  bins: number;
  peak: boolean;
};

export class SpectrumSocket {
  private socket: WebSocket | null = null;
  private closed = false;
  bytesReceived = 0;

  constructor(
    private readonly onSources: (message: SourcesMessage) => void,
    private readonly onLine: (line: SpectrumLine) => void,
    private readonly onStatus: (status: string) => void
  ) {
    this.connect();
  }

  private connect() {
    const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const socket = new WebSocket(`${protocol}//${location.host}/airband/spectrum/ws`);
    socket.binaryType = 'arraybuffer';
    this.socket = socket;
    socket.addEventListener('open', () => this.onStatus('Connected'));
    socket.addEventListener('close', () => {
      if (this.closed) return;
      this.onStatus('Disconnected; reconnecting...');
      setTimeout(async () => {
        if (!this.closed && await stillSignedIn()) this.connect();
      }, 1500);
    });
    socket.addEventListener('message', event => {
      if (typeof event.data === 'string') {
        const message = JSON.parse(event.data);
        if (message.type === 'spectrum_sources') this.onSources(message as SourcesMessage);
        else if (message.type === 'error') this.onStatus(`Server: ${message.message}`);
        return;
      }
      const buffer = event.data as ArrayBuffer;
      this.bytesReceived += buffer.byteLength;
      const line = parseLine(buffer);
      if (line) this.onLine(line);
    });
  }

  view(view: SpectrumView) {
    this.send({ type: 'view', ...view });
  }

  stop() {
    this.send({ type: 'stop' });
  }

  close() {
    this.closed = true;
    this.socket?.close();
  }

  private send(message: unknown) {
    if (this.socket?.readyState === WebSocket.OPEN) {
      this.socket.send(JSON.stringify(message));
    }
  }
}

function parseLine(buffer: ArrayBuffer): SpectrumLine | null {
  if (buffer.byteLength < HEADER_BYTES) return null;
  const view = new DataView(buffer);
  if (view.getUint32(0, true) !== LINE_MAGIC || view.getUint16(4, true) !== 1) return null;
  const bins = view.getUint16(40, true);
  if (HEADER_BYTES + bins > buffer.byteLength) return null;
  return {
    source: view.getUint16(6, true),
    unixMillis: Number(view.getBigInt64(8, true)),
    startHz: view.getFloat64(16, true),
    endHz: view.getFloat64(24, true),
    dbOffset: view.getFloat32(32, true),
    dbStep: view.getFloat32(36, true),
    peak: view.getUint16(42, true) === 1,
    ffts: view.getUint32(44, true),
    levels: new Uint8Array(buffer, HEADER_BYTES, bins)
  };
}

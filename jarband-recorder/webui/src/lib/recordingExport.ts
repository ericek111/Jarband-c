import { fetchHistoryIndex, fetchUtterancePackets } from './historyHttp';
import { OGG_OPUS_GRANULE_RATE, OggOpusWriter, opusSilencePacket } from './oggOpus';
import type { OpusPacket, Utterance } from './types';
import { decodeOpusPackets } from './wav';
import { zipStored } from './zip';

/** Several channels go into one mono track, or each into a file of its own. */
export type ExportLayout = 'mix' | 'separate';

export type RecordingExportRequest = {
  channels: string[];
  fromMillis: number;
  toMillis: number;
  layout: ExportLayout;
  /** Station name per channel, for the title written into the file. */
  labels: Map<string, string>;
};

type Transmission = {
  utterance: Utterance;
  packets: OpusPacket[];
};

type DecodedTransmission = {
  /** First sample, counted from the start of the export. */
  start: number;
  samples: Float32Array;
};

const FETCH_CONCURRENCY = 6;
const DEFAULT_FRAME_MILLIS = 20;
const DEFAULT_INPUT_RATE = 8000;
const MIX_BITRATE = 24_000;
const MIX_BLOCK_SECONDS = 1;
const MAX_ENCODE_QUEUE = 8;

/**
 * Builds a download of every channel between two times, silence included.
 *
 * A separate track copies the recorded Opus packets as they are and fills the gaps
 * between transmissions with silent packets, so nothing is decoded and nothing is lost.
 * A mix decodes every transmission, adds them up and encodes the sum once more.
 */
export async function exportRecording(request: RecordingExportRequest,
                                      onProgress: (text: string) => void,
                                      signal?: AbortSignal) {
  const { fromMillis, toMillis } = request;
  const channels = [...new Set(request.channels)].sort();
  if (!channels.length) throw new Error('Choose at least one channel to download.');
  if (!(toMillis > fromMillis)) throw new Error('The end mark must come after the start mark.');

  onProgress('Reading the index...');
  const utterances = (await fetchHistoryIndex(channels, fromMillis, toMillis))
    .filter(utterance => channels.includes(utterance.channel));
  const transmissions = (await fetchTransmissions(utterances, onProgress, signal))
    .filter(transmission => transmission.packets.length > 0);
  const range = rangeText(fromMillis, toMillis);

  if (request.layout === 'mix' && channels.length > 1) {
    const parts = await mix(transmissions, fromMillis, toMillis,
      comments(channels, request.labels, fromMillis, toMillis), onProgress, signal);
    const name = channels.length <= 3 ? channels.join('+') : `mix-${channels.length}ch`;
    return { blob: new Blob(parts, { type: 'audio/ogg' }), fileName: fileName(`${name}_${range}.opus`) };
  }

  onProgress('Writing the files...');
  const files = channels.map(channel => ({
    name: fileName(`${channel}_${range}.opus`),
    parts: remux(transmissions.filter(transmission => transmission.utterance.channel === channel),
      fromMillis, toMillis, comments([channel], request.labels, fromMillis, toMillis))
  }));
  if (files.length === 1) {
    return { blob: new Blob(files[0].parts, { type: 'audio/ogg' }), fileName: files[0].name };
  }
  return { blob: zipStored(files, new Date()), fileName: fileName(`jarband_${range}.zip`) };
}

/** One transmission as an Ogg Opus file, its recorded packets copied as they are. */
export function transmissionFile(utterance: Utterance, packets: OpusPacket[], label: string) {
  const last = packets[packets.length - 1];
  const fromMillis = packets[0]?.unixMillis ?? utterance.startMillis;
  const toMillis = last ? last.unixMillis + last.durationMillis : utterance.endMillis;
  const channel = utterance.channel;
  return {
    name: fileName(`${channel}_${rangeText(fromMillis, toMillis)}.opus`),
    parts: remux([{ utterance, packets }], fromMillis, toMillis,
      comments([channel], new Map([[channel, label]]), fromMillis, toMillis))
  };
}

async function fetchTransmissions(utterances: Utterance[], onProgress: (text: string) => void,
                                  signal?: AbortSignal) {
  const transmissions: Transmission[] = new Array(utterances.length);
  let next = 0;
  let done = 0;
  const worker = async () => {
    while (next < utterances.length) {
      const index = next++;
      signal?.throwIfAborted();
      const utterance = utterances[index];
      transmissions[index] = {
        utterance,
        packets: await fetchUtterancePackets(utterance, `export:${utterance.channel}`, signal)
      };
      onProgress(`Fetching transmissions: ${++done} of ${utterances.length}`);
    }
  };
  await Promise.all(Array.from({ length: Math.min(FETCH_CONCURRENCY, utterances.length) }, worker));
  return transmissions;
}

/** One channel's packets in a new file, each within half a frame of its time, with silence between. */
function remux(transmissions: Transmission[], fromMillis: number, toMillis: number, tags: string[]) {
  const first = transmissions[0]?.utterance;
  const silenceMillis = first?.frameMillis ?? DEFAULT_FRAME_MILLIS;
  const silence = opusSilencePacket(silenceMillis);
  const totalMillis = toMillis - fromMillis;
  const writer = new OggOpusWriter(first?.sampleRate ?? DEFAULT_INPUT_RATE, 0, tags);
  let cursorMillis = 0;
  const add = (packet: Uint8Array, durationMillis: number) => {
    cursorMillis += durationMillis;
    writer.addPacket(packet, Math.round(cursorMillis * OGG_OPUS_GRANULE_RATE / 1000));
  };

  for (const { packets } of transmissions) {
    for (const packet of packets) {
      const atMillis = packet.unixMillis - fromMillis;
      if (atMillis < 0) continue;
      if (atMillis >= totalMillis || cursorMillis >= totalMillis) break;
      while (cursorMillis + silenceMillis / 2 <= atMillis) add(silence, silenceMillis);
      add(packet.packet, packet.durationMillis);
    }
  }
  while (cursorMillis < totalMillis) add(silence, silenceMillis);
  return writer.finish(Math.round(totalMillis * OGG_OPUS_GRANULE_RATE / 1000));
}

async function mix(transmissions: Transmission[], fromMillis: number, toMillis: number, tags: string[],
                   onProgress: (text: string) => void, signal?: AbortSignal) {
  if (typeof globalThis.AudioEncoder !== 'function') {
    throw new Error('This browser cannot encode audio (no WebCodecs AudioEncoder). Download separate tracks instead.');
  }
  // Transmissions are decoded in time order as the mix reaches them,
  // so only the ones around the current block are held as samples.
  const ordered = transmissions.slice()
    .sort((a, b) => a.utterance.startMillis - b.utterance.startMillis);
  let next = 0;
  const active: DecodedTransmission[] = [];
  let sampleRate = 48_000;
  const decode = async (transmission: Transmission) => {
    const decoded = await decodeOpusPackets(transmission.packets);
    return {
      start: Math.round((transmission.utterance.startMillis - fromMillis) * sampleRate / 1000),
      samples: resample(decoded.samples, decoded.sampleRate, sampleRate)
    };
  };
  if (ordered.length) {
    // Mix at the rate the browser decodes at, so most transmissions need no resampling.
    const decoded = await decodeOpusPackets(ordered[0].packets);
    const supported = await AudioEncoder.isConfigSupported(encoderConfig(decoded.sampleRate));
    if (supported.supported) sampleRate = decoded.sampleRate;
    active.push({
      start: Math.round((ordered[0].utterance.startMillis - fromMillis) * sampleRate / 1000),
      samples: resample(decoded.samples, decoded.sampleRate, sampleRate)
    });
    next = 1;
  }
  const config = encoderConfig(sampleRate);
  if (!(await AudioEncoder.isConfigSupported(config)).supported) {
    throw new Error('This browser cannot encode Opus. Download separate tracks instead.');
  }

  const packets: { data: Uint8Array<ArrayBuffer>; durationMicros: number }[] = [];
  let preSkip = 0;
  let failure = null as DOMException | null;
  const encoder = new AudioEncoder({
    output: (chunk, metadata) => {
      const data = new Uint8Array(chunk.byteLength);
      chunk.copyTo(data);
      packets.push({ data, durationMicros: chunk.duration ?? 20_000 });
      const description = metadata?.decoderConfig?.description;
      if (description) preSkip = opusHeadPreSkip(description) ?? preSkip;
    },
    error: error => {
      failure = error;
    }
  });

  try {
    encoder.configure(config);
    const totalSamples = Math.round((toMillis - fromMillis) * sampleRate / 1000);
    const blockSamples = sampleRate * MIX_BLOCK_SECONDS;
    let lastProgress = -1;
    for (let blockStart = 0; blockStart < totalSamples; blockStart += blockSamples) {
      signal?.throwIfAborted();
      if (failure) throw failure;
      const blockEnd = Math.min(totalSamples, blockStart + blockSamples);
      while (next < ordered.length
          && (ordered[next].utterance.startMillis - fromMillis) * sampleRate / 1000 < blockEnd) {
        active.push(await decode(ordered[next++]));
      }

      const block = new Float32Array(blockEnd - blockStart);
      for (const transmission of active) {
        const start = Math.max(blockStart, transmission.start);
        const end = Math.min(blockEnd, transmission.start + transmission.samples.length);
        for (let i = start; i < end; i++) {
          block[i - blockStart] += transmission.samples[i - transmission.start];
        }
      }
      for (let i = 0; i < block.length; i++) {
        block[i] = Math.max(-1, Math.min(1, block[i]));
      }
      for (let i = active.length - 1; i >= 0; i--) {
        if (active[i].start + active[i].samples.length <= blockEnd) active.splice(i, 1);
      }

      const audio = new AudioData({
        format: 'f32',
        sampleRate,
        numberOfFrames: block.length,
        numberOfChannels: 1,
        timestamp: Math.round(blockStart * 1_000_000 / sampleRate),
        data: block
      });
      encoder.encode(audio);
      audio.close();
      while (encoder.encodeQueueSize > MAX_ENCODE_QUEUE) {
        await new Promise(resolve => setTimeout(resolve, 5));
      }
      const percent = Math.floor(blockEnd * 100 / totalSamples);
      if (percent !== lastProgress) {
        lastProgress = percent;
        onProgress(`Mixing: ${percent}%`);
      }
    }
    await encoder.flush();
  } finally {
    if (encoder.state !== 'closed') encoder.close();
  }
  if (failure) throw failure;

  const writer = new OggOpusWriter(sampleRate, preSkip, tags);
  let granuleMicros = 0;
  for (const packet of packets) {
    granuleMicros += packet.durationMicros;
    writer.addPacket(packet.data, Math.round(granuleMicros * OGG_OPUS_GRANULE_RATE / 1_000_000));
  }
  return writer.finish(preSkip + Math.round((toMillis - fromMillis) * OGG_OPUS_GRANULE_RATE / 1000));
}

function encoderConfig(sampleRate: number): AudioEncoderConfig {
  return { codec: 'opus', sampleRate, numberOfChannels: 1, bitrate: MIX_BITRATE };
}

/** The encoder's delay, when it hands over an OpusHead as its decoder description. */
function opusHeadPreSkip(description: AllowSharedBufferSource) {
  const bytes = ArrayBuffer.isView(description)
    ? new Uint8Array(description.buffer, description.byteOffset, description.byteLength)
    : new Uint8Array(description);
  if (bytes.length < 12 || new TextDecoder().decode(bytes.subarray(0, 8)) !== 'OpusHead') return null;
  return bytes[10] | (bytes[11] << 8);
}

/** Linear interpolation; enough for speech that was coded at 8 or 16 kHz. */
function resample(samples: Float32Array, fromRate: number, toRate: number) {
  if (fromRate === toRate) return samples;
  const out = new Float32Array(Math.round(samples.length * toRate / fromRate));
  const step = fromRate / toRate;
  for (let i = 0; i < out.length; i++) {
    const position = i * step;
    const index = Math.floor(position);
    const next = Math.min(index + 1, samples.length - 1);
    out[i] = samples[index] + (samples[next] - samples[index]) * (position - index);
  }
  return out;
}

function comments(channels: string[], labels: Map<string, string>, fromMillis: number, toMillis: number) {
  const title = channels.map(channel => labels.get(channel) ? `${channel} ${labels.get(channel)}` : channel);
  return [
    `TITLE=${title.join(', ')}`,
    `DATE=${new Date(fromMillis).toISOString().slice(0, 10)}`,
    `DESCRIPTION=${new Date(fromMillis).toISOString()} to ${new Date(toMillis).toISOString()}`
  ];
}

/** "20260930_141503Z-141820Z", or both dates when the range crosses midnight. */
function rangeText(fromMillis: number, toMillis: number) {
  const stamp = (millis: number) => new Date(millis).toISOString().slice(0, 19).replace(/[-:]/g, '');
  const from = stamp(fromMillis);
  const to = stamp(toMillis);
  const time = (text: string) => `${text.slice(9)}Z`;
  return from.slice(0, 8) === to.slice(0, 8)
    ? `${from.slice(0, 8)}_${time(from)}-${time(to)}`
    : `${from.slice(0, 8)}_${time(from)}-${to.slice(0, 8)}_${time(to)}`;
}

function fileName(name: string) {
  return name.replace(/[\\/:*?"<>|\s]+/g, '_');
}

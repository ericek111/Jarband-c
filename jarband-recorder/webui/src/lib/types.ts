export type Channel = {
  id: number;
  name: string;
  frequencyHz: number;
  lastActivityMillis: number;
  active: boolean;
  /** Station name from stations.toml, e.g. "LZIB APP". */
  label?: string;
  /** Spoken callsign from stations.toml, e.g. "STEFANIK RADAR". */
  callsign?: string;
  /** Vertical limits in hundreds of feet, e.g. 40 for 4000 ft. */
  bot?: number;
  top?: number;
};

export type Utterance = {
  channel: string;
  startMillis: number;
  endMillis: number;
  durationMillis?: number;
  averageSnrDb?: number;
  opusUrl?: string;
  startOffset?: number;
  endOffset?: number;
  sampleRate?: number;
  frameMillis?: number;
};

export type ServerMessage =
  | { type: 'channels'; channels: Channel[]; recent: Channel[] }
  | { type: 'activity'; channel: Channel }
  | { type: 'utterance_closed'; utterance: Utterance }
  | { type: 'subscribed' | 'unsubscribed' }
  | { type: 'error'; message: string };

export type OpusPacket = {
  streamKey: string;
  channelName: string;
  channelId: number;
  sampleRate: number;
  unixMillis: number;
  playbackMillis?: number;
  durationMillis: number;
  packet: Uint8Array;
};

export type RecordingBytes = {
  channelId: number;
  channelName: string;
  recordingUrl: string;
  offset: number;
  data: Uint8Array;
};

export type PlaybackMode = {
  realtime: boolean;
  originMillis: number;
  originAudioTime: number;
  speed: number;
};

/** A moment in the recordings a listener marked, shared by all channels in one file on the server. */
export type RecordingMark = {
  id: number;
  millis: number;
  channels: string[];
  note: string;
  createdMillis: number;
};

/** A span of time, `fromMillis` never after `toMillis`. */
export type TimeRange = {
  fromMillis: number;
  toMillis: number;
};

/** A mark as the timeline draws it; `label` shows when the pointer is over it. */
export type TimelineMark = {
  millis: number;
  label: string;
};

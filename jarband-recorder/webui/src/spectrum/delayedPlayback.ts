import type { AudioEngine } from '../lib/audio';
import { fetchHistoryIndex, fetchUtterancePacketWindow, type HistoryPacketWindowRequest } from '../lib/historyHttp';
import type { PlaybackMode, Utterance } from '../lib/types';

// How far ahead of the playing moment audio is fetched, and how often the index is read again
// for transmissions that started since.
const fetchAheadMillis = 5_000;
const reindexMillis = 1_000;
const pumpMillis = 200;
// An open transmission's index row has no end yet, so the index is searched back this far for one.
const longestTransmissionMillis = 10 * 60 * 1000;
// Packets this late are dropped rather than played on top of the next ones.
const lateMillis = 300;

type Cursor = {
  nextOffset: number;
  nextMillis: number;
  complete: boolean;
};

type Session = {
  id: number;
  channels: Set<string>;
  playbackMode: PlaybackMode;
  abort: AbortController;
  /** By channel and start, which stay the same when an open transmission closes. */
  utterances: Map<string, Utterance>;
  cursors: Map<string, Cursor>;
  fetching: boolean;
  indexedAt: number;
};

/**
 * Plays recorded channels a fixed time behind real time, read from the recordings the same way
 * the history timeline reads them: the index and the Opus file by byte range, kept current by the
 * recording bytes the audio socket sends for subscribed channels.
 */
export class DelayedPlayback {
  private session: Session | null = null;
  private nextId = 1;
  private timer: ReturnType<typeof setInterval> | null = null;

  constructor(private readonly audio: AudioEngine, private readonly onStatus: (status: string) => void) {}

  get playing() {
    return this.session !== null;
  }

  /** Plays the channels from `originMillis`, on the server's clock, starting shortly. */
  start(channels: string[], originMillis: number) {
    this.stop();
    this.session = {
      id: this.nextId++,
      channels: new Set(channels),
      playbackMode: { realtime: true, originMillis, originAudioTime: this.audio.audioTime(0.25), speed: 1 },
      abort: new AbortController(),
      utterances: new Map(),
      cursors: new Map(),
      fetching: false,
      indexedAt: 0
    };
    this.timer = setInterval(() => void this.pump(), pumpMillis);
    void this.pump();
  }

  stop() {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    this.session?.abort.abort();
    this.session = null;
    this.audio.flushPrefix('delay:');
  }

  setChannels(channels: string[]) {
    const session = this.session;
    if (!session) return;
    const next = new Set(channels);
    for (const name of session.channels) {
      if (next.has(name)) continue;
      this.audio.flush(this.streamKey(session, name));
      for (const [key, utterance] of session.utterances) {
        if (utterance.channel !== name) continue;
        session.utterances.delete(key);
        session.cursors.delete(key);
      }
    }
    const added = [...next].some(name => !session.channels.has(name));
    session.channels = next;
    if (added) session.indexedAt = 0;
    void this.pump();
  }

  /** New recording bytes arrived; an open transmission may have more to play. */
  nudge() {
    void this.pump();
  }

  /** The moment playing now, on the server's clock. */
  positionMillis() {
    const mode = this.session?.playbackMode;
    if (!mode) return Date.now();
    return mode.originMillis + Math.max(0, this.audio.currentTime() - mode.originAudioTime) * 1000;
  }

  private streamKey(session: Session, channel: string) {
    return `delay:${session.id}:${channel}`;
  }

  private async pump() {
    const session = this.session;
    if (!session || session.fetching || session.channels.size === 0) return;
    session.fetching = true;
    try {
      const position = this.positionMillis();
      if (performance.now() - session.indexedAt >= reindexMillis) {
        await this.reindex(session, position);
        if (session !== this.session) return;
      }
      const horizonMillis = position + fetchAheadMillis;
      const requests = this.requests(session, horizonMillis);
      if (!requests.length) return;

      const chunk = await fetchUtterancePacketWindow(requests, horizonMillis,
        session.playbackMode.originMillis, session.abort.signal);
      if (session !== this.session) return;
      for (const update of chunk.updates) {
        session.cursors.set(update.id, {
          nextOffset: update.nextOffset,
          nextMillis: update.nextMillis,
          complete: update.complete
        });
      }
      const playFrom = this.positionMillis() - lateMillis;
      for (const packet of chunk.packets) {
        if (packet.unixMillis < playFrom || !session.channels.has(packet.channelName)) continue;
        this.audio.enqueue(packet, session.playbackMode);
      }
    } catch (error) {
      if (session === this.session && !session.abort.signal.aborted) {
        this.onStatus(error instanceof Error ? error.message : String(error));
      }
    } finally {
      session.fetching = false;
    }
  }

  private async reindex(session: Session, position: number) {
    session.indexedAt = performance.now();
    const found = await fetchHistoryIndex([...session.channels], position - longestTransmissionMillis,
      Number.MAX_SAFE_INTEGER);
    for (const utterance of found) {
      if (!session.channels.has(utterance.channel)) continue;
      // Long over, and not started already: nothing of it is left to play.
      const open = utterance.endMillis <= utterance.startMillis;
      const key = `${utterance.channel}:${utterance.startMillis}`;
      if (!open && utterance.endMillis < position && !session.cursors.has(key)) continue;
      // The newest row, as an open transmission gains its end when it closes.
      session.utterances.set(key, utterance);
    }
  }

  private requests(session: Session, horizonMillis: number) {
    const requests: HistoryPacketWindowRequest[] = [];
    for (const [id, utterance] of session.utterances) {
      const cursor = session.cursors.get(id);
      if (cursor?.complete || !utterance.opusUrl || utterance.startOffset === undefined) continue;
      if (utterance.startMillis > horizonMillis || (cursor && cursor.nextMillis >= horizonMillis)) continue;
      requests.push({
        id,
        utterance,
        streamKey: this.streamKey(session, utterance.channel),
        byteOffset: cursor?.nextOffset,
        packetMillis: cursor?.nextMillis
      });
    }
    return requests;
  }
}

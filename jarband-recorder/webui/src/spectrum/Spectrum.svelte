<script lang="ts">
  import { onDestroy, onMount } from 'svelte';
  import {
    SpectrumSocket,
    type SourcesMessage,
    type SpectrumChannel,
    type SpectrumLine,
    type SpectrumSource
  } from './spectrumSocket';
  import { TEXTURE_WIDTH, WaterfallGl, paletteRgb } from './waterfallGl';
  import { AudioEngine } from '../lib/audio';
  import { appendHistoryRecordingBytes, rememberHistoryRecordingFile } from '../lib/historyHttp';
  import type { Channel, OpusPacket, RecordingBytes, ServerMessage } from '../lib/types';
  import { connectSocket, send } from '../lib/ws';
  import { DelayedPlayback } from './delayedPlayback';
  import { fetchMe, type Me } from '../lib/session';

  const levelsStorageKey = 'jarband.spectrum.levels';
  // Shared with the main page, so both play at the same volume.
  const playbackVolumeStorageKey = 'jarband.playbackVolume';
  const plotCssHeight = 220;
  const axisCssHeight = 22;
  const levelFloorDb = -160;
  const levelCeilDb = 0;
  const levelMinGapDb = 10;
  // A right-click picks the loudest channel this close to the cursor, by this much signal around it.
  const tuneRadiusHz = 25_000;
  const tuneRadiusPixels = 20;
  const tuneChannelHalfWidthHz = 4_000;
  const tuneWindowMillis = 1_000;
  const holdDecayDbPerSecond = 10;
  // The ruler of seconds into the past, over the waterfall's left edge. A click in its top part
  // goes back to live audio; anywhere below puts the playhead there.
  const rulerCssWidth = 46;
  const liveZoneCssHeight = 50;

  let sources = $state<SpectrumSource[]>([]);
  let sourceId = $state(0);
  let peak = $state(false);
  let minDb = $state(-110);
  let maxDb = $state(-45);
  let status = $state('Connecting...');
  let rateText = $state('');
  /** What is under the cursor, one field per slot so the readout holds still while the mouse moves. */
  type CursorReadout = { frequency: string; time: string; age: string; level: string; channel: string; station: string };
  let cursor = $state<CursorReadout | null>(null);
  let error = $state('');
  /** The key's grants; replaying the past from the ruler needs history. */
  let me = $state<Me | null>(null);
  let listening = $state<string[]>([]);
  let playbackVolume = $state(1);
  let agcEnabled = $state(false);
  /** The playhead's row from the top of the waterfall, in CSS pixels; null while playing live. */
  let playheadRow = $state<number | null>(null);
  let playheadLabel = $state('');

  let channels: SpectrumChannel[] = [];
  let maxBins = TEXTURE_WIDTH;
  let viewStartHz = 0;
  let viewEndHz = 1;
  let socket: SpectrumSocket | null = null;
  let gl: WaterfallGl | null = null;
  let plotCanvas: HTMLCanvasElement;
  let waterfallCanvas: HTMLCanvasElement;
  let waterfallBox: HTMLDivElement;
  let cursorLine: HTMLDivElement;
  let resizeObserver: ResizeObserver | null = null;

  // Listening goes through the main page's audio socket and player: the same recorded channel audio
  // its Listen button plays, which only flows while the channel's squelch is open.
  const audio = new AudioEngine();
  let audioSocket: WebSocket | null = null;
  let audioChannels = new Map<string, Channel>();
  // Playing from the past, read from the recordings like the history timeline does.
  const delayedPlayback = new DelayedPlayback(audio, text => (status = text));
  /** The row the replay plays from, or null while live. */
  let delayedRow: number | null = null;
  let playheadDrag: { pointerId: number; top: number } | null = null;
  let rulerCanvas: HTMLCanvasElement;

  // The rows the waterfall holds, newest at head, for reading a level back under the cursor.
  let history: (SpectrumLine | null)[] = [];
  let historyHead = -1;
  let latest: SpectrumLine | null = null;
  let latestArrival = 0;
  // Max hold in dB per FFT bin over the whole band, so it survives zooming and panning.
  let hold: Float32Array | null = null;
  let holdTime = 0;
  let dbOffset = -160;
  let dbStep = 0.625;
  let dirty = true;
  let frame = 0;
  let viewTimer = 0;
  let statsTimer = 0;
  let linesThisSecond = 0;
  let lastBytes = 0;
  let cursorX: number | null = null;
  let cursorY: number | null = null;
  let drag: { x: number; startHz: number; endHz: number; moved: boolean } | null = null;

  const source = $derived(sources.find(s => s.id === sourceId) ?? null);

  function sourceLowHz(s: SpectrumSource) {
    return s.centerHz - s.sampleRateHz / 2;
  }

  function sourceHighHz(s: SpectrumSource) {
    return s.centerHz + s.sampleRateHz / 2;
  }

  function onSources(message: SourcesMessage) {
    sources = message.sources;
    channels = message.channels.slice().sort((a, b) => a.frequencyHz - b.frequencyHz);
    maxBins = Math.min(message.maxBins, TEXTURE_WIDTH);
    if (!sources.some(s => s.id === sourceId) && sources.length > 0) sourceId = sources[0].id;
    if (sources.length === 0) {
      error = 'The server has no waterfall. Set web.spectrum = true in the configuration.';
      return;
    }
    resetSource();
  }

  function resetSource() {
    const s = source;
    if (!s) return;
    viewStartHz = sourceLowHz(s);
    viewEndHz = sourceHighHz(s);
    gl?.clear();
    history = new Array(gl?.texRows ?? 0).fill(null);
    historyHead = -1;
    latest = null;
    hold = null;
    sendView(true);
    dirty = true;
  }

  function onLine(line: SpectrumLine) {
    const s = source;
    if (!s || line.source !== s.id || !gl) return;
    linesThisSecond++;
    dbOffset = line.dbOffset;
    dbStep = line.dbStep;
    gl.push(line.levels, line.startHz - s.centerHz, line.endHz - s.centerHz);
    historyHead = (historyHead + 1) % history.length;
    history[historyHead] = line;
    latest = line;
    latestArrival = performance.now();
    updateHold(line, s);
    dirty = true;
  }

  /** The FFT bins of a source between two frequencies, clamped to the band; at least one. */
  function fftBinsBetween(s: SpectrumSource, fromHz: number, toHz: number): [number, number] {
    const binHz = s.sampleRateHz / s.fftSize;
    const low = sourceLowHz(s);
    const a = Math.min(Math.max(Math.floor((fromHz - low) / binHz), 0), s.fftSize - 1);
    const b = Math.min(Math.max(Math.ceil((toHz - low) / binHz) - 1, a), s.fftSize - 1);
    return [a, b];
  }

  function updateHold(line: SpectrumLine, s: SpectrumSource) {
    if (!hold || hold.length !== s.fftSize) hold = new Float32Array(s.fftSize).fill(-Infinity);
    const now = performance.now();
    const fall = holdTime ? ((now - holdTime) / 1000) * holdDecayDbPerSecond : 0;
    holdTime = now;
    for (let k = 0; k < hold.length; k++) hold[k] -= fall;
    const bins = line.levels.length;
    const width = (line.endHz - line.startHz) / bins;
    for (let i = 0; i < bins; i++) {
      const db = line.dbOffset + line.levels[i] * line.dbStep;
      const [a, b] = fftBinsBetween(s, line.startHz + i * width, line.startHz + (i + 1) * width);
      for (let k = a; k <= b; k++) if (db > hold[k]) hold[k] = db;
    }
  }

  /** The highest held level between two frequencies, in dB; -Infinity where nothing was seen. */
  function holdBetween(s: SpectrumSource, fromHz: number, toHz: number) {
    if (!hold) return -Infinity;
    const [a, b] = fftBinsBetween(s, fromHz, toHz);
    let max = -Infinity;
    for (let k = a; k <= b; k++) if (hold[k] > max) max = hold[k];
    return max;
  }

  function bins() {
    return Math.max(16, Math.min(waterfallCanvas?.width ?? 1024, maxBins));
  }

  /** Tells the server what to send, a little after the last change so a drag is not a flood. */
  function sendView(now = false) {
    clearTimeout(viewTimer);
    const go = () => {
      const s = source;
      if (!s || !socket) return;
      socket.view({ source: s.id, startHz: viewStartHz, endHz: viewEndHz, bins: bins(), peak });
    };
    if (now) go();
    else viewTimer = window.setTimeout(go, 60);
  }

  function setView(startHz: number, endHz: number) {
    const s = source;
    if (!s) return;
    const low = sourceLowHz(s);
    const high = sourceHighHz(s);
    const minSpan = (s.sampleRateHz / s.fftSize) * 32;
    let span = Math.min(Math.max(endHz - startHz, minSpan), high - low);
    let start = Math.min(Math.max(startHz, low), high - span);
    viewStartHz = start;
    viewEndHz = start + span;
    dirty = true;
    sendView();
  }

  function frequencyAt(cssX: number, element: HTMLElement) {
    return viewStartHz + (cssX / element.clientWidth) * (viewEndHz - viewStartHz);
  }

  function onWheel(event: WheelEvent) {
    event.preventDefault();
    const element = event.currentTarget as HTMLElement;
    const anchor = frequencyAt(event.offsetX, element);
    const factor = Math.exp(event.deltaY * (event.deltaMode === 1 ? 0.05 : 0.0015));
    setView(anchor - (anchor - viewStartHz) * factor, anchor + (viewEndHz - anchor) * factor);
  }

  function onPointerDown(event: PointerEvent) {
    if (event.button !== 0 && event.button !== 1) return;
    (event.currentTarget as HTMLElement).setPointerCapture(event.pointerId);
    drag = { x: event.clientX, startHz: viewStartHz, endHz: viewEndHz, moved: false };
  }

  function onPointerMove(event: PointerEvent) {
    const element = event.currentTarget as HTMLElement;
    cursorX = event.offsetX;
    cursorY = element === waterfallCanvas ? event.offsetY : null;
    if (drag) {
      const dx = event.clientX - drag.x;
      if (Math.abs(dx) > 2) drag.moved = true;
      const shift = (dx / element.clientWidth) * (drag.endHz - drag.startHz);
      setView(drag.startHz - shift, drag.endHz - shift);
    }
    dirty = true;
  }

  function onPointerUp(event: PointerEvent) {
    const clicked = drag && !drag.moved;
    drag = null;
    if (clicked) toggleListenAt(event.offsetX, event.currentTarget as HTMLElement);
  }

  /** The channel a click means: the nearest one, if it is within half a channel or a few pixels. */
  function channelAtClick(cssX: number, element: HTMLElement): SpectrumChannel | null {
    const hz = frequencyAt(cssX, element);
    const tolerance = Math.max(4_200, (6 * (viewEndHz - viewStartHz)) / element.clientWidth);
    let best: SpectrumChannel | null = null;
    for (const channel of channels) {
      const distance = Math.abs(channel.frequencyHz - hz);
      if (distance <= tolerance && (!best || distance < Math.abs(best.frequencyHz - hz))) best = channel;
    }
    return best;
  }

  function toggleListenAt(cssX: number, element: HTMLElement) {
    const channel = channelAtClick(cssX, element);
    if (channel) toggleListen(channel.name);
  }

  /**
   * Right-click: stop the nearest channel being listened to, if one is near the cursor;
   * otherwise listen to the nearby channel with the strongest signal just now.
   */
  function onContextMenu(event: MouseEvent) {
    event.preventDefault();
    const element = event.currentTarget as HTMLElement;
    const hz = frequencyAt(event.offsetX, element);
    const radius = tuneRadius(element);
    let heard: SpectrumChannel | null = null;
    for (const channel of channels) {
      const distance = Math.abs(channel.frequencyHz - hz);
      if (listening.includes(channel.name) && distance <= radius
        && (!heard || distance < Math.abs(heard.frequencyHz - hz))) heard = channel;
    }
    const channel = heard ?? strongestChannelNear(hz, radius);
    if (channel) toggleListen(channel.name);
  }

  function tuneRadius(element: HTMLElement) {
    return Math.max(tuneRadiusHz, (tuneRadiusPixels * (viewEndHz - viewStartHz)) / element.clientWidth);
  }

  function strongestChannelNear(hz: number, radius: number): SpectrumChannel | null {
    if (!latest || history.length === 0) return null;
    // The lines of the last second, newest first; the server's clock, so no skew with ours.
    const since = latest.unixMillis - tuneWindowMillis;
    const recent: SpectrumLine[] = [];
    for (let age = 0; age < history.length; age++) {
      const line = history[(historyHead - age + history.length) % history.length];
      if (!line || line.unixMillis < since) break;
      recent.push(line);
    }
    let best: SpectrumChannel | null = null;
    let bestDb = -Infinity;
    for (const channel of channels) {
      if (Math.abs(channel.frequencyHz - hz) > radius) continue;
      for (const line of recent) {
        const db = levelBetween(line, channel.frequencyHz - tuneChannelHalfWidthHz, channel.frequencyHz + tuneChannelHalfWidthHz);
        if (db !== null && db > bestDb) {
          bestDb = db;
          best = channel;
        }
      }
    }
    return best;
  }

  function toggleListen(name: string) {
    try {
      audio.ensure();
    } catch (e) {
      status = e instanceof Error ? e.message : String(e);
      return;
    }
    if (listening.includes(name)) {
      listening = listening.filter(n => n !== name);
      send(audioSocket, { type: 'unsubscribe_live', channels: [name] });
      audio.flush(name);
    } else {
      listening = [...listening, name];
      // The recording bytes that come with it keep a replay's open transmissions current.
      send(audioSocket, { type: 'subscribe_live', channels: [name] });
    }
    delayedPlayback.setChannels(listening);
    dirty = true;
  }

  function handleAudioMessage(message: ServerMessage) {
    switch (message.type) {
      case 'channels':
        audioChannels = new Map(message.channels.map(c => [c.name, c]));
        // A fresh list follows every (re)connect, and a new connection starts with no subscriptions.
        if (listening.length) send(audioSocket, { type: 'subscribe_live', channels: listening });
        dirty = true;
        break;
      case 'activity':
        audioChannels.set(message.channel.name, message.channel);
        dirty = true;
        break;
      case 'utterance_closed':
        // Names the channel's current recording file, should it be new.
        rememberHistoryRecordingFile(message.utterance);
        break;
      case 'error':
        status = `Audio: ${message.message}`;
        break;
    }
  }

  function handleAudioPacket(packet: OpusPacket) {
    // A replay reads the recordings instead.
    if (!listening.includes(packet.channelName) || delayedPlayback.playing) return;
    try {
      audio.enqueue(packet, null);
    } catch (e) {
      status = e instanceof Error ? e.message : String(e);
    }
  }

  function handleRecordingBytes(bytes: RecordingBytes) {
    appendHistoryRecordingBytes(bytes.recordingUrl, bytes.offset, bytes.data);
    delayedPlayback.nudge();
  }

  /** Waterfall rows per second, measured over the rows on screen so the ruler holds still. */
  function rowsPerSecond() {
    const nominal = source?.linesPerSecond || 1;
    if (!latest || history.length === 0) return nominal;
    const rows = Math.min(history.length - 1, waterfallCanvas?.height ?? 0);
    for (let age = rows; age > 0; age--) {
      const line = history[(historyHead - age + history.length) % history.length];
      if (!line) continue;
      const millis = latest.unixMillis - line.unixMillis;
      // A few seconds of rows are needed for a steady figure.
      return millis >= 2_000 ? (age * 1000) / millis : nominal;
    }
    return nominal;
  }

  function lineAtRow(row: number) {
    if (history.length === 0 || row >= history.length) return null;
    return history[(historyHead - row + history.length) % history.length];
  }

  /**
   * Plays the channels listened to from the moment the waterfall shows at a row, and keeps that delay while
   * the waterfall scrolls on.
   */
  function seekToRow(row: number) {
    try {
      audio.ensure();
    } catch (e) {
      status = e instanceof Error ? e.message : String(e);
      return;
    }
    if (!delayedPlayback.playing) for (const name of listening) audio.flush(name);
    // The row's line has been on screen since the newest one came in, so it moves on by that much.
    const sinceLatest = latest ? performance.now() - latestArrival : 0;
    const line = lineAtRow(row);
    const originMillis = line
      ? line.unixMillis + sinceLatest
      : (latest ? latest.unixMillis + sinceLatest : Date.now()) - (row / rowsPerSecond()) * 1000;
    delayedPlayback.start(listening, originMillis);
    delayedRow = row;
    playheadRow = row;
    dirty = true;
  }

  function goLive() {
    delayedPlayback.stop();
    delayedRow = null;
    playheadRow = null;
    playheadDrag = null;
    dirty = true;
  }

  function playheadRowAt(event: PointerEvent) {
    if (!playheadDrag) return 0;
    const height = waterfallBox.clientHeight;
    return Math.round(Math.min(Math.max(event.clientY - playheadDrag.top, 0), height - 1));
  }

  /** On the ruler or the playhead: the line follows the pointer, and the audio seeks on release. */
  function onPlayheadDown(event: PointerEvent) {
    if (event.button !== 0 || !me?.history) return;
    event.preventDefault();
    event.stopPropagation();
    (event.currentTarget as HTMLElement).setPointerCapture(event.pointerId);
    playheadDrag = { pointerId: event.pointerId, top: waterfallBox.getBoundingClientRect().top };
    playheadRow = playheadRowAt(event);
    dirty = true;
  }

  function onPlayheadMove(event: PointerEvent) {
    if (playheadDrag?.pointerId !== event.pointerId) return;
    playheadRow = playheadRowAt(event);
    dirty = true;
  }

  function onPlayheadUp(event: PointerEvent) {
    if (playheadDrag?.pointerId !== event.pointerId) return;
    const row = playheadRowAt(event);
    playheadDrag = null;
    if (row < liveZoneCssHeight) goLive();
    else seekToRow(row);
  }

  function onPlayheadCancel() {
    if (!playheadDrag) return;
    playheadDrag = null;
    // Back to where the audio is playing from.
    playheadRow = delayedRow;
    dirty = true;
  }

  function formatAge(seconds: number) {
    if (seconds < 60) return `${Math.round(seconds)} s`;
    const s = Math.round(seconds);
    return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
  }

  function drawRuler() {
    const ctx = rulerCanvas.getContext('2d');
    if (!ctx) return;
    const dpr = window.devicePixelRatio || 1;
    const width = rulerCanvas.width;
    const height = rulerCanvas.height;
    ctx.clearRect(0, 0, width, height);
    ctx.fillStyle = 'rgba(10, 13, 18, 0.72)';
    ctx.fillRect(0, 0, width, height);
    // The live zone.
    const live = liveZoneCssHeight * dpr;
    ctx.fillStyle = delayedPlayback.playing ? 'rgba(124, 240, 168, 0.12)' : 'rgba(124, 240, 168, 0.22)';
    ctx.fillRect(0, 0, width, live);
    ctx.font = `600 ${10 * dpr}px system-ui, sans-serif`;
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillStyle = delayedPlayback.playing ? '#9ee6b5' : '#7cf0a8';
    ctx.fillText('LIVE', width / 2, live / 2);

    const rate = rowsPerSecond();
    // Labels at least this far apart.
    const minLabelPixels = 40;
    let step = 600;
    for (const s of [1, 2, 5, 10, 15, 30, 60, 120, 300, 600]) {
      if (s * rate >= minLabelPixels) { step = s; break; }
    }
    ctx.font = `${10 * dpr}px system-ui, sans-serif`;
    ctx.textAlign = 'right';
    ctx.fillStyle = '#9fb0c0';
    ctx.strokeStyle = '#7d8b99';
    ctx.lineWidth = 1;
    for (let i = 1; ; i++) {
      const seconds = (i * step) / 2;
      const y = Math.round(seconds * rate * dpr) + 0.5;
      if (y >= height) break;
      if (y <= live) continue;
      const major = i % 2 === 0;
      ctx.beginPath();
      ctx.moveTo(width - (major ? 8 : 4) * dpr, y);
      ctx.lineTo(width, y);
      ctx.stroke();
      if (major) ctx.fillText(formatAge(seconds), width - 10 * dpr, y);
    }
    ctx.strokeStyle = '#3a4652';
    ctx.beginPath();
    ctx.moveTo(width - 0.5, 0);
    ctx.lineTo(width - 0.5, height);
    ctx.stroke();

    playheadLabel = playheadRow === null ? '' : `−${(playheadRow / rate).toFixed(1)} s`;
  }

  function changeVolume() {
    audio.setVolume(playbackVolume);
    try {
      localStorage.setItem(playbackVolumeStorageKey, String(playbackVolume));
    } catch {
      // Storage can be unavailable in private browser windows.
    }
  }

  function changeAgc() {
    audio.setAgcEnabled(agcEnabled);
  }

  function channelTitle(name: string) {
    const channel = audioChannels.get(name);
    return [channel?.label, channel?.callsign].filter(Boolean).join(' · ') || name;
  }

  function onPointerLeave() {
    if (drag) return;
    cursorX = null;
    cursorY = null;
    dirty = true;
  }

  function resetZoom() {
    const s = source;
    if (s) setView(sourceLowHz(s), sourceHighHz(s));
  }

  function togglePeak() {
    peak = !peak;
    hold = null;
    sendView(true);
  }

  function changeSource(event: Event) {
    sourceId = Number((event.currentTarget as HTMLSelectElement).value);
    resetSource();
  }

  function autoLevels() {
    if (!latest) return;
    const values = Array.from(latest.levels).sort((a, b) => a - b);
    const floor = latest.dbOffset + values[Math.floor(values.length * 0.2)] * latest.dbStep;
    const top = latest.dbOffset + values[values.length - 1] * latest.dbStep;
    minDb = Math.round(floor - 6);
    maxDb = Math.round(Math.max(top + 3, minDb + 20));
    levelsChanged();
  }

  function levelPercent(db: number) {
    return ((db - levelFloorDb) / (levelCeilDb - levelFloorDb)) * 100;
  }

  /** Keeps the two levels apart; the thumb being dragged gives way, not the other one. */
  function levelsChanged(moved: 'min' | 'max' = 'min') {
    if (maxDb - minDb < levelMinGapDb) {
      if (moved === 'max') maxDb = Math.min(minDb + levelMinGapDb, levelCeilDb);
      if (maxDb - minDb < levelMinGapDb) minDb = maxDb - levelMinGapDb;
    }
    try {
      localStorage.setItem(levelsStorageKey, JSON.stringify({ minDb, maxDb }));
    } catch {
      // Private windows may refuse; the levels then just do not survive a reload.
    }
    dirty = true;
  }

  function formatMhz(hz: number, span: number) {
    const decimals = span < 20_000 ? 5 : span < 200_000 ? 4 : 3;
    return (hz / 1e6).toFixed(Math.max(decimals, 3));
  }

  function tickStep(span: number, width: number) {
    const target = span / Math.max(1, width / 110);
    const power = Math.pow(10, Math.floor(Math.log10(target)));
    for (const m of [1, 2, 2.5, 5, 10]) {
      if (m * power >= target) return m * power;
    }
    return 10 * power;
  }

  /** The loudest level of a line between two frequencies, in dB, or null outside the line. */
  function levelBetween(line: SpectrumLine, fromHz: number, toHz: number): number | null {
    const bins = line.levels.length;
    const width = (line.endHz - line.startHz) / bins;
    let a = Math.floor((fromHz - line.startHz) / width);
    let b = Math.ceil((toHz - line.startHz) / width) - 1;
    if (b < 0 || a >= bins) return null;
    a = Math.max(a, 0);
    b = Math.max(a, Math.min(b, bins - 1));
    let max = 0;
    for (let i = a; i <= b; i++) if (line.levels[i] > max) max = line.levels[i];
    return line.dbOffset + max * line.dbStep;
  }

  function nearestChannel(hz: number): SpectrumChannel | null {
    let best: SpectrumChannel | null = null;
    for (const channel of channels) {
      if (Math.abs(channel.frequencyHz - hz) <= 12_500
        && (!best || Math.abs(channel.frequencyHz - hz) < Math.abs(best.frequencyHz - hz))) {
        best = channel;
      }
    }
    return best;
  }

  function drawPlot() {
    const ctx = plotCanvas.getContext('2d');
    if (!ctx) return;
    const dpr = window.devicePixelRatio || 1;
    const width = plotCanvas.width;
    const height = plotCanvas.height;
    const axis = axisCssHeight * dpr;
    const plotHeight = height - axis;
    const span = viewEndHz - viewStartHz;
    ctx.fillStyle = '#0a0d12';
    ctx.fillRect(0, 0, width, height);
    ctx.font = `${11 * dpr}px system-ui, sans-serif`;
    ctx.lineWidth = 1;

    // Level grid.
    const yOf = (db: number) => plotHeight * (1 - (db - minDb) / (maxDb - minDb));
    const dbStepGrid = (maxDb - minDb) > 60 ? 20 : 10;
    ctx.strokeStyle = '#1c2530';
    ctx.fillStyle = '#7d8b99';
    ctx.textBaseline = 'middle';
    for (let db = Math.ceil(minDb / dbStepGrid) * dbStepGrid; db <= maxDb; db += dbStepGrid) {
      const y = Math.round(yOf(db)) + 0.5;
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(width, y);
      ctx.stroke();
      ctx.fillText(`${db} dB`, 4 * dpr, y - 7 * dpr);
    }

    // Frequency grid and axis.
    const step = tickStep(span, width / dpr);
    ctx.textBaseline = 'top';
    ctx.textAlign = 'center';
    for (let hz = Math.ceil(viewStartHz / step) * step; hz <= viewEndHz; hz += step) {
      const x = Math.round(((hz - viewStartHz) / span) * width) + 0.5;
      ctx.strokeStyle = '#1c2530';
      ctx.beginPath();
      ctx.moveTo(x, 0);
      ctx.lineTo(x, plotHeight);
      ctx.stroke();
      ctx.fillStyle = '#9fb0c0';
      ctx.fillText(formatMhz(hz, span), x, plotHeight + 5 * dpr);
    }
    ctx.textAlign = 'left';

    // Channel marks, named when there is room.
    const visible = channels.filter(c => c.frequencyHz >= viewStartHz && c.frequencyHz <= viewEndHz);
    const spacing = visible.length > 1 ? width / visible.length : width;
    ctx.textBaseline = 'top';
    for (const channel of visible) {
      const x = Math.round(((channel.frequencyHz - viewStartHz) / span) * width) + 0.5;
      const heard = listening.includes(channel.name);
      const open = audioChannels.get(channel.name)?.active ?? false;
      if (!heard && !open && spacing <= 6 * dpr) continue;
      ctx.strokeStyle = heard ? 'rgba(124, 240, 168, 0.75)' : open ? 'rgba(255, 210, 90, 0.8)' : 'rgba(79, 163, 217, 0.35)';
      ctx.fillStyle = heard ? '#7cf0a8' : open ? '#ffd25a' : '#4fa3d9';
      ctx.lineWidth = heard ? 2 * dpr : 1;
      ctx.beginPath();
      ctx.moveTo(x, 0);
      // A channel being listened to gets a line down the whole plot.
      ctx.lineTo(x, heard ? plotHeight : 8 * dpr);
      ctx.stroke();
      ctx.lineWidth = 1;
      if (heard || open || spacing > 48 * dpr) ctx.fillText(channel.name, x + 3 * dpr, 2 * dpr);
    }

    if (!latest) return;
    const line = latest;
    const trace = new Float32Array(width);
    for (let x = 0; x < width; x++) {
      const from = viewStartHz + (x / width) * span;
      const to = viewStartHz + ((x + 1) / width) * span;
      trace[x] = levelBetween(line, from, to) ?? NaN;
    }

    // Hold trace, then the live one filled with the waterfall's own colours.
    ctx.strokeStyle = 'rgba(255, 210, 90, 0.55)';
    ctx.beginPath();
    let pen = false;
    for (let x = 0; x < width; x++) {
      const held = source ? holdBetween(source, viewStartHz + (x / width) * span, viewStartHz + ((x + 1) / width) * span) : -Infinity;
      if (!Number.isFinite(held)) { pen = false; continue; }
      const y = Math.max(0, Math.min(plotHeight, yOf(held)));
      if (pen) ctx.lineTo(x, y); else ctx.moveTo(x, y);
      pen = true;
    }
    ctx.stroke();

    const gradient = ctx.createLinearGradient(0, plotHeight, 0, 0);
    for (let i = 0; i <= 8; i++) {
      const [r, g, b] = paletteRgb(i / 8);
      gradient.addColorStop(i / 8, `rgba(${r}, ${g}, ${b}, 0.55)`);
    }
    ctx.fillStyle = gradient;
    ctx.strokeStyle = '#e8f1fa';
    ctx.beginPath();
    pen = false;
    let runStart = 0;
    const closeRun = (end: number) => {
      ctx.lineTo(end, plotHeight);
      ctx.lineTo(runStart, plotHeight);
      ctx.closePath();
    };
    for (let x = 0; x < width; x++) {
      if (Number.isNaN(trace[x])) {
        if (pen) closeRun(x - 1);
        pen = false;
        continue;
      }
      const y = Math.max(0, Math.min(plotHeight, yOf(trace[x])));
      if (!pen) { runStart = x; ctx.moveTo(x, plotHeight); ctx.lineTo(x, y); }
      else ctx.lineTo(x, y);
      pen = true;
    }
    if (pen) closeRun(width - 1);
    ctx.fill();
    ctx.beginPath();
    pen = false;
    for (let x = 0; x < width; x++) {
      if (Number.isNaN(trace[x])) { pen = false; continue; }
      const y = Math.max(0, Math.min(plotHeight, yOf(trace[x])));
      if (pen) ctx.lineTo(x, y); else ctx.moveTo(x, y);
      pen = true;
    }
    ctx.stroke();
  }

  function updateCursor() {
    if (cursorX === null || !source) {
      cursorLine.style.display = 'none';
      cursor = null;
      return;
    }
    cursorLine.style.display = 'block';
    cursorLine.style.left = `${cursorX}px`;
    const element = waterfallCanvas;
    const hz = frequencyAt(cursorX, element);
    const pixelHz = (viewEndHz - viewStartHz) / element.clientWidth;
    const next: CursorReadout = {
      frequency: `${(hz / 1e6).toFixed(5)} MHz`, time: '', age: '', level: '', channel: '', station: ''
    };
    let line = latest;
    if (cursorY !== null && history.length > 0) {
      const age = Math.floor(cursorY);
      line = age < history.length ? history[(historyHead - age + history.length) % history.length] : null;
      if (line) {
        next.time = `${new Date(line.unixMillis).toISOString().slice(11, 19)}Z`;
        next.age = `${((Date.now() - line.unixMillis) / 1000).toFixed(1)} s ago`;
      }
    }
    const level = line ? levelBetween(line, hz - pixelHz / 2, hz + pixelHz / 2) : null;
    if (level !== null) next.level = `${level.toFixed(1)} dB`;
    const channel = nearestChannel(hz);
    if (channel) {
      const offset = (hz - channel.frequencyHz) / 1000;
      next.channel = `${channel.name} ${offset >= 0 ? '+' : '−'}${Math.abs(offset).toFixed(2)} kHz`;
    }
    const target = channelAtClick(cursorX, element);
    // The station of the channel a click would play or stop.
    if (target) next.station = audioChannels.get(target.name)?.label ?? '';
    cursor = next;
  }

  function render() {
    frame = requestAnimationFrame(render);
    if (!dirty || !gl || !source) return;
    dirty = false;
    gl.draw(viewStartHz - source.centerHz, viewEndHz - source.centerHz, minDb, maxDb, dbOffset, dbStep);
    drawPlot();
    drawRuler();
    updateCursor();
  }

  function resize() {
    const dpr = window.devicePixelRatio || 1;
    const oldWidth = waterfallCanvas.width;
    // One waterfall row per CSS pixel, so it scrolls at the same speed on every screen; the width
    // follows device pixels, so the server sends as many bins as the screen can show.
    waterfallCanvas.width = Math.max(1, Math.round(waterfallBox.clientWidth * dpr));
    waterfallCanvas.height = Math.max(1, Math.round(waterfallBox.clientHeight));
    rulerCanvas.width = Math.round(rulerCssWidth * dpr);
    rulerCanvas.height = Math.max(1, Math.round(waterfallBox.clientHeight * dpr));
    plotCanvas.width = Math.max(1, Math.round(plotCanvas.clientWidth * dpr));
    plotCanvas.height = Math.round((plotCssHeight + axisCssHeight) * dpr);
    dirty = true;
    if (waterfallCanvas.width !== oldWidth) sendView();
  }

  onMount(async () => {
    try {
      me = await fetchMe();
    } catch (e) {
      error = e instanceof Error ? e.message : String(e);
      return;
    }
    if (!me.waterfall) {
      error = "This key doesn't have access to the waterfall.";
      return;
    }
    try {
      const saved = JSON.parse(localStorage.getItem(levelsStorageKey) ?? 'null');
      if (saved && Number.isFinite(saved.minDb) && Number.isFinite(saved.maxDb)) {
        minDb = saved.minDb;
        maxDb = saved.maxDb;
      }
    } catch {
      // No stored levels; keep the defaults.
    }
    try {
      gl = new WaterfallGl(waterfallCanvas);
      history = new Array(gl.texRows).fill(null);
    } catch (e) {
      error = e instanceof Error ? e.message : String(e);
      return;
    }
    resizeObserver = new ResizeObserver(resize);
    resizeObserver.observe(waterfallBox);
    resizeObserver.observe(plotCanvas);
    resize();
    socket = new SpectrumSocket(onSources, onLine, text => (status = text));
    try {
      const stored = Number(localStorage.getItem(playbackVolumeStorageKey));
      if (localStorage.getItem(playbackVolumeStorageKey) !== null && Number.isFinite(stored)) {
        playbackVolume = Math.min(Math.max(stored, 0), 1);
      }
    } catch {
      // Keep full volume.
    }
    audio.setVolume(playbackVolume);
    audio.setAgcEnabled(agcEnabled);
    connectSocket(handleAudioMessage, handleAudioPacket, handleRecordingBytes, () => {}, next => (audioSocket = next));
    statsTimer = window.setInterval(() => {
      const bytes = socket?.bytesReceived ?? 0;
      rateText = `${linesThisSecond} lines/s · ${((bytes - lastBytes) / 1024).toFixed(0)} KiB/s`;
      lastBytes = bytes;
      linesThisSecond = 0;
    }, 1000);
    frame = requestAnimationFrame(render);
  });

  onDestroy(() => {
    cancelAnimationFrame(frame);
    clearInterval(statsTimer);
    clearTimeout(viewTimer);
    delayedPlayback.stop();
    resizeObserver?.disconnect();
    socket?.close();
    // connectSocket reconnects on close; leaving the page ends it anyway.
    audioSocket?.close();
  });
</script>

<div class="spectrum-page">
  <header class="spectrum-toolbar">
    <a class="back-link" href="/airband/">← Airband</a>
    {#if sources.length > 1}
      <select value={sourceId} onchange={changeSource} aria-label="SDR">
        {#each sources as s (s.id)}
          <option value={s.id}>SDR {s.id} · {(s.centerHz / 1e6).toFixed(3)} MHz</option>
        {/each}
      </select>
    {/if}
    <button type="button" class:active={peak} aria-pressed={peak} onclick={togglePeak}
      title="Each line shows the peak of its FFTs instead of their average. Catches short bursts.">
      Peak
    </button>
    <button type="button" onclick={resetZoom} title="Show the whole band">
      Full span
    </button>
    <button type="button" onclick={() => { hold = null; dirty = true; }} title="Clear the yellow max-hold trace">
      Clear hold
    </button>
    <button type="button" onclick={autoLevels} title="Set the levels from the newest line">Auto</button>
    <div class="levels" title="Levels of the waterfall's colours">
      <span>{minDb} dB</span>
      <div class="dual-range" style:--lo={`${levelPercent(minDb)}%`} style:--hi={`${levelPercent(maxDb)}%`}>
        <input type="range" min={levelFloorDb} max={levelCeilDb} step="1" bind:value={minDb}
          oninput={() => levelsChanged('min')} aria-label="Lowest level" />
        <input type="range" min={levelFloorDb} max={levelCeilDb} step="1" bind:value={maxDb}
          oninput={() => levelsChanged('max')} aria-label="Highest level" />
      </div>
      <span>{maxDb} dB</span>
    </div>
    <label class="level" title="Volume of the channels you listen to">
      Vol. <input type="range" min="0" max="1" step="0.01" bind:value={playbackVolume} oninput={changeVolume} />
      <span>{Math.round(playbackVolume * 100)} %</span>
    </label>
    <label class="agc" title="Normalize output volume independently per channel">
      <input type="checkbox" bind:checked={agcEnabled} onchange={changeAgc} /> AGC
    </label>
    {#each listening as name (name)}
      <button type="button" class="listening" title={`${channelTitle(name)} -- click to stop`}
        onclick={() => toggleListen(name)}>
        {name} ×
      </button>
    {/each}
  </header>

  {#if error}
    <p class="spectrum-error">{error}</p>
  {/if}

  <canvas class="plot" bind:this={plotCanvas} style:height={`${plotCssHeight + axisCssHeight}px`}
    onwheel={onWheel} onpointerdown={onPointerDown} onpointermove={onPointerMove}
    onpointerup={onPointerUp} onpointerleave={onPointerLeave} oncontextmenu={onContextMenu}></canvas>
  <div class="readout">
    <span class="source-label" title="The SDR, its FFT size and the resolution of one FFT bin">
      {#if source}
        SDR {source.id} · {(source.centerHz / 1e6).toFixed(3)} MHz ·
        {source.fftSize.toLocaleString()}-pt · {(source.sampleRateHz / source.fftSize).toFixed(1)} Hz/bin
      {/if}
    </span>
    {#if cursor}
      <span class="cursor-text">
        <span class="field field-frequency">{cursor.frequency}</span>
        <span class="field field-time">{cursor.time}</span>
        <span class="field field-age">{cursor.age}</span>
        <span class="field field-level">{cursor.level}</span>
        <span class="field field-channel">{cursor.channel}</span>
        <span class="field field-station">{cursor.station}</span>
      </span>
    {:else}
      <span class="cursor-text">Scroll to zoom, drag to pan, click a channel to listen, right-click to listen to the strongest one nearby or stop one{me?.history ? ', click the ruler to replay the past' : ''}.</span>
    {/if}
    <!-- Only problems are worth a word; a working connection shows just the rates. -->
    <span class="status">{[status === 'Connected' ? '' : status, rateText].filter(Boolean).join(' · ')}</span>
  </div>
  <div class="waterfall" bind:this={waterfallBox}>
    <canvas bind:this={waterfallCanvas}
      onwheel={onWheel} onpointerdown={onPointerDown} onpointermove={onPointerMove}
      onpointerup={onPointerUp} onpointerleave={onPointerLeave} oncontextmenu={onContextMenu}></canvas>
    <div class="cursor" bind:this={cursorLine}></div>
    <canvas class="ruler" class:no-history={!me?.history} bind:this={rulerCanvas} style:width={`${rulerCssWidth}px`}
      title="Seconds into the past. Click to play the channels you listen to from there; click the top to go back to live."
      onpointerdown={onPlayheadDown} onpointermove={onPlayheadMove}
      onpointerup={onPlayheadUp} onpointercancel={onPlayheadCancel}></canvas>
    {#if playheadRow !== null}
      <div class="playhead" class:live-drop={playheadRow < liveZoneCssHeight} style:top={`${playheadRow}px`}
        role="slider" tabindex="-1" aria-label="Playback delay" aria-valuetext={playheadLabel}
        aria-valuenow={playheadRow} title="Drag to play from another moment; drop at the top to go back to live"
        onpointerdown={onPlayheadDown} onpointermove={onPlayheadMove}
        onpointerup={onPlayheadUp} onpointercancel={onPlayheadCancel}>
        <span class="playhead-label">{playheadLabel}</span>
      </div>
    {/if}
  </div>
</div>

<style>
  :global(html), :global(body) {
    height: 100%;
    overflow: hidden;
  }

  .spectrum-page {
    display: flex;
    flex-direction: column;
    height: 100vh;
  }

  .spectrum-toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 10px;
    padding: 8px 12px;
    border-bottom: 1px solid #222c36;
    font-size: 13px;
  }

  .back-link {
    color: #9ee6b5;
    text-decoration: none;
  }

  select {
    border: 1px solid #3a4652;
    border-radius: 6px;
    background: #151a21;
    color: #e8edf2;
    padding: 6px 8px;
    font: inherit;
  }

  button {
    padding: 6px 10px;
  }

  .source-label {
    color: #9fb0c0;
  }

  .levels {
    display: inline-flex;
    align-items: center;
    gap: 8px;
  }

  .levels span {
    color: #9ee6b5;
    font-variant-numeric: tabular-nums;
  }

  .levels span:first-child {
    min-width: 56px;
    text-align: right;
  }

  .levels span:last-child {
    min-width: 56px;
  }

  /* Two range inputs stacked on one track; only their thumbs take the pointer. */
  .dual-range {
    position: relative;
    width: 180px;
    height: 18px;
  }

  .dual-range::before {
    content: '';
    position: absolute;
    /* The thumbs' centres stop 7px short of each end. */
    left: 7px;
    right: 7px;
    top: 7px;
    height: 4px;
    border-radius: 2px;
    background: linear-gradient(to right, #3a4652 var(--lo), #7cf0a8 var(--lo), #7cf0a8 var(--hi), #3a4652 var(--hi));
  }

  .dual-range input {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    margin: 0;
    border: 0;
    background: none;
    appearance: none;
    -webkit-appearance: none;
    pointer-events: none;
  }

  .dual-range input::-webkit-slider-thumb {
    -webkit-appearance: none;
    width: 14px;
    height: 14px;
    border: 2px solid #0a0d12;
    border-radius: 50%;
    background: #7cf0a8;
    cursor: pointer;
    pointer-events: auto;
  }

  .dual-range input::-moz-range-thumb {
    width: 14px;
    height: 14px;
    border: 2px solid #0a0d12;
    border-radius: 50%;
    background: #7cf0a8;
    cursor: pointer;
    pointer-events: auto;
  }

  .dual-range input::-moz-range-track {
    background: none;
  }

  .dual-range input:focus-visible::-webkit-slider-thumb {
    outline: 2px solid #e8edf2;
  }

  .dual-range input:focus-visible::-moz-range-thumb {
    outline: 2px solid #e8edf2;
  }

  .level {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    color: #cbd5df;
  }

  .level input {
    width: 120px;
    accent-color: #7cf0a8;
  }

  .level span {
    /* Just wide enough for "100 %", so the AGC after it does not jump while dragging. */
    min-width: 5.5ch;
    color: #9ee6b5;
    font-variant-numeric: tabular-nums;
  }

  .agc {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    /* Sits with the volume it belongs to. */
    margin-left: -4px;
    color: #cbd5df;
  }

  .agc input {
    min-height: 0;
    accent-color: #7cf0a8;
  }

  button.listening {
    background: #175f40;
    border-color: #2fbe75;
    color: #effff5;
  }

  .status {
    color: #7d8b99;
    font-variant-numeric: tabular-nums;
  }

  .spectrum-error {
    margin: 8px 12px;
    color: #ff8a80;
  }

  canvas {
    display: block;
    width: 100%;
    touch-action: none;
    cursor: crosshair;
  }

  /* The SDR at the start, what is under the cursor in the middle, the connection at the end. */
  .readout {
    display: flex;
    gap: 16px;
    height: 22px;
    padding: 3px 12px;
    font-size: 12px;
    color: #cbd5df;
    background: #0a0d12;
    border-top: 1px solid #1c2530;
    border-bottom: 1px solid #1c2530;
    white-space: nowrap;
    overflow: hidden;
    font-variant-numeric: tabular-nums;
  }

  .readout .cursor-text {
    flex: 1 1 auto;
    display: flex;
    justify-content: center;
    gap: 2ch;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  /* Every field keeps its width whether or not it has a value, so nothing beside it moves.
     Numbers sit to the right of their slot, so a changing digit count does not shift them either. */
  .readout .field {
    flex: none;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .readout .field-frequency { width: 13ch; text-align: right; }
  .readout .field-time { width: 9ch; text-align: right; }
  .readout .field-age { width: 10ch; text-align: right; color: #7d8b99; }
  .readout .field-level { width: 9ch; text-align: right; }
  .readout .field-channel { width: 22ch; }
  .readout .field-station { width: 20ch; color: #9ee6b5; }

  .waterfall {
    position: relative;
    flex: 1 1 auto;
    min-height: 0;
  }

  .waterfall canvas {
    height: 100%;
  }

  .waterfall .ruler.no-history {
    display: none;
  }

  .waterfall .ruler {
    position: absolute;
    top: 0;
    left: 0;
    height: 100%;
    cursor: pointer;
  }

  /* A thin line with a taller grip, like the history timeline's playhead. */
  .playhead {
    position: absolute;
    left: 0;
    right: 0;
    height: 11px;
    margin-top: -5px;
    cursor: ns-resize;
    touch-action: none;
  }

  .playhead::before {
    content: '';
    position: absolute;
    left: 0;
    right: 0;
    top: 4px;
    height: 2px;
    background: #7cf0a8;
    box-shadow: 0 0 14px rgb(124 240 168 / 0.36);
  }

  .playhead.live-drop::before {
    background: #9fb0c0;
    box-shadow: none;
  }

  .playhead-label {
    position: absolute;
    left: 4px;
    top: -13px;
    padding: 0 4px;
    border-radius: 3px;
    background: #7cf0a8;
    color: #0a0d12;
    font-size: 11px;
    font-weight: 700;
    line-height: 14px;
    font-variant-numeric: tabular-nums;
    pointer-events: none;
  }

  .playhead.live-drop .playhead-label {
    background: #9fb0c0;
  }

  .cursor {
    display: none;
    position: absolute;
    top: 0;
    bottom: 0;
    width: 1px;
    background: rgba(255, 255, 255, 0.45);
    pointer-events: none;
  }
</style>

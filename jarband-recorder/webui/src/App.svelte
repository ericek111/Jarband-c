<script lang="ts">
  import { onDestroy, onMount } from 'svelte';
  import { SvelteMap, SvelteSet } from 'svelte/reactivity';
  import ChannelTile from './components/ChannelTile.svelte';
  import HistoryTimeline from './components/HistoryTimeline.svelte';
  import { AudioEngine, type AudioRoute } from './lib/audio';
  import { channelAccentColor } from './lib/channelColors';
  import {
    appendHistoryRecordingBytes,
    fetchHistoryIndex,
    fetchRecentHistory,
    fetchUtterancePacketWindow,
    fetchUtterancePackets,
    historyRangeCacheStats,
    rememberHistoryRecordingFile,
    type HistoryPacketWindowRequest
  } from './lib/historyHttp';
  import { addMark, deleteMark, fetchMarks } from './lib/marks';
  import { fetchMe, type Me } from './lib/session';
  import KeysPanel from './components/KeysPanel.svelte';
  import { exportRecording, transmissionFile, type ExportLayout } from './lib/recordingExport';
  import { RowPlaybackHighlighter, utteranceKey } from './lib/rowPlayback';
  import { opusPacketsToWav } from './lib/wav';
  import { zipStored } from './lib/zip';
  import type {
    Channel, OpusPacket, PlaybackMode, RecordingBytes, RecordingMark, ServerMessage, TimelineMark, TimeRange,
    Utterance
  } from './lib/types';
  import { connectSocket, send } from './lib/ws';

  const historyPageSize = 20;
  const recentWindowMillis = 600_000;
  const defaultTimelineWindowMillis = 60 * 60 * 1000;
  const minTimelineWindowMillis = 60 * 1000;
  /** Weeks of history hold ~10^5 utterances; the list renders only the newest. */
  const maxHistoryListRows = 1000;
  const historySkipMillis = 5_000;
  const playbackFetchWindowMillis = 30_000;
  /** Audio start delay for a history window (decode headroom). */
  const historyStartLeadSeconds = 0.15;
  const halfHourMillis = 30 * 60 * 1000;
  const playbackVolumeStorageKey = 'jarband.playbackVolume';
  const downloadFormatStorageKey = 'jarband.downloadFormat';
  /** Up to this many transmissions download as separate files; more go into one zip. */
  const maxSeparateDownloads = 4;
  /** Chrome may drop downloads started at the same moment. */
  const separateDownloadGapMillis = 200;

  type ScheduledHistoryFrame = {
    channel: string;
    targetMillis: number;
    startAtMillis: number;
    endAtMillis: number;
  };

  type HistoryUtteranceCursor = {
    nextOffset: number;
    nextMillis: number;
    complete: boolean;
  };

  type CompactPlaybackInterval = {
    startMillis: number;
    endMillis: number;
    playbackStartMillis: number;
  };

  type HistoryPlaybackSession = {
    playbackId: number;
    channels: string[];
    utterances: Utterance[];
    originMillis: number;
    compact: boolean;
    compactIntervals: CompactPlaybackInterval[];
    playbackMode: PlaybackMode;
    /** Runs on to the live edge, picking up utterances recorded meanwhile, then hands over to live audio. */
    followLive: boolean;
    /** Provisional end of utterances still being recorded, from the packets read so far. */
    openExtents: Map<string, number>;
    abort: AbortController;
    nextMillis: number;
    cursors: Map<string, HistoryUtteranceCursor>;
    activeStreams: Set<string>;
    fetching: boolean;
    /** End of queued audio, playback-timeline millis. Clock is clamped to it. */
    scheduledUntilMillis: number;
  };

  type HistorySelectionOptions = {
    playRealtimeWhenStarting?: boolean;
  };

  let socket: WebSocket | null = null;
  let status = 'Connecting...';
  let socketSubscriptions = new Set<string>();
  const channelsById = new SvelteMap<number, Channel>();
  let channelVersion = 0;
  let selected = new Set<string>();
  let live = new Set<string>();
  const historyAudioRoutes = new SvelteMap<string, AudioRoute>();
  const mutedHistoryChannels = new SvelteSet<string>();
  let filter = '';
  let recentHistory: Utterance[] = [];
  let historyHasOlder = false;
  let skipSilence = true;
  let agcEnabled = true;
  let showHistoryList = false;
  /** What a transmission downloads as: the recorded Opus in Ogg as it is, or decoded to WAV. */
  let downloadFormat: 'ogg' | 'wav' = 'ogg';
  let historyDateValue = '';
  let historyHourSlot = 0;
  let timelineFromMillis = 0;
  let timelineToMillis = 0;
  let timelineFollowRealtime = false;
  let playheadMillis = 0;
  let historyPlaying = false;
  let historyPaused = false;
  /** Set by playhead drag preview, cleared by seek. */
  let draggingPlayhead = false;
  let realtimePlayback = false;
  let playbackSpeed = 1;
  let playbackVolume = 1;
  let wideView = true;
  let playbackClockOriginMillis = 0;
  let playbackClockStartedAt = 0;
  let timelineLoadTimer: ReturnType<typeof setTimeout> | null = null;
  let historyWindowRequestId = 0;
  let now = Date.now();
  let rangeCacheBytes = 0;
  let lastRangeCacheStatsAt = 0;
  let channelsOpen = false;
  let marks: RecordingMark[] = [];
  let marksLoaded = false;
  let marksOpen = false;
  let markNote = '';
  let savingMark = false;
  /** The range selected on the timeline, to download. */
  let selection: TimeRange | null = null;
  /** Channels in the history filter left out of the download. */
  let selectTool = false;
  let exportLayout: ExportLayout = 'mix';
  let exportAbort: AbortController | null = null;
  let exportProgress = '';

  const audio = new AudioEngine();
  const rowHighlighter = new RowPlaybackHighlighter(rows => playingRows = rows);
  let scheduledHistoryFrames: ScheduledHistoryFrame[] = [];
  let historySession: HistoryPlaybackSession | null = null;
  let nextPlaybackId = 1;
  let seekRequestId = 0;
  let playingRows = new Set<string>();
  let replayingLast = new Set<string>();
  /** The last utterance heard on each channel since the page loaded; ↻ replays it without history. */
  const lastHeard = new Map<string, Utterance>();
  let tickTimer: ReturnType<typeof setInterval>;

  const routeOptions: { route: AudioRoute; label: string; description: string }[] = [
    { route: 'left', label: 'L', description: 'Route to left earcup' },
    { route: 'right', label: 'R', description: 'Route to right earcup' },
    { route: 'both', label: 'M', description: 'Route to both earcups' }
  ];

  $: channelList = sortedChannels(channelVersion);
  $: recordedChannels = channelList.filter(channel => channel.lastActivityMillis > 0);
  $: filteredChannels = recordedChannels.filter(channel => matchesFilter(channel, filter));
  // Expire tiles in 1 min steps; add immediately.
  $: recentPruneMillis = Math.floor(now / 60_000) * 60_000;
  $: recentChannels = recordedChannels
    .filter(channel => channel.active || recentPruneMillis - channel.lastActivityMillis <= recentWindowMillis)
    .sort((a, b) => a.frequencyHz - b.frequencyHz);
  $: timelineSpanMillis = Math.max(minTimelineWindowMillis, timelineToMillis - timelineFromMillis);
  $: channelsByName = new Map(channelList.map(channel => [channel.name, channel]));
  // A mark goes on the channels in the history filter, or on the live ones when nothing is filtered.
  $: markChannels = [...(selected.size > 0 ? selected : live)].sort();
  $: if (marksOpen) void loadMarks();
  $: exportChoices = [...selected].sort();
  $: timelineMarks = marks
    .filter(mark => mark.channels.some(name => selected.has(name)))
    .map((mark): TimelineMark => ({
      millis: mark.millis,
      label: `${utcTime(mark.millis)} ${mark.channels.join(', ')}${mark.note ? `: ${mark.note}` : ''}`
    }));
  $: historyListRows = !showHistoryList ? []
    : recentHistory.length > maxHistoryListRows ? recentHistory.slice(0, maxHistoryListRows)
    : recentHistory;
  // The transmissions under the playhead, which the timeline's download button saves.
  $: playheadUtterances = recentHistory
    .filter(utterance => selected.has(utterance.channel)
      && utterance.startMillis <= playheadMillis && playheadMillis <= utterance.endMillis)
    .sort((a, b) => a.startMillis - b.startMillis || a.channel.localeCompare(b.channel));
  $: activeTimelineChannels = channelList
    .filter(channel => selected.has(channel.name) && channel.active && channel.lastActivityMillis > 0)
    .map(channel => ({ name: channel.name, startMillis: channel.lastActivityMillis }));

  /** What the key may do; until it is known, nothing beyond live listening is shown. */
  let me: Me | null = null;
  let accessOpen = false;

  onMount(() => {
    void fetchMe().then(next => {
      me = next;
      if (next.marks) void loadMarks();
    }).catch(error => status = error instanceof Error ? error.message : String(error));
    playbackVolume = storedPlaybackVolume(playbackVolume);
    try {
      if (localStorage.getItem(downloadFormatStorageKey) === 'wav') downloadFormat = 'wav';
    } catch {
      // Storage can be unavailable in private or locked-down browser contexts.
    }
    audio.setVolume(playbackVolume);
    audio.setAgcEnabled(agcEnabled);
    audio.onScheduled(handleFrameScheduled);
    audio.onIdle(handleStreamIdle);
    socket = connectSocket(handleMessage, handlePacket, handleRecordingBytes, next => {
      status = next;
      if (next === 'Connected') {
        socketSubscriptions = new Set();
        syncSocketSubscriptions();
      }
    }, nextSocket => socket = nextSocket);
    tickTimer = setInterval(() => {
      now = Date.now();
      if (now - lastRangeCacheStatsAt >= 500) {
        rangeCacheBytes = historyRangeCacheStats().bytes;
        lastRangeCacheStatsAt = now;
      }
      updateRealtimeTimelineWindow();
      updateTimelinePlaybackClock();
    }, 100);
    return () => {
      socket?.close();
      clearInterval(tickTimer);
      if (timelineLoadTimer) clearTimeout(timelineLoadTimer);
      rowHighlighter.clear();
    };
  });

  onDestroy(() => socket?.close());

  function handleMessage(message: ServerMessage) {
    switch (message.type) {
      case 'channels':
        channelsById.clear();
        for (const channel of message.channels) {
          channelsById.set(channel.id, channel);
        }
        channelVersion += 1;
        resetHistoryWindow();
        break;
      case 'activity':
        updateChannel(message.channel);
        break;
      case 'utterance_closed':
        lastHeard.set(message.utterance.channel, message.utterance);
        if (me?.history) appendLiveUtterance(message.utterance);
        break;
      case 'error':
        replayingLast = new Set();
        status = message.message;
        break;
    }
  }

  function handlePacket(packet: OpusPacket) {
    if (!shouldPlayIncomingPacket(packet)) {
      return;
    }
    try {
      audio.enqueue(packet, playbackModeFor(packet.streamKey));
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
    }
  }

  function handleRecordingBytes(bytes: RecordingBytes) {
    appendHistoryRecordingBytes(bytes.recordingUrl, bytes.offset, bytes.data);
    const session = historySession;
    if (session && !session.fetching && session.activeStreams.size === 0 && bytes.recordingUrl.endsWith('.opus')) {
      void queueNextHistoryWindow(session);
    }
  }

  function playbackModeFor(streamKey: string) {
    return historySession && isSessionStream(streamKey, historySession)
      ? historySession.playbackMode
      : null;
  }

  function shouldPlayIncomingPacket(packet: OpusPacket) {
    if (packet.streamKey.startsWith('history:')) return true;
    if (live.has(packet.channelName)) return true;
    return selected.has(packet.channelName) && realtimePlayback && historyPlaying && !historyPaused;
  }

  function updateChannel(update: Channel) {
    channelsById.set(update.id, { ...(channelsById.get(update.id) ?? update), ...update });
    channelVersion += 1;
  }

  function sortedChannels(_version: number) {
    return Array.from(channelsById.values()).sort((a, b) => a.frequencyHz - b.frequencyHz);
  }

  function showChannelHistory(name: string) {
    updateHistorySelection(new Set([name]), { playRealtimeWhenStarting: true });
  }

  function addChannelHistoryFilter(name: string) {
    const next = new Set(selected);
    next.add(name);
    updateHistorySelection(next);
  }

  function removeSelected(name: string) {
    const next = new Set(selected);
    next.delete(name);
    updateHistorySelection(next);
  }

  function updateHistorySelection(next: Set<string>, options: HistorySelectionOptions = {}) {
    const previous = selected;
    const hadSelection = previous.size > 0;
    const wasPlaying = historyPlaying;
    const wasPaused = historyPaused;
    const wasRealtime = realtimePlayback && historyPlaying && !historyPaused;
    const resumeMillis = currentTimelinePlayhead();

    if (next.size === 0) {
      clearHistoryPlaybackState(true);
      selected = next;
      syncSocketSubscriptions();
      resetHistoryWindow();
      return;
    }

    if (sameSet(previous, next)) {
      return;
    }

    const removedChannels = [...previous].filter(name => !next.has(name));
    const addedChannels = [...next].filter(name => !previous.has(name));
    selected = next;
    syncSocketSubscriptions();

    for (const channel of removedChannels) {
      removeHistoryChannelFromPlayback(channel);
      if (!live.has(channel)) {
        audio.flush(channel);
      }
    }

    if (!hadSelection) {
      resetHistoryWindow();
      if (options.playRealtimeWhenStarting) {
        startRealtimeHistory();
      }
      return;
    }

    playheadMillis = resumeMillis;
    void loadHistoryWindow();

    if (!wasPlaying || wasPaused) {
      historyPaused = wasPaused;
      return;
    }

    if (wasRealtime) {
      historyPlaying = true;
      historyPaused = false;
      realtimePlayback = true;
      playbackClockOriginMillis = 0;
      playbackClockStartedAt = 0;
      return;
    }

    if (addedChannels.length > 0) {
      seekHistoryTo(resumeMillis, false);
    }
  }

  function channelAudioRoute(name: string) {
    return historyAudioRoutes.get(name) ?? 'both';
  }

  function setChannelAudioRoute(name: string, route: AudioRoute) {
    if (channelAudioRoute(name) === route) {
      const muted = !mutedHistoryChannels.has(name);
      if (muted) {
        mutedHistoryChannels.add(name);
      } else {
        mutedHistoryChannels.delete(name);
      }
      audio.setChannelMuted(name, muted);
      return;
    }
    mutedHistoryChannels.delete(name);
    historyAudioRoutes.set(name, route);
    audio.setChannelRoute(name, route);
    audio.setChannelMuted(name, false);
  }

  function toggleLive(name: string) {
    try {
      audio.ensure();
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
      return;
    }
    const next = new Set(live);
    if (next.has(name)) {
      next.delete(name);
      audio.flush(name);
    } else {
      next.add(name);
    }
    live = next;
    syncSocketSubscriptions();
  }

  function toggleLastUtterance(name: string) {
    if (replayingLast.has(name)) {
      stopHistory();
      return;
    }
    try {
      audio.ensure();
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
      return;
    }
    clearHistoryPlaybackState(true);
    realtimePlayback = false;
    const next = new Set(replayingLast);
    next.add(name);
    replayingLast = next;
    if (!me?.history) {
      void replayLastWithoutHistory(name);
      return;
    }
    void fetchRecentHistory([name], Number.POSITIVE_INFINITY, 1)
      .then(result => {
        if (!result.utterances.length) {
          replayingLast = new Set();
          status = `No recording for ${name}`;
          return;
        }
        return playHistoryUtterances(result.utterances, [name], result.utterances[0].startMillis, false);
      })
      .catch(error => {
        replayingLast = new Set();
        status = error instanceof Error ? error.message : String(error);
      });
  }

  /**
   * Without history, the server serves only the bytes of a channel's last utterance, so this
   * fetches exactly that range instead of going through the history index and block cache.
   */
  async function replayLastWithoutHistory(name: string) {
    const token = seekRequestId;
    const utterance = lastHeard.get(name);
    if (!utterance) {
      replayingLast = new Set();
      status = `Nothing heard on ${name} yet`;
      return;
    }
    try {
      const packets = await fetchUtterancePackets(utterance, `history:${name}`);
      if (token !== seekRequestId || !replayingLast.has(name)) return;
      const playbackMode = {
        realtime: true,
        originMillis: utterance.startMillis,
        originAudioTime: audio.audioTime(0.15),
        speed: 1
      } satisfies PlaybackMode;
      for (const packet of packets) audio.enqueue(packet, playbackMode);
      status = `Playing the last ${name} recording`;
      setTimeout(() => {
        if (token === seekRequestId && replayingLast.has(name)) replayingLast = new Set();
      }, Math.max(500, utterance.endMillis - utterance.startMillis + 500));
    } catch (error) {
      replayingLast = new Set();
      status = error instanceof Error ? error.message : String(error);
    }
  }

  function resetHistoryWindow() {
    const endMillis = Date.now();
    playheadMillis = 0;
    setHistoryWindow(endMillis - defaultTimelineWindowMillis, endMillis);
  }

  function startRealtimeHistory() {
    historyPlaying = true;
    historyPaused = false;
    realtimePlayback = true;
    playheadMillis = timelineToMillis || Date.now();
  }

  function loadOlderHistory() {
    if (selected.size === 0) return;
    shiftHistoryWindow(-timelineSpanMillis);
  }

  function loadNewerHistory() {
    if (selected.size === 0) return;
    shiftHistoryWindow(timelineSpanMillis);
  }

  function filterHistoryAtUtterance(utterance: Utterance) {
    clearHistoryPlaybackState(true);
    selected = new Set([utterance.channel]);
    syncSocketSubscriptions();
    const halfWindow = defaultTimelineWindowMillis / 2;
    setHistoryWindow(utterance.startMillis - halfWindow, utterance.startMillis + halfWindow);
  }

  async function loadMarks() {
    try {
      marks = sortedMarks(await fetchMarks());
      marksLoaded = true;
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
    }
  }

  async function saveMark(event: SubmitEvent) {
    event.preventDefault();
    const channels = markChannels;
    if (!channels.length || savingMark) return;
    const millis = selected.size > 0 ? currentTimelinePlayhead() : Date.now();
    savingMark = true;
    try {
      const mark = await addMark(millis, channels, markNote);
      marks = sortedMarks([mark, ...marks.filter(item => item.id !== mark.id)]);
      markNote = '';
      status = `Marked ${utcTime(mark.millis)} on ${channels.join(', ')}`;
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
    } finally {
      savingMark = false;
    }
  }

  async function removeMark(mark: RecordingMark) {
    if (!confirm(`Delete the mark at ${utcDate(mark.millis)} ${utcTime(mark.millis)}?`)) return;
    try {
      await deleteMark(mark.id);
      marks = marks.filter(item => item.id !== mark.id);
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
    }
  }

  function playFromMark(mark: RecordingMark) {
    clearHistoryPlaybackState(true);
    selected = new Set(mark.channels);
    syncSocketSubscriptions();
    // Stop short of now, or the window follows real time and takes the playhead off the mark.
    const toMillis = Math.min(mark.millis + defaultTimelineWindowMillis / 2, Date.now() - 2000);
    setHistoryWindow(toMillis - defaultTimelineWindowMillis, toMillis);
    seekHistoryTo(mark.millis);
  }

  function changeSelection(range: TimeRange | null) {
    selection = range;
    exportProgress = '';
  }

  /** Moves one end of the selection to the playhead, as Audacity's [ and ] do. */
  /** Selected, non-muted channels. */
  function exportChannelNames() {
    return exportChoices.filter(name => !mutedHistoryChannels.has(name));
  }

  function setSelectionEdge(edge: 'from' | 'to') {
    const millis = currentTimelinePlayhead();
    const from = edge === 'from' ? millis : selection?.fromMillis ?? millis;
    const to = edge === 'to' ? millis : selection?.toMillis ?? millis;
    changeSelection({ fromMillis: Math.min(from, to), toMillis: Math.max(from, to) });
  }

  async function downloadExport() {
    if (!selection || exportAbort) return;
    const controller = new AbortController();
    const channels = exportChannelNames();
    exportAbort = controller;
    try {
      const { blob, fileName } = await exportRecording({
        channels,
        fromMillis: selection.fromMillis,
        toMillis: selection.toMillis,
        layout: exportLayout,
        labels: new Map(channels.map(name => [name, markStationText(name)]))
      }, text => exportProgress = text, controller.signal);
      saveBlob(blob, fileName);
      exportProgress = `Downloaded ${fileName}, ${(blob.size / 1024 / 1024).toFixed(1)} MiB`;
    } catch (error) {
      exportProgress = controller.signal.aborted
        ? 'Download cancelled'
        : error instanceof Error ? error.message : String(error);
    } finally {
      exportAbort = null;
    }
  }

  function durationText(millis: number) {
    if (millis < 60_000) return `${(millis / 1000).toFixed(1).padStart(4, '0')} s`;
    const seconds = Math.round(millis / 1000);
    const h = Math.floor(seconds / 3600);
    const m = String(Math.floor(seconds / 60) % 60).padStart(2, '0');
    const s = String(seconds % 60).padStart(2, '0');
    return h ? `${h} h ${m} min` : `${m} min ${s} s`;
  }

  function sortedMarks(items: RecordingMark[]) {
    return items.slice().sort((a, b) => b.millis - a.millis || b.id - a.id);
  }

  function markStationText(name: string) {
    const channel = channelsByName.get(name);
    return channel ? stationText(channel) : '';
  }

  function syncSocketSubscriptions() {
    if (socket?.readyState !== WebSocket.OPEN) return;
    const desired = new Set([...live, ...selected]);
    const subscribe = [...desired].filter(name => !socketSubscriptions.has(name));
    const unsubscribe = [...socketSubscriptions].filter(name => !desired.has(name));
    if (subscribe.length) {
      send(socket, { type: 'subscribe_live', channels: subscribe });
    }
    if (unsubscribe.length) {
      send(socket, { type: 'unsubscribe_live', channels: unsubscribe });
    }
    socketSubscriptions = desired;
  }

  function filterHistoryFromKey(event: KeyboardEvent, utterance: Utterance) {
    if (event.key !== 'Enter' && event.key !== ' ') return;
    event.preventDefault();
    filterHistoryAtUtterance(utterance);
  }

  function playUtterance(utterance: Utterance) {
    try {
      audio.ensure();
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
      return;
    }
    clearHistoryPlaybackState(true);
    realtimePlayback = false;
    rowHighlighter.mark(utterance);
    void playHistoryUtterances([utterance], [utterance.channel], utterance.startMillis, false);
  }

  function toggleUtterancePlayback(utterance: Utterance) {
    if (playingRows.has(utteranceKey(utterance))) {
      stopHistory();
    } else {
      playUtterance(utterance);
    }
  }

  function playSince(utterance: Utterance) {
    try {
      audio.ensure();
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
      return;
    }
    clearHistoryPlaybackState(true);
    realtimePlayback = false;
    const seekId = seekRequestId;
    const channels = [...selected];
    void fetchHistoryIndex(channels, utterance.startMillis, Number.POSITIVE_INFINITY)
      .then(utterances => seekId === seekRequestId
        ? playHistoryUtterances(utterances, channels, utterance.startMillis, !skipSilence, { followLive: true })
        : undefined)
      .catch(error => status = error instanceof Error ? error.message : String(error));
  }

  function setHistoryWindow(fromMillis: number, toMillis: number, loadDelayMillis = 0) {
    const latestTo = Date.now();
    const followsRealtime = toMillis >= latestTo - 1000;
    const safeTo = Math.min(latestTo, Math.max(fromMillis + minTimelineWindowMillis, toMillis));
    const safeFrom = Math.max(0, Math.min(fromMillis, safeTo - minTimelineWindowMillis));
    timelineFromMillis = safeFrom;
    timelineToMillis = safeTo;
    timelineFollowRealtime = followsRealtime;
    if (!playheadMillis) {
      playheadMillis = safeTo;
    }
    syncHistoryRangeControls((safeFrom + safeTo) / 2);
    if (timelineLoadTimer) clearTimeout(timelineLoadTimer);
    if (loadDelayMillis < 0) {
      return;
    }
    if (loadDelayMillis > 0) {
      timelineLoadTimer = setTimeout(() => {
        timelineLoadTimer = null;
        void loadHistoryWindow();
      }, loadDelayMillis);
    } else {
      void loadHistoryWindow();
    }
  }

  function updateRealtimeTimelineWindow() {
    if (!timelineFollowRealtime || timelineToMillis <= timelineFromMillis) return;
    const latestTo = Date.now();
    const span = timelineSpanMillis;
    timelineToMillis = latestTo;
    timelineFromMillis = Math.max(0, latestTo - span);
    // Stopped: playhead tracks now.
    if (!historyPlaying && !historyPaused && !draggingPlayhead) {
      playheadMillis = timelineToMillis;
    }
    syncHistoryRangeControls((timelineFromMillis + timelineToMillis) / 2);
  }

  async function loadHistoryWindow() {
    if (selected.size === 0) {
      historyWindowRequestId += 1;
      recentHistory = [];
      historyHasOlder = false;
      return;
    }
    const requestId = ++historyWindowRequestId;
    try {
      const utterances = await fetchHistoryIndex([...selected], timelineFromMillis, timelineToMillis);
      if (requestId !== historyWindowRequestId) return;
      // Keep rows that live messages added while the index was loading; prefer the closed version.
      const byKey = new Map(utterances.map(utterance => [utteranceKey(utterance), utterance]));
      for (const known of recentHistory) {
        if (!selected.has(known.channel) || known.endMillis < timelineFromMillis || known.startMillis > timelineToMillis) continue;
        const key = utteranceKey(known);
        const current = byKey.get(key);
        if (!current || known.endMillis > current.endMillis) byKey.set(key, known);
      }
      recentHistory = [...byKey.values()].sort((a, b) => b.startMillis - a.startMillis || a.channel.localeCompare(b.channel));
      historyHasOlder = true;
      refreshVisiblePlaybackHighlights();
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
    }
  }

  function shiftHistoryWindow(deltaMillis: number) {
    const span = timelineSpanMillis;
    const latestTo = Date.now();
    let nextFrom = timelineFromMillis + deltaMillis;
    let nextTo = timelineToMillis + deltaMillis;
    if (nextTo > latestTo) {
      nextTo = latestTo;
      nextFrom = latestTo - span;
    }
    setHistoryWindow(nextFrom, nextTo);
  }

  function seekHistoryTo(targetMillis: number, clampToTimeline = true) {
    try {
      audio.ensure();
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
      return;
    }
    clearHistoryPlaybackState(true);
    realtimePlayback = false;
    const seekId = seekRequestId;
    const boundedTargetMillis = clampToTimeline ? clamp(targetMillis, timelineFromMillis, timelineToMillis) : Math.max(0, targetMillis);
    playheadMillis = boundedTargetMillis;
    const channels = [...selected];
    // No upper bound: the browser clock can lag the recorder's, and the session
    // picks up anything newer than this snapshot anyway.
    void fetchHistoryIndex(channels, boundedTargetMillis, Number.POSITIVE_INFINITY)
      .then(utterances => {
        if (seekId !== seekRequestId) return;
        if (!utterances.length) {
          // Nothing recorded after the seek point: this is the live edge.
          jumpToRealtime();
          status = 'No recordings after seek point, following live';
          return;
        }
        return playHistoryUtterances(utterances, channels, boundedTargetMillis, !skipSilence, { followLive: true });
      })
      .catch(error => status = error instanceof Error ? error.message : String(error));
  }

  function toggleTimelinePlayback() {
    if (historyPlaying) {
      pauseTimelinePlayback();
      return;
    }
    seekHistoryTo(playheadMillis || timelineFromMillis);
  }

  function pauseTimelinePlayback() {
    playheadMillis = currentTimelinePlayhead();
    clearHistoryPlaybackState(true);
    historyPaused = true;
    status = 'Historical playback paused';
  }

  function skipTimeline(deltaMillis: number) {
    const targetMillis = clamp(currentTimelinePlayhead() + deltaMillis, timelineFromMillis, timelineToMillis);
    playheadMillis = targetMillis;
    if (historyPlaying || isHistoryStopped()) {
      seekHistoryTo(targetMillis);
    }
  }

  function previewTimelinePlayhead(millis: number) {
    draggingPlayhead = true;
    playheadMillis = clamp(millis, timelineFromMillis, timelineToMillis);
  }

  function handleTimelineSeek(targetMillis: number) {
    draggingPlayhead = false;
    playheadMillis = targetMillis;
    if (historyPlaying || isHistoryStopped()) {
      seekHistoryTo(targetMillis);
    } else {
      historyPaused = true;
    }
  }

  /** Not playing, not paused. Seek starts playback. */
  function isHistoryStopped() {
    return !historyPlaying && !historyPaused && selected.size > 0;
  }

  function changePlaybackSpeed(speed: number) {
    const nextSpeed = clamp(speed, 0.5, 4);
    if (nextSpeed === playbackSpeed) return;
    // Playback-timeline millis (compacted with skip silence).
    const currentPlaybackMillis = playbackClockMillis();
    playbackSpeed = nextSpeed;
    // Live audio always plays at 1x; a history clock would run the playhead ahead of real time.
    if (!historyPlaying || (realtimePlayback && !historySession)) return;

    const session = historySession;
    if (session) {
      session.playbackMode.speed = nextSpeed;
      session.playbackMode.originMillis = currentPlaybackMillis ?? session.originMillis;
      session.playbackMode.originAudioTime = audio.audioTime(0.05);
      syncPlaybackClock(session);
    }
  }

  function changePlaybackVolume(volume: number) {
    playbackVolume = clamp(volume, 0, 1);
    audio.setVolume(playbackVolume);
    persistPlaybackVolume(playbackVolume);
  }

  function changeTopPlaybackVolume(event: Event) {
    changePlaybackVolume(Number((event.currentTarget as HTMLInputElement).value));
  }

  function changeTopAgc(event: Event) {
    changeAgc((event.currentTarget as HTMLInputElement).checked);
  }

  function toggleWideView() {
    wideView = !wideView;
  }

  function changeSkipSilence(nextSkipSilence: boolean) {
    skipSilence = nextSkipSilence;
    // Live listening has no silence to skip; re-seeking from "now" would drop it.
    if (historyPlaying && !(realtimePlayback && !historySession)) {
      seekHistoryTo(currentTimelinePlayhead());
    }
  }

  function changeAgc(nextAgcEnabled: boolean) {
    agcEnabled = nextAgcEnabled;
    audio.setAgcEnabled(agcEnabled);
  }

  function changeShowHistoryList(nextShowHistoryList: boolean) {
    showHistoryList = nextShowHistoryList;
    // Row highlights are only tracked while the list is shown.
    rowHighlighter.clear();
    if (showHistoryList) refreshVisiblePlaybackHighlights();
  }

  function leaveRealtimeNavigation() {
    playheadMillis = currentTimelinePlayhead();
  }

  function downloadUtterance(utterance: Utterance) {
    void downloadUtterances([utterance]);
  }

  function stopHistory() {
    clearHistoryPlaybackState(true);
    historyPaused = false;
    status = 'Historical playback stopped';
  }

  function jumpToRealtime() {
    clearHistoryPlaybackState(true);
    resetHistoryWindow();
    startRealtimeHistory();
    status = 'Historical playback at real time';
  }

  function clearHistoryPlaybackState(flushAudio: boolean) {
    const keepPlayheadMillis = currentTimelinePlayhead();
    seekRequestId += 1;
    historySession?.abort.abort();
    historySession = null;
    if (flushAudio) {
      audio.flushPrefix('history:');
    }
    replayingLast = new Set();
    scheduledHistoryFrames = [];
    rowHighlighter.clear();
    historyPlaying = false;
    realtimePlayback = false;
    playbackClockOriginMillis = 0;
    playbackClockStartedAt = 0;
    if (flushAudio && keepPlayheadMillis > 0) {
      playheadMillis = keepPlayheadMillis;
    }
  }

  function removeHistoryChannelFromPlayback(channel: string) {
    const session = historySession;
    if (!session) return;

    const streamKey = historyStreamKey(session, channel);
    audio.flush(streamKey);
    session.activeStreams.delete(streamKey);
    session.channels = session.channels.filter(item => item !== channel);

    const removedKeys = new Set(session.utterances
      .filter(utterance => utterance.channel === channel)
      .map(utteranceKey));
    session.utterances = session.utterances.filter(utterance => utterance.channel !== channel);
    for (const key of removedKeys) {
      session.cursors.delete(key);
    }

    scheduledHistoryFrames = scheduledHistoryFrames.filter(frame => frame.channel !== channel);
    rowHighlighter.clear();
    refreshVisiblePlaybackHighlights();

    const next = new Set(replayingLast);
    next.delete(channel);
    replayingLast = next;

    if (session.activeStreams.size === 0 && !session.fetching) {
      void queueNextHistoryWindow(session);
    }
  }

  function handleStreamIdle(streamKey: string) {
    const session = historySession;
    if (isSessionStream(streamKey, session)) {
      session.activeStreams.delete(streamKey);
      if (session.activeStreams.size === 0) {
        void queueNextHistoryWindow(session);
      }
    }
  }

  function completePlayback(session: HistoryPlaybackSession) {
    if (session !== historySession) return false;
    const next = new Set(replayingLast);
    for (const channel of session.channels) next.delete(channel);
    replayingLast = next;
    scheduledHistoryFrames = [];
    rowHighlighter.clear();
    historyPlaying = realtimePlayback && !historyPaused;
    historyPaused = false;
    playbackClockOriginMillis = 0;
    playbackClockStartedAt = 0;
    historySession = null;
    if (session.followLive) {
      jumpToRealtime();
      return true;
    }
    status = 'Historical playback finished';
    return true;
  }

  async function playHistoryUtterances(utterances: Utterance[], channels: string[], originMillis: number, realtime: boolean,
                                      options: { followLive?: boolean } = {}) {
    const playbackId = nextPlaybackId++;
    const abort = new AbortController();
    const playbackMode = {
      realtime: true,
      originMillis,
      originAudioTime: audio.audioTime(historyStartLeadSeconds),
      speed: playbackSpeed
    } satisfies PlaybackMode;
    const compact = !realtime;
    historyPlaying = true;
    historyPaused = false;
    playbackClockOriginMillis = originMillis;
    playbackClockStartedAt = performance.now();
    playheadMillis = originMillis;
    const uniqueUtterances = [...new Map(utterances.map(utterance => [utteranceKey(utterance), utterance])).values()]
      .filter(utterance => utterance.endMillis >= originMillis || utterance.startMillis >= originMillis)
      .sort((a, b) => a.startMillis - b.startMillis || a.channel.localeCompare(b.channel));
    historySession = {
      playbackId,
      channels,
      utterances: uniqueUtterances,
      originMillis,
      compact,
      compactIntervals: [],
      playbackMode,
      followLive: options.followLive ?? false,
      openExtents: new Map(),
      abort,
      nextMillis: originMillis,
      cursors: new Map(),
      activeStreams: new Set(),
      fetching: false,
      scheduledUntilMillis: originMillis
    };
    historySession.compactIntervals = compact
      ? buildCompactPlaybackIntervals(historySession, uniqueUtterances, originMillis) : [];
    status = `Fetching history near ${utcTime(originMillis)}...`;
    await queueNextHistoryWindow(historySession);
  }

  async function queueNextHistoryWindow(session: HistoryPlaybackSession | null) {
    if (!session || session !== historySession || session.abort.signal.aborted || session.fetching) {
      return;
    }
    session.fetching = true;
    try {
      while (session === historySession && !session.abort.signal.aborted) {
        // Pick up utterances recorded since the snapshot, and the end of ones that were open.
        if (await refreshSessionUtterances(session)) continue;
        if (session !== historySession || session.abort.signal.aborted) return;
        const window = nextHistoryWindow(session);
        if (!window) {
          completePlayback(session);
          return;
        }

        const chunk = await fetchUtterancePacketWindow(window.requests, window.horizonMillis,
          session.originMillis, session.abort.signal);
        const activeChannels = new Set(session.channels);
        const requestsById = new Map(window.requests.map(request => [request.id, request]));
        const relevantUpdates = chunk.updates.filter(update => {
          const request = requestsById.get(update.id);
          return !!request && activeChannels.has(request.utterance.channel);
        });
        const advanced = relevantUpdates.some(update => {
          const request = requestsById.get(update.id);
          const previousOffset = session.cursors.get(update.id)?.nextOffset
            ?? request?.byteOffset
            ?? request?.utterance.startOffset
            ?? 0;
          return update.nextOffset > previousOffset;
        });
        for (const update of relevantUpdates) {
          session.cursors.set(update.id, {
            nextOffset: update.nextOffset,
            nextMillis: update.nextMillis,
            complete: update.complete
          });
        }
        session.nextMillis = nextHistoryWindowStart(session, window.horizonMillis);
        const playablePackets = chunk.packets.filter(packet => activeChannels.has(packet.channelName));
        if (!playablePackets.length) {
          if (advanced || chunk.packets.length || !relevantUpdates.length) {
            continue;
          }
          if (relevantUpdates.some(update => !update.complete)) {
            status = 'Waiting for recorded audio bytes...';
            return;
          }
          continue;
        }

        extendOpenExtents(session, playablePackets);
        const playbackPackets = playablePackets
          .map(packet => historyPlaybackPacket(session, packet))
          .filter((packet): packet is OpusPacket => packet !== null);
        // Streams without queued packets never go idle; don't track them.
        if (!playbackPackets.length) continue;
        anchorPlaybackWindow(session, playbackPackets);
        for (const packet of playbackPackets) {
          session.activeStreams.add(packet.streamKey);
        }
        for (const packet of playbackPackets) {
          if (session.abort.signal.aborted) break;
          audio.enqueue(packet, session.playbackMode);
          session.scheduledUntilMillis = Math.max(session.scheduledUntilMillis,
            (packet.playbackMillis ?? packet.unixMillis) + packet.durationMillis);
        }
        status = `Queued ${playbackPackets.length} historical packets`;
        return;
      }
    } catch (error) {
      if (!session.abort.signal.aborted && session === historySession) {
        status = error instanceof Error ? error.message : String(error);
      }
    } finally {
      session.fetching = false;
    }
  }


  /** Window fetched after the previous one played out is late; shift the audio origin by the lateness. */
  function anchorPlaybackWindow(session: HistoryPlaybackSession, packets: OpusPacket[]) {
    const mode = session.playbackMode;
    const firstMillis = Math.min(...packets.map(packet => packet.playbackMillis ?? packet.unixMillis));
    const dueAudioTime = mode.originAudioTime + (firstMillis - mode.originMillis) / (1000 * mode.speed);
    const earliestAudioTime = audio.audioTime(historyStartLeadSeconds);
    if (dueAudioTime < earliestAudioTime) {
      mode.originAudioTime += earliestAudioTime - dueAudioTime;
    }
    syncPlaybackClock(session);
  }

  /** Align playhead clock with the audio origin. */
  function syncPlaybackClock(session: HistoryPlaybackSession) {
    const mode = session.playbackMode;
    playbackClockOriginMillis = mode.originMillis;
    playbackClockStartedAt = performance.now() + (mode.originAudioTime - audio.currentTime()) * 1000;
  }

  /** Still being recorded: the recorder writes the record with no duration until the utterance closes. */
  function isOpenUtterance(utterance: Utterance) {
    return utterance.endMillis <= utterance.startMillis;
  }

  /** Remember how far packets of open utterances reach, so compact playback has an interval for them. */
  function extendOpenExtents(session: HistoryPlaybackSession, packets: OpusPacket[]) {
    let extended = false;
    for (const utterance of session.utterances) {
      if (!isOpenUtterance(utterance)) continue;
      const key = utteranceKey(utterance);
      let end = session.openExtents.get(key) ?? 0;
      for (const packet of packets) {
        if (packet.channelName === utterance.channel && packet.unixMillis >= utterance.startMillis) {
          end = Math.max(end, packet.unixMillis + packet.durationMillis);
        }
      }
      if (end > (session.openExtents.get(key) ?? 0)) {
        session.openExtents.set(key, end);
        extended = true;
      }
    }
    if (extended && session.compact) {
      session.compactIntervals = buildCompactPlaybackIntervals(session, session.utterances, session.originMillis);
    }
  }

  /**
   * Re-reads the recording index from the newest utterance the session knows. Open utterances are
   * replaced by their closed records (or dropped if the recorder discarded them) and, for sessions
   * that follow live, utterances recorded since the snapshot are appended. Returns whether the
   * session changed.
   */
  async function refreshSessionUtterances(session: HistoryPlaybackSession) {
    const open = session.utterances.filter(isOpenUtterance);
    if (!open.length && !session.followLive) return false;
    const newestByChannel = new Map<string, number>();
    for (const utterance of session.utterances) {
      newestByChannel.set(utterance.channel, Math.max(newestByChannel.get(utterance.channel) ?? 0, utterance.startMillis));
    }
    // Per channel, so a quiet channel does not make the scan of a busy one reach back to its last utterance.
    const scans = session.followLive
      ? session.channels.map(channel => ({ channel, fromMillis: newestByChannel.get(channel) ?? session.originMillis }))
      : [...new Set(open.map(utterance => utterance.channel))].map(channel => ({
        channel,
        fromMillis: Math.min(...open.filter(utterance => utterance.channel === channel).map(utterance => utterance.startMillis))
      }));
    const fromByChannel = new Map(scans.map(scan => [scan.channel, scan.fromMillis]));
    const fresh = (await Promise.all(scans.map(scan =>
      fetchHistoryIndex([scan.channel], scan.fromMillis, Number.POSITIVE_INFINITY)))).flat();
    if (session !== historySession || session.abort.signal.aborted) return false;

    const freshByKey = new Map(fresh.map(utterance => [utteranceKey(utterance), utterance]));
    const channels = new Set(session.channels);
    let changed = false;
    const next: Utterance[] = [];
    for (const utterance of session.utterances) {
      const key = utteranceKey(utterance);
      const update = freshByKey.get(key);
      if (!update) {
        // An open record that vanished was truncated away by the recorder.
        if (isOpenUtterance(utterance) && utterance.startMillis >= (fromByChannel.get(utterance.channel) ?? Infinity)) {
          session.cursors.delete(key);
          session.openExtents.delete(key);
          changed = true;
          continue;
        }
        next.push(utterance);
      } else if (isOpenUtterance(utterance) && !isOpenUtterance(update)) {
        next.push(update);
        session.openExtents.delete(key);
        changed = true;
      } else {
        next.push(utterance);
      }
      freshByKey.delete(key);
    }
    if (session.followLive) {
      for (const utterance of freshByKey.values()) {
        if (!channels.has(utterance.channel)) continue;
        if (utterance.endMillis < session.originMillis && utterance.startMillis < session.originMillis) continue;
        next.push(utterance);
        changed = true;
      }
    }
    if (!changed) return false;
    session.utterances = next.sort((a, b) => a.startMillis - b.startMillis || a.channel.localeCompare(b.channel));
    if (session.compact) {
      session.compactIntervals = buildCompactPlaybackIntervals(session, session.utterances, session.originMillis);
    }
    return true;
  }

  function nextHistoryWindow(session: HistoryPlaybackSession) {
    return nextTimelineHistoryWindow(session);
  }

  function nextTimelineHistoryWindow(session: HistoryPlaybackSession) {
    let startMillis = session.nextMillis;
    let horizonMillis = startMillis + playbackFetchWindowMillis;
    let requests = historyWindowRequests(session, startMillis, horizonMillis);
    if (!requests.length) {
      const next = session.utterances.find(utterance =>
        utterance.startMillis > startMillis && !session.cursors.get(utteranceKey(utterance))?.complete);
      if (!next) return null;
      startMillis = next.startMillis;
      horizonMillis = startMillis + playbackFetchWindowMillis;
      requests = historyWindowRequests(session, startMillis, horizonMillis);
    }
    return requests.length ? { horizonMillis, requests } : null;
  }

  function historyWindowRequests(session: HistoryPlaybackSession, startMillis: number, horizonMillis: number) {
    const requests: HistoryPacketWindowRequest[] = [];
    for (const utterance of session.utterances) {
      if (utterance.startMillis > horizonMillis) continue;
      // An utterance still being recorded has no end yet; its cursor decides when it is done.
      if (!isOpenUtterance(utterance) && utterance.endMillis < startMillis) continue;
      const id = utteranceKey(utterance);
      const cursor = session.cursors.get(id);
      if (cursor?.complete || !utterance.opusUrl || utterance.startOffset === undefined) continue;
      requests.push({
        id,
        utterance,
        streamKey: historyStreamKey(session, utterance.channel),
        byteOffset: cursor?.nextOffset,
        packetMillis: cursor?.nextMillis
      });
    }
    return requests;
  }

  function historyPlaybackPacket(session: HistoryPlaybackSession, packet: OpusPacket) {
    if (!session.compact) return packet;
    const playbackMillis = compactPlaybackMillis(session, packet.unixMillis);
    return playbackMillis === null ? null : { ...packet, playbackMillis };
  }

  function buildCompactPlaybackIntervals(session: Pick<HistoryPlaybackSession, 'openExtents'>,
                                         utterances: Utterance[], originMillis: number) {
    const intervals: { startMillis: number; endMillis: number }[] = [];
    for (const utterance of utterances) {
      const startMillis = Math.max(originMillis, utterance.startMillis);
      const endMillis = isOpenUtterance(utterance)
        ? session.openExtents.get(utteranceKey(utterance)) ?? 0
        : utteranceEffectiveEndMillis(utterance);
      if (endMillis <= startMillis) continue;
      const previous = intervals[intervals.length - 1];
      if (previous && startMillis <= previous.endMillis) {
        previous.endMillis = Math.max(previous.endMillis, endMillis);
      } else {
        intervals.push({ startMillis, endMillis });
      }
    }

    let playbackStartMillis = originMillis;
    return intervals.map(interval => {
      const compactInterval = { ...interval, playbackStartMillis };
      playbackStartMillis += interval.endMillis - interval.startMillis;
      return compactInterval;
    });
  }

  function compactPlaybackMillis(session: HistoryPlaybackSession, packetMillis: number) {
    for (const interval of session.compactIntervals) {
      if (packetMillis < interval.startMillis) {
        return interval.playbackStartMillis;
      }
      if (packetMillis <= interval.endMillis) {
        return interval.playbackStartMillis + packetMillis - interval.startMillis;
      }
    }
    return null;
  }

  function originalMillisForCompactPlayback(session: HistoryPlaybackSession, playbackMillis: number) {
    for (const interval of session.compactIntervals) {
      const playbackEndMillis = interval.playbackStartMillis + interval.endMillis - interval.startMillis;
      if (playbackMillis < interval.playbackStartMillis) return interval.startMillis;
      if (playbackMillis <= playbackEndMillis) {
        return interval.startMillis + playbackMillis - interval.playbackStartMillis;
      }
    }
    const last = session.compactIntervals[session.compactIntervals.length - 1];
    return last?.endMillis ?? playbackMillis;
  }

  function utteranceEffectiveEndMillis(utterance: Utterance) {
    const durationEndMillis = utterance.durationMillis && utterance.durationMillis > 0
      ? utterance.startMillis + utterance.durationMillis
      : utterance.endMillis;
    return Math.max(utterance.startMillis, durationEndMillis);
  }

  function historyStreamKey(session: HistoryPlaybackSession, channel: string) {
    return `history:${session.playbackId}:${channel}`;
  }

  function nextHistoryWindowStart(session: HistoryPlaybackSession, horizonMillis: number) {
    const incompleteMillis = [...session.cursors.values()]
      .filter(cursor => !cursor.complete && cursor.nextMillis < horizonMillis)
      .map(cursor => cursor.nextMillis);
    return incompleteMillis.length ? Math.min(...incompleteMillis) : horizonMillis;
  }

  function isSessionStream(streamKey: string, session: HistoryPlaybackSession | null): session is HistoryPlaybackSession {
    return !!session && streamKey.startsWith(`history:${session.playbackId}:`);
  }

  function channelFromHistoryStreamKey(streamKey: string) {
    return streamKey.replace(/^history:\d+:/, '');
  }

  function downloadPlayheadUtterances() {
    void downloadUtterances(playheadUtterances);
  }

  function changeDownloadFormat(format: 'ogg' | 'wav') {
    downloadFormat = format;
    try {
      localStorage.setItem(downloadFormatStorageKey, format);
    } catch {
      // Storage can be unavailable in private or locked-down browser contexts.
    }
  }

  /** Transmissions as files of the chosen format; many go into one zip instead. */
  async function downloadUtterances(utterances: Utterance[]) {
    if (!utterances.length) return;
    const format = downloadFormat;
    try {
      status = `Preparing ${utterances.length} transmission${utterances.length > 1 ? 's' : ''}...`;
      const files = await Promise.all(utterances.map(async utterance => {
        const packets = await fetchUtterancePackets(utterance, `download:${utterance.channel}`);
        const file = transmissionFile(utterance, packets, markStationText(utterance.channel));
        if (format === 'ogg') return file;
        const wav = await opusPacketsToWav(packets);
        return { name: file.name.replace(/\.opus$/, '.wav'), parts: [new Uint8Array(await wav.arrayBuffer())] };
      }));
      if (files.length <= maxSeparateDownloads) {
        for (const [index, file] of files.entries()) {
          if (index > 0) await new Promise(resolve => setTimeout(resolve, separateDownloadGapMillis));
          saveBlob(new Blob(file.parts, { type: format === 'ogg' ? 'audio/ogg' : 'audio/wav' }), file.name);
        }
        status = files.length === 1 ? `Downloaded ${files[0].name}` : `Downloaded ${files.length} files`;
        return;
      }
      const fileName = `jarband_${new Date(utterances[0].startMillis).toISOString().slice(0, 19).replace(/[-:]/g, '')}Z.zip`;
      saveBlob(zipStored(files, new Date()), fileName);
      status = `Downloaded ${fileName}`;
    } catch (error) {
      status = error instanceof Error ? error.message : String(error);
    }
  }

  function saveBlob(blob: Blob, fileName: string) {
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = fileName;
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 30_000);
  }

  function handleFrameScheduled(streamKey: string, targetMillis: number, startTime: number,
                                durationSeconds: number, channelName: string) {
    if (!streamKey.startsWith('history:')) return;
    const channel = channelName || channelFromHistoryStreamKey(streamKey);
    const delayMillis = Math.max(0, (startTime - audio.currentTime()) * 1000);
    const startAtMillis = performance.now() + delayMillis;
    const endAtMillis = startAtMillis + durationSeconds * 1000 + 150;
    scheduledHistoryFrames = [
      ...scheduledHistoryFrames.filter(frame => frame.endAtMillis > performance.now()),
      {
        channel,
        targetMillis,
        startAtMillis,
        endAtMillis
      }
    ];
    if (!showHistoryList) return;
    const utterance = listedHistory().find(item =>
      item.channel === channel
        && targetMillis >= item.startMillis
        && targetMillis <= item.endMillis);
    if (!utterance) return;
    rowHighlighter.mark(utterance, delayMillis, durationSeconds * 1000 + 150);
  }

  /** The rows the list shows; read directly so it is current before the reactive slice updates. */
  function listedHistory() {
    return recentHistory.length > maxHistoryListRows ? recentHistory.slice(0, maxHistoryListRows) : recentHistory;
  }

  function refreshVisiblePlaybackHighlights() {
    const nowMillis = performance.now();
    scheduledHistoryFrames = scheduledHistoryFrames.filter(frame => frame.endAtMillis > nowMillis);
    if (!showHistoryList || !scheduledHistoryFrames.length) return;
    for (const utterance of listedHistory()) {
      const frame = scheduledHistoryFrames.find(item =>
        item.channel === utterance.channel
          && item.targetMillis >= utterance.startMillis
          && item.targetMillis <= utterance.endMillis);
      if (!frame) continue;
      rowHighlighter.mark(utterance,
        Math.max(0, frame.startAtMillis - nowMillis),
        Math.max(250, frame.endAtMillis - Math.max(nowMillis, frame.startAtMillis)));
    }
  }

  function updateTimelinePlaybackClock() {
    if (!historyPlaying) return;
    playheadMillis = currentTimelinePlayhead();
  }

  /** Clock position in playback-timeline millis, clamped to [origin, scheduledUntil]. */
  function playbackClockMillis(nowMillis = performance.now()) {
    if (!historyPlaying || playbackClockOriginMillis <= 0 || playbackClockStartedAt <= 0) return null;
    const playbackMillis = playbackClockOriginMillis + (nowMillis - playbackClockStartedAt) * playbackSpeed;
    const session = historySession;
    return session ? clamp(playbackMillis, session.originMillis, session.scheduledUntilMillis) : playbackMillis;
  }

  function currentTimelinePlayhead() {
    const nowMillis = performance.now();
    const activeFrame = scheduledHistoryFrames
      .filter(frame => frame.startAtMillis <= nowMillis && frame.endAtMillis >= nowMillis)
      .sort((a, b) => b.startAtMillis - a.startAtMillis)[0];
    if (activeFrame) {
      return activeFrame.targetMillis;
    }
    const playbackMillis = playbackClockMillis(nowMillis);
    if (playbackMillis !== null) {
      return historySession?.compact ? originalMillisForCompactPlayback(historySession, playbackMillis) : playbackMillis;
    }
    if (realtimePlayback && historyPlaying && !historyPaused) {
      return Date.now();
    }
    return playheadMillis || timelineToMillis || Date.now();
  }

  function appendLiveUtterance(utterance: Utterance) {
    rememberHistoryRecordingFile(utterance);
    if (selected.size === 0 || !selected.has(utterance.channel)) {
      return;
    }
    if (timelineFollowRealtime && timelineToMillis > timelineFromMillis) {
      const latestTo = Math.max(Date.now(), utterance.endMillis, utterance.startMillis);
      const span = timelineSpanMillis;
      timelineToMillis = latestTo;
      timelineFromMillis = Math.max(0, latestTo - span);
      syncHistoryRangeControls((timelineFromMillis + timelineToMillis) / 2);
    }
    if (utterance.endMillis < timelineFromMillis || utterance.startMillis > timelineToMillis) {
      return;
    }
    const key = utteranceKey(utterance);
    recentHistory = [utterance, ...recentHistory.filter(item => utteranceKey(item) !== key)]
      .sort((a, b) => b.startMillis - a.startMillis)
      .slice(0, historyPageSize * 50);
    historyHasOlder = true;
  }

  function lastActiveText(channel: Channel) {
    if (channel.active) return 'active';
    if (!channel.lastActivityMillis) return 'never';
    const seconds = Math.max(0, Math.round((now - channel.lastActivityMillis) / 1000));
    if (seconds < 60) return `${seconds}s ago`;
    const minutes = Math.round(seconds / 60);
    if (minutes < 60) return `${minutes}m ago`;
    return `${Math.round(minutes / 60)}h ago`;
  }

  /** Channels are searched by frequency, station label and callsign alike. */
  function matchesFilter(channel: Channel, query: string) {
    const needle = query.trim().toLowerCase();
    if (!needle) return true;
    return [channel.name, channel.label, channel.callsign]
      .some(field => field !== undefined && field.toLowerCase().includes(needle));
  }

  function stationText(channel: Channel) {
    return channel.label ?? '';
  }

  /** Hovering the station name spells it out: the callsign, or the label when it is cut off. */
  function stationTitleText(channel: Channel) {
    return channel.callsign ?? channel.label ?? '';
  }

  function verticalLimit(hundredsFeet: number | undefined) {
    if (hundredsFeet === undefined) return '';
    return hundredsFeet === 0 ? 'GND' : String(hundredsFeet).padStart(3, '0');
  }

  /** Vertical limits as an en-dashed range, e.g. "040\u2013095", "\u2013095" or "GND\u2013". */
  function verticalLimitsText(channel: Channel) {
    if (channel.bot === undefined && channel.top === undefined) return '';
    return `${verticalLimit(channel.bot)}\u2013${verticalLimit(channel.top)}`;
  }

  function utcTime(millis: number) {
    if (!Number.isFinite(millis)) return '';
    const iso = new Date(millis).toISOString();
    return `${iso.slice(11, 19)}.${iso.charAt(20)}Z`;
  }

  function utcDate(millis: number) {
    if (!Number.isFinite(millis)) return '';
    return new Date(millis).toISOString().slice(0, 10);
  }

  function showDateSeparator(index: number) {
    if (index <= 0) return true;
    return utcDate(recentHistory[index].startMillis) !== utcDate(recentHistory[index - 1].startMillis);
  }

  function utcDateValue(millis: number) {
    if (!Number.isFinite(millis)) return '';
    return new Date(millis).toISOString().slice(0, 10);
  }

  function utcDayStartMillis(value: string) {
    if (!value) return 0;
    const [year, month, day] = value.split('-').map(Number);
    if (!year || !month || !day) return 0;
    return Date.UTC(year, month - 1, day);
  }

  function hourSlotLabel(slot: number) {
    const totalMinutes = clamp(Math.round(slot), 0, 47) * 30;
    const hours = Math.floor(totalMinutes / 60);
    const minutes = totalMinutes % 60;
    return `${hours.toString().padStart(2, '0')}:${minutes.toString().padStart(2, '0')}Z`;
  }

  function syncHistoryRangeControls(centerMillis: number) {
    if (!Number.isFinite(centerMillis)) return;
    historyDateValue = utcDateValue(centerMillis);
    const dayStart = utcDayStartMillis(historyDateValue);
    historyHourSlot = clamp(Math.round((centerMillis - dayStart) / halfHourMillis), 0, 47);
  }

  function centerHistoryWindowFromControls(loadDelayMillis = 0) {
    if (!historyDateValue) {
      historyDateValue = utcDateValue(Date.now());
    }
    const centerMillis = utcDayStartMillis(historyDateValue) + historyHourSlot * halfHourMillis;
    setHistoryWindow(centerMillis - halfHourMillis, centerMillis + halfHourMillis, loadDelayMillis);
  }

  function changeHistoryDate() {
    centerHistoryWindowFromControls();
  }

  function changeHistoryHour(event: Event) {
    historyHourSlot = Number((event.currentTarget as HTMLInputElement).value);
    centerHistoryWindowFromControls(250);
  }

  function duration(utterance: Utterance) {
    const millis = utterance.durationMillis && utterance.durationMillis > 0
      ? utterance.durationMillis
      : utterance.endMillis - utterance.startMillis;
    return Number.isFinite(millis) ? Math.max(0, millis / 1000).toFixed(1) : '?';
  }

  function snr(utterance: Utterance) {
    return Number.isFinite(utterance.averageSnrDb) ? `${utterance.averageSnrDb!.toFixed(1)} dB` : '-';
  }

  function historyChannelColor(channel: string) {
    return selected.size > 1 && selected.has(channel) ? channelAccentColor(channel) : null;
  }

  function clamp(value: number, min: number, max: number) {
    return Math.min(max, Math.max(min, value));
  }

  function sameSet(left: Set<string>, right: Set<string>) {
    if (left.size !== right.size) return false;
    for (const item of left) {
      if (!right.has(item)) return false;
    }
    return true;
  }

  function storedPlaybackVolume(fallback: number) {
    try {
      const rawVolume = localStorage.getItem(playbackVolumeStorageKey);
      if (rawVolume === null) return fallback;
      const volume = Number(rawVolume);
      return Number.isFinite(volume) ? clamp(volume, 0, 1) : fallback;
    } catch {
      return fallback;
    }
  }

  function persistPlaybackVolume(volume: number) {
    try {
      localStorage.setItem(playbackVolumeStorageKey, String(volume));
    } catch {
      // Storage can be unavailable in private or locked-down browser contexts.
    }
  }
</script>

<main class:wide-view={wideView}>
  <section class="recent-section">
    <div class="section-heading">
      <div class="section-heading-main">
        <h2>Recent activity</h2>
        <div class="top-volume-control">
          <span>Vol.: {Math.round(playbackVolume * 100)} %</span>
          <input value={playbackVolume} type="range" min="0" max="1" step="0.01"
            aria-label="Playback volume" oninput={changeTopPlaybackVolume} />
          <label class="top-agc-control" title="Normalize output volume independently per channel">
            <input checked={agcEnabled} type="checkbox" aria-label="Enable per-channel AGC"
              onchange={changeTopAgc} />
            AGC
          </label>
        </div>
        <button type="button" class:active={wideView} class="view-toggle"
          aria-pressed={wideView}
          title={wideView ? 'Switch to narrow view' : 'Switch to wide view'}
          onclick={toggleWideView}>
          Wide
        </button>
        {#if me?.waterfall}
          <a class="page-link" href="/airband/spectrum.html" target="_blank" rel="noopener"
            title="Live waterfall of the whole band">Waterfall</a>
        {/if}
      </div>
      <div class="status">{status}</div>
    </div>
    <div class="channel-grid">
      {#each recentChannels as channel (channel.id)}
        <ChannelTile name={channel.name} active={channel.active} lastActiveLabel={lastActiveText(channel)}
          stationLabel={stationText(channel)} stationTitle={stationTitleText(channel)}
          verticalLimits={verticalLimitsText(channel)}
          selected={selected.has(channel.name)} historyColor={historyChannelColor(channel.name)}
          live={live.has(channel.name)}
          replaying={replayingLast.has(channel.name)}
          onHistory={showChannelHistory} onAddFilter={addChannelHistoryFilter} onRemoveFilter={removeSelected}
          onLive={toggleLive} onReplayLast={toggleLastUtterance}
            history={me?.history ?? false} />
      {/each}
    </div>
  </section>

  <details bind:open={channelsOpen}>
    <summary>Channels</summary>
    {#if channelsOpen}
      <div class="channels-controls">
        <input bind:value={filter} type="search" placeholder="Filter by frequency, station or callsign" />
        <button type="button" onclick={() => send(socket, { type: 'list_channels' })}>Refresh</button>
      </div>
      <div class="channel-grid">
        {#each filteredChannels as channel (channel.id)}
          <ChannelTile name={channel.name} active={channel.active} lastActiveLabel={lastActiveText(channel)}
            stationLabel={stationText(channel)} stationTitle={stationTitleText(channel)}
            verticalLimits={verticalLimitsText(channel)}
            selected={selected.has(channel.name)} historyColor={historyChannelColor(channel.name)}
            live={live.has(channel.name)}
            replaying={replayingLast.has(channel.name)}
            onHistory={showChannelHistory} onAddFilter={addChannelHistoryFilter} onRemoveFilter={removeSelected}
            onLive={toggleLive} onReplayLast={toggleLastUtterance}
            history={me?.history ?? false} />
        {/each}
      </div>
    {/if}
  </details>

  {#if me?.history}
  <section>
    <h2>Historical Playback</h2>
    <div class="filter-chips">
      {#if selected.size === 0}
        <span class="filter-empty">Select a channel to show history</span>
      {:else}
        {#each [...selected].sort() as name}
          <div class="filter-chip">
            <button type="button" class="filter-chip-remove" aria-label={`Remove ${name} from history filter`}
              onclick={() => removeSelected(name)}>
              <span aria-hidden="true">×</span>
            </button>
            <span class="filter-chip-name" style:color={historyChannelColor(name)}>{name}</span>
            <div class="route-buttons" aria-label={`Audio route for ${name}`}>
              {#each routeOptions as option}
                <button type="button" class:active={channelAudioRoute(name) === option.route}
                  class:muted={channelAudioRoute(name) === option.route && mutedHistoryChannels.has(name)}
                  aria-label={channelAudioRoute(name) === option.route
                    ? `${mutedHistoryChannels.has(name) ? 'Unmute' : 'Mute'} ${name}`
                    : `${option.description} for ${name}`}
                  onclick={() => setChannelAudioRoute(name, option.route)}>
                  {option.label}
                </button>
              {/each}
            </div>
          </div>
        {/each}
      {/if}
    </div>

    <div class="history-controls">
      <label class="date-control">
        <input bind:value={historyDateValue} type="date" aria-label="Timeline date in Zulu"
          onchange={changeHistoryDate} />
      </label>
      <label class="hour-control">
        <span>{hourSlotLabel(historyHourSlot)}</span>
        <input value={historyHourSlot} type="range" min="0" max="47" step="1"
          aria-label="Timeline center time in Zulu" oninput={changeHistoryHour} />
      </label>
      {#if me.marks}
      <form class="mark-form" onsubmit={saveMark}>
        <input bind:value={markNote} type="text" maxlength="2000" placeholder="Note (optional)"
          aria-label="Note for the mark" />
        <button type="submit" disabled={markChannels.length === 0 || savingMark}
          title={markChannels.length
            ? `Mark the current moment on ${markChannels.join(', ')}`
            : 'Select or listen to a channel to mark it'}>
          Mark
        </button>
      </form>
      {/if}
    </div>

    <HistoryTimeline utterances={recentHistory} fromMillis={timelineFromMillis} toMillis={timelineToMillis}
      {playheadMillis} selected={selected.size > 0} outlineBlocks={selected.size > 1}
      playing={historyPlaying}
      {playbackSpeed} {skipSilence} showList={showHistoryList}
      skipMillis={historySkipMillis} cacheBytes={rangeCacheBytes}
      activeChannels={activeTimelineChannels} nowMillis={now} realtime={realtimePlayback && historyPlaying && !historyPaused}
      onNavigate={leaveRealtimeNavigation} onWindowChange={setHistoryWindow} onPreviewPlayhead={previewTimelinePlayhead}
      onSeek={handleTimelineSeek} onTogglePlayback={toggleTimelinePlayback}
      onSkip={skipTimeline} onStop={jumpToRealtime}
      onSpeedChange={changePlaybackSpeed}
      onSkipSilenceChange={changeSkipSilence}
      onShowListChange={changeShowHistoryList}
      marks={timelineMarks} {selection} bind:selectTool onSelectionChange={changeSelection}
      downloadCount={playheadUtterances.length} onDownload={downloadPlayheadUtterances}
      {downloadFormat} onDownloadFormatChange={changeDownloadFormat} />

    {#if selected.size > 0}
      <div class="export-panel">
        <span class="export-label">Download:</span>
        <span class="export-tools">
          <button type="button" class="icon-button" class:tool-on={selectTool}
            aria-pressed={selectTool} aria-label="Select a range"
            title="Select a range: drag across the timeline (or hold Shift and drag). Drag an edge to adjust it, Esc clears it."
            onclick={() => selectTool = !selectTool}>
            <span class="icon-symbol">⇹</span>
          </button>
          <button type="button" class="icon-button" disabled={exportAbort !== null} onclick={() => setSelectionEdge('from')}
            aria-label="Start range at playhead" title="Start range at playhead">
            <span class="icon-symbol">↦</span>
          </button>
          <button type="button" class="icon-button" disabled={exportAbort !== null} onclick={() => setSelectionEdge('to')}
            aria-label="End range at playhead" title="End range at playhead">
            <span class="icon-symbol">↤</span>
          </button>
        </span>
        {#if selection}
          <span class="export-range">
            {utcDate(selection.fromMillis)} {utcTime(selection.fromMillis)} to
            {#if utcDate(selection.toMillis) !== utcDate(selection.fromMillis)}{utcDate(selection.toMillis)}{/if}
            {utcTime(selection.toMillis)}
            ({durationText(selection.toMillis - selection.fromMillis)})
          </span>
        {:else}
          <span class="filter-empty">No range selected. Use ⇹ or Shift+drag on the timeline.</span>
        {/if}
        {#if selection}
          {#if exportChannelNames().length > 1}
            <select bind:value={exportLayout} disabled={exportAbort !== null}
              aria-label="How to download several channels">
              <option value="mix">mix into mono</option>
              <option value="separate">per channel (zip)</option>
            </select>
          {/if}
          {#if exportAbort}
            <button type="button" onclick={() => exportAbort?.abort()}>Cancel</button>
          {:else}
            <button type="button" onclick={downloadExport}
              disabled={exportChannelNames().length === 0 || selection.toMillis <= selection.fromMillis}>
              Download
            </button>
            <button type="button" onclick={() => changeSelection(null)}>Clear</button>
          {/if}
        {/if}
        <span class="export-progress">{exportProgress}</span>
      </div>
    {/if}

    {#if me.marks}
    <details bind:open={marksOpen}>
      <summary>Marks{marksLoaded ? ` (${marks.length})` : ''}</summary>
      {#if marksOpen}
        {#if marksLoaded && marks.length === 0}
          <span class="filter-empty">No marks yet</span>
        {/if}
        <div class="history-list marks-list">
          {#each marks as mark (mark.id)}
            <div class="mark-row">
              <div class="mark-channels">
                {#each mark.channels as name}
                  <span class="mark-channel">
                    <strong>{name}</strong>
                    {#if markStationText(name)}<span class="station-label">{markStationText(name)}</span>{/if}
                  </span>
                {/each}
              </div>
              <span class="mark-time">{utcDate(mark.millis)} {utcTime(mark.millis)}</span>
              <span class="mark-note">{mark.note}</span>
              <div class="utterance-actions">
                <button type="button" class="icon-button" aria-label="Play from this mark"
                  title="Play from the mark"
                  onclick={() => playFromMark(mark)}>
                  <span class="icon-symbol">▶</span>
                </button>
                <button type="button" class="icon-button" aria-label="Delete this mark"
                  onclick={() => removeMark(mark)}>
                  <span class="icon-symbol">×</span>
                </button>
              </div>
            </div>
          {/each}
        </div>
      {/if}
    </details>
    {/if}

    {#if showHistoryList}
      <div class="history-list">
        {#each historyListRows as utterance, index (utteranceKey(utterance))}
          {#if showDateSeparator(index)}
            <div class="history-date">{utcDate(utterance.startMillis)}</div>
          {/if}
          <div class:playing-row={playingRows.has(utteranceKey(utterance))} class="utterance">
            <span class="utterance-channel" role="link" tabindex="0"
              style:color={historyChannelColor(utterance.channel)}
              aria-label={`Filter history to ${utterance.channel}`}
              onclick={() => filterHistoryAtUtterance(utterance)}
              onkeydown={(event) => filterHistoryFromKey(event, utterance)}>
              {utterance.channel}
            </span>
            <span>{utcTime(utterance.startMillis)}</span>
            <span>{duration(utterance)}s</span>
            <span>{snr(utterance)}</span>
            <div class="utterance-actions">
              <button type="button" class="icon-button" aria-label="Play or stop this recording"
                onclick={() => toggleUtterancePlayback(utterance)}>
                <span class="icon-symbol">{playingRows.has(utteranceKey(utterance)) ? '■' : '▶'}</span>
              </button>
              <button type="button" class="icon-button" aria-label="Play recordings since this time"
                onclick={() => playSince(utterance)}>
                <span class="icon-symbol">⤒</span>
              </button>
              <button type="button" class="icon-button" aria-label={`Download this recording as ${downloadFormat.toUpperCase()}`}
                onclick={() => downloadUtterance(utterance)}>
                <span class="icon-symbol">↓</span>
              </button>
            </div>
          </div>
        {/each}
        {#if recentHistory.length > historyListRows.length}
          <div class="history-date">{recentHistory.length - historyListRows.length} older not listed; zoom in</div>
        {/if}
      </div>

      <div class="pager">
        <button type="button" disabled={selected.size === 0 || timelineToMillis >= now - 1000} onclick={loadNewerHistory}>Newer</button>
        <button type="button" disabled={!historyHasOlder || selected.size === 0} onclick={loadOlderHistory}>Older</button>
      </div>
    {/if}
  </section>
  {/if}

  {#if me}
    <details bind:open={accessOpen}>
      <summary>Access</summary>
      {#if accessOpen}
        <KeysPanel {me} channelNames={channelList.map(channel => channel.name)} />
      {/if}
    </details>
  {/if}
</main>

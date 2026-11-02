<script lang="ts">
  import { onDestroy, onMount } from 'svelte';
  import { channelAccentColor } from '../lib/channelColors';
  import type { TimelineMark, TimeRange, Utterance } from '../lib/types';

  const minTimelineWindowMillis = 60 * 1000;
  const maxTimelineWindowMillis = 8 * 7 * 24 * 60 * 60 * 1000;
  const timelineZoomStep = 1.6;
  /** ln(zoom) per wheel pixel; a 100 px mouse notch zooms by 1.22x. */
  const wheelZoomPerPixel = 0.002;
  /** Trackpad pinch arrives as ctrl+wheel with small deltas. */
  const pinchWheelZoomPerPixel = 0.01;
  const wheelLinePixels = 16;
  const maxWheelEventPixels = 200;
  const minTimelineSnrDb = 35;
  const maxTimelineSnrDb = 50;
  const playheadHitPixels = 10;
  const touchPlayheadHitPixels = 20;
  /** Utterances narrower than this are widened so they stay visible. */
  const blockMinPixels = 2;
  /** Same-channel blocks closer than this merge into one rectangle ... */
  const mergeGapPixels = 1;
  /** ... until the rectangle is this wide, so the envelope keeps its shape when zoomed out. */
  const maxMergedRunPixels = 6;
  const selectionEdgeHitPixels = 6;
  const markHitPixels = 5;
  /** A drag shorter than this is a click, not a selection. */
  const minSelectionPixels = 4;

  type TimelineDragMode = 'seek' | 'pan' | 'select' | 'pinch';
  type ActiveTimelineChannel = {
    name: string;
    startMillis: number;
  };

  let {
    utterances,
    fromMillis,
    toMillis,
    playheadMillis,
    selected,
    outlineBlocks,
    playing,
    playbackSpeed,
    skipSilence,
    showList,
    skipMillis,
    cacheBytes,
    activeChannels,
    nowMillis,
    realtime,
    marks,
    selection,
    selectTool = $bindable(false),
    downloadCount,
    downloadFormat,
    onNavigate,
    onWindowChange,
    onPreviewPlayhead,
    onSeek,
    onTogglePlayback,
    onSkip,
    onStop,
    onSpeedChange,
    onSkipSilenceChange,
    onShowListChange,
    onSelectionChange,
    onDownload,
    onDownloadFormatChange
  }: {
    utterances: Utterance[];
    fromMillis: number;
    toMillis: number;
    playheadMillis: number;
    selected: boolean;
    outlineBlocks: boolean;
    playing: boolean;
    playbackSpeed: number;
    skipSilence: boolean;
    showList: boolean;
    skipMillis: number;
    cacheBytes: number;
    activeChannels: ActiveTimelineChannel[];
    nowMillis: number;
    realtime: boolean;
    marks: TimelineMark[];
    selection: TimeRange | null;
    /** Plain drag selects a range. */
    selectTool?: boolean;
    /** How many transmissions are under the playhead, for the download button. */
    downloadCount: number;
    downloadFormat: 'ogg' | 'wav';
    onNavigate: () => void;
    onWindowChange: (fromMillis: number, toMillis: number, loadDelayMillis?: number) => void;
    onPreviewPlayhead: (millis: number) => void;
    onSeek: (millis: number) => void;
    onTogglePlayback: () => void;
    onSkip: (deltaMillis: number) => void;
    onStop: () => void;
    onSpeedChange: (speed: number) => void;
    onSkipSilenceChange: (skipSilence: boolean) => void;
    onShowListChange: (showList: boolean) => void;
    onSelectionChange: (range: TimeRange | null) => void;
    onDownload: () => void;
    onDownloadFormatChange: (format: 'ogg' | 'wav') => void;
  } = $props();

  let canvas = $state<HTMLCanvasElement | null>(null);
  let dragMode = $state<TimelineDragMode | null>(null);
  let dragStartX = $state(0);
  let dragStartFromMillis = $state(0);
  let dragStartToMillis = $state(0);
  let dragMoved = $state(false);
  /** The end of the selection that stays put while the other follows the pointer. */
  let dragAnchorMillis = 0;
  /** A drag that began a new selection seeks instead when it turns out to be a click. */
  let dragStartedSelection = false;
  let hoverCursor = $state('');
  let hoverTitle = $state('');
  let viewFromMillis = $state(0);
  let viewToMillis = $state(0);
  let drawFrame = 0;
  let wheelFrame = 0;
  let wheelZoomLog = 0;
  let wheelPanPixels = 0;
  let wheelRatio = 0.5;
  let wheelWidth = 1;
  /** Pointers down on the canvas, by id: client x and y. */
  const activePointers = new Map<number, { x: number; y: number }>();
  let pinchStartDistance = 1;
  let pinchStartSpan = 0;
  let pinchAnchorMillis = 0;
  let selectionBeforeDrag: TimeRange | null = null;

  $effect(() => {
    if (dragMode) return;
    viewFromMillis = fromMillis;
    viewToMillis = toMillis;
  });

  let effectiveFromMillis = $derived(viewFromMillis || fromMillis);
  let effectiveToMillis = $derived(viewToMillis || toMillis);
  let spanMillis = $derived(Math.max(minTimelineWindowMillis, effectiveToMillis - effectiveFromMillis));
  let ticks = $derived(buildTimelineTicks(effectiveFromMillis, effectiveToMillis));
  let playheadPercent = $derived(timelinePositionPercent(playheadMillis, effectiveFromMillis, effectiveToMillis));
  let effectiveRealtime = $derived(realtime);

  $effect(() => {
    scheduleDraw(canvas, ticks, utterances, activeChannels, playheadMillis, effectiveFromMillis, effectiveToMillis,
      effectiveRealtime, nowMillis, outlineBlocks, marks, selection);
  });

  onMount(() => {
    const redraw = () => scheduleDraw(canvas, ticks, utterances, activeChannels, playheadMillis,
      effectiveFromMillis, effectiveToMillis, effectiveRealtime, nowMillis, outlineBlocks, marks, selection);
    window.addEventListener('resize', redraw);
    return () => window.removeEventListener('resize', redraw);
  });

  onDestroy(() => {
    if (drawFrame) cancelAnimationFrame(drawFrame);
    if (wheelFrame) cancelAnimationFrame(wheelFrame);
  });

  /** Vertical wheel zooms around the pointer, horizontal wheel pans; deltas are summed per frame. */
  function wheelTimeline(event: WheelEvent) {
    if (!selected || toMillis <= fromMillis) return;
    event.preventDefault();
    if (dragMode) return;
    const element = event.currentTarget as HTMLElement;
    const rect = element.getBoundingClientRect();
    wheelRatio = clamp((event.clientX - rect.left) / Math.max(1, rect.width), 0, 1);
    wheelWidth = Math.max(1, rect.width);
    const gain = event.ctrlKey ? pinchWheelZoomPerPixel : wheelZoomPerPixel;
    wheelZoomLog += wheelPixels(event, event.deltaY, rect.height) * gain;
    wheelPanPixels += wheelPixels(event, event.deltaX, rect.width);
    if (!wheelFrame) wheelFrame = requestAnimationFrame(applyWheel);
  }

  function wheelPixels(event: WheelEvent, delta: number, pagePixels: number) {
    const pixels = event.deltaMode === WheelEvent.DOM_DELTA_LINE ? delta * wheelLinePixels
      : event.deltaMode === WheelEvent.DOM_DELTA_PAGE ? delta * pagePixels
      : delta;
    return clamp(pixels, -maxWheelEventPixels, maxWheelEventPixels);
  }

  function applyWheel() {
    wheelFrame = 0;
    const zoomFactor = Math.exp(wheelZoomLog);
    const panMillis = wheelPanPixels / wheelWidth * spanMillis;
    wheelZoomLog = 0;
    wheelPanPixels = 0;
    const anchor = effectiveFromMillis + spanMillis * wheelRatio + panMillis;
    const nextSpan = clamp(spanMillis * zoomFactor, minTimelineWindowMillis, maxTimelineWindowMillis);
    const nextFrom = anchor - nextSpan * wheelRatio;
    setLocalTimelineWindow(nextFrom, nextFrom + nextSpan);
    onNavigate();
    onWindowChange(viewFromMillis, viewToMillis, 450);
  }

  function zoomTimelineButton(direction: 'in' | 'out') {
    if (!selected || toMillis <= fromMillis) return;
    zoomTimelineAt(effectiveRealtime ? 1 : 0.5, direction === 'out' ? timelineZoomStep : 1 / timelineZoomStep, 250);
  }

  function zoomTimelineAt(ratio: number, zoomFactor: number, loadDelayMillis = 0) {
    const anchor = effectiveFromMillis + spanMillis * ratio;
    const nextSpan = clamp(spanMillis * zoomFactor, minTimelineWindowMillis, maxTimelineWindowMillis);
    let nextFrom = anchor - nextSpan * ratio;
    let nextTo = nextFrom + nextSpan;
    [nextFrom, nextTo] = clampWindow(nextFrom, nextTo);
    viewFromMillis = nextFrom;
    viewToMillis = nextTo;
    onNavigate();
    onWindowChange(nextFrom, nextTo, loadDelayMillis);
  }

  function beginTimelineDrag(event: PointerEvent) {
    if (!selected || toMillis <= fromMillis || event.button !== 0) return;
    const element = event.currentTarget as HTMLCanvasElement;
    element.setPointerCapture(event.pointerId);
    activePointers.set(event.pointerId, { x: event.clientX, y: event.clientY });
    if (activePointers.size === 2) {
      beginPinch(element);
      return;
    }
    if (activePointers.size > 2 || dragMode) return;
    const rect = element.getBoundingClientRect();
    const cursorX = event.clientX - rect.left;
    const playheadX = playheadPercent === null ? Number.NaN : (playheadPercent / 100) * rect.width;
    const hitPixels = event.pointerType === 'touch' ? touchPlayheadHitPixels : playheadHitPixels;
    const edge = selectionEdgeAt(cursorX, rect.width);
    selectionBeforeDrag = selection;
    dragStartX = event.clientX;
    dragStartFromMillis = effectiveFromMillis;
    dragStartToMillis = effectiveToMillis;
    dragMoved = false;
    dragStartedSelection = false;
    viewFromMillis = effectiveFromMillis;
    viewToMillis = effectiveToMillis;
    if (Math.abs(cursorX - playheadX) <= hitPixels) {
      dragMode = 'seek';
      onPreviewPlayhead(millisFromTimelineEvent(event, element));
    } else if (edge && selection) {
      dragMode = 'select';
      dragAnchorMillis = edge === 'from' ? selection.toMillis : selection.fromMillis;
    } else if (selectTool || event.shiftKey) {
      dragMode = 'select';
      dragAnchorMillis = millisFromTimelineEvent(event, element);
      dragStartedSelection = true;
    } else {
      dragMode = 'pan';
      onNavigate();
    }
  }

  /** A second finger turns whatever the first one started into a pinch zoom. */
  function beginPinch(element: HTMLElement) {
    if (dragMode === 'seek') {
      onSeek(playheadMillis);
    } else if (dragMode === 'select' && dragMoved) {
      onSelectionChange(selectionBeforeDrag);
    }
    if (dragMode !== 'pan') onNavigate();
    dragMode = 'pinch';
    dragMoved = true;
    viewFromMillis = effectiveFromMillis;
    viewToMillis = effectiveToMillis;
    const rect = element.getBoundingClientRect();
    const { midX, distance } = pinchGeometry();
    pinchStartDistance = Math.max(1, distance);
    pinchStartSpan = effectiveToMillis - effectiveFromMillis;
    pinchAnchorMillis = effectiveFromMillis + pinchStartSpan * (midX - rect.left) / Math.max(1, rect.width);
  }

  function pinchGeometry() {
    const [a, b] = [...activePointers.values()];
    return { midX: (a.x + b.x) / 2, distance: Math.hypot(a.x - b.x, a.y - b.y) };
  }

  /** Keeps the instant first under the fingers' midpoint there while the span follows their spread. */
  function movePinch(element: HTMLElement) {
    if (activePointers.size !== 2) return;
    const rect = element.getBoundingClientRect();
    const { midX, distance } = pinchGeometry();
    const ratio = (midX - rect.left) / Math.max(1, rect.width);
    const nextSpan = clamp(pinchStartSpan * pinchStartDistance / Math.max(1, distance),
      minTimelineWindowMillis, maxTimelineWindowMillis);
    const nextFrom = pinchAnchorMillis - nextSpan * ratio;
    setLocalTimelineWindow(nextFrom, nextFrom + nextSpan);
    onWindowChange(viewFromMillis, viewToMillis, -1);
  }

  function moveTimelineDrag(event: PointerEvent) {
    const element = event.currentTarget as HTMLCanvasElement;
    if (activePointers.has(event.pointerId)) {
      activePointers.set(event.pointerId, { x: event.clientX, y: event.clientY });
    }
    if (!dragMode) {
      updateHover(event, element);
      return;
    }
    if (dragMode === 'pinch') {
      movePinch(element);
      return;
    }
    const threshold = dragMode === 'select' ? minSelectionPixels : 3;
    dragMoved ||= Math.abs(event.clientX - dragStartX) > threshold;
    if (dragMode === 'seek') {
      onPreviewPlayhead(millisFromTimelineEvent(event, element));
      return;
    }
    if (dragMode === 'select') {
      if (dragMoved) onSelectionChange(orderedRange(dragAnchorMillis, millisFromTimelineEvent(event, element)));
      return;
    }
    const rect = element.getBoundingClientRect();
    const deltaRatio = (event.clientX - dragStartX) / Math.max(1, rect.width);
    const deltaMillis = -deltaRatio * (dragStartToMillis - dragStartFromMillis);
    setLocalTimelineWindow(dragStartFromMillis + deltaMillis, dragStartToMillis + deltaMillis);
    onWindowChange(viewFromMillis, viewToMillis, -1);
  }

  function endTimelineDrag(event: PointerEvent) {
    const element = event.currentTarget as HTMLCanvasElement;
    if (element.hasPointerCapture(event.pointerId)) {
      element.releasePointerCapture(event.pointerId);
    }
    activePointers.delete(event.pointerId);
    if (!dragMode) return;
    if (dragMode === 'pinch') {
      // The pinch ends with the last finger; one left behind does not start a pan.
      if (activePointers.size > 0) return;
      dragMode = null;
      onWindowChange(viewFromMillis, viewToMillis, 350);
      return;
    }
    const mode = dragMode;
    dragMode = null;
    if (mode === 'select') {
      if (dragMoved) {
        onSelectionChange(orderedRange(dragAnchorMillis, millisFromTimelineEvent(event, element)));
      } else if (dragStartedSelection) {
        onSeek(millisFromTimelineEvent(event, element));
      }
    } else if (mode === 'seek') {
      onSeek(millisFromTimelineEvent(event, element));
    } else if (!dragMoved) {
      onSeek(millisFromTimelineEvent(event, element));
    } else {
      onWindowChange(viewFromMillis, viewToMillis, 350);
    }
    updateHover(event, element);
  }

  function cancelTimelineDrag(event: PointerEvent) {
    const element = event.currentTarget as HTMLCanvasElement;
    if (element.hasPointerCapture(event.pointerId)) {
      element.releasePointerCapture(event.pointerId);
    }
    activePointers.delete(event.pointerId);
    // Commit seek drag so draggingPlayhead is cleared.
    if (dragMode === 'seek') onSeek(millisFromTimelineEvent(event, element));
    if (dragMode === 'pinch' || dragMode === 'pan') onWindowChange(viewFromMillis, viewToMillis, 350);
    if (dragMode !== 'pinch' || activePointers.size === 0) dragMode = null;
  }

  function timelineKey(event: KeyboardEvent) {
    if (event.key === 'Escape' && selection) {
      event.preventDefault();
      onSelectionChange(null);
    }
  }

  /** The pointer over a selection edge can drag it; over a mark, it shows the mark's note. */
  function updateHover(event: PointerEvent, element: HTMLElement) {
    const rect = element.getBoundingClientRect();
    const cursorX = event.clientX - rect.left;
    const mark = marks.find(item => {
      const x = xOfMillis(item.millis, rect.width);
      return x !== null && Math.abs(x - cursorX) <= markHitPixels;
    });
    hoverTitle = mark?.label ?? '';
    hoverCursor = selectionEdgeAt(cursorX, rect.width) ? 'ew-resize'
      : selectTool || event.shiftKey ? 'text'
      : '';
  }

  function selectionEdgeAt(cursorX: number, width: number): 'from' | 'to' | null {
    if (!selection) return null;
    const fromX = xOfMillis(selection.fromMillis, width);
    const toX = xOfMillis(selection.toMillis, width);
    // A narrow selection is widened from the side nearest the pointer.
    const fromDistance = fromX === null ? Infinity : Math.abs(cursorX - fromX);
    const toDistance = toX === null ? Infinity : Math.abs(cursorX - toX);
    if (Math.min(fromDistance, toDistance) > selectionEdgeHitPixels) return null;
    return fromDistance < toDistance ? 'from' : 'to';
  }

  function xOfMillis(millis: number, width: number) {
    const percent = timelinePositionPercent(millis, effectiveFromMillis, effectiveToMillis);
    return percent === null ? null : (percent / 100) * width;
  }

  function orderedRange(a: number, b: number): TimeRange {
    return { fromMillis: Math.min(a, b), toMillis: Math.max(a, b) };
  }

  function setLocalTimelineWindow(nextFrom: number, nextTo: number) {
    [viewFromMillis, viewToMillis] = clampWindow(nextFrom, nextTo);
  }

  function clampWindow(nextFrom: number, nextTo: number): [number, number] {
    const span = nextTo - nextFrom;
    const latestTo = Date.now();
    if (nextFrom < 0) {
      nextFrom = 0;
      nextTo = span;
    }
    if (nextTo > latestTo) {
      nextTo = latestTo;
      nextFrom = latestTo - span;
    }
    return [nextFrom, nextTo];
  }

  function changeSpeed(event: Event) {
    onSpeedChange(Number((event.currentTarget as HTMLInputElement).value));
  }

  function resetSpeed() {
    onSpeedChange(1);
  }

  function changeSkipSilence(event: Event) {
    onSkipSilenceChange((event.currentTarget as HTMLInputElement).checked);
  }

  function changeShowList(event: Event) {
    onShowListChange((event.currentTarget as HTMLInputElement).checked);
  }

  function millisFromTimelineEvent(event: PointerEvent, element: HTMLElement) {
    const rect = element.getBoundingClientRect();
    const ratio = clamp((event.clientX - rect.left) / Math.max(1, rect.width), 0, 1);
    return Math.round(effectiveFromMillis + spanMillis * ratio);
  }

  function historyRangeLabel() {
    if (!effectiveFromMillis || !effectiveToMillis) return '';
    const count = utterances.length === 1 ? '1 recording' : `${utterances.length} recordings`;
    return `${utcDateMinute(effectiveFromMillis)} - ${utcDateMinute(effectiveToMillis)} · ${count}`;
  }

  function cacheLabel() {
    return `Cache ${formatBytes(cacheBytes)}`;
  }

  function formatBytes(bytes: number) {
    if (!Number.isFinite(bytes) || bytes <= 0) return '0 B';
    const units = ['B', 'KiB', 'MiB', 'GiB'];
    let value = bytes;
    let unitIndex = 0;
    while (value >= 1024 && unitIndex < units.length - 1) {
      value /= 1024;
      unitIndex += 1;
    }
    const digits = value >= 10 || unitIndex === 0 ? 0 : 1;
    return `${value.toFixed(digits)} ${units[unitIndex]}`;
  }

  function utcDateTime(millis: number) {
    if (!Number.isFinite(millis) || millis <= 0) return '';
    const iso = new Date(millis).toISOString();
    return `${iso.slice(0, 19)}.${iso.charAt(20)}Z`;
  }

  function utcDateMinute(millis: number) {
    if (!Number.isFinite(millis)) return '';
    return `${new Date(millis).toISOString().slice(0, 16).replace('T', ' ')}Z`;
  }

  function timelinePositionPercent(millis: number, startMillis: number, endMillis: number) {
    if (!millis || endMillis <= startMillis || millis < startMillis || millis > endMillis) return null;
    return ((millis - startMillis) / (endMillis - startMillis)) * 100;
  }

  function buildTimelineTicks(startMillis: number, endMillis: number) {
    const span = endMillis - startMillis;
    if (span <= 0) return [];
    const hour = 60 * 60 * 1000;
    const day = 24 * hour;
    const interval = span <= 2 * hour ? 15 * 60 * 1000
      : span <= 12 * hour ? hour
      : span <= 2 * day ? 6 * hour
      : span <= 14 * day ? day
      : 7 * day;
    const builtTicks: { millis: number; left: number; label: string; major: boolean }[] = [];
    const first = Math.ceil(startMillis / interval) * interval;
    for (let millis = first; millis <= endMillis && builtTicks.length < 240; millis += interval) {
      const date = new Date(millis);
      const major = interval >= day || (date.getUTCHours() === 0 && date.getUTCMinutes() === 0);
      builtTicks.push({
        millis,
        left: ((millis - startMillis) / span) * 100,
        label: major ? date.toISOString().slice(5, 10) : `${date.toISOString().slice(11, 16)}Z`,
        major
      });
    }
    return builtTicks;
  }

  function scheduleDraw(_canvas: HTMLCanvasElement | null, _ticks: typeof ticks, _utterances: Utterance[],
                        _activeChannels: ActiveTimelineChannel[],
                        _playheadMillis: number, _fromMillis: number, _toMillis: number,
                        _realtime: boolean, _nowMillis: number, _outlineBlocks: boolean,
                        _marks: TimelineMark[], _selection: TimeRange | null) {
    if (!canvas) return;
    if (drawFrame) cancelAnimationFrame(drawFrame);
    drawFrame = requestAnimationFrame(() => {
      drawFrame = 0;
      drawTimelineCanvas();
    });
  }

  function drawTimelineCanvas() {
    if (!canvas) return;
    const rect = canvas.getBoundingClientRect();
    const width = Math.max(1, Math.round(rect.width));
    const height = Math.max(1, Math.round(rect.height));
    const scale = window.devicePixelRatio || 1;
    const pixelWidth = Math.round(width * scale);
    const pixelHeight = Math.round(height * scale);
    if (canvas.width !== pixelWidth || canvas.height !== pixelHeight) {
      canvas.width = pixelWidth;
      canvas.height = pixelHeight;
    }
    const context = canvas.getContext('2d');
    if (!context) return;
    context.setTransform(scale, 0, 0, scale, 0, 0);
    context.clearRect(0, 0, width, height);

    context.fillStyle = '#10151c';
    context.beginPath();
    context.roundRect(0, 0, width, height, 8);
    context.fill();

    const gradient = context.createLinearGradient(0, 0, 0, height * 0.42);
    gradient.addColorStop(0, 'rgb(255 255 255 / 0.03)');
    gradient.addColorStop(1, 'rgb(255 255 255 / 0)');
    context.fillStyle = gradient;
    context.fillRect(0, 0, width, height * 0.42);

    context.strokeStyle = '#26313d';
    context.beginPath();
    context.moveTo(0, height / 2);
    context.lineTo(width, height / 2);
    context.stroke();

    context.font = '11px system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif';
    context.textBaseline = 'top';
    for (const tick of ticks) {
      const x = (tick.left / 100) * width;
      context.strokeStyle = tick.major ? '#526579' : '#33404d';
      context.lineWidth = tick.major ? 2 : 1;
      context.beginPath();
      context.moveTo(x, 0);
      context.lineTo(x, height);
      context.stroke();
      context.fillStyle = tick.major ? '#c3cfda' : '#8493a2';
      context.fillText(tick.label, Math.min(width - 80, x + 6), 8, 78);
    }

    drawUtteranceBlocks(context, width, height);

    if (selection) {
      const fromX = (clamp(selection.fromMillis, effectiveFromMillis, effectiveToMillis) - effectiveFromMillis)
        / spanMillis * width;
      const toX = (clamp(selection.toMillis, effectiveFromMillis, effectiveToMillis) - effectiveFromMillis)
        / spanMillis * width;
      context.fillStyle = 'rgb(120 170 255 / 0.2)';
      context.fillRect(fromX, 0, Math.max(0, toX - fromX), height);
      context.strokeStyle = '#8fb6ff';
      context.lineWidth = 1.5;
      for (const [millis, x] of [[selection.fromMillis, fromX], [selection.toMillis, toX]]) {
        if (millis < effectiveFromMillis || millis > effectiveToMillis) continue;
        context.beginPath();
        context.moveTo(x, 0);
        context.lineTo(x, height);
        context.stroke();
      }
    }

    context.strokeStyle = '#f5c451';
    context.fillStyle = '#f5c451';
    context.lineWidth = 1.5;
    for (const mark of marks) {
      const x = xOfMillis(mark.millis, width);
      if (x === null) continue;
      context.setLineDash([4, 3]);
      context.beginPath();
      context.moveTo(x, 0);
      context.lineTo(x, height);
      context.stroke();
      context.setLineDash([]);
      context.beginPath();
      context.moveTo(x - 5, height);
      context.lineTo(x + 5, height);
      context.lineTo(x, height - 8);
      context.closePath();
      context.fill();
    }

    if (playheadPercent !== null) {
      const playheadX = (playheadPercent / 100) * width;
      context.strokeStyle = '#7cf0a8';
      context.lineWidth = 2;
      context.shadowColor = 'rgb(124 240 168 / 0.36)';
      context.shadowBlur = 14;
      context.beginPath();
      context.moveTo(playheadX, 0);
      context.lineTo(playheadX, height);
      context.stroke();
      context.shadowBlur = 0;
      context.fillStyle = '#7cf0a8';
      context.beginPath();
      context.roundRect(playheadX - 6, 0, 12, 12, 3);
      context.fill();
    }

    if (realtime) {
      context.font = '700 11px system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif';
      context.textBaseline = 'top';
      const label = 'Real-time';
      const textWidth = context.measureText(label).width;
      const x = width - textWidth - 18;
      context.fillStyle = 'rgb(16 21 28 / 0.78)';
      context.beginPath();
      context.roundRect(x - 8, 8, textWidth + 16, 22, 4);
      context.fill();
      context.fillStyle = '#7cf0a8';
      context.fillText(label, x, 13);
    }
  }

  type BlockRun = { x0: number; x1: number; busyPixels: number; heightRatio: number; count: number };

  /**
   * Each channel's utterances become rectangles in pixel space. Neighbours less than
   * mergeGapPixels apart merge, up to maxMergedRunPixels wide, so a week of utterances
   * costs a few rectangles per pixel column, not one per utterance. A merged rectangle is
   * as tall as its loudest utterance, scaled down by how much of it is silence.
   */
  function drawUtteranceBlocks(context: CanvasRenderingContext2D, width: number, height: number) {
    const from = effectiveFromMillis;
    const to = effectiveToMillis;
    if (to <= from) return;
    const pixelsPerMilli = width / (to - from);
    const runsByChannel = new Map<string, BlockRun[]>();
    // The list is newest first; walking it backwards meets each channel in time order.
    for (let index = utterances.length - 1; index >= 0; index -= 1) {
      const utterance = utterances[index];
      const end = Math.max(utterance.endMillis, utterance.startMillis + 100);
      if (end < from || utterance.startMillis > to) continue;
      const startX = (Math.max(utterance.startMillis, from) - from) * pixelsPerMilli;
      const endX = (Math.min(end, to) - from) * pixelsPerMilli;
      const x1 = Math.max(endX, startX + blockMinPixels);
      const heightRatio = snrHeightRatio(utterance.averageSnrDb);
      let runs = runsByChannel.get(utterance.channel);
      if (!runs) runsByChannel.set(utterance.channel, runs = []);
      const run = runs.at(-1);
      if (run && startX >= run.x0 && startX <= run.x1 + mergeGapPixels
          && run.x1 - run.x0 < maxMergedRunPixels) {
        run.x1 = Math.max(run.x1, x1);
        run.busyPixels += endX - startX;
        run.heightRatio = Math.max(run.heightRatio, heightRatio);
        run.count += 1;
      } else {
        runs.push({ x0: startX, x1, busyPixels: endX - startX, heightRatio, count: 1 });
      }
    }

    for (const [channel, runs] of runsByChannel) {
      const color = channelAccentColor(channel);
      const edgeColor = outlineBlocks ? color : mixCanvasColor(color, '#ffffff', 0.22);
      context.fillStyle = color;
      context.strokeStyle = edgeColor;
      context.lineWidth = outlineBlocks ? 2 : 1;
      for (const run of runs) {
        const runWidth = run.x1 - run.x0;
        if (run.count === 1 && runWidth >= 4) {
          drawDetailedBlock(context, run.x0, runWidth, run.heightRatio * height, height);
          continue;
        }
        const duty = clamp(run.busyPixels / Math.max(1e-6, runWidth), 0, 1);
        const blockHeight = run.heightRatio * height * (0.3 + 0.7 * Math.sqrt(duty));
        const y = (height - blockHeight) / 2;
        if (outlineBlocks) {
          context.lineWidth = 1;
          context.strokeRect(run.x0 + 0.5, y + 0.5, Math.max(0, runWidth - 1), Math.max(0, blockHeight - 1));
          context.lineWidth = 2;
        } else {
          context.fillRect(run.x0, y, runWidth, blockHeight);
        }
      }
    }

    for (const channel of activeChannels) {
      if (channel.startMillis > to || nowMillis < from) continue;
      const startX = (clamp(channel.startMillis, from, to) - from) * pixelsPerMilli;
      const endX = (clamp(Math.max(nowMillis, channel.startMillis + 100), from, to) - from) * pixelsPerMilli;
      const color = channelAccentColor(channel.name);
      context.fillStyle = color;
      context.strokeStyle = outlineBlocks ? color : mixCanvasColor(color, '#ffffff', 0.22);
      context.lineWidth = outlineBlocks ? 2 : 1;
      drawDetailedBlock(context, startX, Math.max(blockMinPixels, endX - startX), height * 0.56, height);
    }
  }

  function drawDetailedBlock(context: CanvasRenderingContext2D, x: number, blockWidth: number,
                             blockHeight: number, height: number) {
    context.beginPath();
    context.roundRect(x, (height - blockHeight) / 2, blockWidth, blockHeight, 2);
    if (!outlineBlocks) context.fill();
    context.stroke();
  }

  function snrHeightRatio(averageSnrDb: number | undefined) {
    const snrDb = Number.isFinite(averageSnrDb) ? averageSnrDb! : minTimelineSnrDb;
    const ratio = (clamp(snrDb, minTimelineSnrDb, maxTimelineSnrDb) - minTimelineSnrDb)
      / (maxTimelineSnrDb - minTimelineSnrDb);
    return 0.18 + ratio * 0.7;
  }

  function mixCanvasColor(color: string, other: string, amount: number) {
    const match = /^hsl\(([-\d.]+) ([\d.]+)% ([\d.]+)%\)$/.exec(color);
    if (!match) return color;
    const hue = Number(match[1]);
    const saturation = Number(match[2]);
    const lightness = Number(match[3]);
    const targetLightness = other === '#ffffff' ? 100 : 0;
    return `hsl(${hue} ${saturation}% ${lightness + (targetLightness - lightness) * amount}%)`;
  }

  function clamp(value: number, min: number, max: number) {
    return Math.min(max, Math.max(min, value));
  }
</script>

<div class="timeline-shell">
  <div class="timeline-topline">
    <span class="timeline-topline-main">
      <span class="playhead-time">{utcDateTime(playheadMillis)}</span>
      <span class="history-range">{historyRangeLabel()}</span>
    </span>
    <span class="timeline-topline-right">
      <span>{cacheLabel()}</span>
    </span>
  </div>
  <div class="timeline-controls">
    <div class="control-group playback-buttons">
      <button type="button" class="icon-button" disabled={!selected}
        aria-label={playing ? 'Pause historical playback' : 'Play historical playback'}
        title={playing ? 'Pause historical playback' : 'Play historical playback'}
        onclick={onTogglePlayback}>
        <span class="icon-symbol">{playing ? 'Ⅱ' : '▶'}</span>
      </button>
      <button type="button" class="icon-button" disabled={!selected}
        aria-label="Skip back 5 seconds" title="Skip back 5 seconds"
        onclick={() => onSkip(-skipMillis)}>
        <span class="icon-symbol">↶</span>
      </button>
      <button type="button" class="icon-button" disabled={!selected}
        aria-label="Skip forward 5 seconds" title="Skip forward 5 seconds"
        onclick={() => onSkip(skipMillis)}>
        <span class="icon-symbol">↷</span>
      </button>
      <button type="button" class="icon-button" disabled={!selected}
        aria-label="Jump to real time" title="Stop history playback and jump to real time"
        onclick={onStop}>
        <span class="icon-symbol">■</span>
      </button>
    </div>
    <div class="control-group select-tool">
      <button type="button" class="format-toggle"
        title="What transmissions download as, here and in the list: OGG keeps the recorded Opus as it is, WAV decodes it. Click to switch."
        onclick={() => onDownloadFormatChange(downloadFormat === 'ogg' ? 'wav' : 'ogg')}>
        {downloadFormat.toUpperCase()}
      </button>
      <button type="button" class="icon-button" disabled={!selected || downloadCount === 0}
        aria-label={downloadCount > 1 ? `Download ${downloadCount} utterances` : 'Download single utterance'}
        title={downloadCount > 1 ? `Download ${downloadCount} utterances` : 'Download single utterance'}
        onclick={onDownload}>
        <span class="icon-symbol">⤓</span>
      </button>
    </div>
    <div class="control-group zoom-buttons">
      <button type="button" class="icon-button" disabled={!selected}
        aria-label="Zoom out" title="Zoom the timeline out"
        onclick={() => zoomTimelineButton('out')}>
        <span class="icon-symbol">−</span>
      </button>
      <button type="button" class="icon-button" disabled={!selected}
        aria-label="Zoom in" title="Zoom the timeline in"
        onclick={() => zoomTimelineButton('in')}>
        <span class="icon-symbol">+</span>
      </button>
    </div>
    <label class="control-group speed-control">
      <button type="button" class="speed-label" aria-label="Reset playback speed to 1.0x"
        title="Reset playback speed to 1.0x" onclick={resetSpeed}>
        {playbackSpeed.toFixed(1)}×
      </button>
      <input value={playbackSpeed} type="range" min="0.5" max="4" step="0.1"
        oninput={changeSpeed} />
    </label>
    <label class="control-group checkbox skip-silence">
      <input checked={skipSilence} type="checkbox" onchange={changeSkipSilence} />
      Skip silence
    </label>
    <label class="control-group checkbox show-list">
      <input checked={showList} type="checkbox" onchange={changeShowList} />
      Show list
    </label>
  </div>
  <canvas class="history-timeline" role="slider" aria-label="Historical playback seek bar"
    bind:this={canvas}
    aria-valuemin={effectiveFromMillis} aria-valuemax={effectiveToMillis}
    aria-valuenow={clamp(playheadMillis || effectiveFromMillis, effectiveFromMillis, effectiveToMillis)}
    tabindex="0"
    title={hoverTitle || undefined}
    style:cursor={hoverCursor || undefined}
    onkeydown={timelineKey}
    onwheel={wheelTimeline}
    onpointerdown={beginTimelineDrag}
    onpointermove={moveTimelineDrag}
    onpointerup={endTimelineDrag}
    onpointercancel={cancelTimelineDrag}>
  </canvas>
</div>

<style>
  .timeline-shell {
    display: grid;
    gap: 8px;
    margin-top: 12px;
  }

  .timeline-topline {
    display: flex;
    justify-content: space-between;
    gap: 12px;
    color: #9aa7b4;
    font-size: 12px;
  }

  .timeline-topline-main {
    display: inline-flex;
    gap: 12px;
    min-width: 0;
  }

  .playhead-time {
    color: #7cf0a8;
    white-space: nowrap;
  }

  .history-range {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .timeline-topline-right {
    display: inline-flex;
    gap: 12px;
    justify-content: flex-end;
    text-align: right;
    white-space: nowrap;
  }

  .timeline-controls {
    display: flex;
    align-items: center;
    gap: 0;
    flex-wrap: wrap;
  }

  .control-group {
    position: relative;
    display: inline-flex;
    align-items: center;
    gap: 6px;
    padding-right: 14px;
    margin-right: 14px;
  }

  .control-group:not(:last-child)::after {
    content: "";
    position: absolute;
    top: 5px;
    right: 0;
    width: 1px;
    height: 24px;
    background: #33404d;
  }

  .speed-control {
    display: inline-grid;
    grid-template-columns: 42px minmax(130px, 190px);
    align-items: center;
    gap: 8px;
    min-height: 34px;
    color: #cbd5df;
    font-size: 13px;
  }

  .format-toggle {
    height: 34px;
    min-width: 46px;
    padding: 0 6px;
    color: #9ee6b5;
    font-size: 12px;
    font-weight: 700;
  }

  .speed-label {
    border: 0;
    padding: 0;
    background: none;
    color: #9ee6b5;
    cursor: pointer;
    font-weight: 700;
    text-align: right;
  }

  .speed-control input {
    width: 100%;
    accent-color: #7cf0a8;
  }

  .history-timeline {
    display: block;
    width: 100%;
    height: 116px;
    border: 1px solid #2b3440;
    border-radius: 8px;
    background: #10151c;
    cursor: grab;
    touch-action: none;
    user-select: none;
  }

  .history-timeline:active {
    cursor: grabbing;
  }

  .history-timeline:focus-visible {
    outline: 2px solid #66819d;
    outline-offset: 2px;
  }
</style>

<script lang="ts">
  let {
    name,
    lastActiveLabel,
    stationLabel,
    stationTitle,
    verticalLimits,
    active,
    selected,
    historyColor,
    live,
    replaying,
    onHistory,
    onAddFilter,
    onRemoveFilter,
    onLive,
    onReplayLast,
    history = true
  }: {
    name: string;
    lastActiveLabel: string;
    stationLabel: string;
    stationTitle: string;
    verticalLimits: string;
    active: boolean;
    selected: boolean;
    historyColor: string | null;
    live: boolean;
    replaying: boolean;
    onHistory: (name: string) => void;
    onAddFilter: (name: string) => void;
    onRemoveFilter: (name: string) => void;
    onLive: (name: string) => void;
    onReplayLast: (name: string) => void;
    /** Whether the key may play recordings; without it only live listening is offered. */
    history?: boolean;
  } = $props();

  function showHistory() {
    onHistory(name);
  }

  function addFilter() {
    if (selected) {
      onRemoveFilter(name);
    } else {
      onAddFilter(name);
    }
  }

  function toggleLive() {
    onLive(name);
  }

  function replayLast() {
    onReplayLast(name);
  }
</script>

<div class:active-channel={active} class="channel">
  <div class="channel-head">
    <strong style:color={historyColor}>{name}</strong>
    <span class="last-active">{lastActiveLabel}</span>
  </div>
  <div class="station-row">
    <span class="station-label" title={stationTitle}>{stationLabel}</span>
    <span class="vertical-limits">{verticalLimits}</span>
  </div>
  {#if history}
    <div class:active={selected} class="split-button">
      <button type="button" onclick={showHistory}>History</button>
      <button type="button" aria-label={`${selected ? 'Remove' : 'Add'} ${name} ${selected ? 'from' : 'to'} history filter`}
        onclick={addFilter}>{selected ? '-' : '+'}</button>
    </div>
  {/if}
  <div class="listen-row">
    <button type="button" class:live onclick={toggleLive}>
      {live ? 'Listening' : 'Listen'}
    </button>
    {#if history}
      <button type="button" class="icon-button replay-last" aria-label={`Play last ${name} utterance`}
        onclick={replayLast}>
        <span class="icon-symbol">{replaying ? '■' : '↻'}</span>
      </button>
    {/if}
  </div>
</div>

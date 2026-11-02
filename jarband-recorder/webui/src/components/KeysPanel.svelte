<script lang="ts">
  import {
    createUser, listUsers, rotateUser, signInLink, signOut, updateUser,
    type GrantsForm, type KeyUser, type Me
  } from '../lib/session';

  let { me, channelNames }: { me: Me; channelNames: string[] } = $props();

  type Flag = 'history' | 'waterfall' | 'marks' | 'delegate';
  const flags: { flag: Flag; label: string; description: string }[] = [
    { flag: 'history', label: 'History', description: 'Play and download recordings of its channels' },
    { flag: 'waterfall', label: 'Waterfall', description: 'See the live waterfall of the whole band' },
    { flag: 'marks', label: 'Marks', description: 'See, add and delete marks on its channels' },
    { flag: 'delegate', label: 'Create keys', description: 'Hand out keys with a part of its own access' }
  ];
  const chipLimit = 6;

  const allChannels = $derived(me.channels.includes('*'));
  // The channels this key can hand out: its own, or every known one when it has all of them.
  const grantable = $derived(
    (allChannels ? channelNames : me.channels.filter(name => name !== '*')).slice().sort());
  const grantableFlags = $derived(flags.filter(item => me[item.flag]));

  let users = $state<KeyUser[]>([]);
  let loaded = $state(false);
  let error = $state('');
  let busy = $state(false);
  /** A key just created or rotated. It is shown only this once. */
  let revealed = $state<{ label: string; key: string } | null>(null);
  let copied = $state<'key' | 'link' | null>(null);
  /** 'new', the id of the key being edited, or null. */
  let editing = $state<string | null>(null);
  let form = $state(emptyForm());
  let channelFilter = $state('');

  function emptyForm() {
    return { label: '', all: false, channels: new Set<string>(),
      history: false, waterfall: false, marks: false, delegate: false };
  }

  const shownChannels = $derived(grantable.filter(name =>
    name.toLowerCase().includes(channelFilter.trim().toLowerCase())));
  const tree = $derived(ordered(users));

  /** Keys in tree order, each with its depth below the signed-in key. */
  function ordered(list: KeyUser[]) {
    const children = new Map<string, KeyUser[]>();
    for (const user of list) {
      const parent = user.parent ?? '';
      children.set(parent, [...(children.get(parent) ?? []), user]);
    }
    const out: { user: KeyUser; depth: number }[] = [];
    const walk = (parent: string, depth: number) => {
      for (const user of (children.get(parent) ?? []).sort((a, b) => a.label.localeCompare(b.label))) {
        out.push({ user, depth });
        walk(user.id, depth + 1);
      }
    };
    walk(me.id, 0);
    return out;
  }

  async function load() {
    if (!me.delegate) return;
    try {
      users = (await listUsers()).users;
      loaded = true;
    } catch (e) {
      error = e instanceof Error ? e.message : String(e);
    }
  }

  $effect(() => {
    void load();
  });

  async function run(action: () => Promise<void>) {
    busy = true;
    error = '';
    try {
      await action();
    } catch (e) {
      error = e instanceof Error ? e.message : String(e);
    }
    busy = false;
  }

  function grantsOf(): GrantsForm {
    return {
      channels: form.all ? ['*'] : [...form.channels],
      history: form.history, waterfall: form.waterfall, marks: form.marks, delegate: form.delegate
    };
  }

  function startCreate() {
    editing = 'new';
    form = emptyForm();
    channelFilter = '';
  }

  function startEdit(user: KeyUser) {
    editing = user.id;
    channelFilter = '';
    form = {
      label: user.label,
      all: user.channels.includes('*'),
      channels: new Set(user.channels.filter(name => name !== '*')),
      history: user.history, waterfall: user.waterfall, marks: user.marks, delegate: user.delegate
    };
  }

  function toggleChannel(name: string) {
    const next = new Set(form.channels);
    if (next.has(name)) next.delete(name); else next.add(name);
    form.channels = next;
  }

  function selectShown(on: boolean) {
    const next = new Set(form.channels);
    for (const name of shownChannels) {
      if (on) next.add(name); else next.delete(name);
    }
    form.channels = next;
  }

  function save(event: SubmitEvent) {
    event.preventDefault();
    void run(async () => {
      if (editing === 'new') {
        const created = await createUser(form.label, grantsOf());
        reveal(form.label || created.id, created.key);
      } else if (editing) {
        await updateUser(editing, { label: form.label, grants: grantsOf() });
      }
      editing = null;
      await load();
    });
  }

  function toggleDisabled(user: KeyUser) {
    void run(async () => {
      await updateUser(user.id, { disabled: !user.disabled });
      await load();
    });
  }

  function rotate(user: KeyUser) {
    if (!confirm(`Give "${user.label || user.id}" a new key? The current one stops working at once.`)) return;
    void run(async () => reveal(user.label || user.id, (await rotateUser(user.id)).key));
  }

  function rotateOwn() {
    if (!confirm('Replace your own key? This browser stays signed in; everywhere else that uses it is signed out.')) return;
    void run(async () => reveal('your own key', (await rotateUser(me.id)).key));
  }

  function reveal(label: string, key: string) {
    revealed = { label, key };
    copied = null;
  }

  async function copy(which: 'key' | 'link') {
    if (!revealed) return;
    try {
      await navigator.clipboard.writeText(which === 'key' ? revealed.key : signInLink(revealed.key));
      copied = which;
    } catch {
      error = 'Copying failed; select the key and copy it by hand.';
    }
  }

  function channelChips(channels: string[]) {
    if (channels.includes('*')) return { names: [], all: true, more: 0 };
    const sorted = channels.slice().sort();
    return { names: sorted.slice(0, chipLimit), all: false, more: Math.max(0, sorted.length - chipLimit) };
  }

  function statusOf(user: KeyUser) {
    if (user.disabled) return { text: 'Disabled', kind: 'off' };
    if (!user.active) return { text: 'Off: a key above is disabled', kind: 'off' };
    return null;
  }

  const formValid = $derived(form.all || form.channels.size > 0 || form.waterfall);
</script>

{#snippet grantChips(grants: { channels: string[]; history: boolean; waterfall: boolean; marks: boolean; delegate: boolean })}
  {@const chips = channelChips(grants.channels)}
  <div class="chips">
    {#if chips.all}
      <span class="chip chip-channel">All channels</span>
    {:else if chips.names.length === 0}
      <span class="chip chip-none">No channels</span>
    {:else}
      {#each chips.names as name}<span class="chip chip-channel">{name}</span>{/each}
      {#if chips.more > 0}
        <span class="chip chip-more" title={grants.channels.slice().sort().slice(chipLimit).join(', ')}>+{chips.more}</span>
      {/if}
    {/if}
    {#each flags as item}
      {#if grants[item.flag]}<span class="chip chip-flag" title={item.description}>{item.label}</span>{/if}
    {/each}
  </div>
{/snippet}

{#snippet editor()}
  <form class="editor" onsubmit={save}>
    <div class="editor-head">
      <h3>{editing === 'new' ? 'New key' : 'Edit key'}</h3>
      {#if editing === 'new'}<span class="muted">It gets at most what your own key has.</span>{/if}
    </div>

    <label class="field">
      <span class="field-label">Label</span>
      <input bind:value={form.label} maxlength="100" placeholder="Who or what this key is for, e.g. tower laptop" />
    </label>

    <div class="field">
      <div class="field-row">
        <span class="field-label">Channels</span>
        {#if !form.all}<span class="muted">{form.channels.size} of {grantable.length} selected</span>{/if}
      </div>
      {#if allChannels}
        <label class="toggle">
          <input type="checkbox" bind:checked={form.all} />
          <span>All channels, including ones added later</span>
        </label>
      {/if}
      {#if !form.all}
        <div class="channel-tools">
          <input type="search" bind:value={channelFilter} placeholder="Filter channels" aria-label="Filter channels" />
          <button type="button" onclick={() => selectShown(true)}>Select {channelFilter ? 'shown' : 'all'}</button>
          <button type="button" onclick={() => selectShown(false)}>Clear {channelFilter ? 'shown' : 'all'}</button>
        </div>
        <div class="channel-picker">
          {#each shownChannels as name (name)}
            <button type="button" class="pick" class:picked={form.channels.has(name)}
              aria-pressed={form.channels.has(name)} onclick={() => toggleChannel(name)}>{name}</button>
          {:else}
            <span class="muted">No channel matches.</span>
          {/each}
        </div>
      {/if}
    </div>

    <div class="field">
      <span class="field-label">Also allow</span>
      <div class="permissions">
        {#each grantableFlags as item}
          <label class="permission">
            <input type="checkbox" bind:checked={form[item.flag]} />
            <span>
              <strong>{item.label}</strong>
              <span class="muted">{item.description}</span>
            </span>
          </label>
        {/each}
      </div>
    </div>

    <div class="actions">
      <button type="submit" class="primary" disabled={busy || !formValid}
        title={formValid ? '' : 'Give it at least one channel or the waterfall'}>
        {editing === 'new' ? 'Create key' : 'Save changes'}
      </button>
      <button type="button" onclick={() => (editing = null)}>Cancel</button>
    </div>
  </form>
{/snippet}

<div class="keys-panel">
  <div class="card own">
    <div class="own-text">
      <span class="eyebrow">Signed in</span>
      {@render grantChips(me)}
    </div>
    {#if me.auth}
      <div class="actions">
        <button type="button" disabled={busy} onclick={rotateOwn}>Replace my key</button>
        <button type="button" onclick={() => void signOut()}>Sign out</button>
      </div>
    {/if}
  </div>

  {#if revealed}
    <div class="card revealed" role="status">
      <div>
        <strong>New key for {revealed.label}</strong>
        <span class="muted">Copy it now. It is not stored and cannot be shown again.</span>
      </div>
      <code class="key-text" aria-label="The new key">{revealed.key}</code>
      <div class="actions">
        <button type="button" class:primary={copied !== 'key'} onclick={() => void copy('key')}>
          {copied === 'key' ? 'Copied ✓' : 'Copy key'}
        </button>
        <button type="button" onclick={() => void copy('link')}
          title="Opening this link signs in with the key; anyone you send it to gets this access">
          {copied === 'link' ? 'Link copied ✓' : 'Copy sign-in link'}
        </button>
        <button type="button" onclick={() => (revealed = null)}>Done</button>
      </div>
    </div>
  {/if}

  {#if error}<p class="error" role="alert">{error}</p>{/if}

  {#if me.delegate}
    <div class="list-head">
      <h3>Keys you manage {#if loaded}<span class="muted">({users.length})</span>{/if}</h3>
      {#if editing !== 'new'}
        <button type="button" class="primary" onclick={startCreate}>+ New key</button>
      {/if}
    </div>

    {#if editing === 'new'}{@render editor()}{/if}

    {#if loaded && users.length === 0 && editing !== 'new'}
      <p class="empty">No keys yet. A new key can get any part of your own access, and you can change or disable it later.</p>
    {/if}

    <div class="tree">
      {#each tree as { user, depth } (user.id)}
        {@const status = statusOf(user)}
        <div class="node" class:nested={depth > 0} style:--depth={depth}>
          <div class="card key" class:inactive={status !== null}>
            <div class="key-main">
              <div class="key-title">
                <strong>{user.label || 'Unnamed key'}</strong>
                {#if status}<span class="pill pill-{status.kind}">{status.text}</span>{/if}
              </div>
              {@render grantChips(user)}
              <span class="meta">{user.id}{user.created ? ` · created ${user.created.slice(0, 10)}` : ''}</span>
            </div>
            <div class="actions key-actions">
              <button type="button" disabled={busy} class:active={editing === user.id}
                onclick={() => editing === user.id ? (editing = null) : startEdit(user)}>Edit</button>
              <button type="button" disabled={busy} onclick={() => toggleDisabled(user)}>
                {user.disabled ? 'Enable' : 'Disable'}
              </button>
              <button type="button" disabled={busy} onclick={() => rotate(user)}
                title="Replace the key; the current one stops working">New key</button>
            </div>
          </div>
          {#if editing === user.id}{@render editor()}{/if}
        </div>
      {/each}
    </div>
  {/if}
</div>

<style>
  .keys-panel { display: grid; gap: 12px; margin-top: 4px; }
  h3 { margin: 0; font-size: 15px; color: #d7e0ea; }
  .muted { color: #8b98a6; font-weight: 400; font-size: 13px; }
  .actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
  button.primary { background: #175f40; border-color: #2fbe75; color: #effff5; }
  button.primary:hover:not(:disabled) { background: #1d7550; border-color: #46d08a; }
  button.primary:disabled { background: #151a21; border-color: #3a4652; }

  .card { border: 1px solid #2a3440; border-radius: 8px; background: #11161c; padding: 12px 14px; }
  .own { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; }
  .own-text { display: grid; gap: 6px; min-width: 0; }
  .eyebrow { font-size: 12px; font-weight: 650; letter-spacing: .04em; text-transform: uppercase; color: #8b98a6; }

  .revealed { display: grid; gap: 10px; border-color: #2f7a52; background: #102119; }
  .revealed > div:first-child { display: grid; gap: 2px; }
  .key-text { display: block; padding: 9px 10px; border: 1px solid #2f5a43; border-radius: 6px; background: #0b1510;
    font: 14px/1.4 ui-monospace, SFMono-Regular, Menlo, monospace; color: #9ee6b5; overflow-wrap: anywhere;
    user-select: all; }

  .error { margin: 0; padding: 8px 12px; border: 1px solid #7a3b35; border-radius: 6px; background: #241413; color: #ffb4a8; }
  .empty { margin: 0; color: #8b98a6; }

  .list-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-top: 6px; }

  .tree { display: grid; gap: 8px; }
  .node { display: grid; gap: 8px; margin-left: calc(var(--depth) * 22px); }
  .node.nested > .key { position: relative; }
  /* An elbow from the parent above to the middle of this key's card. */
  .node.nested > .key::before { content: ''; position: absolute; left: -14px; top: -9px; height: calc(50% + 9px);
    width: 10px; border-left: 1px solid #33404d; border-bottom: 1px solid #33404d; border-bottom-left-radius: 6px; }

  .key { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px 16px; }
  .key.inactive .key-main { opacity: .6; }
  .key-main { display: grid; gap: 6px; min-width: 0; flex: 1 1 320px; }
  .key-title { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
  .meta { color: #6f7c8a; font-size: 12px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
  .key-actions button { padding: 6px 10px; font-size: 13px; }

  .chips { display: flex; flex-wrap: wrap; gap: 5px; }
  .chip { display: inline-flex; align-items: center; padding: 2px 8px; border-radius: 999px; font-size: 12px;
    line-height: 18px; border: 1px solid; white-space: nowrap; }
  .chip-channel { color: #d7e0ea; border-color: #3a4652; background: #18202a; }
  .chip-more, .chip-none { color: #8b98a6; border-color: #33404d; background: transparent; }
  .chip-flag { color: #c8f5da; border-color: #2f6b4b; background: #13251d; }

  .pill { font-size: 11px; font-weight: 650; padding: 1px 8px; border-radius: 999px; }
  .pill-off { color: #ffcdc5; background: #3a1d1a; border: 1px solid #7a3b35; }

  .editor { display: grid; gap: 14px; border: 1px solid #3a5a4b; border-radius: 8px; background: #0f1519; padding: 14px; }
  .editor-head { display: flex; flex-wrap: wrap; align-items: baseline; gap: 10px; }
  .field { display: grid; gap: 6px; }
  .field-row { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
  .field-label { font-size: 13px; font-weight: 650; color: #cbd5df; }
  .toggle, .permission { display: flex; gap: 10px; align-items: flex-start; cursor: pointer; }
  .toggle input, .permission input { min-height: 0; margin-top: 3px; accent-color: #2fbe75; }
  .channel-tools { display: flex; flex-wrap: wrap; gap: 8px; }
  .channel-tools input { flex: 1 1 200px; }
  .channel-picker { display: flex; flex-wrap: wrap; gap: 6px; max-height: 240px; overflow: auto; padding: 2px; }
  .pick { padding: 4px 10px; border-radius: 999px; font-size: 13px; color: #aab6c2; }
  .pick.picked { background: #175f40; border-color: #2fbe75; color: #effff5; }
  .permissions { display: grid; grid-template-columns: repeat(auto-fit, minmax(240px, 1fr)); gap: 8px; }
  .permission { padding: 8px 10px; border: 1px solid #2a3440; border-radius: 6px; }
  .permission > span { display: grid; gap: 2px; }

  @media (max-width: 640px) {
    .node { margin-left: calc(var(--depth) * 12px); }
    .key-actions { width: 100%; }
    .key-actions button { flex: 1 1 auto; }
  }
</style>

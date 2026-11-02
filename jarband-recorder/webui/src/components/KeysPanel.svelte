<script lang="ts">
  import {
    createUser, listUsers, rotateUser, signInLink, signOut, updateUser,
    type GrantsForm, type KeyUser, type Me
  } from '../lib/session';

  let { me, channelNames }: { me: Me; channelNames: string[] } = $props();

  const allChannels = $derived(me.channels.includes('*'));
  // The channels this key can hand out: its own, or every known one when it has all of them.
  const grantable = $derived(allChannels ? channelNames : me.channels.filter(name => name !== '*'));

  let self = $state<KeyUser | null>(null);
  let users = $state<KeyUser[]>([]);
  let error = $state('');
  let busy = $state(false);
  /** A key just created or rotated. It is shown only this once. */
  let revealed = $state<{ label: string; key: string } | null>(null);
  let editing = $state<string | null>(null);
  let form = $state(emptyForm());
  let filter = $state('');

  function emptyForm() {
    return { label: '', all: false, channels: new Set<string>(), history: false, waterfall: false,
      marks: false, delegate: false };
  }

  const shownChannels = $derived(grantable.filter(name => name.toLowerCase().includes(filter.trim().toLowerCase())));

  async function load() {
    if (!me.delegate) return;
    try {
      const result = await listUsers();
      self = result.self;
      users = result.users;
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
    revealed = null;
  }

  function startEdit(user: KeyUser) {
    editing = user.id;
    revealed = null;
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

  function save(event: SubmitEvent) {
    event.preventDefault();
    void run(async () => {
      if (editing === 'new') {
        const created = await createUser(form.label, grantsOf());
        revealed = { label: form.label || created.id, key: created.key };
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
    void run(async () => {
      const rotated = await rotateUser(user.id);
      revealed = { label: user.label || user.id, key: rotated.key };
    });
  }

  function rotateOwn() {
    if (!confirm('Replace your own key? This browser stays signed in; every other place that uses the key is signed out.')) return;
    void run(async () => {
      const rotated = await rotateUser(me.id);
      revealed = { label: 'your key', key: rotated.key };
    });
  }

  function copy(text: string) {
    void navigator.clipboard?.writeText(text);
  }

  function grantsText(user: { channels: string[]; history: boolean; waterfall: boolean; marks: boolean; delegate: boolean }) {
    const channels = user.channels.includes('*') ? 'all channels'
      : user.channels.length === 0 ? 'no channels'
      : user.channels.length <= 4 ? user.channels.join(', ')
      : `${user.channels.length} channels`;
    const extras = (['history', 'waterfall', 'marks', 'delegate'] as const).filter(flag => user[flag]);
    return [channels, ...extras].join(' · ');
  }

  function depth(user: KeyUser) {
    let level = 0;
    let parent = user.parent;
    while (parent && parent !== me.id && level < 8) {
      parent = users.find(item => item.id === parent)?.parent;
      level++;
    }
    return level;
  }
</script>

<div class="keys-panel">
  <div class="keys-own">
    <span>Signed in with {grantsText(me)}</span>
    {#if me.auth}
      <button type="button" disabled={busy} onclick={rotateOwn}>Replace my key</button>
      <button type="button" onclick={() => void signOut()}>Sign out</button>
    {/if}
  </div>

  {#if revealed}
    <div class="keys-revealed" role="status">
      <p>New key for <strong>{revealed.label}</strong>. Copy it now; it is not shown again.</p>
      <code>{revealed.key}</code>
      <div class="keys-actions">
        <button type="button" onclick={() => copy(revealed!.key)}>Copy key</button>
        <button type="button" onclick={() => copy(signInLink(revealed!.key))}
          title="A link that signs in with this key">Copy sign-in link</button>
        <button type="button" onclick={() => (revealed = null)}>Done</button>
      </div>
    </div>
  {/if}

  {#if error}<p class="keys-error" role="alert">{error}</p>{/if}

  {#if me.delegate}
    <div class="keys-list">
      {#each users as user (user.id)}
        <div class="key-row" class:inactive={!user.active} style:margin-left={`${depth(user) * 18}px`}>
          <strong>{user.label || user.id}</strong>
          <span class="key-grants">{grantsText(user)}</span>
          <span class="key-state">
            {user.disabled ? 'disabled' : user.active ? '' : 'off (a key above is disabled)'}
            {#if user.created}<span class="key-created">since {user.created.slice(0, 10)}</span>{/if}
          </span>
          <div class="keys-actions">
            <button type="button" disabled={busy} onclick={() => startEdit(user)}>Edit</button>
            <button type="button" disabled={busy} onclick={() => toggleDisabled(user)}>
              {user.disabled ? 'Enable' : 'Disable'}
            </button>
            <button type="button" disabled={busy} onclick={() => rotate(user)}>New key</button>
          </div>
        </div>
      {:else}
        <span class="filter-empty">No keys below yours yet</span>
      {/each}
    </div>

    {#if editing}
      <form class="key-form" onsubmit={save}>
        <label class="key-label">
          Label
          <input bind:value={form.label} maxlength="100" placeholder="Who or what this key is for" />
        </label>
        <fieldset>
          <legend>Channels</legend>
          {#if allChannels}
            <label><input type="checkbox" bind:checked={form.all} /> All channels, including future ones</label>
          {/if}
          {#if !form.all}
            {#if grantable.length > 12}
              <input type="search" bind:value={filter} placeholder="Filter channels" />
            {/if}
            <div class="key-channels">
              {#each shownChannels as name}
                <label><input type="checkbox" checked={form.channels.has(name)} onchange={() => toggleChannel(name)} /> {name}</label>
              {/each}
            </div>
          {/if}
        </fieldset>
        <fieldset>
          <legend>Also allow</legend>
          {#if me.history}<label><input type="checkbox" bind:checked={form.history} /> History</label>{/if}
          {#if me.waterfall}<label><input type="checkbox" bind:checked={form.waterfall} /> Waterfall</label>{/if}
          {#if me.marks}<label><input type="checkbox" bind:checked={form.marks} /> Marks</label>{/if}
          <label><input type="checkbox" bind:checked={form.delegate} /> Creating keys</label>
        </fieldset>
        <div class="keys-actions">
          <button type="submit" disabled={busy}>{editing === 'new' ? 'Create key' : 'Save'}</button>
          <button type="button" onclick={() => (editing = null)}>Cancel</button>
        </div>
      </form>
    {:else}
      <div class="keys-actions">
        <button type="button" onclick={startCreate}>New key…</button>
      </div>
    {/if}
  {/if}
</div>

<style>
  .keys-panel { display: grid; gap: 12px; margin-top: 8px; }
  .keys-own, .keys-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
  .keys-own span { color: #aab6c2; margin-right: 8px; }
  .keys-revealed { border: 1px solid #3d7a55; background: #13231a; border-radius: 6px; padding: 10px 12px; display: grid; gap: 8px; }
  .keys-revealed p { margin: 0; }
  .keys-revealed code { font-size: 14px; overflow-wrap: anywhere; color: #9ee6b5; }
  .keys-error { color: #ff8a80; margin: 0; }
  .keys-list { display: grid; gap: 6px; }
  .key-row { display: grid; grid-template-columns: minmax(120px, 1fr) minmax(0, 2fr) auto auto; gap: 12px; align-items: center;
    border: 1px solid #2a3440; border-radius: 6px; padding: 6px 10px; }
  .key-row.inactive { opacity: 0.6; }
  .key-grants { color: #cbd5df; overflow-wrap: anywhere; }
  .key-state { color: #ffb4a8; font-size: 13px; white-space: nowrap; }
  .key-created { color: #7d8a97; margin-left: 6px; }
  .key-form { display: grid; gap: 10px; border: 1px solid #2a3440; border-radius: 6px; padding: 12px; }
  .key-form fieldset { border: 1px solid #2a3440; border-radius: 6px; display: flex; flex-wrap: wrap; gap: 6px 16px; }
  .key-label { display: grid; gap: 4px; color: #aab6c2; }
  .key-channels { display: flex; flex-wrap: wrap; gap: 4px 14px; max-height: 220px; overflow: auto; width: 100%; }
  .key-channels label { white-space: nowrap; }
  @media (max-width: 700px) {
    .key-row { grid-template-columns: 1fr; gap: 4px; }
  }
</style>

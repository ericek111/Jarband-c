/**
 * What the signed-in key may do. The server enforces all of it; the page only uses it to hide
 * what would be refused anyway.
 */
export type Me = {
  id: string;
  /** Channel names, or ['*'] for every channel. */
  channels: string[];
  history: boolean;
  waterfall: boolean;
  marks: boolean;
  delegate: boolean;
  /** False when the server runs without keys, on loopback only. */
  auth: boolean;
};

export function signInUrl() {
  return `/airband/login?next=${encodeURIComponent(location.pathname + location.search)}`;
}

/** The key's grants, or a trip to the sign-in page when the key is missing or no longer valid. */
export async function fetchMe(): Promise<Me> {
  const response = await fetch('/airband/api/me');
  if (response.status === 401) {
    location.assign(signInUrl());
    return new Promise(() => {});
  }
  if (!response.ok) throw new Error(`Failed to load the session (HTTP ${response.status})`);
  return await response.json() as Me;
}

/**
 * After a socket closes: if the key stopped working, go to sign-in rather than reconnect
 * forever. Returns false when it navigated away.
 */
export async function stillSignedIn() {
  try {
    const response = await fetch('/airband/api/me');
    if (response.status === 401) {
      location.assign(signInUrl());
      return false;
    }
  } catch {
    // The server is down; keep reconnecting.
  }
  return true;
}

export async function signOut() {
  await fetch('/airband/logout', { method: 'POST' });
  location.assign('/airband/login');
}

/** A link that signs in with the key. The key is in the fragment, which never reaches the server. */
export function signInLink(key: string) {
  return `${location.origin}/airband/login#key=${encodeURIComponent(key)}`;
}

export type KeyUser = {
  id: string;
  parent?: string;
  label: string;
  created?: string;
  disabled: boolean;
  /** False when this key or one above it is disabled. */
  active: boolean;
  channels: string[];
  history: boolean;
  waterfall: boolean;
  marks: boolean;
  delegate: boolean;
};

export type GrantsForm = {
  channels: string[];
  history: boolean;
  waterfall: boolean;
  marks: boolean;
  delegate: boolean;
};

const usersUrl = '/airband/api/users';

export async function listUsers(): Promise<{ self: KeyUser; users: KeyUser[] }> {
  const response = await fetch(usersUrl);
  if (!response.ok) throw new Error(await errorText(response, 'Failed to load the keys'));
  return await response.json();
}

export async function createUser(label: string, grants: GrantsForm): Promise<{ id: string; key: string }> {
  return await postForm(usersUrl, grantsParams(grants, { label }), 'Failed to create the key');
}

export async function updateUser(id: string, changes: { label?: string; disabled?: boolean; grants?: GrantsForm }) {
  const params = changes.grants ? grantsParams(changes.grants, { id, grants: '1' }) : new URLSearchParams({ id });
  if (changes.label !== undefined) params.set('label', changes.label);
  if (changes.disabled !== undefined) params.set('disabled', changes.disabled ? '1' : '0');
  await postForm(`${usersUrl}/update`, params, 'Failed to update the key');
}

export async function rotateUser(id: string): Promise<{ id: string; key: string }> {
  return await postForm(`${usersUrl}/rotate`, new URLSearchParams({ id }), 'Failed to rotate the key');
}

function grantsParams(grants: GrantsForm, extra: Record<string, string>) {
  const params = new URLSearchParams(extra);
  for (const channel of grants.channels) params.append('channel', channel);
  for (const flag of ['history', 'waterfall', 'marks', 'delegate'] as const) {
    if (grants[flag]) params.set(flag, '1');
  }
  return params;
}

async function postForm(url: string, params: URLSearchParams, fallback: string) {
  const response = await fetch(url, { method: 'POST', body: params });
  if (!response.ok) throw new Error(await errorText(response, fallback));
  return await response.json();
}

async function errorText(response: Response, fallback: string) {
  try {
    const body = await response.json() as { error?: string };
    return body.error || fallback;
  } catch {
    return `${fallback} (HTTP ${response.status})`;
  }
}

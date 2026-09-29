import type { RecordingMark } from './types';

const marksUrl = '/airband/api/marks';

export async function fetchMarks(): Promise<RecordingMark[]> {
  const response = await fetch(marksUrl);
  if (!response.ok) throw new Error(await errorText(response, 'Failed to load marks'));
  const body = await response.json() as { marks: RecordingMark[] };
  return body.marks;
}

export async function addMark(millis: number, channels: string[], note: string): Promise<RecordingMark> {
  const response = await fetch(marksUrl, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ millis: Math.round(millis), channels, note })
  });
  if (!response.ok) throw new Error(await errorText(response, 'Failed to save the mark'));
  return await response.json() as RecordingMark;
}

export async function deleteMark(id: number) {
  const response = await fetch(`${marksUrl}?id=${id}`, { method: 'DELETE' });
  if (!response.ok) throw new Error(await errorText(response, 'Failed to delete the mark'));
}

async function errorText(response: Response, fallback: string) {
  try {
    const body = await response.json() as { error?: string };
    return body.error || fallback;
  } catch {
    return `${fallback} (HTTP ${response.status})`;
  }
}

// Thin fetch wrapper shared by every module. Errors are surfaced as ApiError, never replaced with made-up data:
// status 0 means the API could not be reached.

/**
 * Browsers authenticate with an HttpOnly session cookie that page scripts cannot read. localStorage only
 * records *that* this browser is signed in ('cookie'). A longer stored value is a token from an older
 * build; upgradeLegacySession() moves it into the cookie once and forgets it.
 */
const SIGNED_IN = 'cookie';
export const isSignedIn = () => Boolean(localStorage.getItem('zynckle-token'));
export const markSignedIn = () => localStorage.setItem('zynckle-token', SIGNED_IN);
const legacyToken = () => { const t = localStorage.getItem('zynckle-token') || ''; return t && t !== SIGNED_IN ? t : ''; };
/** Headers for every API call: the CSRF header the server requires on cookie-authenticated writes. */
export const authHeaders = (): Record<string, string> => { const t = legacyToken(); return { 'X-Zynckle-Request': '1', ...(t ? { Authorization: `Bearer ${t}` } : {}) }; };
export async function upgradeLegacySession() {
  if (!legacyToken()) return;
  try { const r = await fetch('/api/auth/cookie', { method: 'POST', headers: authHeaders(), credentials: 'same-origin' }); if (r.ok) markSignedIn(); }
  catch { /* offline: try again next load */ }
}

export class ApiError extends Error {
  constructor(message: string, public status: number, public data: Record<string, unknown> = {}) { super(message); }
}

type Options = { method?: string; body?: unknown; raw?: BodyInit; headers?: Record<string, string>; signal?: AbortSignal };

export async function api<T = unknown>(path: string, { method, body, raw, headers = {}, signal }: Options = {}): Promise<T> {
  const signedIn = isSignedIn();
  let response: Response | null = null;
  try {
    response = await fetch(path, {
      method: method || (body !== undefined || raw !== undefined ? 'POST' : 'GET'),
      body: raw ?? (body !== undefined ? JSON.stringify(body) : undefined),
      headers: { ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}), ...authHeaders(), ...headers },
      credentials: 'same-origin',
      signal,
    });
  } catch (error) {
    if ((error as Error).name === 'AbortError') throw error;
    throw new ApiError('Cannot reach the Zynckle API. Check that the backend is running.', 0);
  }

  const type = response.headers.get('content-type') || '';
  const data = type.includes('application/json') ? await response.json().catch(() => ({})) : null;
  if (!response.ok) {
    if (response.status === 401 && signedIn && path !== '/api/auth/login') window.dispatchEvent(new CustomEvent('zynckle:session-expired'));
    throw new ApiError((data && (data as { error?: string }).error) || `Request failed (${response.status})`, response.status, data || {});
  }
  return (data ?? (await response.blob())) as T;
}

export const errorMessage = (error: unknown, fallback = 'Something went wrong') => (error instanceof Error && error.message ? error.message : fallback);

/** Upload a raw body with progress reporting (fetch has no upload progress). */
export function uploadWithProgress<T>(path: string, file: Blob, headers: Record<string, string>, onProgress?: (fraction: number) => void): Promise<T> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', path);
    for (const [key, value] of Object.entries(authHeaders())) xhr.setRequestHeader(key, value);
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    for (const [key, value] of Object.entries(headers)) xhr.setRequestHeader(key, value);
    xhr.upload.onprogress = event => { if (event.lengthComputable) onProgress?.(event.loaded / event.total); };
    xhr.onload = () => {
      let data: Record<string, unknown> = {};
      try { data = JSON.parse(xhr.responseText); } catch { /* not JSON */ }
      if (xhr.status >= 200 && xhr.status < 300) resolve(data as T);
      else reject(new ApiError(String(data.error || `Upload failed (${xhr.status})`), xhr.status, data));
    };
    xhr.onerror = () => reject(new ApiError('Upload failed — the API is unreachable', 0));
    xhr.send(file);
  });
}

export type Source = { n?: number; type: string; id: string; label: string; location?: string | null; link?: string | null; snippet?: string; score?: number; retrieved?: boolean };
export type Retrieval = { rag: 'auto' | 'deep' | 'agent'; mode: 'hybrid' | 'lexical' | 'research'; steps?: string[]; queries: string[]; tookMs: number; passages: number; indexed: { chunks: number; sources: number } };
export type StreamMeta = { conversationId: string | null; provider: string; providerId: string; model: string; sources: Source[]; mode: string; section?: string | null; retrieval?: Retrieval | null };

/** POST to the SSE endpoint and surface meta / delta / done / error frames. */
export async function streamAI(body: Record<string, unknown>, handlers: { onMeta?: (meta: StreamMeta) => void; onStep?: (text: string) => void; onDelta: (text: string) => void; signal?: AbortSignal }): Promise<{ messageId: string | null }> {
  try {
    const response = await fetch('/api/ai/stream', {
      method: 'POST', signal: handlers.signal,
      headers: { 'Content-Type': 'application/json', ...authHeaders() }, credentials: 'same-origin',
      body: JSON.stringify(body),
    });
    if (!response.ok || !response.body) {
      // A real API answered with an error (rate limit, validation, provider down): surface it.
      const data = (response.headers.get('content-type') || '').includes('json') ? await response.json().catch(() => null) : null;
      if (data?.error) throw new ApiError(String(data.error), response.status, data);
      throw new ApiError(`The assistant request failed (${response.status})`, response.status);
    }
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let result = { messageId: null as string | null };
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      let index;
      while ((index = buffer.indexOf('\n\n')) >= 0) {
        const frame = buffer.slice(0, index);
        buffer = buffer.slice(index + 2);
        const event = frame.match(/^event: (.+)$/m)?.[1];
        const raw = frame.match(/^data: (.+)$/m)?.[1];
        if (!event || !raw) continue;
        const data = JSON.parse(raw);
        if (event === 'meta') handlers.onMeta?.(data);
        else if (event === 'step') handlers.onStep?.(data.text);
        else if (event === 'delta') handlers.onDelta(data.text);
        else if (event === 'done') result = data;
        else if (event === 'error') throw new ApiError(data.error, data.status || 502);
      }
    }
    return result;
  } catch (error) {
    if ((error as Error).name === 'AbortError' || error instanceof ApiError) throw error;
    throw new ApiError('Cannot reach the Zynckle API. Check that the backend is running.', 0);
  }
}

export const formatBytes = (size: number) => size < 1024 ? `${size} B` : size < 1048576 ? `${(size / 1024).toFixed(1)} KB` : size < 1073741824 ? `${(size / 1048576).toFixed(1)} MB` : `${(size / 1073741824).toFixed(2)} GB`;

export function timeAgo(value: string | number | Date) {
  const seconds = Math.round((Date.now() - new Date(value).getTime()) / 1000);
  if (seconds < 45) return 'just now';
  const units: [number, string][] = [[60, 'minute'], [3600, 'hour'], [86400, 'day'], [604800, 'week'], [2629800, 'month'], [31557600, 'year']];
  let label = `${Math.round(seconds / 60)}m ago`;
  for (let i = units.length - 1; i >= 0; i--) {
    if (seconds >= units[i][0]) { const n = Math.round(seconds / units[i][0]); label = `${n} ${units[i][1]}${n === 1 ? '' : 's'} ago`; break; }
  }
  return label;
}

/** Calendar date (YYYY-MM-DD) in the viewer's local time zone — never UTC. */
export const localDate = (value: Date | string | number = new Date()) => { const d = new Date(value); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`; };

export type Member = { id: string; name: string; email: string; avatar: string; role?: string; title?: string };

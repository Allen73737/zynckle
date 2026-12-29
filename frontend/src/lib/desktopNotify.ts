// Desktop notifications for workspace events (mentions, assignments, invites, due dates).
// With Web Push ('push') they arrive even when Zynckle is closed, shown by public/sw.js. Where push is
// unavailable ('on') the page shows them itself, which only works while a tab is open.
import { api } from './api';

const KEY = 'zynckle-desktop-notifications';
export type DesktopState = 'push' | 'on' | 'off' | 'denied' | 'unsupported';

const read = () => { try { return localStorage.getItem(KEY); } catch { return null; } };
const write = (value: 'push' | 'on' | 'off') => { try { localStorage.setItem(KEY, value); } catch { /* ignore */ } return value; };

export function desktopState(): DesktopState {
  if (!('Notification' in window)) return 'unsupported';
  if (Notification.permission === 'denied') return 'denied';
  const saved = read();
  return Notification.permission === 'granted' && (saved === 'push' || saved === 'on') ? saved : 'off';
}

const b64 = (buffer: ArrayBuffer | null) => btoa(String.fromCharCode(...new Uint8Array(buffer || new ArrayBuffer(0)))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');

async function subscribe() {
  const { publicKey } = await api<{ publicKey: string }>('/api/push/key');
  const registration = await navigator.serviceWorker.register('/sw.js');
  await navigator.serviceWorker.ready;
  let subscription = await registration.pushManager.getSubscription();
  // A subscription made for another server key can never be delivered to: replace it.
  if (subscription && b64(subscription.options.applicationServerKey) !== publicKey) { await subscription.unsubscribe(); subscription = null; }
  subscription ??= await registration.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: publicKey });
  await api('/api/push/subscriptions', { body: { endpoint: subscription.endpoint, p256dh: b64(subscription.getKey('p256dh')), auth: b64(subscription.getKey('auth')) } });
}

/** Ask for permission (must run from a click) and remember the choice. Returns the resulting state. */
export async function setDesktopNotifications(on: boolean): Promise<DesktopState> {
  if (!('Notification' in window)) return 'unsupported';
  if (!on) {
    const subscription = await navigator.serviceWorker?.getRegistration('/').then(r => r?.pushManager?.getSubscription());
    if (subscription) {
      await api('/api/push/subscriptions', { method: 'DELETE', body: { endpoint: subscription.endpoint } }).catch(() => {});
      await subscription.unsubscribe();
    }
    return write('off');
  }
  const permission = Notification.permission === 'default' ? await Notification.requestPermission() : Notification.permission;
  if (permission !== 'granted') return permission === 'denied' ? 'denied' : 'off';
  if (!('serviceWorker' in navigator) || !('PushManager' in window)) return write('on');
  try { await subscribe(); return write('push'); }
  catch { return write('on'); } // no push service reachable: fall back to notifications while open
}

/** A subscription belongs to the sign-in session, so attach this browser again after each sign-in. */
export function syncPush() { if (desktopState() === 'push') subscribe().catch(() => {}); }

/** Page-shown notification for browsers without push; clicking it focuses the tab and opens the link. */
export function desktopNotify(n: { id?: string; title: string; body?: string; link?: string | null }, open: (path: string) => void) {
  if (desktopState() !== 'on' || document.visibilityState === 'visible') return;
  try {
    const note = new Notification(n.title, { body: n.body || '', tag: n.id || n.title });
    note.onclick = () => { window.focus(); if (n.link) open(n.link); note.close(); };
  } catch { /* some browsers only allow notifications from a service worker */ }
}

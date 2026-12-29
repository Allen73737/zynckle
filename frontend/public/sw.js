// Receives Web Push messages while Zynckle is closed. No caching or fetch handling on purpose.

self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', event => event.waitUntil(self.clients.claim()));

self.addEventListener('push', event => {
  let n = {};
  try { n = event.data ? event.data.json() : {}; } catch { /* show the generic notice */ }
  event.waitUntil((async () => {
    const open = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
    // The app shows its own toast when you are looking at it.
    if (open.some(c => c.visibilityState === 'visible' && c.focused)) return;
    await self.registration.showNotification(n.title || 'Something new in Zynckle', { body: n.body || '', tag: n.id, data: { link: n.link || '/' } });
  })());
});

self.addEventListener('notificationclick', event => {
  event.notification.close();
  const url = new URL(event.notification.data?.link || '/', self.location.origin);
  const target = url.origin === self.location.origin ? url.href : self.location.origin; // only ever open the app
  event.waitUntil((async () => {
    const [tab] = await self.clients.matchAll({ type: 'window' });
    if (!tab) return self.clients.openWindow(target);
    await tab.focus();
    return tab.navigate(target);
  })());
});

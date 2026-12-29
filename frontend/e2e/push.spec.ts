import { expect, test } from '@playwright/test';

// The default headless shell always denies notifications; full Chromium in new headless mode does not.
test.use({ channel: 'chromium' });

test('a push message shows a notification while no Zynckle tab is open', async ({ page, context }) => {
  await context.grantPermissions(['notifications']);
  await page.goto('/icon.svg'); // any page on the origin will do: the worker runs without the app
  const cdp = await context.newCDPSession(page);
  const registered = new Promise<string>(resolve => cdp.on('ServiceWorker.workerRegistrationUpdated', e => { if (e.registrations[0]) resolve(e.registrations[0].registrationId); }));
  await cdp.send('ServiceWorker.enable');
  const origin = new URL(page.url()).origin;
  await page.evaluate(async () => { await navigator.serviceWorker.register('/sw.js'); await navigator.serviceWorker.ready; });
  const registrationId = await registered;
  await page.goto('about:blank');
  await cdp.send('ServiceWorker.deliverPushMessage', { origin, registrationId, data: JSON.stringify({ id: 'n1', title: 'Due today: Ship it', body: '', link: '/tasks' }) });
  await page.goto('/icon.svg');
  await expect.poll(() => page.evaluate(async () => (await (await navigator.serviceWorker.getRegistration('/'))!.getNotifications()).map(n => [n.title, n.data.link]))).toEqual([['Due today: Ship it', '/tasks']]);
});

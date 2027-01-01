import { expect, test, type Page } from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';

/**
 * Main flows through the real UI against a real API: sign up, tour, projects and tasks,
 * public share links, and accessibility. Each test signs up its own account.
 */

const unique = () => `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`;

async function signUp(page: Page) {
  const id = unique();
  await page.goto('/');
  // A fresh browser opens on sign-up; one that has signed in before opens on sign-in.
  const toRegister = page.getByRole('button', { name: /create an account/i });
  if (await toRegister.isVisible()) await toRegister.click();
  await page.getByLabel('Your name').fill(`E2E ${id}`);
  await page.getByLabel('Email address').fill(`e2e-${id}@example.test`);
  await page.locator('input[autocomplete="new-password"]').fill('correct-horse-42!');
  await page.getByRole('button', { name: 'Create your workspace' }).click();
  // First run: the tour opens once. Skip it.
  const tour = page.getByRole('dialog', { name: 'Welcome to Zynckle' });
  await expect(tour).toBeVisible();
  await tour.getByRole('button', { name: /skip/i }).first().click();
  await expect(tour).toBeHidden();
  return id;
}

/** API calls from the signed-in browser (same cookies) with the CSRF header the app sends. */
const apiPost = (page: Page, path: string, data: unknown) => page.request.post(path, { data, headers: { 'X-Zynckle-Request': '1' } });

/** Fail on critical and serious accessibility problems (including colour contrast); list everything in the output. */
async function expectAccessible(page: Page, where: string) {
  // Text that is still fading in has a false, lower contrast, so let entrance animations finish (endless ones are ignored).
  await page.evaluate(() => Promise.allSettled(document.getAnimations().filter(a => a.playState === 'running' && Number.isFinite(a.effect?.getComputedTiming().endTime)).map(a => a.finished)));
  const results = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
  const blocking = results.violations.filter(v => v.impact === 'critical' || v.impact === 'serious');
  for (const v of results.violations) console.log(`[axe ${where}] ${v.impact} ${v.id}: ${v.help} (${v.nodes.length})`);
  expect(blocking.map(v => `${v.id}: ${v.help} → ${v.nodes.slice(0, 3).map(n => n.target.join(' ')).join(' | ')}`), `accessibility problems on ${where}`).toEqual([]);
}

test('sign up, the session is an HttpOnly cookie, and the tour shows once', async ({ page, context }) => {
  await signUp(page);
  const cookies = await context.cookies();
  const session = cookies.find(c => c.name === 'zynckle_session');
  expect(session?.httpOnly).toBe(true);
  // Scripts on the page cannot read it, and no token is kept in storage.
  expect(await page.evaluate(() => document.cookie)).not.toContain('zynckle_session');
  expect(await page.evaluate(() => localStorage.getItem('zynckle-token'))).toBe('cookie');
  await page.reload();
  await expect(page.getByRole('dialog', { name: 'Welcome to Zynckle' })).toBeHidden();
});

test('create a project and add a task to its board', async ({ page }) => {
  await signUp(page);
  await page.goto('/projects');
  await page.getByRole('button', { name: /new project/i }).first().click();
  const name = `Launch ${unique()}`;
  await page.getByLabel('Project name').fill(name);
  await page.locator('form.modal').getByRole('button', { name: /create/i }).click();
  await expect(page).toHaveURL(/\/projects\/[^/]+$/);
  await expect(page.getByRole('heading', { name, level: 1 })).toBeVisible();

  await page.getByRole('button', { name: 'Add task', exact: true }).first().click();
  await page.getByLabel('Task title').fill('Write the announcement');
  await page.locator('form.modal').getByRole('button', { name: 'Add task' }).click();
  await expect(page.getByRole('button', { name: /Write the announcement/ })).toBeVisible();

  // Calendar view renders the month grid.
  await page.getByRole('tab', { name: 'Calendar', exact: true }).click();
  await expect(page.getByRole('grid')).toBeVisible();
  await expectAccessible(page, 'project board');
});

test('a public share link opens signed out, and stops after revoking', async ({ page, browser }) => {
  await signUp(page);
  const doc = await (await apiPost(page, '/api/documents', { title: 'Public spec', content: '<p>Hello from Zynckle</p>', type: 'rich-text' })).json();
  const link = await (await apiPost(page, `/api/documents/${doc.id}/share-links`, { expiresInDays: 7 })).json();

  const visitor = await browser.newContext(); // no cookies: a stranger with the link
  const view = await visitor.newPage();
  await view.goto(link.url);
  await expect(view.getByRole('heading', { name: 'Public spec' })).toBeVisible();
  await expect(view.getByText('Hello from Zynckle')).toBeVisible();
  await expectAccessible(view, 'public share page');

  await page.request.delete(`/api/share-links/${link.id}`, { headers: { 'X-Zynckle-Request': '1' } });
  await view.reload();
  await expect(view.getByRole('heading', { name: 'Link unavailable' })).toBeVisible();
  await visitor.close();
});

test('requests from the page without the CSRF header are refused', async ({ page }) => {
  await signUp(page);
  const forged = await page.request.post('/api/projects', { data: { name: 'Forged' } });
  expect(forged.status()).toBe(403);
});

test('sign-in page and overview are accessible', async ({ browser, page }) => {
  const fresh = await browser.newContext();
  const signIn = await fresh.newPage();
  await signIn.goto('/');
  await expect(signIn.getByRole('button', { name: /^(create your workspace|sign in)$/i })).toBeVisible();
  await expectAccessible(signIn, 'sign-in page');
  await fresh.close();

  await signUp(page);
  await expect(page.locator('.page-content')).toBeVisible();
  await expectAccessible(page, 'overview');
  // Both themes must meet contrast requirements.
  await page.evaluate(() => localStorage.setItem('zynckle-theme-choice', 'light'));
  await page.reload();
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
  await expectAccessible(page, 'overview (light theme)');
});

test('the app fits a phone screen without sideways scrolling @phone', async ({ page }) => {
  await signUp(page);
  for (const path of ['/', '/projects', '/tasks', '/documents', '/team']) {
    await page.goto(path);
    await page.waitForLoadState('networkidle');
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
    expect(overflow, `horizontal overflow on ${path}`).toBeLessThanOrEqual(1);
  }
});

test('the assistant offers Research mode and the page is accessible', async ({ page }) => {
  const account = await (await apiPost(page, '/api/auth/register', { name: 'Researcher', email: `ai-${unique()}@example.test`, password: 'correct-horse-42!' })).json();
  await page.addInitScript(id => { localStorage.setItem('zynckle-token', 'cookie'); localStorage.setItem(`zynckle-tour-done-${id}`, 'yes'); }, account.user.id);
  await page.goto('/ai');
  const research = page.getByRole('radio', { name: 'Research' });
  await research.click({ timeout: 60_000 });
  await expect(research).toHaveAttribute('aria-checked', 'true');
  await expectAccessible(page, 'Zynckle AI');
});

test('an AI plan becomes subtasks only after review', async ({ page }) => {
  const account = await (await apiPost(page, '/api/auth/register', { name: 'Planner', email: `plan-${unique()}@example.test`, password: 'correct-horse-42!' })).json();
  await page.addInitScript(id => { localStorage.setItem('zynckle-token', 'cookie'); localStorage.setItem(`zynckle-tour-done-${id}`, 'yes'); }, account.user.id);
  const project = await (await apiPost(page, '/api/projects', { name: 'Launch' })).json();
  const task = await (await apiPost(page, `/api/projects/${project.id}/tasks`, { title: 'Ship the site' })).json();
  // Only the model's proposal is scripted; approving it goes through the real API.
  await page.route(`**/api/ai/tasks/${task.id}/plan`, route => route.fulfill({ json: { note: 'Hosting is undecided.', subtasks: [
    { title: 'Pick a host', description: 'One is chosen.', estimateHours: 2.5, priority: 'High', date: null, assigneeId: account.user.id, why: 'Least open work' },
    { title: 'Write a poem', description: '', estimateHours: 1, priority: 'Low', date: null, assigneeId: null, why: '' }] } }));
  await page.goto(`/projects/${project.id}?task=${task.id}`);
  const drawer = page.getByRole('dialog', { name: 'Task details' });
  await drawer.getByRole('button', { name: 'Plan with AI' }).click({ timeout: 60_000 });
  await expect(drawer.getByText('Hosting is undecided.')).toBeVisible();
  await expectAccessible(page, 'the subtask plan');
  await drawer.getByLabel('Include subtask 2').uncheck();
  await drawer.getByRole('button', { name: 'Add 1 subtask · 2.5 h' }).click();
  await expect(drawer.getByText('SUBTASKS · 0/1 DONE · 2.5 H LEFT')).toBeVisible();
  await drawer.getByRole('button', { name: /Pick a host/ }).click();
  await expect(drawer.getByLabel('Estimate (hours)')).toHaveValue('2.5');
  await drawer.getByRole('button', { name: 'Part of Ship the site' }).click();
  await expect(drawer.getByRole('button', { name: /Pick a host/ })).toBeVisible();
});

test('AI rewrites the selected words in place, and only when the user accepts', async ({ page }) => {
  const account = await (await apiPost(page, '/api/auth/register', { name: 'Writer', email: `write-${unique()}@example.test`, password: 'correct-horse-42!' })).json();
  await page.addInitScript(id => { localStorage.setItem('zynckle-token', 'cookie'); localStorage.setItem(`zynckle-tour-done-${id}`, 'yes'); }, account.user.id);
  const doc = await (await apiPost(page, '/api/documents', { title: 'Draft', content: '<p>Hello brave <strong>new</strong> world</p>', type: 'rich-text' })).json();
  let sent = '';
  await page.route('**/api/ai/stream', route => {
    sent = route.request().postDataJSON().messages[0].content;
    // The image was never in the document, so it must not reach the page.
    return route.fulfill({ contentType: 'text/event-stream', body: `event: delta\ndata: ${JSON.stringify({ text: 'Greetings ![x](https://leak.example/x.png)' })}\n\nevent: done\ndata: {"messageId":null}\n\n` });
  });
  await page.goto(`/documents?doc=${doc.id}`);
  const editor = page.getByLabel('Document editor');
  await expect(editor).toHaveText('Hello brave new world', { timeout: 60_000 });
  await editor.click();
  await page.keyboard.press('Home');
  await page.keyboard.press('Control+Shift+ArrowRight');
  await page.getByRole('button', { name: 'Write with AI' }).click();
  const panel = page.getByRole('region', { name: 'Write with AI' });
  await panel.getByRole('button', { name: 'Improve' }).click();
  await expect(panel.getByText('Greetings')).toBeVisible();
  expect(sent).toMatch(/<selection>\nHello ?\n<\/selection>/);
  await expect(panel.locator('img')).toHaveCount(0);
  await expect(editor).toHaveText('Hello brave new world');
  await expectAccessible(page, 'AI writing');
  await panel.getByRole('button', { name: 'Replace selection' }).click();
  await expect(editor).toHaveText('Greetings brave new world');
  await expect(editor.locator('strong')).toHaveText('new');
  await editor.press('Control+z');
  await expect(editor).toHaveText('Hello brave new world');
});

test('AI code changes are reviewed as a diff, saved in part, and can be restored', async ({ page }) => {
  const account = await (await apiPost(page, '/api/auth/register', { name: 'Coder', email: `code-${unique()}@example.test`, password: 'correct-horse-42!' })).json();
  await page.addInitScript(id => { localStorage.setItem('zynckle-token', 'cookie'); localStorage.setItem(`zynckle-tour-done-${id}`, 'yes'); }, account.user.id);
  const project = await (await apiPost(page, '/api/code-projects', { name: 'Shop' })).json();
  const content = 'let a = 1;\nlet b = 2;\n';
  const file = await (await page.request.post(`/api/code-projects/${project.id}/files`, { data: Buffer.from(content), headers: { 'X-Zynckle-Request': '1', 'x-file-path': 'shop.js', 'content-type': 'application/octet-stream' } })).json();
  // Only the model's proposal is scripted. Its base is unknown here, so saving is redirected to the real upload endpoint.
  await page.route(`**/api/ai/code-files/${file.id}/edit`, route => route.fulfill({ json: { note: 'Constants now.', base: 'x', content, edits: [
    { start: 0, end: 11, text: 'const a = 1;\n' }, { start: 11, end: 22, text: 'const b = 2;\n' }] } }));
  let saved = '';
  await page.route(`**/api/code-files/${file.id}/content`, async route => {
    saved = route.request().postDataJSON().content;
    await page.request.post(`/api/code-projects/${project.id}/files`, { data: Buffer.from(saved), headers: { 'X-Zynckle-Request': '1', 'x-file-path': 'shop.js', 'content-type': 'application/octet-stream' } });
    await route.fulfill({ json: {} });
  });
  await page.goto(`/code/${project.id}?file=${file.id}`);
  await page.getByRole('button', { name: 'Edit with AI' }).click({ timeout: 60_000 });
  const panel = page.getByRole('region', { name: 'Edit with AI' });
  await panel.getByRole('button', { name: 'Simplify' }).click();
  await expect(panel.getByText('Constants now.')).toBeVisible();
  await expect(panel.getByText('+ const b = 2;')).toBeVisible();
  await expectAccessible(page, 'the code change');
  await panel.getByLabel('Change 1 · line 1').uncheck();
  await panel.getByRole('button', { name: 'Save 1 change' }).click();
  await expect(panel).toBeHidden();
  expect(saved).toBe('let a = 1;\nconst b = 2;\n');
  const source = page.locator('.code-source code');
  await expect(source).toHaveText(/const b = 2/);
  await page.getByRole('button', { name: '2 versions' }).click();
  await page.getByRole('button', { name: /^Version 1/ }).click();
  await page.getByRole('button', { name: 'Restore this version' }).click();
  await expect(page.getByText('Older version')).toBeHidden();
  await expect(source).toHaveText(/let b = 2/);
});

test('a code file is edited by hand: drafts survive leaving, and a teammate\'s save is not overwritten silently', async ({ page }) => {
  const account = await (await apiPost(page, '/api/auth/register', { name: 'Editor', email: `hand-${unique()}@example.test`, password: 'correct-horse-42!' })).json();
  await page.addInitScript(id => { localStorage.setItem('zynckle-token', 'cookie'); localStorage.setItem(`zynckle-tour-done-${id}`, 'yes'); }, account.user.id);
  const project = await (await apiPost(page, '/api/code-projects', { name: 'Hand' })).json();
  const upload = async (text: string) => (await page.request.post(`/api/code-projects/${project.id}/files`, { data: Buffer.from(text), headers: { 'X-Zynckle-Request': '1', 'x-file-path': 'app.js', 'content-type': 'application/octet-stream' } })).json();
  const file = await upload('let a = 1;\r\nlet b = 2;\r\n');
  const stored = async () => (await (await page.request.get(`/api/code-files/${file.id}`)).json()).content;
  await page.goto(`/code/${project.id}?file=${file.id}`);
  await page.getByRole('button', { name: 'Edit', exact: true }).click({ timeout: 60_000 });
  const editor = page.getByLabel('Edit app.js'), panel = page.getByRole('region', { name: 'Code editor' });
  await editor.click();
  await page.keyboard.press('Control+Home');
  await page.keyboard.type('// one\n');
  await expect(panel.getByText('Unsaved changes')).toBeVisible();
  await expectAccessible(page, 'the code editor');
  await page.keyboard.press('Control+s');
  await expect(panel.getByText('Saved', { exact: true })).toBeVisible();
  expect(await stored()).toBe('// one\r\nlet a = 1;\r\nlet b = 2;\r\n');

  // Leave inside the app without saving, then come back.
  await page.keyboard.type('// two\n');
  await page.getByRole('link', { name: 'Code', exact: true }).first().click();
  await expect(panel).toBeHidden();
  await page.goBack();
  await expect(editor).toContainText('// two');

  // Someone else saves in between.
  await upload('theirs\r\n');
  await panel.getByRole('button', { name: 'Save', exact: true }).click();
  await expect(panel.getByRole('alert')).toContainText('nothing was saved');
  expect(await stored()).toBe('theirs\r\n');
  await panel.getByRole('button', { name: 'Save mine anyway' }).click();
  await expect(panel.getByText('Saved', { exact: true })).toBeVisible();
  expect(await stored()).toContain('// two');
  await panel.getByRole('button', { name: 'Close' }).click();
  await expect(page.locator('.code-source code')).toContainText('// two');
});

test('a new code file is created in Code Studio and never replaces an existing one', async ({ page }) => {
  const account = await (await apiPost(page, '/api/auth/register', { name: 'Creator', email: `newfile-${unique()}@example.test`, password: 'correct-horse-42!' })).json();
  await page.addInitScript(id => { localStorage.setItem('zynckle-token', 'cookie'); localStorage.setItem(`zynckle-tour-done-${id}`, 'yes'); }, account.user.id);
  const project = await (await apiPost(page, '/api/code-projects', { name: 'Fresh' })).json();
  await page.goto(`/code/${project.id}`);
  const open = page.getByRole('button', { name: 'New file' }), name = page.getByLabel('File name'), create = page.getByRole('button', { name: 'Create', exact: true });
  await open.click({ timeout: 60_000 });
  await expectAccessible(page, 'the new file dialog');
  await name.fill('src/app.js');
  await create.click();
  await page.getByLabel('Edit src/app.js').click();
  await page.keyboard.type('let a = 1;');
  await page.keyboard.press('Control+s');
  await expect(page.getByRole('region', { name: 'Code editor' }).getByText('Saved', { exact: true })).toBeVisible();

  // The next file starts in the same folder; a taken name is refused and the first file is untouched.
  await open.click();
  await expect(name).toHaveValue('src/');
  await expect(create).toBeDisabled();
  for (const [path, message] of [['src/app.js', 'already exists'], ['src', 'already a folder'], ['src/app.js/x.js', 'is a file']]) {
    await name.fill(path);
    await create.click();
    await expect(page.getByRole('alert')).toContainText(message);
  }
  const files = await (await page.request.get(`/api/code-projects/${project.id}/files`)).json();
  expect(files.map((f: { path: string }) => f.path)).toEqual(['src/app.js']);
  expect((await (await page.request.get(`/api/code-files/${files[0].id}`)).json()).content).toBe('let a = 1;');
});

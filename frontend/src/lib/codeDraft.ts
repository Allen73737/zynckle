/** Unsaved code edits, kept for this browser tab so that leaving the page never loses them. */
export type Draft = { base: string; text: string };
const key = (fileId: string) => `zynckle-code-draft-${fileId}`;

export function draftOf(fileId: string): Draft | null {
  try { return JSON.parse(sessionStorage.getItem(key(fileId)) || 'null'); } catch { return null; }
}
export function keepDraft(fileId: string, draft: Draft | null) {
  try { if (draft) sessionStorage.setItem(key(fileId), JSON.stringify(draft)); else sessionStorage.removeItem(key(fileId)); }
  catch { /* storage is full or blocked: the browser still warns before the tab closes */ }
}

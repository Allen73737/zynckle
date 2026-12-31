import { HighlightStyle } from '@codemirror/language';
import { EditorView } from '@codemirror/view';
import { tags } from '@lezer/highlight';

/** The look shared by the LaTeX and code editors. */
export const highlight = HighlightStyle.define([
  { tag: tags.keyword, color: 'var(--ink-strong)', fontWeight: '600' },
  { tag: [tags.tagName, tags.typeName], color: 'var(--ink-strong)' },
  { tag: tags.comment, color: 'var(--muted)', fontStyle: 'italic' },
  { tag: [tags.bracket, tags.squareBracket], color: 'var(--muted)' },
  { tag: [tags.string, tags.number, tags.atom], color: 'var(--olive)' },
]);

export const theme = EditorView.theme({
  '&': { height: '100%', fontSize: '13px', backgroundColor: 'var(--surface)', color: 'var(--ink)' },
  '.cm-content': { fontFamily: "'DM Mono', monospace", padding: '16px 0', caretColor: 'var(--ink-strong)' },
  '.cm-gutters': { backgroundColor: 'var(--surface-soft)', color: 'var(--muted)', border: 'none', borderRight: '1px solid var(--line)' },
  '.cm-activeLine': { backgroundColor: 'color-mix(in srgb, var(--surface-soft) 70%, transparent)' },
  '.cm-activeLineGutter': { backgroundColor: 'var(--surface-soft)', color: 'var(--ink-strong)' },
  '&.cm-focused': { outline: 'none' },
  '.cm-selectionBackground, &.cm-focused .cm-selectionBackground': { backgroundColor: 'color-mix(in srgb, var(--ink-strong) 18%, transparent) !important' },
  '.cm-cursor': { borderLeftColor: 'var(--ink-strong)' },
  '.cm-tooltip': { backgroundColor: 'var(--surface)', border: '1px solid var(--line)' },
  '.cm-panels': { backgroundColor: 'var(--surface-soft)', color: 'var(--ink)' },
});

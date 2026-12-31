import { useEffect, useRef, useState } from 'react';
import { EditorView, keymap } from '@codemirror/view';
import { EditorState } from '@codemirror/state';
import { basicSetup } from 'codemirror';
import { indentWithTab } from '@codemirror/commands';
import { StreamLanguage, syntaxHighlighting, type StreamParser } from '@codemirror/language';
import { javascript, json, typescript } from '@codemirror/legacy-modes/mode/javascript';
import { c, cpp, csharp, java, kotlin } from '@codemirror/legacy-modes/mode/clike';
import { css, sCSS } from '@codemirror/legacy-modes/mode/css';
import { go } from '@codemirror/legacy-modes/mode/go';
import { html, xml } from '@codemirror/legacy-modes/mode/xml';
import { properties } from '@codemirror/legacy-modes/mode/properties';
import { python } from '@codemirror/legacy-modes/mode/python';
import { ruby } from '@codemirror/legacy-modes/mode/ruby';
import { rust } from '@codemirror/legacy-modes/mode/rust';
import { shell } from '@codemirror/legacy-modes/mode/shell';
import { standardSQL } from '@codemirror/legacy-modes/mode/sql';
import { toml } from '@codemirror/legacy-modes/mode/toml';
import { yaml } from '@codemirror/legacy-modes/mode/yaml';
import { highlight, theme } from './lib/codeEditorTheme';
import { draftOf, keepDraft } from './lib/codeDraft';
import type { CodeFile } from './CodeStudio';
import { api, ApiError, errorMessage } from './lib/api';

const modes: Record<string, StreamParser<any>> = {
  js: javascript, mjs: javascript, cjs: javascript, jsx: javascript, ts: typescript, tsx: typescript, json,
  java, c, h: c, cpp, cc: cpp, cxx: cpp, hpp: cpp, cs: csharp, kt: kotlin, css, scss: sCSS, go, html, htm: html, vue: html, svg: xml, xml,
  py: python, rb: ruby, rs: rust, sh: shell, sql: standardSQL, toml, yml: yaml, yaml, ini: properties, properties,
};

/** Edit one file by hand. Every save is a new version; unsaved text is kept as a draft in this tab. */
export default function CodeEditor({ file, content, onSaved, onClose }: {
  file: CodeFile; content: string; onSaved: (file: CodeFile, content: string) => void; onClose: () => void;
}) {
  const host = useRef<HTMLDivElement>(null), view = useRef<EditorView | null>(null);
  // The editor works with \n; a file that uses Windows line endings gets them back when it is saved.
  const crlf = content.includes('\r\n');
  const base = useRef(file.base), stored = useRef(content.replace(/\r\n?/g, '\n'));
  const [dirty, setDirty] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [conflict, setConflict] = useState(false);

  const save = async (overwrite = false) => {
    if (busy || !view.current) return;
    const text = view.current.state.doc.toString();
    if (text === stored.current && !conflict) return;
    setBusy(true); setError('');
    try {
      if (overwrite) base.current = (await api<CodeFile>(`/api/code-files/${file.id}`)).base;
      const next = crlf ? text.replace(/\n/g, '\r\n') : text;
      const saved = await api<CodeFile>(`/api/code-files/${file.id}/content`, { method: 'PUT', body: { base: base.current, content: next } });
      base.current = saved.base; stored.current = text;
      const now = view.current?.state.doc.toString() ?? text; // typing may have continued meanwhile
      keepDraft(file.id, now === text ? null : { base: saved.base, text: now });
      setDirty(now !== text); setConflict(false);
      onSaved(saved, next);
    } catch (e) {
      setConflict(e instanceof ApiError && e.status === 409);
      setError(errorMessage(e, 'The file could not be saved'));
    }
    setBusy(false);
  };
  const saveRef = useRef(save); saveRef.current = save;

  useEffect(() => {
    const draft = draftOf(file.id);
    if (draft) base.current = draft.base; // so a draft older than someone else's save is noticed
    setDirty(!!draft);
    let timer = 0;
    const keep = () => {
      window.clearTimeout(timer); timer = 0;
      const text = editor.state.doc.toString();
      keepDraft(file.id, text === stored.current ? null : { base: base.current, text });
    };
    const editor = view.current = new EditorView({
      parent: host.current!,
      state: EditorState.create({
        doc: draft?.text ?? content,
        extensions: [
          basicSetup, syntaxHighlighting(highlight), theme,
          modes[file.path.split('.').pop()!.toLowerCase()] ? StreamLanguage.define(modes[file.path.split('.').pop()!.toLowerCase()]) : [],
          EditorView.contentAttributes.of({ 'aria-label': `Edit ${file.path}` }),
          keymap.of([indentWithTab, { key: 'Mod-s', preventDefault: true, run: () => { saveRef.current(); return true; } }]),
          EditorView.updateListener.of(update => {
            if (!update.docChanged) return;
            setDirty(update.state.doc.toString() !== stored.current);
            window.clearTimeout(timer); timer = window.setTimeout(keep, 300);
          }),
        ],
      }),
    });
    editor.focus();
    return () => { if (timer) keep(); editor.destroy(); view.current = null; };
  }, [file.id]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    if (!dirty) return;
    const warn = (e: BeforeUnloadEvent) => e.preventDefault();
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);

  const close = () => {
    if (dirty) {
      if (!window.confirm('Discard your unsaved changes?')) return;
      // Back to the stored text first, so nothing is kept as a draft when the editor goes away.
      view.current?.dispatch({ changes: { from: 0, to: view.current.state.doc.length, insert: stored.current } });
      keepDraft(file.id, null);
    }
    onClose();
  };

  return <section className="zy-code-edit" aria-label="Code editor">
    <div className="zy-code-edit-bar">
      <span role="status">{busy ? 'Saving…' : dirty ? 'Unsaved changes' : 'Saved'}</span>
      <button type="button" className="button-secondary" onClick={close}>{dirty ? 'Discard' : 'Close'}</button>
      <button type="button" className="button-primary" disabled={busy || !dirty} onClick={() => save()} title="Ctrl+S">Save</button>
    </div>
    {error && <p className="auth-error" role="alert">{error}{conflict && <> <button type="button" className="text-button" disabled={busy} onClick={() => save(true)}>Save mine anyway</button> The other version stays in the history.</>}</p>}
    <div ref={host} className="zy-cm"/>
  </section>;
}

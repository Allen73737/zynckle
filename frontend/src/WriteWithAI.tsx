import { useEffect, useRef, useState } from 'react';
import { useEditorState, type Editor } from '@tiptap/react';
import { DOMSerializer } from '@tiptap/pm/model';
import { ArrowRight, LoaderCircle, Sparkles, X } from 'lucide-react';
import { markdownToHtml } from './Markdown';
import { errorMessage, streamAI } from './lib/api';

type Range = { from: number; to: number };
const MAX_SELECTION = 5000; // the answer is limited to 2,400 tokens, so a longer rewrite could be cut short

const PRESETS: { label: string; instruction: string; needsText?: boolean }[] = [
  { label: 'Improve', instruction: 'Improve the clarity and flow of the selection. Keep its meaning, tone, language and rough length.', needsText: true },
  { label: 'Fix grammar', instruction: 'Fix spelling, grammar and punctuation in the selection. Change nothing else.', needsText: true },
  { label: 'Shorten', instruction: 'Make the selection about half as long. Keep every important fact.', needsText: true },
  { label: 'Expand', instruction: 'Expand the selection with useful detail that follows from the document. Do not invent facts.', needsText: true },
  { label: 'Continue writing', instruction: 'Continue the document from the cursor with the next one to three paragraphs, in the same voice. Return only the new text.' },
  { label: 'Summarise', instruction: 'Summarise the selection, or the whole document when nothing is selected, in a few short bullets.' },
];

/** What a rewrite replaces: the exact text inside one paragraph, or whole blocks when the selection crosses several. */
function selectedRange(editor: Editor): Range | null {
  const { from, to, empty, $from, $to } = editor.state.selection;
  if (empty) return null;
  return $from.sameParent($to) || !$from.depth || !$to.depth ? { from, to } : { from: $from.before(1), to: $to.after(1) };
}

function htmlOf(editor: Editor, { from, to }: Range) {
  const holder = document.implementation.createHTMLDocument('').createElement('div');
  holder.append(DOMSerializer.fromSchema(editor.schema).serializeFragment(editor.state.doc.slice(from, to).content, { document: holder.ownerDocument }));
  return holder.innerHTML;
}

/** Sanitised HTML for the answer. Images the user did not select are dropped: a remote image address could leak workspace text. */
function answerHtml(markdown: string, original: string) {
  const doc = new DOMParser().parseFromString(markdownToHtml(markdown), 'text/html');
  const known = new Set([...new DOMParser().parseFromString(original, 'text/html').images].map(i => i.getAttribute('src')));
  for (const image of [...doc.images]) if (!known.has(image.getAttribute('src'))) image.remove();
  return doc.body.innerHTML;
}

/** Write or rewrite inside the editor. The document changes only when the user inserts the result. */
export function WriteWithAI({ editor, onClose }: { editor: Editor; onClose: () => void }) {
  const [instruction, setInstruction] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [result, setResult] = useState<{ markdown: string; range: Range | null; original: string } | null>(null);
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);
  const selected = useEditorState({ editor, selector: ({ editor: e }) => { const { from, to } = e.state.selection; return e.state.doc.textBetween(from, to, ' ').slice(0, 90); } });

  const ask = async (text: string) => {
    const range = selectedRange(editor), original = range ? htmlOf(editor, range) : '';
    if (original.length > MAX_SELECTION) { setError('That is too much text for one go. Select a shorter part.'); return; }
    const { doc, selection } = editor.state;
    request.current?.abort();
    const controller = request.current = new AbortController();
    setBusy(true); setError(''); setResult({ markdown: '', range, original });
    const content = [`Instruction: ${text}`, original && `<selection>\n${original}\n</selection>`,
      `<before>\n${doc.textBetween(0, selection.from, '\n').slice(-6000)}\n</before>`, `<after>\n${doc.textBetween(selection.to, doc.content.size, '\n').slice(0, 2500)}\n</after>`].filter(Boolean).join('\n\n');
    try {
      await streamAI({ mode: 'write', rag: text === instruction ? 'auto' : 'off', messages: [{ role: 'user', content }] }, {
        signal: controller.signal, onDelta: delta => setResult(r => r && { ...r, markdown: r.markdown + delta }),
      });
    } catch (e) {
      if (request.current !== controller) return; // replaced by a newer request
      setResult(null); // half an answer must not replace a whole paragraph
      if (!controller.signal.aborted) setError(errorMessage(e, 'The text could not be written'));
    }
    if (request.current === controller) setBusy(false);
  };

  const html = result?.markdown ? answerHtml(result.markdown, result.original) : '';
  const finish = () => { setResult(null); setInstruction(''); setError(''); };
  const replace = () => {
    if (!result) return;
    // Teammates may have edited meanwhile, so replace only where the original text still is.
    const range = [result.range, selectedRange(editor)].find(r => r && r.to <= editor.state.doc.content.size && htmlOf(editor, r) === result.original);
    if (!range) { setError('The original text has changed. Select it again and retry, or insert the result below.'); return; }
    const { parent } = editor.state.doc.resolve(range.from);
    const body = new DOMParser().parseFromString(html, 'text/html').body;
    const only = body.children.length === 1 && body.firstElementChild;
    const content = parent.type.spec.code ? { type: 'text', text: body.textContent || ' ' } : parent.inlineContent && only && only.tagName === 'P'
      ? result.original.match(/^\s*/)![0] + only.innerHTML.trim() + result.original.match(/\s*$/)![0] : html; // keep the spaces a double-click selects
    editor.chain().focus().insertContentAt(range, content).run();
    finish();
  };
  const insert = () => {
    const { empty, $to } = editor.state.selection;
    const blank = empty && $to.depth === 1 && !$to.parent.content.size;
    const end = $to.depth ? $to.after(1) : $to.pos;
    editor.chain().focus().insertContentAt(blank ? { from: $to.before(1), to: end } : end, html).run();
    finish();
  };

  return <section className="zy-write" aria-label="Write with AI">
    <form onSubmit={e => { e.preventDefault(); ask(instruction); }}>
      <Sparkles size={15} aria-hidden="true"/>
      <input value={instruction} onChange={e => setInstruction(e.target.value)} maxLength={1000} autoFocus placeholder={selected ? 'Tell AI how to change the selection…' : 'Tell AI what to write…'} aria-label="Instruction for AI"/>
      <button className="button-primary" disabled={busy || !instruction.trim()} aria-label="Write"><ArrowRight size={14}/></button>
      <button type="button" className="icon-button" onClick={onClose} aria-label="Close AI writing"><X size={15}/></button>
    </form>
    <div className="zy-write-presets">{PRESETS.map(p => <button key={p.label} type="button" className="button-secondary" disabled={busy || (p.needsText && !selected)} onClick={() => ask(p.instruction)}>{p.label}</button>)}</div>
    <small>{selected ? `Selected: “${selected}${selected.length === 90 ? '…' : ''}”` : 'Select text to rewrite it, or place the cursor where new text should go.'}</small>
    {result && <div className="zy-write-result">
      {html ? <div className="md" dangerouslySetInnerHTML={{ __html: html }}/> : busy && <p>Writing…</p>}
      <div className="modal-actions">{busy
        ? <button type="button" className="button-secondary" onClick={() => request.current?.abort()}><LoaderCircle className="spin" size={13}/> Stop</button>
        : <><button type="button" className="button-secondary" onClick={finish}>Discard</button>
          <button type="button" className={result.range ? 'button-secondary' : 'button-primary'} onClick={insert} disabled={!html}>Insert below</button>
          {result.range && <button type="button" className="button-primary" onClick={replace} disabled={!html}>Replace selection</button>}</>}</div>
    </div>}
    {error && <p className="auth-error" role="alert">{error}</p>}
  </section>;
}

import { useState } from 'react';
import { ArrowRight, LoaderCircle, X } from 'lucide-react';
import { api, errorMessage } from './lib/api';
import './rich-text.css'; // shares the "Write with AI" panel styles
import './code-preview.css';

type Edit = { start: number; end: number; text: string };
type Proposal = { note: string; base: string; content: string; edits: (Edit & { chosen: boolean })[] };

const PRESETS = [
  { label: 'Fix bugs', instruction: 'Find and fix real bugs in this file. Do not change behaviour that is already correct.' },
  { label: 'Handle errors', instruction: 'Add the error handling and input checks this file is missing. Keep the normal behaviour the same.' },
  { label: 'Simplify', instruction: 'Simplify this file without changing what it does: remove duplication and dead code, and make names clear.' },
  { label: 'Add comments', instruction: 'Add short comments where the reason for the code is not obvious. Do not change any code.' },
];

const linesOf = (text: string) => { const lines = text.split(/\r?\n/); if (!lines[lines.length - 1]) lines.pop(); return lines; };

/** One change as diff lines: the lines both sides share at either end become context, at most three each way. */
function diff(content: string, { start, end, text }: Edit) {
  const before = linesOf(content.slice(start, end)), after = linesOf(text);
  let head = 0, tail = 0;
  while (head < Math.min(before.length, after.length) && before[head] === after[head]) head++;
  while (tail < Math.min(before.length, after.length) - head && before[before.length - 1 - tail] === after[after.length - 1 - tail]) tail++;
  return {
    line: content.slice(0, start).split('\n').length + head,
    above: before.slice(Math.max(0, head - 3), head), removed: before.slice(head, before.length - tail),
    added: after.slice(head, after.length - tail), below: before.slice(before.length - tail).slice(0, 3),
  };
}

/** Ask for a change to one file, review it as a diff, and save only the parts that are ticked. */
export function EditWithAI({ fileId, onClose, onSaved }: { fileId: string; onClose: () => void; onSaved: () => Promise<void> }) {
  const [instruction, setInstruction] = useState('');
  const [busy, setBusy] = useState<'ask' | 'save' | null>(null);
  const [error, setError] = useState('');
  const [proposal, setProposal] = useState<Proposal | null>(null);
  const chosen = proposal?.edits.filter(e => e.chosen) || [];

  const ask = async (text: string) => {
    setBusy('ask'); setError(''); setProposal(null);
    try {
      const p = await api<Omit<Proposal, 'edits'> & { edits: Edit[] }>(`/api/ai/code-files/${fileId}/edit`, { body: { instruction: text } });
      setProposal({ ...p, edits: p.edits.map(e => ({ ...e, chosen: true })) });
    } catch (e) { setError(errorMessage(e, 'The change could not be prepared')); }
    setBusy(null);
  };
  const save = async () => {
    if (!proposal) return;
    setBusy('save'); setError('');
    // Edits are sorted and never overlap, so working from the end keeps the earlier positions valid.
    const content = chosen.reduceRight((text, e) => text.slice(0, e.start) + e.text + text.slice(e.end), proposal.content);
    try { await api(`/api/code-files/${fileId}/content`, { method: 'PUT', body: { base: proposal.base, content } }); await onSaved(); }
    catch (e) { setError(errorMessage(e, 'The change could not be saved')); setBusy(null); }
  };

  return <section className="zy-write" aria-label="Edit with AI">
    <form onSubmit={e => { e.preventDefault(); ask(instruction); }}>
      <input value={instruction} onChange={e => setInstruction(e.target.value)} maxLength={4000} autoFocus placeholder="Describe the change, or paste an error to fix…" aria-label="Change to make"/>
      <button className="button-primary" disabled={!!busy || !instruction.trim()} aria-label="Propose change"><ArrowRight size={14}/></button>
      <button type="button" className="icon-button" onClick={onClose} aria-label="Close AI editing"><X size={15}/></button>
    </form>
    <div className="zy-write-presets">{PRESETS.map(p => <button key={p.label} type="button" className="button-secondary" disabled={!!busy} onClick={() => ask(p.instruction)}>{p.label}</button>)}</div>
    {busy === 'ask' && <small role="status"><LoaderCircle className="spin" size={12}/> Reading the file and preparing a change…</small>}
    {proposal && <div className="zy-write-result">
      <p>{proposal.note || (proposal.edits.length ? 'Review the change before saving it.' : 'No change was suggested.')}</p>
      {proposal.edits.map((edit, i) => {
        const d = diff(proposal.content, edit);
        return <div key={edit.start} className={`zy-diff ${edit.chosen ? '' : 'off'}`}>
          <label><input type="checkbox" checked={edit.chosen} onChange={e => setProposal({ ...proposal, edits: proposal.edits.map((x, n) => n === i ? { ...x, chosen: e.target.checked } : x) })}/> Change {i + 1} · line {d.line}</label>
          <pre tabIndex={0} aria-label={`Change ${i + 1}`}><code>
            {d.above.map((l, n) => <span key={`a${n}`}>{`  ${l}`}</span>)}
            {d.removed.map((l, n) => <del key={`r${n}`}>{`- ${l}`}</del>)}
            {d.added.map((l, n) => <ins key={`n${n}`}>{`+ ${l}`}</ins>)}
            {d.below.map((l, n) => <span key={`b${n}`}>{`  ${l}`}</span>)}
          </code></pre>
        </div>;
      })}
      <div className="modal-actions">
        <button type="button" className="button-secondary" disabled={busy === 'save'} onClick={() => setProposal(null)}>Discard</button>
        {proposal.edits.length > 0 && <button type="button" className="button-primary" disabled={!!busy || !chosen.length} onClick={save}>{busy === 'save' ? 'Saving…' : `Save ${chosen.length} change${chosen.length === 1 ? '' : 's'}`}</button>}
      </div>
    </div>}
    {error && <p className="auth-error" role="alert">{error}</p>}
  </section>;
}

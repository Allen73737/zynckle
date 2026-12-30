import { useState } from 'react';
import { Check, LoaderCircle, Sparkles } from 'lucide-react';
import { statusOf, type Task } from './ProjectViews';
import { api, errorMessage, type Member } from './lib/api';

type Proposal = { title: string; description: string; estimateHours: number | null; priority: string; date: string | null; assigneeId: string | null; why: string };
const hours = (list: { estimateHours?: number | null }[]) => list.reduce((sum, t) => sum + (t.estimateHours || 0), 0);

/** A task's subtasks, and the AI plan that proposes them. Nothing is created until the user approves it. */
export function Subtasks({ task, tasks, members, canEdit, unsaved, onOpen, onCreated }: {
  task: Task; tasks: Task[]; members: Member[]; canEdit: boolean; unsaved: boolean; onOpen: (task: Task) => void; onCreated: (tasks: Task[]) => void;
}) {
  const [plan, setPlan] = useState<{ note: string; items: (Proposal & { chosen: boolean })[] } | null>(null);
  const [busy, setBusy] = useState<'plan' | 'add' | null>(null);
  const [error, setError] = useState('');
  const subtasks = tasks.filter(t => t.parentId === task.id)
    .sort((a, b) => String(a.createdAt).localeCompare(String(b.createdAt)) || (a.position || 0) - (b.position || 0));
  const open = subtasks.filter(t => statusOf(t) !== 'Done');
  const chosen = plan?.items.filter(i => i.chosen) || [];

  const propose = async () => {
    setBusy('plan'); setError('');
    try {
      const d = await api<{ note: string; subtasks: Proposal[] }>(`/api/ai/tasks/${task.id}/plan`, { method: 'POST' });
      setPlan({ note: d.note, items: d.subtasks.map(s => ({ ...s, chosen: true })) });
    } catch (e) { setError(errorMessage(e, 'The plan could not be created')); }
    setBusy(null);
  };
  const add = async (e: React.FormEvent) => {
    e.preventDefault(); setBusy('add'); setError('');
    try {
      onCreated(await api<Task[]>(`/api/projects/${task.projectId}/tasks/bulk`, { body: { parentId: task.id, tasks: chosen.map(({ chosen: _chosen, why: _why, ...t }) => t) } }));
      setPlan(null);
    } catch (e) { setError(errorMessage(e, 'The subtasks could not be added')); }
    setBusy(null);
  };
  const change = (index: number, values: Partial<Proposal & { chosen: boolean }>) => setPlan(p => p && { ...p, items: p.items.map((item, i) => i === index ? { ...item, ...values } : item) });

  return <section className="zy-subtasks" aria-label="Subtasks">
    <header><div className="eyebrow">SUBTASKS{subtasks.length > 0 && ` · ${subtasks.length - open.length}/${subtasks.length} DONE${hours(open) ? ` · ${hours(open)} H LEFT` : ''}`}</div>
      {canEdit && !plan && <button type="button" className="button-secondary" onClick={propose} disabled={busy !== null || unsaved} title={unsaved ? 'Save your changes first' : undefined}>{busy === 'plan' ? <LoaderCircle className="spin" size={13}/> : <Sparkles size={13}/>} {busy === 'plan' ? 'Planning…' : 'Plan with AI'}</button>}</header>
    {subtasks.length > 0 && <ul>{subtasks.map(t => <li key={t.id}><button type="button" className={statusOf(t) === 'Done' ? 'done' : ''} onClick={() => onOpen(t)}>
      <strong>{t.title}</strong><small>{[statusOf(t), t.assignee?.name, t.estimateHours && `${t.estimateHours} h`].filter(Boolean).join(' · ')}</small></button></li>)}</ul>}
    {!subtasks.length && !plan && <p className="welcome-sub">{canEdit ? 'AI can split this task into steps, estimate them and suggest who should do each.' : 'No subtasks yet.'}</p>}
    {plan && <form className="zy-subtask-plan" onSubmit={add} aria-label="Proposed subtasks">
      {plan.note && <p>{plan.note}</p>}
      <ol>{plan.items.map((item, i) => { const n = `subtask ${i + 1}`; return <li key={i}>
        <input type="checkbox" checked={item.chosen} onChange={e => change(i, { chosen: e.target.checked })} aria-label={`Include ${n}`}/>
        <fieldset disabled={!item.chosen}>
          <input value={item.title} onChange={e => change(i, { title: e.target.value })} maxLength={240} required aria-label={`Title of ${n}`}/>
          {item.description && <small>{item.description}</small>}
          <div>
            <input type="number" min={0.25} max={999} step={0.25} value={item.estimateHours ?? ''} onChange={e => change(i, { estimateHours: e.target.value ? Number(e.target.value) : null })} placeholder="Hours" aria-label={`Hours for ${n}`}/>
            <select value={item.assigneeId || ''} onChange={e => change(i, { assigneeId: e.target.value || null, why: '' })} aria-label={`Assignee of ${n}`}><option value="">Unassigned</option>{members.map(m => <option key={m.id} value={m.id}>{m.name}</option>)}</select>
            <input type="date" value={item.date || ''} onChange={e => change(i, { date: e.target.value || null })} aria-label={`Due date of ${n}`}/>
          </div>
          {item.why && <small>{members.find(m => m.id === item.assigneeId)?.name}: {item.why}</small>}
        </fieldset>
      </li>; })}</ol>
      <div className="modal-actions"><button type="button" className="button-secondary" onClick={() => setPlan(null)} disabled={busy !== null}>Discard</button>
        <button className="button-primary" disabled={busy !== null || !chosen.length}>{busy === 'add' ? <LoaderCircle className="spin" size={14}/> : <Check size={14}/>} Add {chosen.length} subtask{chosen.length === 1 ? '' : 's'}{hours(chosen) ? ` · ${hours(chosen)} h` : ''}</button></div>
    </form>}
    {error && <p className="auth-error" role="alert">{error}</p>}
  </section>;
}

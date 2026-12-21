import GoalPeriods from './GoalPeriods';
import { useEffect, useRef, useState } from 'react';
import { ChevronLeft, ChevronRight, CircleCheck, Plus, Target, X } from 'lucide-react';
import { api } from '../api/client';
import { localDayKey } from '../api/chief-plans';
import { listTasks, type Task } from '../api/schedule';
import { focusDuration } from './chief-plan-axis';
import './weekly-goals.css';

type Goal = {
  id: string; title: string; budget: number | null; completed: boolean;
  tasks: {id: string; title: string; done: boolean}[];
  actualMinutes: number; scheduledMinutes: number; missingDurations: number;
};
type Week = { start: string; goals: Goal[] };
type Draft = { id?: string; title: string; budget: string; completed: boolean; ids: string[] };
const path = '/api/workspace/weekly-goals';

function add(date: string, days: number) {
  const value = new Date(date + 'T12:00:00');
  value.setDate(value.getDate() + days);
  return localDayKey(value);
}
function monday() {
  const now = new Date();
  return add(localDayKey(now), -((now.getDay() + 6) % 7));
}

function Progress({ goal }: {goal: Goal}) {
  const count = goal.tasks.filter(task => task.done).length;
  const balance = goal.budget == null ? null : goal.budget - goal.actualMinutes;
  return <>
    <strong>{goal.completed && <CircleCheck size={15} />} {goal.title}</strong>
    <small>{goal.completed ? '已达成' : goal.tasks.length ? '任务 ' + count + '/' + goal.tasks.length : '尚未关联任务'}
      {' · 已记录 ' + focusDuration(goal.actualMinutes)}</small>
    {balance !== null && goal.budget && <>
      <progress aria-label={goal.title + '预算使用'} value={Math.min(goal.actualMinutes,goal.budget)} max={goal.budget}/>
      <small data-over={balance < 0}>{balance < 0 ? '超出 ' : '剩余 '}{focusDuration(Math.abs(balance))} / {focusDuration(goal.budget)}</small>
    </>}
    {(goal.scheduledMinutes > 0 || goal.missingDurations > 0) && <small>
      {[goal.scheduledMinutes > 0 && '未反馈排期 ' + focusDuration(goal.scheduledMinutes),
        goal.missingDurations > 0 && goal.missingDurations + ' 项完成未填时长'].filter(Boolean).join(' · ')}
    </small>}
  </>;
}

export default function WeeklyGoals({ version, onChanged }: {version: number; onChanged: () => void}) {
  const [start, setStart] = useState(monday);
  const [week, setWeek] = useState<Week>();
  const [draft,setDraft] = useState<Draft>();
  const [tasks,setTasks] = useState<Task[]>([]);
  const [error,setError] = useState('');
  const [busy,setBusy] = useState(false);
  const [filter,setFilter] = useState('');
  const [reload,setReload] = useState(0);
  const dialog = useRef<HTMLDialogElement>(null);
  const sequence = useRef(0);
  const current = monday();
  useEffect(() => {
    const id = ++sequence.current;
    api<Week>(path + '?day=' + start).then(data => {
      if (id === sequence.current) { setWeek(data); setError(''); }
    }).catch(() => { if (id === sequence.current) setError('周目标加载失败，请重试。'); });
    return () => { sequence.current++; };
  }, [start, version, reload]);
  useEffect(() => {
    const refresh = () => { if (!document.hidden && !dialog.current?.open) setReload(n => n+1); };
    document.addEventListener('visibilitychange',refresh);
    return () => document.removeEventListener('visibilitychange',refresh);
  }, []);
  const goals = week?.start === start ? week.goals : [];
  const active = goals.find(g => g.id === draft?.id);
  async function edit(goal?: Goal) {
    setError('');
    setFilter('');
    setTasks([]);
    setDraft({id: goal?.id, title: goal?.title ?? '', completed: goal?.completed ?? false,
      budget: goal?.budget?.toString() ?? '', ids: goal?.tasks.map(t => t.id) ?? []});
    dialog.current?.showModal();
    setBusy(true);
    try { setTasks(await listTasks()); }
    catch { setError('看板任务读取失败，请重新打开。'); }
    finally { setBusy(false); }
  }
  function close() {
    dialog.current?.close();
    setDraft(undefined);
    setError('');
  }
  async function save(remove: boolean) {
    if (!draft || busy || (!remove && !draft.title.trim())) return;
    if (remove && !window.confirm('移除这个周目标？看板任务和日历安排都会保留。')) return;
    setBusy(true);
    setError('');
    try {
      const next = await api<Week>(path + (draft.id ? '/' + draft.id : '') + '?day=' + start, {
        method: remove ? 'DELETE' : draft.id ? 'PUT' : 'POST',
        body: remove ? undefined : JSON.stringify({title:draft.title.trim(), budget:draft.budget ? Number(draft.budget) : null,
          completed:draft.completed,taskIds:draft.ids}),
      });
      sequence.current++;
      setWeek(next);
      close();
      onChanged();
    } catch (e) { setError(e instanceof Error ? e.message : '保存失败，请重试。'); }
    finally { setBusy(false); }
  }
  const claimed = new Set(goals.filter(g => g.id !== draft?.id).flatMap(g => g.tasks.map(t => t.id)));
  const options = tasks.filter(t => !claimed.has(t.id) && t.title.toLowerCase().includes(filter.toLowerCase()));
  return <section className="week-goals" aria-label="每周目标">
    <header>
      <h2><Target size={17}/>{current === start ? '本周目标' : '周目标'}</h2>
      <button type="button" className="ghost" aria-label="上一周目标" onClick={() => setStart(add(start,-7))}><ChevronLeft size={14}/></button>
      <small>{start.slice(5).replace('-','/') + ' – ' + add(start,6).slice(5).replace('-','/')}</small>
      <button type="button" className="ghost" aria-label="下一周目标" onClick={() => setStart(add(start,7))}><ChevronRight size={14}/></button>
      {current !== start && <button type="button" className="ghost" onClick={() => setStart(current)}>回本周</button>}
      <GoalPeriods start={start} onWeek={week => { setStart(week); setReload(n => n + 1); }} onChanged={onChanged}/>
      <button type="button" className="ghost" disabled={week?.start !== start} onClick={() => void edit()}><Plus size={14}/>添加目标</button>
    </header>
    {!draft && error && <p role="alert">{error} <button type="button" className="ghost" onClick={() => setReload(n => n+1)}>重试</button></p>}
    {!goals.length && week?.start === start && <small>这周最想推进什么？可以先写下目标，再关联看板任务。</small>}
    {!!goals.length && <div className="week-cards">{goals.map(g => <button type="button" key={g.id}
      data-done={g.completed} onClick={() => void edit(g)}><Progress goal={g}/></button>)}</div>}
    <dialog ref={dialog} className="week-editor" aria-label="周目标设置" onCancel={e => { e.preventDefault(); if (!busy) close(); }}>
      {draft && <form onSubmit={e => {e.preventDefault(); void save(false);}}>
        <header><h2>{draft.id ? '编辑周目标' : '新建周目标'}</h2>
          <button className="ghost" type="button" disabled={busy} aria-label="关闭周目标" onClick={close}><X size={16}/></button></header>
        <small>{start} 至 {add(start,6)}</small>
        <label>希望达成什么？<input required maxLength={120} placeholder="例如，完成数据库实验并提交报告"
          value={draft.title} onChange={e => setDraft({...draft,title:e.target.value})}/></label>
        <label>时间预算（分钟，选填）<input type="number" min={1} max={10080} placeholder="不限"
          value={draft.budget} onChange={e => setDraft({...draft,budget:e.target.value})}/></label>
        <div className="week-presets">{[60,180,300,600].map(n => <button type="button" className="ghost" key={n}
          aria-pressed={draft.budget === String(n)} onClick={() => setDraft({...draft,budget:String(n)})}>{n/60} 小时</button>)}</div>
        <small>按日程开始日期归周。只扣除关联日程中已完成并填报的耗时。</small>
        <label>关联任务 · {draft.ids.length}<input type="search" placeholder="搜索看板任务" value={filter} onChange={e => setFilter(e.target.value)}/></label>
        <div className="week-links">
          {!busy && !options.length && <small>没有匹配的可用任务。每项任务每周只关联一个目标。</small>}
          {options.map(t => <label key={t.id}><input type="checkbox" checked={draft.ids.includes(t.id)}
            onChange={e => setDraft({...draft,ids:e.target.checked ? [...draft.ids,t.id] : draft.ids.filter(id => id !== t.id)})}/>
            {t.title}<small>{t.status==='done' ? '已完成' : t.dueOn || '无截止日'}</small></label>)}
        </div>
        {active && <label className="week-done"><input type="checkbox" checked={draft.completed}
          onChange={e => setDraft({...draft,completed:e.target.checked})}/>目标已达成</label>}
        {error && <p role="alert">{error}</p>}
        <footer>{draft.id && <button type="button" className="ghost" disabled={busy} onClick={() => void save(true)}>删除目标</button>}
          <button type="submit" className="primary" disabled={busy || !draft.title.trim()}>保存目标</button></footer>
      </form>}
    </dialog>
  </section>;
}

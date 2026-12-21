import { useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { ArrowUpRight, ChevronLeft, ChevronRight, Flag, Plus, X } from 'lucide-react';
import { api } from '../api/client';
import { localDayKey } from '../api/chief-plans';
import './goal-periods.css';

type Kind = 'month' | 'stage';
type Period = {
  id: string; kind: Kind; title: string; starts: string; ends: string; parent: string | null;
  completed: boolean; total: number; achieved: number;
};
type Overview = {
  month: string; goals: Period[];
  actions: {id: string; title: string; week: string; parent: string | null; completed: boolean}[];
};
type Draft = Omit<Period, 'total' | 'achieved'> & {actions: string[]};
const path = '/api/workspace/goal-periods';
const monthKey = (date: string) => date.slice(0,7) + '-01';
function shift(month: string, delta: number) {
  const date = new Date(month + 'T12:00:00');
  date.setMonth(date.getMonth() + delta);
  return localDayKey(date);
}

export default function GoalPeriods({start, onWeek, onChanged}: {
  start: string; onWeek: (date: string) => void; onChanged: () => void;
}) {
  const panel = useRef<HTMLDialogElement>(null);
  const [overview,setOverview] = useState<Overview>();
  const [draft,setDraft] = useState<Draft>();
  const [error,setError] = useState('');
  const [busy,setBusy] = useState(false);
  const [date,setDate] = useState('');
  const stages = overview?.goals.filter(g => g.kind === 'stage') ?? [];
  const months = overview?.goals.filter(g => g.kind === 'month') ?? [];

  async function load(month: string) {
    setDate(month);
    setBusy(true);
    setError('');
    setOverview(undefined);
    try { setOverview(await api<Overview>(path + '?day=' + month)); }
    catch { setError('读取目标失败，请重试。'); }
    finally { setBusy(false); }
  }
  function open() {
    setDraft(undefined);
    panel.current?.showModal();
    const today = localDayKey(new Date());
    const selected = new Date(start + 'T12:00:00');
    selected.setDate(selected.getDate()+6);
    void load(monthKey(start<=today && today<=localDayKey(selected) ? today : start));
  }
  function edit(kind: Kind, item?: Period, parent?: string) {
    setError('');
    setDraft({
      kind, id:item?.id ?? '', title:item?.title ?? '', completed:item?.completed ?? false,
      starts:item?.starts ?? date, ends:item?.ends ?? (kind==='stage' ? shift(date,2) : date),
      parent:item?.parent ?? parent ?? null,
      actions:item ? overview!.actions.filter(a => a.parent===item.id).map(a => a.id) : [],
    });
  }
  async function save(remove=false) {
    if (!draft || busy) return;
    if (remove && !window.confirm('删除这个目标？下层目标、任务和日程都会保留。')) return;
    setBusy(true);
    setError('');
    const {id,...body}=draft;
    try {
      const data=await api<Overview>(path+(id?'/'+id:'')+(remove?'?day='+date:''),{
        method:remove?'DELETE':id?'PUT':'POST', body:remove?undefined:JSON.stringify(body),
      });
      setDraft(undefined);
      onChanged();
      if (data.month===date) setOverview(data);
      else await load(draft.starts<=date && date<=draft.ends ? date : draft.starts);
    } catch (e) { setError(e instanceof Error ? e.message : '保存失败，请重试。'); }
    finally { setBusy(false); }
  }
  function card(g: Period) {
    const stage=g.kind==='stage';
    return <article key={g.id} className={'period-'+g.kind}>
      <button type="button" className="period-title" onClick={()=>edit(g.kind,g)}>
        <strong>{g.completed && '✓ '}{g.title}</strong><small>编辑</small>
      </button>
      <small>{stage && g.starts.slice(0,7)+' 至 '+g.ends.slice(0,7)+' · '}
        {g.achieved}/{g.total} {stage?'个月目标':'个周目标'}已达成</small>
      {g.total>0 && <progress aria-label={g.title+'完成进度'} value={g.achieved} max={g.total}/>}
      {stage ? <>
        {months.filter(m=>m.parent===g.id).map(card)}
        <button type="button" className="ghost" onClick={()=>edit('month',undefined,g.id)}><Plus size={13}/>添加月目标</button>
      </> : overview?.actions.filter(a=>a.parent===g.id).map(a=>
        <button className="period-action" key={a.id} type="button" onClick={()=>{panel.current?.close();onWeek(a.week);}}>
          <small>{a.week.slice(5)} 起</small>{a.completed?'✓ ':''}{a.title}<ArrowUpRight size={14}/>
        </button>)}
    </article>;
  }

  return <>
    <button className="ghost" type="button" onClick={open}><Flag size={14}/>月度与阶段</button>
    {createPortal(<dialog ref={panel} className="period-panel" aria-label="月度与阶段目标"
      onCancel={e=>{if(busy) e.preventDefault();}}>
      <header><h2>{draft ? (draft.id?'编辑':'新建')+(draft.kind==='stage'?'阶段目标':'月目标') : '月度与阶段目标'}</h2>
        <button type="button" className="ghost" disabled={busy} aria-label="关闭目标面板" onClick={()=>panel.current?.close()}><X size={16}/></button>
      </header>
      {error && <p role="alert">{error} {!draft && <button type="button" className="ghost" onClick={()=>void load(date)}>重试</button>}</p>}
      {draft ? <form onSubmit={e=>{e.preventDefault();void save();}}>
        <label>目标名称<input required autoFocus maxLength={120} value={draft.title}
          onChange={e=>setDraft({...draft,title:e.target.value})} placeholder={draft.kind==='stage'?'例如，找到合适的实习':'例如，完成三场模拟面试'}/></label>
        {draft.kind==='stage' ? <div className="period-range">
          <label>开始月份<input required type="month" value={draft.starts.slice(0,7)}
            onChange={e=>setDraft({...draft,starts:monthKey(e.target.value)})}/></label>
          <label>结束月份<input required type="month" min={draft.starts.slice(0,7)} value={draft.ends.slice(0,7)}
            onChange={e=>setDraft({...draft,ends:monthKey(e.target.value)})}/></label>
        </div> : <>
          <h3>{date.slice(0,7)} · 所属阶段</h3>
          <div className="period-chips">
            <button type="button" aria-pressed={!draft.parent} onClick={()=>setDraft({...draft,parent:null})}>独立月目标</button>
            {stages.map(g=><button type="button" key={g.id} aria-pressed={draft.parent===g.id}
              onClick={()=>setDraft({...draft,parent:g.id})}>{g.title}</button>)}
          </div>
          <h3>关联周目标</h3>
          <small>跨月周次只归属一个月。可先保存月目标，创建周目标后再来关联。</small>
          {overview?.actions.map(a=><label key={a.id} className="period-link">
            <input type="checkbox" disabled={!!a.parent && a.parent!==draft.id} checked={draft.actions.includes(a.id)}
              onChange={e=>setDraft({...draft,actions:e.target.checked?[...draft.actions,a.id]:draft.actions.filter(id=>id!==a.id)})}/>
            {a.week.slice(5)} 起 · {a.title}{a.parent && a.parent!==draft.id && '（已关联）'}
          </label>)}
        </>}
        <label className="period-link"><input type="checkbox" checked={draft.completed}
          onChange={e=>setDraft({...draft,completed:e.target.checked})}/>目标已达成</label>
        <footer>
          {draft.id && <button type="button" className="ghost" disabled={busy} onClick={()=>void save(true)}>删除</button>}
          <button type="button" className="ghost" disabled={busy} onClick={()=>{setDraft(undefined);setError('');}}>取消</button>
          <button type="submit" className="primary" disabled={busy || !draft.title.trim()}>保存</button>
        </footer>
      </form> : <>
        {date && <nav aria-label="切换目标月份">
          <button type="button" className="ghost" disabled={busy} aria-label="上个月目标" onClick={()=>void load(shift(date,-1))}><ChevronLeft size={16}/></button>
          <strong>{date.slice(0,4)} 年 {Number(date.slice(5,7))} 月</strong>
          <button type="button" className="ghost" disabled={busy} aria-label="下个月目标" onClick={()=>void load(shift(date,1))}><ChevronRight size={16}/></button>
          <button type="button" className="ghost" disabled={busy} onClick={()=>void load(monthKey(localDayKey(new Date())))}>本月</button>
        </nav>}
        {busy && <p role="status">正在读取目标…</p>}
        {overview && <>
          <div className="period-range">
            <button type="button" className="ghost" onClick={()=>edit('stage')}><Plus size={14}/>新建阶段</button>
            <button type="button" className="ghost" onClick={()=>edit('month')}><Plus size={14}/>新建月目标</button>
          </div>
          {!overview.goals.length && <p>这个月还没有目标。可以先写下本月希望取得的成果，再把它放进一个阶段。</p>}
          {stages.map(card)}
          {months.filter(g=>!g.parent).map(card)}
        </>}
      </>}
    </dialog>,document.body)}
  </>;
}

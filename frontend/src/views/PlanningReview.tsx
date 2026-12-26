import { type Ref, useImperativeHandle, useEffect, useRef, useState } from 'react';
import { BookOpen, Moon, X } from 'lucide-react';
import { api } from '../api/client';
import { localDayKey, localZone } from '../api/chief-plans';
import { listEvents, type Outcome, type ScheduleEvent } from '../api/schedule';
import './planning-review.css';

const root = '/api/workspace/planning-review';
const put = (path: string, body: unknown) => api<void>(root + path, { method: 'PUT', body: JSON.stringify(body) });
const labels = { done: '已完成', missed: '未完成', postponed: '推迟' };
export type Report = {
  energy: string;
  daily: { day: string; reflection?: string; question?: string; questionId?: string; status: 'pending' | 'running' | 'retry' | 'failed' | 'ready'; result: string | null; evidence: string | null }[];
  rules: { key: string; value: string }[];
  patterns: { key: string; label: string; n: number; summary: string; evidence: string }[];
  revisions: { kind: 'draft' | 'applied' | 'edit'; n: number }[];
};
export const saveMarks = (entries: ScheduleEvent[], note?: { day: string; reflection: string }) => put('', { ...note, zone: localZone(), marks: entries.map(e => ({
  id: e.id, version: e.feedbackVersion, outcome: e.outcome, actualMinutes: e.actualMinutes,
})) });

export function OutcomeButtons({ entry, disabled, onChange }: {
  entry: ScheduleEvent; disabled: boolean; onChange: (entry: ScheduleEvent) => void;
}) {
  return <div className="review-options" role="group" aria-label={entry.title + '执行情况'}>
    {(Object.keys(labels) as Outcome[]).map(key =>
      <button type="button" key={key} data-mark={key} disabled={disabled} aria-pressed={entry.outcome === key}
        title={entry.outcome === key ? '取消标记' : key === 'postponed' ? '仅记录推迟，不移动日程' : labels[key]}
        onClick={() => onChange({ ...entry, outcome: entry.outcome === key ? null : key, actualMinutes: null })}>
        {labels[key]}</button>)}
  </div>;
}

export function readFeedback(text: string, events: ScheduleEvent[]) {
  const changes: Record<string, ScheduleEvent> = {};
  if (/[?？]|明天|昨天|假如|如果|是否|计划|后天|能不能/.test(text)) return changes;
  for (const phrase of text.split(/[，,。；;！\n]/)) {
    const matches = events.filter(e => phrase.includes(e.title));
    if (matches.length !== 1) continue;
    const entry = matches[0];
    const rest = phrase.replace(entry.title, '');
    const outcome = /推迟|延期|延后/.test(rest) ? 'postponed'
      : /未完成|没完成|没做完|没做|没能完成/.test(rest) ? 'missed'
      : /已完成|完成了|做完了|搞定了/.test(rest) ? 'done' : null;
    if (!outcome || entry.outcome === outcome) continue;
    const minutes = rest.match(/(?:用了|耗时|花了)\s*([0-9]+)\s*分钟/);
    changes[entry.id] = { ...entry, outcome, actualMinutes: outcome === 'done' && minutes ? Number(minutes[1]) : null };
  }
  return changes;
}

export type ReviewHandle = { preview: (text: string, saved: () => void) => void };
export default function PlanningReview({ reviewRef, onChanged }: { onChanged?: () => void; reviewRef?: Ref<ReviewHandle> }) {
  const [preview, setPreview] = useState('');
  const saved = useRef<(() => void) | undefined>(undefined);
  useImperativeHandle(reviewRef, () => ({ preview(text, done) {
    if (!busy) open('review', text, done);
  }}));
  const ruleInput = useRef<HTMLInputElement>(null);
  const dialog = useRef<HTMLDialogElement>(null);
  const [tab, setTab] = useState<'review' | 'memory'>();
  const [day, setDay] = useState('');
  const [entries, setEntries] = useState<ScheduleEvent[]>([]);
  const [changes, setChanges] = useState<Record<string, ScheduleEvent>>({});
  const [report, setReport] = useState<Report>();
  const [rule, setRule] = useState('');
  const [editing, setEditing] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [clock, setClock] = useState(new Date());
  useEffect(() => {
    const timer = setInterval(() => setClock(new Date()), 60000);
    return () => clearInterval(timer);
  }, []);
  useEffect(() => {
    if (busy || !tab || !report?.daily?.some(item => item.status === 'running')) return;
    const controller = new AbortController();
    const timer = setTimeout(() => {
      api<Report>(root + '?day=' + day, { signal: controller.signal }).then(next => {
        if (!controller.signal.aborted) setReport(next);
      }).catch(() => {
        if (!controller.signal.aborted) setError('复盘状态刷新失败，请重新打开查看。');
      });
    }, 3000);
    return () => { clearTimeout(timer); controller.abort(); };
  }, [report, day, busy, tab]);
  const today = localDayKey(clock);
  const [note,setNote] = useState('');
  const noteChanged = note.trim() !== (report?.daily?.find(item => item.day === day)?.reflection ?? '');
  const dirty = Object.keys(changes).length > 0 || noteChanged;
  async function persist() {
    await saveMarks(Object.values(changes), noteChanged ? {day,reflection:note.trim()} : undefined);
    window.dispatchEvent(new Event('review-change'));
  }
  async function run(action: () => Promise<void>) {
    setBusy(true);
    setError('');
    try { await action(); }
    catch (e) { setError(e instanceof Error ? e.message : '请稍后重试'); }
    finally { setBusy(false); }
  }
  async function load(date: string, text = '') {
    setDay(date);
    setEntries([]);
    setReport(undefined);
    setChanges({});
    const next = new Date(date + 'T12:00:00');
    next.setDate(next.getDate() + 1);
    const [events, summary] = await Promise.all([listEvents(date, localDayKey(next)), api<Report>(root + '?day=' + date)]);
    setEntries(events);
    setPreview(text);
    if (text) setChanges(readFeedback(text, events));
    setNote(summary.daily?.find(item => item.day === date)?.reflection ?? '');
    setReport(summary);
  }
  function open(mode: 'review' | 'memory', text = '', done?: () => void) {
    saved.current = done;
    setTab(mode);
    setRule('');
    setEditing('');
    dialog.current?.showModal();
    void run(() => load(localDayKey(new Date()), text));
  }
  function setting(key: string, value: string) {
    void run(async () => {
      await put('/setting', { key, value });
      if (key.startsWith('rule:')) { setEditing(''); setRule(''); }
      setReport(await api<Report>(root + '?day=' + day));
      window.dispatchEvent(new Event('review-change'));
    });
  }
  function discard() { return !busy && (!dirty || window.confirm('放弃未保存的回顾？')); }
  const rows = entries.map(e => changes[e.id] ?? e);
  const invalid = rows.some(e => e.actualMinutes != null &&
    (!Number.isInteger(e.actualMinutes) || e.actualMinutes < 1 || e.actualMinutes > 1440));
  async function startReview(date: string) {
    try {
      await api<void>(root + '/daily/' + date, { method: 'POST' });
      window.dispatchEvent(new Event('review-change'));
    } finally {
      setReport(await api<Report>(root + '?day=' + day));
    }
  }
  const selected = report?.daily?.find(item => item.day === day);
  const completed = rows.filter(e => e.outcome === 'done').length;
  return <>
    <button type="button" className="ghost" disabled={busy} onClick={() => open('memory')}><BookOpen size={15} />规划记忆</button>
    <button type="button" className="ghost" disabled={busy} onClick={() => open('review')}><Moon size={15} />
      {clock.getHours() >= 19 ? '今晚回顾' : '今日回顾'}</button>
    <dialog className="planning-review" ref={dialog} onClose={() => { setTab(undefined); onChanged?.(); }} aria-label={tab === 'memory' ? '规划记忆' : '执行回顾'}
      onCancel={e => { if (!discard()) e.preventDefault(); }}>
      <header><strong>{tab === 'memory' ? '规划记忆' : '执行回顾'}</strong>
        <button type="button" className="ghost" aria-label="关闭" onClick={() => { if (discard()) dialog.current?.close(); }}><X size={16} /></button>
      </header>
      {error && <p role="alert">{error}</p>}
      {!report && busy && <p>正在读取…</p>}
      {report && tab === 'review' && <>
        {preview && <p role="status">{dirty ? '已预填，请核对后保存。' : '没有匹配到可更新的唯一日程，请手动选择。'}{preview}</p>}
        <input type="date" aria-label="回顾日期" max={today} value={day} disabled={busy}
          onChange={e => { const date = e.target.value; if (date && date <= today && discard()) void run(() => load(date)); }} />
        <h3>{day === today ? '今天' : '当天'}的精力</h3>
        <div className="review-options">{['充沛','一般','疲惫','需要休息'].map(item =>
          <button type="button" key={item} aria-pressed={report.energy === item} disabled={busy}
            onClick={() => setting('energy:' + day, report.energy === item ? '' : item)}>{item}</button>)}</div>
        <p>精力选择即时保存，仅当天有效。</p>
        <h3>已完成 {completed} 项 · 未标记 {rows.filter(e => !e.outcome).length} 项</h3>
        <p>未标记保持未知。再次点击可撤销，推迟仅作记录。</p>
        {report.revisions.map(r => <small key={r.kind}>{{draft:'草案',applied:'写入',edit:'调整'}[r.kind]} {r.n} 次　</small>)}
        {!rows.length && <p>这一天没有日程。</p>}
        {rows.map(e => <article key={e.id}>
          <small>{e.allDay ? '全天' : e.startsAt.slice(11,16) + ' – ' + e.endsAt.slice(11,16)}</small>
          <strong>{e.title}</strong>
          <OutcomeButtons entry={e} disabled={busy} onChange={next => setChanges(prev => ({...prev,[e.id]: next}))} />
          {e.outcome === 'done' && <label>实际耗时 <input type="number" min="1" max="1440" placeholder="选填" disabled={busy}
            value={e.actualMinutes ?? ''} onChange={ev => setChanges({...changes,[e.id]:{...e,actualMinutes:ev.target.value === '' ? null : Number(ev.target.value)}})} /> 分钟</label>}
        </article>)}
        <label className="review-note">补充今天的经过
          <textarea maxLength={2000} rows={3} disabled={busy} value={note} onChange={e=>setNote(e.target.value)}
            placeholder="例如，中午的机器学习推迟了，晚上已经全部完成。当时我是这样取舍的…" />
        </label>
        <small>可以单独保存。原时段的标记会保留，复盘会结合你补充的最终结果。</small>
        {!dirty && selected?.result && <article className="daily-observation">{selected.result}</article>}
        {!dirty && selected?.status === 'running' && <p role="status">正在复盘，关闭窗口后仍会继续。</p>}
        <footer>
          {(note.trim() || rows.some(e => e.outcome && e.startsAt.startsWith(day))) &&
            (dirty || (selected && !['running','ready'].includes(selected.status))) &&
            <button type="button" className="ghost" disabled={busy || invalid} onClick={() => void run(async () => {
              if (dirty) {
                await persist();
                if (preview) saved.current?.();
                await load(day);
              }
              await startReview(day);
            })}>{dirty ? '保存并立即复盘' : selected?.status === 'pending' ? '立即复盘' : '重试复盘'}</button>}
          <button type="button" className="primary" disabled={busy || !dirty || invalid}
          onClick={() => void run(async () => { await persist(); setChanges({}); if (preview) saved.current?.(); dialog.current?.close(); })}>
          保存回顾{Object.keys(changes).length > 0 && ' · ' + Object.keys(changes).length + ' 项'}</button></footer>
      </>}
      {report && tab === 'memory' && <>
        <h3>我的规划偏好</h3>
        <p>普通对话和幕僚长都会参考这里保存的偏好。本轮有不同安排时，以你当下的要求为准。</p>
        <form onSubmit={e => { e.preventDefault(); if (rule.trim()) setting(editing || 'rule:' + crypto.randomUUID(), rule); }}>
          <input ref={ruleInput} aria-label="规划偏好" placeholder="例如，两场会议之间留 15 分钟" maxLength={180} value={rule}
            onChange={e => setRule(e.target.value)} disabled={busy} />
          <button className="ghost" disabled={busy || !rule.trim()}>{editing ? '保存' : '添加'}</button>
          {editing && <button type="button" className="ghost" onClick={() => { setEditing(''); setRule(''); }}>取消</button>}
        </form>
        {report.rules.map(r => <article key={r.key}>{r.value}
          <div className="review-options"><button type="button" disabled={busy} onClick={() => {setRule(r.value);setEditing(r.key);}}>编辑</button>
          <button type="button" disabled={busy} onClick={() => setting(r.key,'')}>删除</button></div></article>)}
        <h3>每日复盘</h3>
        <p>有执行反馈或补充的日期，次日 00:10 起自动复盘。补记后约 5 分钟重新生成。只参考最近 30 天内最新的 7 条结果。</p>
        {!report.daily?.length && <p>在今日回顾中标记日程后，这里会出现第一条记录。</p>}
        {report.daily?.map((item, index) => <article className="daily-observation" key={item.day}>
          <details open={index === 0}>
            <summary>{item.day}　{{ready:'复盘建议',failed:'生成失败',pending:'等待复盘',running:'正在复盘…',retry:'暂未成功，将自动重试'}[item.status]}</summary>
            {item.result && <p>{item.result}</p>}
            {item.reflection && <p>我的补充 · {item.reflection}</p>}
            {item.evidence && <details><summary>执行依据</summary><p>{item.evidence}</p></details>}
            <div className="review-options">
              {['pending','retry','failed'].includes(item.status) &&
                <button type="button" disabled={busy} onClick={() => void run(() => startReview(item.day))}>
                  {item.status === 'pending' ? '立即复盘' : '重试复盘'}
                </button>}
              {item.result && <button type="button" disabled={busy} onClick={() => {
                setEditing('');
                setRule((item.result ?? '').slice(0, 180));
                ruleInput.current?.focus();
              }}>改写为偏好</button>}
              <button type="button" disabled={busy} onClick={() => {
                if (window.confirm('移除这天的复盘并停止参考？原始反馈会保留。')) void run(async () => {
                  await api<void>(root + '/daily/' + item.day, { method: 'DELETE' });
                  window.dispatchEvent(new Event('review-change'));
                  setReport({ ...report, daily: report.daily.filter(row => row.day !== item.day) });
                });
              }}>忽略这天</button>
            </div>
          </details>
        </article>)}
        <h3>近 30 天的观察</h3>
        <p>时段和改期需覆盖至少三天，同名日程需填写至少三次实际耗时。未标记的日程不计入完成情况。</p>
        {!report.patterns.length && <p>还没有足够的记录，可以从今日回顾开始。</p>}
        {report.patterns.map(r => <article key={r.key}><strong>{r.label}</strong><p>{r.summary}</p>
          <details><summary>查看依据 · {r.n} 条</summary><p>{r.evidence}</p></details>
          <button type="button" className="ghost" disabled={busy} onClick={() => {
            if (window.confirm('以后不再参考这一类观察？原始记录会保留。')) setting(r.key,'1');
          }}>不再参考</button></article>)}
      </>}
    </dialog>
  </>;
}

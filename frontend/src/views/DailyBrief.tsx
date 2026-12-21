import { useEffect, useRef, useState } from 'react';
import { ChevronDown, Compass, RefreshCw, Sparkles, TriangleAlert } from 'lucide-react';
import { api } from '../api/client';
import { localDayKey, localZone } from '../api/chief-plans';
import './daily-brief.css';

const names = { focus: '优先处理', advance: '重点推进', wait: '等待', hold: '暂缓' };
type Level = keyof typeof names;
type Item = {
  id: string; title: string; level: Level; reason: string; manual: boolean;
  minutes: number | null; due: string | null; scheduled: boolean; postponed: number;
};
type Brief = { summary: string; items: Item[]; alerts: string[]; analyzed: boolean; suggestAnalysis?: boolean };
const groups = [
  { title: names.focus, levels: ['focus'] },
  { title: names.advance, levels: ['advance'] },
  { title: '等待与暂缓', levels: ['wait', 'hold'] },
];
const path = '/api/workspace/brief';

export default function DailyBrief({ version }: { version: number }) {
  const [brief, setBrief] = useState<Brief>();
  const [expanded, setExpanded] = useState<string[]>([]);
  const [editing, setEditing] = useState('');
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [day, setDay] = useState('');
  const sequence = useRef(0);
  const writing = useRef(false);
  async function load(method = 'GET', id = '', level = '', automatic = false) {
    if (writing.current) return;
    writing.current = method !== 'GET';
    const current = ++sequence.current;
    const date = localDayKey(new Date());
    setBusy(method);
    setError('');
    const query = new URLSearchParams({ zone: localZone() });
    if (automatic) query.set('automatic','true');
    if (id) { query.set('level', level); query.set('day', day); }
    try {
      const result = await api<Brief>(path + (id ? '/' + id : '') + '?' + query, { method });
      if (sequence.current !== current) return;
      setDay(date);
      setBrief(result);
      if (method !== 'GET') setEditing('');
      if (method === 'GET' && result.suggestAnalysis) {
        void load('POST','','',true);
      }
    } catch {
      if (sequence.current === current) setError(method === 'POST' ? '研判暂时不可用，当前判断已保留。'
        : method === 'PUT' ? '调整未保存，请刷新后重试。' : '暂时无法读取简报。');
    } finally {
      if (sequence.current === current) { setBusy(''); writing.current = false; }
    }
  }
  useEffect(() => {
    void load();
    const refresh = () => { if (!document.hidden && !writing.current) void load(); };
    const timer = setInterval(refresh, 300000);
    document.addEventListener('visibilitychange', refresh);
    return () => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', refresh);
      if (!writing.current) sequence.current++;
    };
  }, [version]);

  return <section className="daily-brief" aria-label="幕僚长今日简报">
    <header>
      <h2><Compass size={18} />今日简报</h2>
      <small>{brief?.analyzed ? '已结合近况' : '任务与日程'}</small>
      <button className="ghost" type="button" disabled={!!busy} title="刷新简报" aria-label="刷新简报" onClick={() => void load()}>
        <RefreshCw size={14} /></button>
      {!!brief?.items.length && <button type="button" className="ghost" disabled={!!busy} onClick={() => void load('POST')}
        title="结合授权笔记、已确认画像、规划记忆和任务备注重新评估"><Sparkles size={14} />
        {busy === 'POST' ? '正在研判…' : brief.analyzed ? '重新研判' : '结合近况研判'}</button>}
    </header>
    {error && <p role="alert">{error}</p>}
    {!brief && busy && <p role="status">正在核对待办和时间…</p>}
    {brief && <>
      <p className="brief-summary">{brief.summary}</p>
      {!!brief.alerts.length && <div className="brief-alerts">{brief.alerts.map((alert,i) =>
        <span key={i}><TriangleAlert size={13} />{alert}</span>)}</div>}
      {!!brief.items.length && <div className="brief-columns">{groups.map(group => {
        const items = brief.items.filter(item => group.levels.includes(item.level));
        const open = expanded.includes(group.title);
        return <section key={group.title} data-level={group.levels[0]}>
          <h3>{group.title}<small>{items.length}</small></h3>
          {!items.length && <small>暂无事项</small>}
          {items.slice(0, open ? undefined : 2).map(item => <article key={item.id}>
            <button type="button" className="brief-task" aria-expanded={editing === item.id} disabled={!!busy}
              aria-label={'调整「' + item.title + '」的优先级'} onClick={() => setEditing(editing === item.id ? '' : item.id)}>
              <strong>{item.title}</strong><ChevronDown size={14} />
            </button>
            <small>{[item.manual && '已指定', group.levels.length > 1 && names[item.level],
              item.due && (item.due === day ? '今天截止' : item.due + ' 截止'), item.minutes && item.minutes + ' 分钟',
              item.scheduled && '已排期'].filter(Boolean).join(' · ')}</small>
            <p>{item.reason}</p>
            {editing === item.id && <div className="brief-options"><small>只调整今天的判断</small>
              {(Object.keys(names) as Level[]).map(key => <button type="button" key={key} aria-pressed={item.level === key}
                disabled={!!busy} onClick={() => void load('PUT',item.id,key)}>{names[key]}</button>)}
              {item.manual && <button type="button" disabled={!!busy} onClick={() => void load('PUT',item.id,'auto')}>恢复自动</button>}
            </div>}
          </article>)}
          {items.length > 2 && <button type="button" className="brief-more" aria-expanded={open}
            onClick={() => setExpanded(open ? expanded.filter(t => t !== group.title) : [...expanded,group.title])}>
            {open ? '收起' : '还有 ' + (items.length - 2) + ' 项'}<ChevronDown size={13} /></button>}
        </section>;
      })}</div>}
    </>}
  </section>;
}

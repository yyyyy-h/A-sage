import { useEffect, useRef, useState } from 'react';
import { RefreshCw } from 'lucide-react';
import { api, ApiRequestError, type MemoryEntry } from '../api/client';

type Finding = {
  kind: 'core' | 'pattern' | 'tension' | 'change' | 'question';
  title: string; text: string; boundary: string; support: string[]; counter: string[];
};
type Report = { writtenAt: string | null; reviewed: number; total: number; findings: Finding[] };
type EvidenceProps = { entries: Map<string,MemoryEntry>; onLocate: (id: string) => void };

function Reading({item,entries,onLocate}: EvidenceProps & {item: Finding}) {
  function evidence(ids:string[]) {
    return ids.map(id => {
      const row = entries.get(id);
      return row ? <button className="pg-memory" key={id} onClick={()=>onLocate(id)}>
        <small>{row.observedOn} · {row.knowledge==='user_confirmed'?'本人确认':'记忆记录'} ↘</small>
        {row.content}
      </button> : <p key={id}>记忆已变化，请刷新画像。</p>;
    });
  }
  return <div className="pg-reading">
    <p>{item.text}</p>
    {(item.counter.length>0 || item.kind==='tension' || item.kind==='core') &&
      <p className="pg-boundary">{item.boundary}</p>}
    <details className="pg-references">
      <summary>支持依据 {item.support.length}　·　{item.counter.length ? '反向依据 '+item.counter.length : '查看复核范围'}</summary>
      {!item.counter.length && item.kind!=='tension' && item.kind!=='core' && <p className="pg-boundary">{item.boundary}</p>}
      <h4>支持这一判断</h4>{evidence(item.support)}
      <h4>反向依据</h4>
      {item.counter.length ? evidence(item.counter) : <p className="pg-boundary">本次复核未列出直接反例，不能据此排除其他情境。</p>}
    </details>
  </div>;
}

export function DimensionInsight({dimension,entries,onLocate}: EvidenceProps & {dimension:string}) {
  const [result,setResult] = useState<{key:string; entries:typeof entries; report:Report}>();
  const [error,setError] = useState('');
  const [loading,setLoading] = useState(true);
  const [attempt,setAttempt] = useState(0);
  const consumed = useRef(0);
  const report = result?.key===dimension && result.entries===entries ? result.report : undefined;

  useEffect(()=>{
    const controller = new AbortController();
    const {signal} = controller;
    setLoading(true);
    setError('');
    const timer = window.setTimeout(async()=>{
      try {
        const force = attempt!==consumed.current;
        consumed.current = attempt;
        const data = await api<Report>('/api/user-memory/dimensions/'+dimension+'?refresh='+force,{method:'POST',signal,cache:'no-store'});
        if (!signal.aborted) setResult({key:dimension,entries,report:data});
      } catch (cause) {
        if (!signal.aborted) {
          setResult(undefined);
          setError(cause instanceof ApiRequestError ? cause.message : '未能读取理解，请稍后重试。');
        }
      } finally { if (!signal.aborted) setLoading(false); }
    },250);
    return ()=>{ window.clearTimeout(timer); controller.abort(); };
  },[dimension,entries,attempt]);

  const find = (kind:Finding['kind'])=>report?.findings.find(f=>f.kind===kind);
  const core = find('core');
  const patterns = report?.findings.filter(f=>f.kind==='pattern')??[];
  const tension = find('tension');
  const read = (item:Finding)=><Reading item={item} entries={entries} onLocate={onLocate}/>;
  return <div className="pg-insight" aria-busy={loading}>
    <div className="pg-letter-meta">
      {loading ? <span role="status">正在梳理经历，核对可能的反例…</span> : <>
        {report?.writtenAt && <span>{new Date(report.writtenAt).toLocaleDateString('zh-CN')} · 已复核 {report.reviewed}
          {report.total>report.reviewed && ' / '+report.total} 条记忆</span>}
        {(error || !!report?.writtenAt) && <button onClick={()=>setAttempt(n=>n+1)}><RefreshCw/>{error?'重试':'重新理解'}</button>}
      </>}
    </div>
    {error && <p role="alert">{error}</p>}
    {report && !core && <p>{report.writtenAt ? '核对之后，我还没有足够依据形成稳定的判断。' :
      '还需要来自不同出处的长期记忆，才能判断哪些是规律，哪些只是一次经历。'}</p>}
    {core && <div key={report?.writtenAt}>
      {read(core)}
      {patterns.length>0 && <h3>反复出现的规律</h3>}
      {patterns.map((item,i)=><details key={i}><summary><span>0{i+1}</span>{item.title}</summary>{read(item)}</details>)}
      {tension && <section><h3>值得留意的张力</h3><h4>{tension.title}</h4>{read(tension)}</section>}
      {(['change','question'] as const).map(kind=>{
        const item = find(kind);
        return item && <details key={kind}><summary>{kind==='change'?'正在发生的变化':'我还想了解的'}</summary>{read(item)}</details>;
      })}
    </div>}
  </div>;
}

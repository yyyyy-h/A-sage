import { useEffect, useRef, useState } from 'react';
import { ArrowUpRight, RefreshCw } from 'lucide-react';
import { api, ApiRequestError, type MemoryEntry } from '../api/client';

const captions = { observation: '', hypothesis: '一个猜想', challenge: '我想直说', question: '我还想知道' };
type Letter = {
  writtenAt: string | null;
  pending: number;
  paragraphs: {kind: keyof typeof captions; text: string; refs: string[]}[];
};

export function PortraitLetter({entries, onLocate}: {
  entries: Map<string, MemoryEntry>; onLocate: (id: string) => void;
}) {
  const consumed = useRef(0);
  const [revision, setRevision] = useState(0);
  const [response, setResponse] = useState<{entries: typeof entries; letter: Letter}>();
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const letter = response?.entries === entries ? response.letter : undefined;

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    setError('');
    setLoading(true);
    const start = window.setTimeout(async () => {
      try {
        const refresh = revision !== consumed.current;
        consumed.current = revision;
        const data = await api<Letter>('/api/user-memory/portrait?refresh=' + refresh,
          { method: 'POST', signal, cache: 'no-store' });
        if (!signal.aborted) setResponse({entries, letter: data});
      } catch (cause) {
        if (!signal.aborted) {
          setResponse(undefined);
          setError(cause instanceof ApiRequestError ? cause.message : '暂时没能读到信，请稍后再试。');
        }
      } finally {
        if (!signal.aborted) setLoading(false);
      }
    }, 0);
    return () => { window.clearTimeout(start); controller.abort(); };
  }, [entries, revision]);

  return <article className="pg-letter" aria-busy={loading}>
    <h2>我眼中的你</h2>
    <div className="pg-letter-meta">
      {letter?.writtenAt && <time dateTime={letter.writtenAt}>{new Date(letter.writtenAt).toLocaleDateString('zh-CN',
        {year:'numeric',month:'long',day:'numeric'})}</time>}
      {loading ? <span role="status">正在梳理已确认的记忆…</span> :
        <button onClick={() => setRevision(v => v+1)}><RefreshCw/>{error ? '重试' : '重新写一封'}</button>}
    </div>
    {error && <p role="alert">{error}</p>}
    {letter && !letter.paragraphs.length && <>
      <p>我还想多听你讲几件具体的事。等有了至少两处来源、三条可用的长期记忆，我再写下对你的理解。</p>
      <p>最近的状态、待确认的线索和有争议的记录暂时不写进这封信。</p>
    </>}
    {letter?.paragraphs.map(({kind,text,refs}, i) => <section key={i}>
      {captions[kind] && <h3>{captions[kind]}</h3>}
      <p>{text}</p>
      <details>
        <summary>依据 · {refs.length}</summary>
        {refs.map(id => {
          const source = entries.get(id);
          return source ? <button key={id} onClick={() => onLocate(id)}>
            <span>{source.observedOn}　{source.knowledge === 'user_confirmed' ? '本人确认' : '记忆记录'}</span>
            {source.content} <ArrowUpRight/>
          </button> : <small key={id}>记忆已变化，请刷新页面。</small>;
        })}
      </details>
    </section>)}
    {!!letter?.paragraphs.length && <footer>—— A-sage</footer>}
    {!!letter?.pending && <small>另有 {letter.pending} 条新观察尚未写入，积累到三条后，下次打开时更新。</small>}
  </article>;
}

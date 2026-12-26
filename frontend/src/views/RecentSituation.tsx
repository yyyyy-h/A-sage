import { useEffect, useRef, useState } from 'react';
import { RefreshCw } from 'lucide-react';
import { api } from '../api/client';

const labels = { focus: '近期关注', open: '未决问题', change: '状态变化', tension: '可能的矛盾' };
const sources = { note: '笔记', dialogue: '对话', chief: '幕僚长对话', calendar: '日程与反馈', change: '改期记录', reflection: '复盘补记' };
type Insight = {
  kind: keyof typeof labels;
  text: string;
  evidence: { day: string; kind: keyof typeof sources; quote: string }[];
};
type Situation = { state: 'empty' | 'updating' | 'ready' | 'unavailable' | 'invalidInput' | 'missingKey'; updatedAt?: string; items: Insight[] };

export default function RecentSituation({ revision }: { revision: object }) {
  const [view, setView] = useState<Situation>();
  const [version, refresh] = useState(0);
  const requested = useRef(0);
  useEffect(() => {
    let active = true;
    let timer: number;
    let waiting = false;
    const zone = encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone);
    async function load(force = false) {
      if (!active || waiting) return;
      waiting = true;
      window.clearTimeout(timer);
      try {
        const result = await api<Situation>('/api/user-memory/situation?zone=' + zone + '&refresh=' + force,
          { method: 'POST' });
        if (!active) return;
        if (!Array.isArray(result.items)) throw new Error();
        setView(result);
        timer = window.setTimeout(() => void load(), result.state === 'updating' ? 3000 : 120000);
      } catch {
        if (active) setView({ state: 'unavailable', items: [] });
      } finally { waiting = false; }
    }
    const onFocus = () => void load();
    setView(undefined);
    void load(version !== requested.current);
    requested.current = version;
    window.addEventListener('focus', onFocus);
    return () => { active = false; window.clearTimeout(timer); window.removeEventListener('focus', onFocus); };
  }, [revision, version]);

  const updating = !view || view.state === 'updating';
  return <section className="recent-situation" aria-label="个人近况">
    <header>
      <h2>个人近况</h2>
      <small>近七天 · 含未来一周安排</small>
      <button type="button" className="ghost" disabled={updating} onClick={() => refresh(v => v + 1)}>
        <RefreshCw size={14} className={updating ? 'profile-refreshing' : undefined} /> {updating ? '整理中' : '重新整理'}
      </button>
    </header>
    {view?.state === 'ready' && view.items.length > 0 ? <>
      <div className="situation-grid">
        {(Object.keys(labels) as (keyof typeof labels)[]).map(kind => {
          const items = view.items.filter(item => item.kind === kind);
          return items.length > 0 && <article key={kind} data-kind={kind}>
            <h3>{labels[kind]}</h3>
            {items.map((item, index) => <div key={index}>
              <p>{item.text}</p>
              <details>
                <summary>查看依据 · {item.evidence.length}</summary>
                {item.evidence.map((ref, i) => <blockquote key={i}>
                  <small>{ref.day} · {sources[ref.kind]}</small><br />{ref.quote}
                </blockquote>)}
              </details>
            </div>)}
          </article>;
        })}
      </div>
      <small>仅供近期对话与规划参考，不写入长期画像。{view.updatedAt && '更新于 ' + new Date(view.updatedAt).toLocaleString()}</small>
    </> : <p role="status">{updating ? '正在整理近期记录…' : view.state === 'invalidInput'
      ? '近况资料格式校验失败，本次未调用模型。'
      : view.state === 'missingKey' ? '请先在用户中心启用模型密钥。'
      : view.state === 'unavailable' ? '本次未能整理近况，请稍后重试。' : '目前还没有足够的依据。'}</p>}
  </section>;
}

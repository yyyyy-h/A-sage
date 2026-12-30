import { useEffect, useState } from 'react';
import { ArrowUp, ArrowUpRight, CalendarDays, CircleDashed, History, Sparkles } from 'lucide-react';
import { listMessages, type Conversation } from '../api/client';
import { localDayKey } from '../api/chief-plans';
import { listEvents, listTasks, type ScheduleEvent, type Task } from '../api/schedule';
import HomeGalaxy from './HomeGalaxy';
import type { RailView } from '../components/AppRail';
import './home.css';

function Echo({ item, open }: { item: Conversation; open: () => void }) {
  const [quote, setQuote] = useState('');
  const [loading, setLoading] = useState(false);
  async function reveal() {
    setLoading(true);
    try {
      const { items } = await listMessages(item.id);
      const line = items.find(m => m.role === 'you' && (!m.meta || m.meta === '{}') && m.content.length >= 10 && m.content.length <= 110);
      setQuote(line ? '“' + line.content + '”' : item.title);
    } catch { setQuote(item.title); }
    finally { setLoading(false); }
  }
  return <div className="home-echo">
    <button disabled={loading} onClick={quote ? open : reveal}>
      <History size={14} />来自过去的你 <span>{localDayKey(new Date(item.updatedAt)).slice(5, 10).replace('-', ' / ')}</span>
      <ArrowUpRight size={14} />
    </button>
    {quote && <button className="home-quote" onClick={open}>{quote}</button>}
  </div>;
}

export default function HomeView({ username, conversations, onStart, onNavigate, onResume }: {
  username: string; conversations: Conversation[]; onStart: (text: string) => Promise<void>;
  onNavigate: (view: RailView) => void; onResume: (id: string) => void;
}) {
  const [now, setNow] = useState(() => new Date());
  const [events, setEvents] = useState<ScheduleEvent[] | null>();
  const [tasks, setTasks] = useState<Task[] | null>();
  const [text, setText] = useState('');
  const [sending, setSending] = useState(false);
  const [failed, setFailed] = useState(false);
  const today = localDayKey(now);
  const hour = now.getHours();
  const tomorrow = localDayKey(new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1));
  useEffect(() => {
    const tick = () => setNow(new Date());
    const timer = window.setInterval(tick, 30000);
    window.addEventListener('focus', tick);
    return () => { clearInterval(timer); window.removeEventListener('focus', tick); };
  }, []);
  useEffect(() => {
    let active = true;
    function refresh() {
      listEvents(today, tomorrow).then(rows => { if (active) setEvents(rows); }, () => { if (active) setEvents(null); });
      listTasks().then(rows => { if (active) setTasks(rows); }, () => { if (active) setTasks(null); });
    }
    refresh();
    window.addEventListener('focus', refresh);
    return () => { active = false; window.removeEventListener('focus', refresh); };
  }, [today, tomorrow]);
  const agenda = events?.filter(e => new Date(e.endsAt) > now && e.outcome !== 'done')
    .sort((a, b) => Number(a.allDay) - Number(b.allDay) || a.startsAt.localeCompare(b.startsAt)).slice(0, 3);
  const priorities = tasks?.filter(t => t.status !== 'done')
    .sort((a,b) => (a.dueOn ?? '9999').localeCompare(b.dueOn ?? '9999')).slice(0, 3);
  const previous = conversations.find(c => c.messageCount > 0 && localDayKey(new Date(c.updatedAt)) < today);
  const greeting = hour < 5 ? '夜深了' : hour < 11 ? '早上好' : hour < 14 ? '中午好' : hour < 18 ? '下午好' : '晚上好';
  async function start() {
    if (!text.trim() || sending) return;
    setSending(true);
    setFailed(false);
    try { await onStart(text.trim()); }
    catch { setFailed(true); setSending(false); }
  }
  return <main className="sage-home">
    <div className="home-date">{now.toLocaleDateString('zh-CN', { month: 'long', day: 'numeric', weekday: 'long' })}</div>
    <HomeGalaxy />
    <h1>{greeting}{username && '，' + username}。</h1>
    <p>{hour >= 19 || hour < 5 ? '今天，有什么想记住的瞬间？' : hour < 12 ? '今天，想从哪件事开始？' : '此刻，有什么想一起想想的？'}</p>
    <div className="home-input">
      <textarea rows={2} aria-label="和 A-sage 对话" placeholder="和我聊聊……" value={text}
        onChange={e => setText(e.target.value)} disabled={sending}
        onKeyDown={e => {
          if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) { e.preventDefault(); void start(); }
        }} />
      <div><button onClick={() => onNavigate('chief-of-staff')}><Sparkles size={15} />找幕僚长</button>
        <button className="home-send" aria-label="发送" disabled={sending || !text.trim()} onClick={start}><ArrowUp size={19}/></button>
      </div>
    </div>
    {failed && <small role="alert">未能开始对话，请重试。</small>}
    <div className="home-brief" data-tilt>
      <section><button onClick={() => onNavigate('calendar')}><CalendarDays size={16}/>今日安排<ArrowUpRight size={15}/></button>
        {agenda?.map(e => <div key={e.id}><time>{e.allDay ? '全天' : new Date(e.startsAt) <= now ? '进行中' : e.startsAt.slice(11,16)}</time><span>{e.title}</span></div>)}
        {!agenda?.length && <small>{events === null ? '暂时无法读取日历' : events ? '今天余下的时间留给自己' : '正在读取日历…'}</small>}
      </section>
      <section><button onClick={() => onNavigate('tasks')}><CircleDashed size={16}/>值得关注<ArrowUpRight size={15}/></button>
        {priorities?.map(t => <div key={t.id}><time className={t.dueOn && t.dueOn <= today ? 'due' : ''}>{!t.dueOn ? '待定' : t.dueOn < today ? '已逾期' : t.dueOn === today ? '今天' : t.dueOn === tomorrow ? '明天' : t.dueOn.slice(5).replace('-', '/')}</time><span>{t.title}</span></div>)}
        {!priorities?.length && <small>{tasks === null ? '暂时无法读取任务' : tasks ? '目前没有待办' : '正在读取任务…'}</small>}
      </section>
    </div>
    {previous && <Echo key={previous.id} item={previous} open={() => onResume(previous.id)} />}
  </main>;
}

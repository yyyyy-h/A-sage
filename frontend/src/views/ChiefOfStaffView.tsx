import WeeklyGoals from './WeeklyGoals';
import DailyBrief from './DailyBrief';
import PlanningReview, { type ReviewHandle } from './PlanningReview';
import { useCallback, useEffect, useRef, useState, type CSSProperties } from 'react';
import { ArrowUpRight, ChevronDown, Columns3, MessageCircle, Plus, Sparkles, X } from 'lucide-react';
import {
  acceptTaskSuggestion, analyzeTaskSuggestions, dismissTaskSuggestion, listTaskSuggestions, type TaskSuggestion,
} from '../api/schedule';
import ChiefChat from './ChiefChat';
import ChiefPlanPane, { type PlanDay } from './ChiefPlanPane';
import { localDayKey } from '../api/chief-plans';
import { clockLabel, focusDuration, type DaySummary } from './chief-plan-axis';
import './chief-of-staff.css';

export default function ChiefOfStaffView({ onOpenBoard, onOpenNote }: {
  onOpenBoard: () => void;
  onOpenNote: (id: string) => void;
}) {
  const now = new Date();
  const tomorrow = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1);
  const days = [{ day: localDayKey(now), label: '今日' }, { day: localDayKey(tomorrow), label: '明日' }];
  const [hourRanges, setHourRanges] = useState<Record<string, DaySummary>>({});
  const [briefVersion, setBriefVersion] = useState(0);
  const refreshBrief = () => setBriefVersion(n => n + 1);
  const reviewRef = useRef<ReviewHandle>(null);
  const reviewHeading = useRef<HTMLHeadingElement>(null);
  const [showAll, setShowAll] = useState(false);
  const reportRange = useCallback((day: string, range: DaySummary) => {
    setHourRanges((current) => current[day]?.start === range.start && current[day]?.end === range.end
      && current[day]?.mainTitle === range.mainTitle && current[day]?.focusMinutes === range.focusMinutes
      && current[day]?.deferredCount === range.deferredCount
      ? current : { ...current, [day]: range });
  }, []);
  const visibleRanges = days.flatMap(({ day }) => hourRanges[day] ? [hourRanges[day]] : []);
  const range = { start: Math.min(8, ...visibleRanges.map(({ start }) => start)),
    end: Math.max(22, ...visibleRanges.map(({ end }) => end)) };
  const hours = Array.from({ length: Math.min(24, range.end) - range.start + 1 }, (_, index) => range.start + index);
  const [selectedDay, setSelectedDay] = useState(days[0].day);
  const currentDay = days.find(({ day }) => day === selectedDay)?.day ?? days[0].day;
  const [planDiscussion, setPlanDiscussion] = useState<PlanDay | null>(null);
  const [planVersions, setPlanVersions] = useState<Record<string, number>>({});
  const [discussion, setDiscussion] = useState<{ item: TaskSuggestion } | null>(null);
  const [items, setItems] = useState<TaskSuggestion[]>([]);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    let active = true;
    void listTaskSuggestions().then((result) => {
      if (active) setItems(result);
    }).catch(() => {
      if (active) setError('暂时无法加载幕僚长建议。');
    }).finally(() => {
      if (active) setLoading(false);
    });
    return () => { active = false; };
  }, []);

  async function run(operation: () => Promise<void>) {
    if (busy) return;
    setBusy(true);
    setNotice('');
    setError('');
    try {
      await operation();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '操作失败，请重试。');
    } finally {
      setBusy(false);
    }
  }

  async function analyze() {
    const now = new Date();
    const today = [now.getFullYear(), now.getMonth() + 1, now.getDate()].map((part) => String(part).padStart(2, '0')).join('-');
    const result = await analyzeTaskSuggestions(today);
    setItems(await listTaskSuggestions());
    setNotice(!result.hasNotes ? '可以在笔记设置中允许 Agent 使用相关笔记，再回来分析。'
      : result.added ? `新增 ${result.added} 条待查看的建议。` : '这次没有发现新的候选事项。');
  }

  async function resolve(item: TaskSuggestion, accept: boolean) {
    await (accept ? acceptTaskSuggestion(item.id) : dismissTaskSuggestion(item.id));
    setItems((current) => current.filter(({ id }) => id !== item.id));
    if (accept) {
      refreshBrief();
      setNotice('已加入待办。');
    }
  }

  return (
    <main className="chief-page">
      <header className="chief-header">
        <div>
          <h1><Sparkles size={22} aria-hidden="true" />幕僚长</h1>
          <p>结合获准使用的笔记、已确认的画像、日程和待办，判断近期值得处理的事情。</p>
        </div>
        <div className="chief-actions">
          <PlanningReview onChanged={refreshBrief} reviewRef={reviewRef} />
          <button type="button" className="ghost" onClick={onOpenBoard}>
            <Columns3 size={15} aria-hidden="true" />任务看板
          </button>
          <button type="button" className="primary" disabled={busy || loading} onClick={() => void run(analyze)}>
            <Sparkles size={15} aria-hidden="true" />分析近况
          </button>
        </div>
      </header>

      <DailyBrief version={briefVersion} />
      <WeeklyGoals version={briefVersion} onChanged={refreshBrief} />
      <section className="chief-plans" aria-labelledby="chief-plans-title">
        <header className="chief-plans-header">
          <div className="chief-plans-caption">
            <h2 id="chief-plans-title">两日总览</h2>
            <ul className="chief-plan-legend" aria-label="时间块类型">
              <li data-kind="calendar">已有日程</li>
              <li data-kind="task">草案</li>
              <li data-kind="buffer">留白</li>
            </ul>
          </div>
          <div className="chief-actions">
            <div className="chief-plan-tabs" role="group" aria-label="查看规划日期">
              {days.map((target) => <button key={target.day} type="button"
                aria-pressed={currentDay === target.day} aria-controls={`plan-${target.day}`}
                onClick={() => setSelectedDay(target.day)}>{target.label}</button>)}
            </div>
            <button type="button" className="ghost chief-review-jump" onClick={() => {
              reviewHeading.current?.focus({ preventScroll: true });
              reviewHeading.current?.scrollIntoView?.({ block: 'start' });
            }}>
              {items.length ? `${items.length} 条待查看` : '可能要解决的事情'}<ChevronDown size={14} aria-hidden="true" />
            </button>
          </div>
        </header>
        <div className="chief-plan-mobile-overviews">
          {days.map((target) => {
            const summary = hourRanges[target.day];
            return <div key={target.day}>
              <strong>{target.label}</strong>
              <span>{summary?.mainTitle || '暂无主任务'}</span>
              {summary && (summary.focusMinutes > 0 || summary.deferredCount > 0) && <small>
                {[summary.focusMinutes ? focusDuration(summary.focusMinutes) : '',
                  summary.deferredCount ? `${summary.deferredCount} 项待安排` : ''].filter(Boolean).join(' · ')}
              </small>}
            </div>;
          })}
        </div>
        <div className="chief-plan-grid" style={{ '--axis-hours': range.end - range.start } as CSSProperties}>
          <div className="chief-plan-axis" aria-hidden="true">
            {hours.map((hour) => <span key={hour} style={{ top: `${(hour - range.start) * 100 / (range.end - range.start)}%` }}>
              {clockLabel(hour * 60)}
            </span>)}
          </div>
          {days.map((target) => <ChiefPlanPane key={target.day} target={target} shown={currentDay === target.day}
            onChanged={refreshBrief} range={range} onRange={reportRange} reloadVersion={planVersions[target.day] ?? 0} onDiscuss={(plan) => {
              setDiscussion(null);
              setPlanDiscussion(plan);
            }} />)}
        </div>
      </section>

      <section className="chief-review" aria-labelledby="chief-review-title">
        <header>
          <h2 id="chief-review-title" tabIndex={-1} ref={reviewHeading}>可能要解决的事情</h2>
          {items.length > 0 && <span>{items.length} 条待查看</span>}
        </header>
        {error && <p className="chief-feedback" role="alert">{error}</p>}
        {(notice || busy) && <p className="chief-feedback" role="status">{busy ? '幕僚长正在处理…' : notice}</p>}
        {!error && !notice && !busy && items.length === 0 && (
          <p className="chief-feedback">{loading ? '正在加载建议…' : '点击「分析近况」，看看最近有哪些值得留意的事。'}</p>
        )}
        {items.length > 0 && <ul className="chief-list">
          {(showAll ? items : items.slice(0, 3)).map((item) => {
            const shortReason = item.reason.length > 64 ? item.reason.slice(0, 64).trimEnd() + '…' : item.reason;
            return <li key={item.id} className="chief-suggestion">
              <details className="chief-suggestion-entry">
                <summary>
                  <span>
                    <strong>{item.title}</strong>
                    <span className="chief-suggestion-preview">{shortReason}</span>
                  </span>
                  <ChevronDown size={16} aria-hidden="true" />
                </summary>
                <div className="chief-suggestion-detail">
                  {shortReason !== item.reason && <p>{item.reason}</p>}
                  <details className="chief-suggestion-evidence">
                    <summary>笔记依据 · {item.noteTitle}</summary>
                    <blockquote>{item.evidence}</blockquote>
                    <button type="button" className="ghost"
                      onClick={() => onOpenNote(item.noteId)}>打开原笔记 <ArrowUpRight size={13} aria-hidden="true" /></button>
                  </details>
                  <div className="chief-actions chief-suggestion-actions">
                    <button type="button" className="ghost" disabled={busy}
                      onClick={() => { setPlanDiscussion(null); setDiscussion({ item }); }}><MessageCircle size={14} aria-hidden="true" />聊聊这件事</button>
                    <button type="button" className="ghost" disabled={busy}
                      onClick={() => void run(() => resolve(item, true))}><Plus size={15} aria-hidden="true" />加入待办</button>
                    <button type="button" className="ghost" disabled={busy} title="忽略建议" aria-label={`忽略「${item.title}」`}
                      onClick={() => void run(() => resolve(item, false))}><X size={16} aria-hidden="true" /></button>
                  </div>
                </div>
              </details>
            </li>;
          })}
        </ul>}
        {items.length > 3 && <button type="button" className="ghost chief-review-more" aria-expanded={showAll}
          onClick={() => setShowAll((current) => !current)}>{showAll ? '收起其余建议' : `展开其余 ${items.length - 3} 条建议`}</button>}
      </section>
      <ChiefChat onReview={(text, done) => reviewRef.current?.preview(text, done)} discussion={discussion} planDiscussion={planDiscussion}
        onClearDiscussion={() => { setDiscussion(null); setPlanDiscussion(null); }}
        onPlanUpdated={(day) => {
          refreshBrief();
          if (!day) {
            setPlanVersions(versions => Object.fromEntries(days.map(({ day }) => [day, (versions[day] ?? 0) + 1])));
            return;
          }
          setSelectedDay(day);
          setPlanVersions((versions) => ({ ...versions, [day]: (versions[day] ?? 0) + 1 }));
        }} />
    </main>
  );
}

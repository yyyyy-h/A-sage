import { OutcomeButtons, saveMarks } from './PlanningReview';
import { useCallback, useEffect, useLayoutEffect, useRef, useState, type CSSProperties, type DragEvent, type FormEvent } from 'react';
import { CalendarDays, ChevronDown, ChevronLeft, ChevronRight, Clock3, Columns3, Copy, Flag, GripVertical, Pencil, Plus, Sparkles, Trash2, X } from 'lucide-react';
import {
  listEvents, listTaskSuggestions, listTasks, moveTask, removeEvent, removeTask, saveEvent, saveTask,
  type EventInput, type ScheduleEvent, type Task,
} from '../api/schedule';
import ChoiceMenu from '../components/ChoiceMenu';
import { useAnchoredPopover } from '../components/useAnchoredPopover';
import './schedule.css';

const columns = [{ id: 'todo', label: '待办' }, { id: 'doing', label: '进行中' }, { id: 'done', label: '已完成' }] as const;
const modes = [{ id: 'day', label: '日' }, { id: 'week', label: '周' }, { id: 'month', label: '月' }, { id: 'list', label: '列表' }] as const;
const estimatePresets = [15, 30, 60, 120];
const weekdays = ['一', '二', '三', '四', '五', '六', '日'];
const taskMime = 'application/x-asage-workspace-task';
type Mode = typeof modes[number]['id'];
type Editor = { id?: string; taskId: string | null; title: string; description: string; day: string; endDay: string;
  allDay: boolean; startTime: string; endTime: string };

const dateKey = (d: Date) => [d.getFullYear(), d.getMonth() + 1, d.getDate()].map((v) => String(v).padStart(2, '0')).join('-');
const asDate = (key: string) => new Date(key + 'T12:00:00');
function shift(day: string, days: number) {
  const d = asDate(day);
  d.setDate(d.getDate() + days);
  return dateKey(d);
}
function monday(day: string) {
  return shift(day, -((asDate(day).getDay() + 6) % 7));
}
function monthStart(day: string, offset = 0) {
  const d = asDate(day);
  return dateKey(new Date(d.getFullYear(), d.getMonth() + offset, 1, 12));
}
function dateLabel(day: string) {
  return new Intl.DateTimeFormat('zh-CN', { month: 'long', day: 'numeric', weekday: 'short' }).format(asDate(day));
}
function estimateLabel(minutes: number) {
  const hours = Math.floor(minutes / 60);
  const remainder = minutes % 60;
  if (hours === 0) return `${minutes} 分钟`;
  return remainder === 0 ? `${hours} 小时` : `${hours} 小时 ${remainder} 分钟`;
}

function dragTask(event: DragEvent, id: string) {
  event.dataTransfer.setData(taskMime, id);
  event.dataTransfer.effectAllowed = 'move';
}
function newEditor(day: string, task?: Task): Editor {
  return { taskId: task?.id ?? null, title: task?.title ?? '', description: '', day, endDay: day,
    allDay: true, startTime: '09:00', endTime: '10:00' };
}
function editEvent(event: ScheduleEvent): Editor {
  const end = event.endsAt.slice(0, 10);
  return { ...event, day: event.startsAt.slice(0, 10), endDay: event.allDay ? shift(end, -1) : end,
    startTime: event.allDay ? '09:00' : event.startsAt.slice(11, 16),
    endTime: event.allDay ? '10:00' : event.endsAt.slice(11, 16) };
}
function eventInput(editor: Editor): EventInput {
  return { title: editor.title.trim(), description: editor.description, taskId: editor.taskId, allDay: editor.allDay,
    startsAt: editor.day + 'T' + (editor.allDay ? '00:00' : editor.startTime),
    endsAt: (editor.allDay ? shift(editor.endDay, 1) : editor.endDay) + 'T' + (editor.allDay ? '00:00' : editor.endTime) };
}

const statusOptions = columns.map(({ id, label }) => ({
  value: id, label, icon: <span className="schedule-dot" data-state={id} aria-hidden="true" />,
}));
const dueFilters = [
  { value: 'all', label: '所有日期' }, { value: 'today', label: '今天截止' },
  { value: 'overdue', label: '已逾期' }, { value: 'none', label: '无截止日期' },
];

type CalendarDetail = { anchor: HTMLButtonElement; day: string } & (
  | { kind: 'due'; task: Task }
  | { kind: 'event'; entry: ScheduleEvent }
);

function eventDateLabel(entry: ScheduleEvent) {
  const { day, endDay, allDay, startTime, endTime } = editEvent(entry);
  if (allDay) return day === endDay ? `${dateLabel(day)} · 全天` : `${dateLabel(day)} — ${dateLabel(endDay)} · 全天`;
  return day === endDay ? `${dateLabel(day)} · ${startTime}–${endTime}`
    : `${dateLabel(day)} ${startTime} — ${dateLabel(endDay)} ${endTime}`;
}

export default function ScheduleView({ view, onNavigate }: {
  view: 'tasks' | 'calendar'; onNavigate: (view: 'tasks' | 'calendar' | 'chief-of-staff') => void;
}) {
  const [tasks, setTasks] = useState<Task[]>([]);
  const [suggestionCount, setSuggestionCount] = useState<number>();
  const [events, setEvents] = useState<ScheduleEvent[]>([]);
  const [version, refresh] = useState(0);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [title, setTitle] = useState('');
  const [editing, setEditing] = useState<Task>();
  const [dateFilter, setDateFilter] = useState('all');
  const [today, setToday] = useState(() => dateKey(new Date()));
  useEffect(() => {
    const refresh = () => setToday(dateKey(new Date()));
    const midnight = new Date();
    midnight.setHours(24, 0, 0, 0);
    const timer = window.setTimeout(refresh, midnight.getTime() - Date.now() + 50);
    window.addEventListener('focus', refresh);
    return () => {
      window.clearTimeout(timer);
      window.removeEventListener('focus', refresh);
    };
  }, [today]);
  const [day, setDay] = useState(today);
  const [openWeek, setOpenWeek] = useState<string>();
  const [mode, setMode] = useState<Mode>('month');
  const [editor, setEditor] = useState<Editor>();
  const [detail, setDetail] = useState<CalendarDetail>();
  const detailPanel = useRef<HTMLElement>(null);
  const dismissDetail = useCallback(() => setDetail(undefined), []);
  useAnchoredPopover(detailPanel, detail?.anchor ?? null, dismissDetail, 'beside');

  useLayoutEffect(() => {
    if (detail) detailPanel.current?.focus({ preventScroll: true });
  }, [detail]);

  function closeDetail() {
    detail?.anchor.focus({ preventScroll: true });
    dismissDetail();
  }
  const [dropTarget, setDropTarget] = useState<string>();
  const dialog = useRef<HTMLDialogElement>(null);
  const firstMonthDay = monthStart(day);
  const from = mode === 'month' ? monday(firstMonthDay) : mode === 'week' ? monday(day) : mode === 'list' ? firstMonthDay : day;
  const to = mode === 'month' ? shift(from, 42) : mode === 'week' ? shift(from, 7) : mode === 'list' ? monthStart(day, 1) : shift(day, 1);

  useEffect(() => {
    let active = true;
    listTasks().then((result) => { if (active) setTasks(result); },
      () => { if (active) setError('无法加载任务，请重试。'); })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [version]);

  useEffect(() => {
    if (view !== 'tasks') return;
    let active = true;
    void listTaskSuggestions().then((items) => {
      if (active) setSuggestionCount(items.length);
    }).catch(() => undefined);
    return () => { active = false; };
  }, [view]);

  useEffect(() => {
    if (view !== 'calendar') return;
    let active = true;
    listEvents(from, to).then((result) => { if (active) setEvents(result); },
      () => { if (active) setError('无法加载日程，请重试。'); });
    return () => { active = false; };
  }, [view, from, to, version]);

  const editorOpen = editor !== undefined;
  useEffect(() => {
    if (editorOpen && !dialog.current?.open) dialog.current?.showModal();
  }, [editorOpen]);

  async function mutate(operation: () => Promise<void>, onSaved?: () => void) {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      await operation();
      onSaved?.();
      refresh((n) => n + 1);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '保存失败，请重试。');
    } finally {
      setBusy(false);
    }
  }

  function openEditor(value: Editor) {
    setError('');
    setDetail(undefined);
    setEditor(value);
  }

  function step(direction: number) {
    setDay(mode === 'month' || mode === 'list' ? monthStart(day, direction)
      : shift(day, mode === 'week' ? direction * 7 : direction));
  }

  function dropOnCalendar(event: DragEvent, target: string) {
    event.preventDefault();
    setDropTarget(undefined);
    const task = tasks.find((item) => item.id === event.dataTransfer.getData(taskMime));
    if (task && task.status !== 'done' && !task.scheduled && !busy) openEditor(newEditor(target, task));
  }

  function dropArea(target: string) {
    return {
      'data-drop-active': dropTarget === target || undefined,
      onDragOver: (event: DragEvent<HTMLElement>) => {
        if (!event.dataTransfer.types.includes(taskMime)) return;
        event.preventDefault();
        event.dataTransfer.dropEffect = 'move';
        setDropTarget(target);
      },
      onDragLeave: (event: DragEvent<HTMLElement>) => {
        if (event.relatedTarget instanceof Node && event.currentTarget.contains(event.relatedTarget)) return;
        setDropTarget((current) => current === target ? undefined : current);
      },
    };
  }

  function submitEvent(event: FormEvent) {
    event.preventDefault();
    if (!editor) return;
    const input = eventInput(editor);
    if (input.endsAt <= input.startsAt) {
      setError('结束时间必须晚于开始时间。');
      return;
    }
    void mutate(() => saveEvent(input, editor.id), () => setEditor(undefined));
  }

  const pending = tasks.filter((task) => !task.scheduled && task.status !== 'done');
  const days: string[] = [];
  for (let key = from; key < to; key = shift(key, 1)) days.push(key);

  const defaultDay = day < today ? today : day;
  function pastStyle(key: string): CSSProperties {
    // ISO date-only strings use UTC, so daylight saving never changes the day count.
    const daysAgo = (Date.parse(today) - Date.parse(key)) / 86400000;
    return { '--depth': Math.min(1, 0.2 + daysAgo / 30) } as CSSProperties;
  }

  function renderDay(key: string, history = false) {
    if (key < today && !history) {
      if (mode === 'list') return null;
      return <section key={key} className="schedule-day schedule-past" style={pastStyle(key)}>
        <time dateTime={key} aria-label={dateLabel(key)}>{mode === 'day' ? dateLabel(key) : asDate(key).getDate()}</time>
      </section>;
    }
    const entries = events.filter((event) => event.startsAt.slice(0, 10) <= key && event.endsAt.slice(0, 16) > key + 'T00:00');
    const weekday = asDate(key).getDay();
    const dues = tasks.filter((task) => task.dueOn === key && task.status !== 'done');
    if (mode === 'list' && entries.length + dues.length === 0) return null;
    return (
      <section key={key} className={`schedule-day ${history ? "schedule-history-day" : ""} ${key.slice(0, 7) !== day.slice(0, 7) && mode === 'month' ? 'outside-month' : ''}`}
        data-weekend={weekday === 0 || weekday === 6 || undefined} data-today={key === today || undefined}
        {...(!history && dropArea(key))} onDrop={history ? undefined : (event) => dropOnCalendar(event, key)}>
        {!history && <button type="button" className="schedule-day-open" aria-label={`在 ${key} 新建日程`}
          onClick={() => openEditor(newEditor(key))}>
          <span className={key === today ? 'schedule-today' : ''}>{mode === 'day' || mode === 'list' ? dateLabel(key) : asDate(key).getDate()}</span>
          <Plus size={13} aria-hidden="true" />
        </button>}
        {dues.map((task) => <button key={task.id} className="schedule-entry schedule-due" type="button"
          title={`${task.title} · 截止日`} aria-haspopup="dialog"
          aria-expanded={detail?.kind === 'due' && detail.task.id === task.id}
          onClick={(event) => setDetail({ kind: 'due', task, day: key, anchor: event.currentTarget })}>
          <span>{task.title} · 截止</span>
        </button>)}
        {entries.map((entry) => <button key={entry.id} className="schedule-entry" type="button" title={entry.title}
          data-kind={entry.allDay ? 'all-day' : 'timed'} aria-haspopup="dialog"
          aria-expanded={detail?.kind === 'event' && detail.entry.id === entry.id && detail.day === key}
          onClick={(event) => setDetail({ kind: 'event', entry, day: key, anchor: event.currentTarget })}>
          {!entry.allDay && entry.startsAt.startsWith(key) && <time>{entry.startsAt.slice(11, 16)}</time>}<span>{entry.title}</span>
        </button>)}
      </section>
    );
  }

  function renderWeek(week: string[]) {
    const start = week[0];
    if (week[6] >= today) return week.map((key) => renderDay(key));
    const expanded = openWeek === start;
    const label = dateLabel(start) + '至' + dateLabel(week[6]);
    return <section key={start} className="schedule-history">
      <button type="button" className="schedule-week-toggle" aria-expanded={expanded}
        aria-label={`${expanded ? '收起' : '展开'} ${label} 的日程`} title={expanded ? '收起本周' : '查看这一周的日程'}
        onClick={() => setOpenWeek(expanded ? undefined : start)}>
        {week.map((key) => <time key={key} dateTime={key} style={pastStyle(key)}>{asDate(key).getDate()}</time>)}
        <ChevronDown size={14} aria-hidden="true" />
      </button>
      <div className="schedule-history-body" inert={!expanded} aria-hidden={!expanded}>
        <div>{week.map((key) => renderDay(key, true))}</div>
      </div>
    </section>;
  }

  const renderedDays = mode === 'month'
    ? days.flatMap((_, i) => i % 7 === 0 ? renderWeek(days.slice(i, i + 7)) : [])
    : days.map((key) => renderDay(key));
  return (
    <main className="schedule-page" onDragEnd={() => setDropTarget(undefined)}>
      <header className="schedule-header">
        <h1>{view === 'tasks' ? <><Columns3 size={21} />任务看板</> : <><CalendarDays size={21} />日历</>}</h1>
        <div className="schedule-header-actions">
          {view === 'tasks' && <button type="button" className="ghost schedule-action schedule-chief-link"
            onClick={() => onNavigate('chief-of-staff')}>
            <Sparkles size={16} aria-hidden="true" />幕僚长
            {suggestionCount !== undefined && <span>{suggestionCount} 条待查看</span>}
          </button>}
          <button type="button" className="ghost schedule-action" onClick={() => onNavigate(view === 'tasks' ? 'calendar' : 'tasks')}>
            {view === 'tasks' ? <><CalendarDays size={16} />打开日历</> : <><Columns3 size={16} />任务看板</>}
          </button>
        </div>
      </header>
      {error && !editor && !detail && <p className="schedule-feedback" role="alert">{error} <button type="button" className="ghost"
        onClick={() => { setError(''); refresh((n) => n + 1); }}>刷新</button></p>}
      {view === 'tasks' ? (
        <div className="schedule-board">
          <form className="schedule-task-add" onSubmit={(event) => {
            event.preventDefault();
            if (title.trim()) void mutate(() => saveTask({ title: title.trim() }), () => setTitle(''));
          }}>
            <input aria-label="任务名称" placeholder="添加任务…" maxLength={200} value={title}
              onChange={(event) => setTitle(event.target.value)} required />
            <button className="primary schedule-action" disabled={busy || !title.trim()}><Plus size={16} />添加</button>
          </form>
          <div className="schedule-board-tools">
            <ChoiceMenu label="按截止日期筛选" value={dateFilter} options={dueFilters} onChange={setDateFilter} />
          </div>
          <div className="schedule-columns">
            {columns.map(({ id, label }) => {
              const shown = tasks.filter((task) => task.status === id && (dateFilter === 'all'
                || dateFilter === 'today' && task.dueOn === today || dateFilter === 'none' && !task.dueOn
                || dateFilter === 'overdue' && task.dueOn !== null && task.dueOn < today && task.status !== 'done'));
              return <section key={id} className="schedule-column" data-status={id} {...dropArea(id)}
                onDrop={(event) => {
                  event.preventDefault();
                  setDropTarget(undefined);
                  const task = tasks.find((item) => item.id === event.dataTransfer.getData(taskMime));
                  if (task && task.status !== id) void mutate(() => moveTask(task.id, id));
                }}>
                <h2><span className="schedule-dot" />{label}<span className="schedule-column-count">{shown.length}</span></h2>
                {!shown.length && <p className="schedule-empty">{loading ? '加载中…' : '可将任务拖到这里'}</p>}
                {shown.map((task) => editing?.id === task.id ? (
                  <form key={task.id} className="schedule-card schedule-fields" onSubmit={(event) => {
                    event.preventDefault();
                    if (editing.title.trim()) void mutate(() => saveTask({
                      title: editing.title.trim(), description: editing.description, dueOn: editing.dueOn,
                      estimatedMinutes: editing.estimatedMinutes,
                    }, task.id),
                      () => setEditing(undefined));
                  }}>
                    <label>任务名称<input required maxLength={200} value={editing.title}
                      onChange={(event) => setEditing({ ...editing, title: event.target.value })} /></label>
                    <label>备注<textarea value={editing.description} maxLength={2000}
                      onChange={(event) => setEditing({ ...editing, description: event.target.value })} /></label>
                    <div className="schedule-task-planning">
                      <label>截止日期<input type="date" value={editing.dueOn ?? ''}
                        onChange={(event) => setEditing({ ...editing, dueOn: event.target.value || null })} /></label>
                      <label htmlFor="task-estimate">预计耗时
                        <span className="schedule-estimate-input">
                          <Clock3 size={14} aria-hidden="true" />
                          <input id="task-estimate" aria-describedby="task-estimate-unit" type="number" inputMode="numeric" min={1} max={2147483647} step={1}
                            value={editing.estimatedMinutes ?? ''} placeholder="选填"
                            onChange={(event) => setEditing({ ...editing,
                              estimatedMinutes: Number.isNaN(event.currentTarget.valueAsNumber) ? null : event.currentTarget.valueAsNumber })} />
                          <span id="task-estimate-unit" aria-hidden="true">分钟</span>
                        </span>
                      </label>
                    </div>
                    <div className="schedule-estimate-presets" role="group" aria-label="常用耗时">
                      {estimatePresets.map((minutes) => <button key={minutes} type="button"
                        aria-pressed={editing.estimatedMinutes === minutes}
                        onClick={() => setEditing({ ...editing, estimatedMinutes: minutes })}>{estimateLabel(minutes)}</button>)}
                    </div>
                    <div className="schedule-form-actions">
                      <button type="button" className="ghost" disabled={busy} onClick={() => {
                        if (window.confirm('删除这个任务？已有日程会保留。')) void mutate(() => removeTask(task.id), () => setEditing(undefined));
                      }}>删除</button>
                      <button type="button" className="ghost" onClick={() => setEditing(undefined)} disabled={busy}>取消</button>
                      <button className="primary" disabled={busy || !editing.title.trim()}>保存</button>
                    </div>
                  </form>
                ) : (
                  <article className="schedule-card" key={task.id} draggable={!busy} onDragStart={(event) => dragTask(event, task.id)}>
                    <button type="button" className="schedule-card-title" onClick={() => setEditing(task)}>
                      <GripVertical size={15} aria-hidden="true" />{task.title}
                    </button>
                    {task.description && <p>{task.description}</p>}
                    <div className="schedule-card-meta">
                      <div className="schedule-task-details">
                        {task.dueOn ? <span className="schedule-task-deadline"
                          data-urgency={task.status === 'done' ? undefined : task.dueOn < today ? 'overdue' : task.dueOn === today ? 'today' : undefined}>
                          <Flag size={13} aria-hidden="true" />
                          {task.status !== 'done' && task.dueOn < today ? '逾期 ' :
                            task.status !== 'done' && task.dueOn === today ? '今天截止 ' : '截止 '}
                          <time dateTime={task.dueOn}>{task.dueOn}</time>
                        </span> : task.scheduled && <span>已排期</span>}
                        {task.estimatedMinutes != null && <span className="schedule-task-estimate">
                          <Clock3 size={13} aria-hidden="true" />约 {estimateLabel(task.estimatedMinutes)}
                        </span>}
                      </div>
                      <ChoiceMenu label={`更改「${task.title}」状态，当前${columns.find(({ id }) => id === task.status)?.label}`}
                        compact value={task.status} options={statusOptions} disabled={busy}
                        onChange={(status) => void mutate(() => moveTask(task.id, status))} />
                    </div>
                  </article>
                ))}
              </section>;
            })}
          </div>
        </div>
      ) : (
        <div className="schedule-calendar">
          <aside className="schedule-calendar-side">
            <label className="schedule-jump">跳转到日期<input type="date" value={day}
              onChange={(event) => { if (event.target.value) setDay(event.target.value); }} /></label>
            <h2>未排期任务 <span>{pending.length}</span></h2>
            <p>拖到日期上排期，或点击任务选择时间。</p>
            {pending.length === 0 && <p className="schedule-empty">暂无未排期任务</p>}
            {pending.map((task) => <button key={task.id} type="button" className="schedule-unscheduled" draggable
              onDragStart={(event) => dragTask(event, task.id)} onClick={() => openEditor(newEditor(defaultDay, task))}>
              <GripVertical size={15} aria-hidden="true" />{task.title}
            </button>)}
          </aside>
          <div className="schedule-calendar-main">
            <div className="schedule-calendar-bar">
              <div className="schedule-calendar-nav">
                <button type="button" className="ghost" onClick={() => setDay(today)}>今天</button>
                <button type="button" className="ghost" aria-label="上一个时段" onClick={() => step(-1)}><ChevronLeft size={16} /></button>
                <button type="button" className="ghost" aria-label="下一个时段" onClick={() => step(1)}><ChevronRight size={16} /></button>
              </div>
              <h2>{mode === 'day' ? dateLabel(day) : mode === 'week' ? `${dateLabel(from)} — ${dateLabel(shift(to, -1))}`
                : `${asDate(day).getFullYear()} 年 ${asDate(day).getMonth() + 1} 月`}</h2>
              <div className="schedule-modes" aria-label="日历视图">
                {modes.map((option) => <button type="button" key={option.id} aria-pressed={mode === option.id}
                  onClick={() => setMode(option.id)}>{option.label}</button>)}
              </div>
              <button type="button" className="primary schedule-action" onClick={() => openEditor(newEditor(defaultDay))}><Plus size={16} />新建日程</button>
            </div>
            <div className="schedule-grid-scroll">
              <div key={`${mode}:${from}`} className={`schedule-grid schedule-view-${mode}`}>
                {(mode === 'month' || mode === 'week') && weekdays.map((name) => <div key={name} className="schedule-weekday">周{name}</div>)}
                {renderedDays}
                {mode === 'list' && !renderedDays.some(Boolean) && <p className="schedule-empty">本月暂无可显示的日程</p>}
              </div>
            </div>
          </div>
        </div>
      )}
      {detail && <section className="schedule-detail anchored-popover" ref={detailPanel} popover={typeof HTMLElement.prototype.showPopover === 'function' ? 'manual' : undefined}
        role="dialog" tabIndex={-1} aria-labelledby="schedule-detail-title" data-kind={detail.kind === 'due'
          ? 'due' : detail.entry.allDay ? 'all-day' : 'timed'}
        onBlur={(event) => { if (!event.currentTarget.contains(event.relatedTarget)) dismissDetail(); }}
        onKeyDown={(event) => {
          if (event.key === 'Escape') {
            event.stopPropagation();
            closeDetail();
          }
        }}>
        <div className="schedule-detail-actions">
          {detail.kind === 'event' && <>
            <button type="button" className="ghost" aria-label="编辑日程" title="编辑日程" disabled={busy}
              onClick={() => openEditor(editEvent(detail.entry))}><Pencil size={16} /></button>
            <button type="button" className="ghost" aria-label="复制日程" title="复制日程" disabled={busy}
              onClick={() => openEditor({ ...editEvent(detail.entry), id: undefined, taskId: null })}><Copy size={16} /></button>
            <button type="button" className="ghost" aria-label="删除日程" title="删除日程" disabled={busy}
              onClick={() => {
                if (window.confirm('删除这个日程？')) void mutate(() => removeEvent(detail.entry.id), closeDetail);
              }}><Trash2 size={16} /></button>
          </>}
          <button type="button" className="ghost" aria-label="关闭详情" title="关闭详情"
            onClick={closeDetail}><X size={17} /></button>
        </div>
        <h2 id="schedule-detail-title"><span aria-hidden="true" />
          {detail.kind === 'due' ? detail.task.title : detail.entry.title}</h2>
        {detail.kind === 'due' ? <>
          <p className="schedule-detail-meta"><Flag size={15} aria-hidden="true" />
            截止 {detail.task.dueOn && dateLabel(detail.task.dueOn)} <span>·</span> {columns.find(({ id }) => id === detail.task.status)?.label}</p>
          {detail.task.estimatedMinutes != null && <p className="schedule-detail-meta">
            <Clock3 size={15} aria-hidden="true" />预计 {estimateLabel(detail.task.estimatedMinutes)}
          </p>}
          {detail.task.description && <p className="schedule-detail-description">{detail.task.description}</p>}
          {!detail.task.scheduled && detail.task.dueOn && <button type="button" className="ghost schedule-action" disabled={busy}
            onClick={() => openEditor(newEditor(detail.day, detail.task))}><Plus size={15} />安排日程</button>}
        </> : <>
          <p className="schedule-detail-meta"><CalendarDays size={15} aria-hidden="true" />{eventDateLabel(detail.entry)}</p>
          {detail.entry.feedbackVersion && <OutcomeButtons entry={detail.entry} disabled={busy}
            onChange={entry => void mutate(() => saveMarks([entry]), closeDetail)} />}
          {detail.entry.description && <p className="schedule-detail-description">{detail.entry.description}</p>}
          {detail.entry.taskId && <p className="schedule-detail-meta">关联任务 · {tasks.find(({ id }) => id === detail.entry.taskId)?.title ?? detail.entry.title}</p>}
        </>}
        {error && <p className="schedule-feedback" role="alert">{error}</p>}
      </section>}
      {editor && <dialog ref={dialog} className="schedule-dialog" aria-labelledby="schedule-editor-title"
        onCancel={(event) => { event.preventDefault(); if (!busy) setEditor(undefined); }}>
        <form className="schedule-fields" onSubmit={submitEvent}>
          <header><h2 id="schedule-editor-title">{editor.id ? '编辑日程' : '新建日程'}</h2>
            <button type="button" className="ghost" aria-label="关闭" disabled={busy} onClick={() => setEditor(undefined)}><X size={17} /></button></header>
          {error && <p className="schedule-feedback" role="alert">{error}</p>}
          <label>日程标题<input autoFocus required maxLength={200} value={editor.title}
            onChange={(event) => setEditor({ ...editor, title: event.target.value })} /></label>
          {editor.taskId && <p className="schedule-linked">关联任务 · {tasks.find((task) => task.id === editor.taskId)?.title ?? editor.title}</p>}
          <label className="schedule-checkbox"><input type="checkbox" checked={editor.allDay}
            onChange={(event) => setEditor({ ...editor, allDay: event.target.checked })} />全天</label>
          <div className="schedule-datefields">
            <label>开始日期<input type="date" required value={editor.day}
              onChange={(event) => setEditor({ ...editor, day: event.target.value,
                endDay: event.target.value > editor.endDay ? event.target.value : editor.endDay })} /></label>
            <label>结束日期<input type="date" min={editor.day} required value={editor.endDay}
              onChange={(event) => setEditor({ ...editor, endDay: event.target.value })} /></label>
            {!editor.allDay && <>
              <label>开始时间<input type="time" required value={editor.startTime}
                onChange={(event) => setEditor({ ...editor, startTime: event.target.value })} /></label>
              <label>结束时间<input type="time" required value={editor.endTime}
                onChange={(event) => setEditor({ ...editor, endTime: event.target.value })} /></label>
            </>}
          </div>
          <label>说明<textarea maxLength={2000} value={editor.description}
            onChange={(event) => setEditor({ ...editor, description: event.target.value })} /></label>
          <div className="schedule-form-actions">
            {editor.id && <button type="button" className="ghost" disabled={busy} onClick={() => {
              if (editor.id && window.confirm('删除这个日程？')) void mutate(() => removeEvent(editor.id!), () => setEditor(undefined));
            }}>删除</button>}
            <button type="button" className="ghost" disabled={busy} onClick={() => setEditor(undefined)}>取消</button>
            <button className="primary" disabled={busy || !editor.title.trim()}>保存</button>
          </div>
        </form>
      </dialog>}
    </main>
  );
}

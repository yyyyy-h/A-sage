import { OutcomeButtons, saveMarks } from './PlanningReview';
import { useEffect, useRef, useState, type CSSProperties } from 'react';
import { CalendarCheck, MessageCircle, Sparkles, X } from 'lucide-react';
import {
  applyDayPlan, generateDayPlan, getDayPlan, saveDayPlan, type DayPlan, type PlanBlock, type PlanContents,
} from '../api/chief-plans';
import { cardEnd, clockLabel, clockMinute, focusDuration, groupTimelineRows, layoutDay, minuteAt, type DaySummary, type HourRange, type AxisItem } from './chief-plan-axis';

export type PlanDay = { day: string; label: string };

const calendarTones = ['mint', 'sky', 'peach', 'lilac', 'rose'] as const;

function calendarTone(title: string) {
  let hash = 0;
  for (const character of title.trim().toLowerCase()) {
    hash = Math.imul(hash, 31) + character.codePointAt(0)! | 0;
  }
  return calendarTones[(hash >>> 0) % calendarTones.length];
}

function changes(before: PlanContents, after: PlanContents) {
  const range = (block: PlanBlock) => `${block.start}–${block.end}`;
  const same = (a: PlanBlock, b: PlanBlock) => (a.taskId && b.taskId) ? a.taskId === b.taskId : a.title === b.title;
  const old = [...before.blocks];
  const updated = after.blocks.flatMap((block) => {
    const i = old.findIndex((previous) => same(previous, block));
    if (i === -1) return [`新增 ${range(block)} ${block.title}`];
    const [previous] = old.splice(i, 1);
    return range(previous) === range(block) && previous.title === block.title ? []
      : [`${previous.title} 由 ${range(previous)} 改为 ${range(block)}`];
  });
  return [
    ...updated,
    ...old.map((block) => `移除 ${range(block)} ${block.title}`),
    ...after.deferred.filter((item) => !before.deferred.some((previous) => previous.title === item.title && previous.reason === item.reason))
      .map((item) => `顺延或等待 · ${item.title}`),
  ];
}

type SelectedItem = { type: 'draft'; index: number } | { type: 'calendar'; id: string } | { type: 'group'; keys: string[] };

export default function ChiefPlanPane({ onChanged, target, shown, range, onRange, reloadVersion, onDiscuss }: {
  onChanged?: () => void; target: PlanDay; shown: boolean; range: HourRange; onRange: (day: string, range: DaySummary) => void;
  reloadVersion: number; onDiscuss: (target: PlanDay) => void;
}) {
  const { day } = target;
  const [view, setView] = useState<DayPlan>();
  const snapshot = useRef<DayPlan | undefined>(undefined);
  const [edits, setEdits] = useState<PlanContents>();
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [difference, setDifference] = useState<string[]>([]);
  const [retry, setRetry] = useState(0);
  const [selected, setSelected] = useState<SelectedItem>();
  const dialogRef = useRef<HTMLDialogElement>(null);
  const opener = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    let active = true;
    void getDayPlan(day).then((next) => {
      if (!active) return;
      const previous = snapshot.current?.draft;
      if (reloadVersion && previous && next.draft && previous.revision !== next.draft.revision) {
        setDifference(changes(previous.contents, next.draft.contents));
        setEdits(undefined);
      }
      snapshot.current = next;
      setView(next);
      setError('');
    }).catch((failure) => {
      if (active) setError(failure instanceof Error ? failure.message : '无法读取规划草案。');
    });
    return () => { active = false; };
  }, [day, reloadVersion, retry]);

  async function run(label: string, operation: () => Promise<DayPlan>, compare = false) {
    if (busy) return;
    setBusy(label);
    setError('');
    try {
      const next = await operation();
      if (compare && view?.draft && next.draft) {
        setDifference(changes(view.draft.contents, next.draft.contents));
      } else setDifference([]);
      setEdits(undefined);
      onChanged?.();
      snapshot.current = next;
      setView(next);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '暂时无法更新规划。');
    } finally {
      setBusy('');
    }
  }

  const draft = view?.draft;
  const contents = edits ?? draft?.contents;
  const scheduled = view?.calendar ?? [];
  const blocks = contents?.blocks ?? [];
  const rows = layoutDay(day, scheduled, draft?.applied ? [] : blocks);
  const firstHour = Math.floor(Math.min(8 * 60, ...rows.map(({ start }) => start)) / 60);
  const lastHour = Math.ceil(Math.max(22 * 60, ...rows.map(cardEnd)) / 60);


  const editor = selected?.type === 'draft' ? blocks[selected.index] : undefined;
  const calendarEvent = selected?.type === 'calendar' ? scheduled.find(({ id }) => id === selected.id) : undefined;
  const groupedItems = selected?.type === 'group' ? rows.filter((row) => selected.keys.includes(row.key)) : [];
  const open = editor !== undefined || calendarEvent !== undefined || groupedItems.length > 0;
  useEffect(() => {
    const dialog = dialogRef.current;
    if (open && dialog && !dialog.open) {
      if (dialog.showModal) dialog.showModal();
      else dialog.open = true;
    }
  }, [open]);

  function selectItem(item: AxisItem) {
    setSelected(item.type === 'draft' ? { type: 'draft', index: item.index } : { type: 'calendar', id: item.event.id });
  }

  function closeDetail() {
    setSelected(undefined);
    requestAnimationFrame(() => opener.current?.focus());
  }

  function patchBlock(index: number, patch: Partial<PlanBlock>) {
    if (contents) setEdits({ ...contents, blocks: contents.blocks.map((block, i) => i === index ? { ...block, ...patch } : block) });
  }

  function remove(index: number) {
    if (contents) setEdits({ ...contents, blocks: contents.blocks.filter((_, i) => i !== index) });
  }

  const overlap = (block: PlanBlock, index: number) =>
    blocks.some((other, i) => i !== index && other.start < block.end && other.end > block.start);
  const overwritten = scheduled.filter((event) => !event.allDay && !event.replaceable &&
    blocks.some((block) => minuteAt(event.startsAt, day) < clockMinute(block.end)
      && minuteAt(event.endsAt, day) > clockMinute(block.start)));
  const invalid = blocks.some((block) => !block.start || !block.end || block.end <= block.start);
  const now = new Date();
  const minute = [now.getHours(), now.getMinutes()].map((part) => String(part).padStart(2, '0')).join(':');
  const past = (block: PlanBlock) => target.label === '今日' && block.start <= minute;
  const conflict = blocks.some((block, index) => past(block) || overlap(block, index));
  const mainTitle = blocks.find((block) => block.kind === 'task')?.title ?? '';
  const focusMinutes = blocks.reduce((sum, block) => block.kind === 'task'
    ? sum + Math.max(0, clockMinute(block.end) - clockMinute(block.start)) : sum, 0);
  const deferredCount = contents?.deferred.length ?? 0;
  useEffect(() => {
    onRange(day, { start: firstHour, end: lastHour, mainTitle, focusMinutes, deferredCount });
  }, [day, firstHour, lastHour, mainTitle, focusMinutes, deferredCount, onRange]);

  const allDay = scheduled.filter((event) => event.allDay);
  const span = (range.end - range.start) * 60;
  const date = new Intl.DateTimeFormat('zh-CN', { month: 'long', day: 'numeric' }).format(new Date(day + 'T12:00'));
  const status = draft?.applied ? '已写入日历' : draft ? '草案' : view ? '还没有草案' : '正在读取日程…';
  return (
    <section className="chief-plan-day" id={`plan-${day}`} data-current={shown} aria-labelledby={`plan-day-title-${day}`}>
      <header className="chief-plan-day-header">
        <div className="chief-plan-day-heading">
          <h3 id={`plan-day-title-${day}`}>{target.label} <time dateTime={day}>{date}</time></h3>
          <span className="chief-plan-status">{status}</span>
        </div>
        <p className="chief-plan-overview">
          {mainTitle && <strong title={mainTitle}>{mainTitle}</strong>}
          {focusMinutes > 0 && <span>计划投入 {focusDuration(focusMinutes)}</span>}
          {deferredCount > 0 && <span>{deferredCount} 项待安排</span>}
          {!mainTitle && !deferredCount && <span>{scheduled.length} 项已有日程</span>}
        </p>
        <div className="chief-plan-actions">
          <button type="button" className="ghost" disabled={!view || !!edits || !!busy}
            onClick={() => void run('正在生成…', () => generateDayPlan(day), true)}>
            <Sparkles size={14} aria-hidden="true" />{draft ? '重新生成' : '生成草案'}
          </button>
          <button type="button" className="ghost" disabled={!view || !!edits || !!busy} onClick={() => onDiscuss(target)}>
            <MessageCircle size={14} aria-hidden="true" />讨论这天的安排
          </button>
        </div>
        {busy && <p className="chief-feedback" role="status">{busy}</p>}
        {error && <div className="chief-plan-error" role="alert">
          {error} <button type="button" className="ghost" onClick={() => setRetry((count) => count + 1)}>重新载入</button>
        </div>}
        {!!allDay.length && <div className="chief-plan-all-day">
          <span>全天</span>
          {allDay.map((event) => <button key={event.id} type="button" className="ghost" data-tone={calendarTone(event.title)}
            onClick={(click) => { opener.current = click.currentTarget; setSelected({ type: 'calendar', id: event.id }); }}>
            {event.title}
          </button>)}
        </div>}
      </header>

      <div className="chief-plan-track" aria-label={target.label + '时间线'}>
        {groupTimelineRows(rows).map((group) => {
          const [item] = group;
          if (group.length > 1) {
            const last = group[group.length - 1];
            const top = (item.start - range.start * 60) * 100 / span;
            const height = (cardEnd(last) - item.start) * 100 / span;
            const rangeLabel = `${clockLabel(item.start)}–${clockLabel(last.end)}`;
            const style = { '--block-top': `${top}%`, '--block-height': `${height}%`,
              '--block-start': '0%', '--block-width': '100%' } as CSSProperties;
            return <button type="button" className="chief-plan-tile" key={item.key} style={style} data-kind="group"
              aria-label={`${rangeLabel} ${group.length} 项紧邻安排`}
              onClick={(event) => {
                opener.current = event.currentTarget;
                setSelected({ type: 'group', keys: group.map(({ key }) => key) });
              }}>
              <span>{group.length} 项紧邻安排</span><time>{rangeLabel}</time>
            </button>;
          }
          const isDraft = item.type === 'draft';
          const invalidTime = isDraft && (past(item.block) || overlap(item.block, item.index) || item.end <= item.start);
          const kind = isDraft ? item.block.kind : 'calendar';
          const top = (item.start - range.start * 60) * 100 / span;
          const height = (cardEnd(item) - item.start) * 100 / span;
          const style = { '--block-top': `${top}%`, '--block-height': `${height}%`,
            '--block-start': `${item.lane * 100 / item.lanes}%`, '--block-width': `${100 / item.lanes}%` } as CSSProperties;
          const time = `${clockLabel(item.start)}–${clockLabel(item.end)}`;
          return <button type="button" key={item.key} className="chief-plan-tile" style={style} data-kind={kind}
            data-tone={isDraft ? undefined : calendarTone(item.title)}
            data-compact={cardEnd(item) - item.start <= 32 || undefined}
            data-conflict={invalidTime || undefined} aria-label={`${time} ${item.title}`} title={`${time} ${item.title}`}
            onClick={(event) => {
              opener.current = event.currentTarget;
              selectItem(item);
            }}>
            <span>{item.title}</span><time>{time}</time>
          </button>;
        })}
      </div>

      <div className="chief-plan-followup">
        {contents?.blocks.some(block => block.reason) && <details className="chief-plan-deferred">
          <summary>为什么这样安排</summary>
          <ul>{contents.blocks.map((block, index) => block.reason && <li key={index}>
            <strong>{block.start} · {block.title}</strong> <span>{block.reason}</span>
          </li>)}</ul>
        </details>}
        {!!contents?.deferred.length && <details className="chief-plan-deferred">
          <summary>顺延 / 等待 · {contents.deferred.length} 项</summary>
          <ul>{contents.deferred.map((item, index) => <li key={index}><strong>{item.title}</strong> <span>{item.reason}</span></li>)}</ul>
        </details>}
        {difference.length > 0 && <details className="chief-plan-diff" open>
          <summary>本次调整 · {difference.length} 项变化</summary>
          <ul>{difference.map((line, index) => <li key={index}>{line}</li>)}</ul>
        </details>}
      </div>
      {draft && !draft.applied && <footer className="chief-plan-actions chief-plan-footer">
        {edits && <>
          <button type="button" className="ghost" disabled={!!busy} onClick={() => setEdits(undefined)}>取消改动</button>
          <button type="button" className="ghost" disabled={invalid || !!busy}
            onClick={() => void run('正在保存…', () => saveDayPlan(day, draft.revision, edits), true)}>保存改动</button>
        </>}
        {conflict && <span className="chief-plan-warning">有安排已过时或草案内的时间重叠。</span>}
        {!conflict && overwritten.length > 0 && <span className="chief-plan-warning">
          确认后将覆盖「{overwritten[0].title}」{overwritten.length > 1 ? `等 ${overwritten.length} 项日程` : ''}
        </span>}
        <button type="button" className="primary" disabled={!!edits || !!busy || conflict || !blocks.some((slot) => slot.kind === 'task')}
          onClick={() => void run('正在写入日历…', () => applyDayPlan(day, draft.revision))}>
          <CalendarCheck size={15} aria-hidden="true" />确认并写入日历
        </button>
      </footer>}

      {open && <dialog ref={dialogRef} className="chief-plan-detail" aria-labelledby={`plan-detail-${day}`}
        onCancel={(event) => { event.preventDefault(); closeDetail(); }}>
        <header>
          <h3 id={`plan-detail-${day}`}>{editor?.title ?? calendarEvent?.title ?? '紧邻安排'}</h3>
          <button type="button" className="ghost" aria-label="关闭日程详情" onClick={closeDetail}><X size={16} /></button>
        </header>
        {!!groupedItems.length && <ul className="chief-plan-group-items">
          {groupedItems.map((item) => <li key={item.key}>
            <button type="button" className="ghost" onClick={() => selectItem(item)}>
              <time>{clockLabel(item.start)}–{clockLabel(item.end)}</time> {item.title}
            </button>
          </li>)}
        </ul>}
        {calendarEvent?.feedbackVersion && <OutcomeButtons entry={{ ...calendarEvent, description: '', taskId: null }}
          disabled={!!busy || !!edits} onChange={entry => {
            setSelected(undefined);
            void run('保存执行反馈…', async () => {
              await saveMarks([entry]);
              return getDayPlan(day);
            });
          }} />}
        {calendarEvent && <p>{calendarEvent.allDay ? '全天' :
          `${clockLabel(minuteAt(calendarEvent.startsAt, day))}–${clockLabel(minuteAt(calendarEvent.endsAt, day))}`} · 日历安排</p>}
        {editor && selected?.type === 'draft' && <>
          {editor.reason && <p>{editor.reason}</p>}
          <div className="chief-plan-detail-fields">
            <label>开始时间<input type="time" aria-label={`${editor.title}开始时间`} value={editor.start} disabled={!!busy}
              onChange={(event) => patchBlock(selected.index, { start: event.target.value })} /></label>
            <label>结束时间<input type="time" aria-label={`${editor.title}结束时间`} value={editor.end} disabled={!!busy}
              onChange={(event) => patchBlock(selected.index, { end: event.target.value })} /></label>
          </div>
          {past(editor) && <p className="chief-plan-warning">开始时间已过。</p>}
          {overlap(editor, selected.index) && <p className="chief-plan-warning">与其他安排的时间重叠。</p>}
          {editor.end <= editor.start && <p className="chief-plan-warning">结束时间需要晚于开始时间。</p>}
          <footer className="chief-plan-actions chief-plan-footer">
            <button type="button" className="ghost" disabled={!!busy}
              onClick={() => { remove(selected.index); closeDetail(); }}>移除此安排</button>
            <button type="button" className="primary" onClick={closeDetail}>完成</button>
          </footer>
        </>}
      </dialog>}
    </section>
  );
}

import type { DayPlan, PlanBlock } from '../api/chief-plans';

export type HourRange = { start: number; end: number };
export type DaySummary = { start: number; end: number; mainTitle: string; focusMinutes: number; deferredCount: number };

export function focusDuration(minutes: number) {
  const hours = Math.floor(minutes / 60);
  const rest = minutes % 60;
  return hours ? `${hours} 小时${rest ? ` ${rest} 分钟` : ''}` : `${rest} 分钟`;
}
export type AxisItem = { start: number; end: number; lane: number; lanes: number; visibleEnd?: number; key: string; title: string } & (
  { type: 'calendar'; event: DayPlan['calendar'][number] } | { type: 'draft'; block: PlanBlock; index: number }
);

export function minuteAt(dateTime: string, day: string) {
  if (dateTime.slice(0, 10) < day) return 0;
  if (dateTime.slice(0, 10) > day) return 1440;
  return clockMinute(dateTime.slice(11, 16));
}

export function clockMinute(time: string) {
  const [hour, minute] = time.split(':').map(Number);
  return Number.isFinite(hour) && Number.isFinite(minute) ? hour * 60 + minute : 0;
}

export function clockLabel(minutes: number) {
  return [Math.floor(minutes / 60), minutes % 60].map((value) => String(value).padStart(2, '0')).join(':');
}

export function cardEnd(item: Pick<AxisItem, 'start' | 'end' | 'visibleEnd'>) {
  // At the most compact scale, 45 minutes of space fits a single line of text.
  return item.visibleEnd ?? Math.max(item.start + 45, item.end);
}

export function layoutDay(day: string, scheduled: DayPlan['calendar'], blocks: PlanBlock[]): AxisItem[] {
  const rows: AxisItem[] = [
    ...scheduled.filter((event) => !event.allDay).map((event): AxisItem => ({
      type: 'calendar', event, key: event.id, title: event.title, start: minuteAt(event.startsAt, day),
      end: minuteAt(event.endsAt, day), lane: 0, lanes: 1,
    })),
    ...blocks.flatMap((block, index): AxisItem[] => !block.start || !block.end ? [] : [{
      type: 'draft', block, index, key: `draft-${index}`, title: block.title, start: clockMinute(block.start),
      end: clockMinute(block.end), lane: 0, lanes: 1,
    }]),
  ];
  rows.sort((a, b) => a.start - b.start || a.end - b.end);
  // Reuse lanes whenever intervals end, and give width back to unrelated blocks.
  let group: AxisItem[] = [];
  let laneEnds: number[] = [];
  let end = 0;
  const finish = () => { group.forEach((item) => { item.lanes = laneEnds.length; }); };
  for (const item of rows) {
    const displayEnd = Math.max(item.start, item.end);
    if (item.start >= end) {
      finish();
      group = [];
      laneEnds = [];
      end = 0;
    }
    const free = laneEnds.findIndex((time) => time <= item.start);
    item.lane = free < 0 ? laneEnds.length : free;
    laneEnds[item.lane] = displayEnd;
    end = Math.max(end, displayEnd);
    group.push(item);
  }
  finish();
  for (let index = 0; index < rows.length; index++) {
    const item = rows[index];
    const next = rows.slice(index + 1).find((other) => other.start >= item.end
      && (item.lanes !== other.lanes || item.lane === other.lane));
    item.visibleEnd = Math.min(cardEnd(item), next?.start ?? Number.POSITIVE_INFINITY);
  }
  return rows;
}

export function groupTimelineRows(rows: AxisItem[]): AxisItem[][] {
  const groups: AxisItem[][] = [];
  for (const item of rows) {
    const group = groups.at(-1);
    const previous = group?.at(-1);
    if (group && previous && previous.lanes === 1 && item.lanes === 1
        && item.start >= previous.end && item.start - previous.start < 24) {
      group.push(item);
    } else groups.push([item]);
  }
  return groups;
}

import { api } from './client';

export type PlanBlock = {
  start: string; end: string; title: string; kind: 'task' | 'buffer'; taskId: string | null; reason: string;
};
export type PlanContents = { blocks: PlanBlock[]; deferred: { title: string; reason: string }[] };
export type DayPlan = {
  draft: { revision: string; applied: boolean; contents: PlanContents } | null;
  calendar: { id: string; title: string; startsAt: string; endsAt: string; allDay: boolean; replaceable?: boolean; feedbackVersion?: string; outcome?: import("./schedule").Outcome | null; actualMinutes?: number | null }[];
};

export const localDayKey = (date: Date) =>
  [date.getFullYear(), date.getMonth() + 1, date.getDate()].map((part) => String(part).padStart(2, '0')).join('-');
export const localZone = () => Intl.DateTimeFormat().resolvedOptions().timeZone;

const path = (day: string, action = '') => `/api/workspace/day-plans/${day}${action}?${new URLSearchParams({ zone: localZone() })}`;

export const getDayPlan = (day: string) => api<DayPlan>(path(day));
export const generateDayPlan = (day: string) => api<DayPlan>(path(day, '/generate'), { method: 'POST', body: '{}' });
export const saveDayPlan = (day: string, revision: string, contents: PlanContents) =>
  api<DayPlan>(path(day), { method: 'PUT', body: JSON.stringify({ revision, contents }) });
export const applyDayPlan = (day: string, revision: string) =>
  api<DayPlan>(path(day, '/apply'), { method: 'POST', body: JSON.stringify({ revision }) });

import { api } from './client';

export type TaskStatus = 'todo' | 'doing' | 'done';
export type TaskInput = { title: string; description?: string; dueOn?: string | null; estimatedMinutes?: number | null; status?: TaskStatus };
export type Task = { id: string; title: string; description: string; dueOn: string | null; estimatedMinutes: number | null; status: TaskStatus; scheduled: boolean };
export type EventInput = { title: string; description: string; taskId: string | null; startsAt: string; endsAt: string; allDay: boolean };
export type Outcome = 'done' | 'missed' | 'postponed';
export type ScheduleEvent = EventInput & { id: string; feedbackVersion?: string; outcome?: Outcome | null; actualMinutes?: number | null };

const tasksUrl = '/api/workspace/tasks';
const eventsUrl = '/api/workspace/events';
const write = (url: string, method: string, value?: unknown) =>
  api<void>(url, { method, ...(value === undefined ? {} : { body: JSON.stringify(value) }) });

export const listTasks = () => api<Task[]>(tasksUrl);
export const saveTask = (task: TaskInput, id?: string) => write(id ? `${tasksUrl}/${id}` : tasksUrl, id ? 'PUT' : 'POST', task);
export const moveTask = (id: string, status: TaskStatus) => write(`${tasksUrl}/${id}/status`, 'PATCH', { status });
export const removeTask = (id: string) => write(`${tasksUrl}/${id}`, 'DELETE');
export const listEvents = (from: string, to: string) =>
  api<ScheduleEvent[]>(`${eventsUrl}?${new URLSearchParams({ from, to })}`);
export const saveEvent = (event: EventInput, id?: string) => write(id ? `${eventsUrl}/${id}` : eventsUrl, id ? 'PUT' : 'POST', event);
export const removeEvent = (id: string) => write(`${eventsUrl}/${id}`, 'DELETE');

export type TaskSuggestion = {
  id: string; title: string; reason: string; noteId: string; noteTitle: string; evidence: string;
};

const suggestionsUrl = '/api/workspace/task-suggestions';
export const listTaskSuggestions = () => api<TaskSuggestion[]>(suggestionsUrl);
export const analyzeTaskSuggestions = (today: string) => api<{ added: number; hasNotes: boolean }>(
  `${suggestionsUrl}/analyze?${new URLSearchParams({ today })}`, { method: 'POST' });
export const acceptTaskSuggestion = (id: string) => write(`${suggestionsUrl}/${id}/accept`, 'POST');
export const dismissTaskSuggestion = (id: string) => write(`${suggestionsUrl}/${id}`, 'DELETE');

import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { expect, test, vi } from 'vitest';
import { listEvents, listTasks, moveTask, saveEvent, saveTask } from '../api/schedule';
import ScheduleView from './ScheduleView';
import AppRail, { WorkspaceLinks } from '../components/AppRail';

vi.mock('../api/schedule', () => ({
  listTasks: vi.fn(), listEvents: vi.fn(), saveEvent: vi.fn(), saveTask: vi.fn(),
  listTaskSuggestions: vi.fn(async () => []),
  moveTask: vi.fn(), removeTask: vi.fn(), removeEvent: vi.fn(),
}));

test('task board and calendar are in the tools group in both navigation layouts', () => {
  const navigate = vi.fn();
  const { rerender } = render(<WorkspaceLinks view="chat" onChange={navigate} />);
  const group = screen.getByText('工具').closest('details')!;
  expect(within(group).getByRole('button', { name: '任务看板' })).toBeVisible();
  expect(within(group).getByRole('button', { name: '日历' })).toBeVisible();
  expect(within(group).queryByRole('button', { name: /术语库|复盘/ })).not.toBeInTheDocument();
  rerender(<AppRail view="calendar" onChange={navigate} onAccount={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: '工具' }));
  const menu = screen.getByRole('group', { name: '工具' });
  expect(within(menu).queryByRole('button', { name: /术语库|复盘/ })).not.toBeInTheDocument();
  expect(within(menu).getByRole('button', { name: '日历' })).toHaveAttribute('aria-current', 'page');
  fireEvent.click(within(menu).getByRole('button', { name: '任务看板' }));
  expect(navigate).toHaveBeenCalledWith('tasks');
  expect(screen.queryByRole('group', { name: '工具' })).not.toBeInTheDocument();
});

test('quick add accepts the task title alone', async () => {
  vi.mocked(listTasks).mockResolvedValue([]);
  vi.mocked(saveTask).mockResolvedValue(undefined);
  render(<ScheduleView view="tasks" onNavigate={vi.fn()} />);
  fireEvent.change(screen.getByRole('textbox', { name: '任务名称' }), { target: { value: '复盘' } });
  fireEvent.click(screen.getByRole('button', { name: '添加' }));
  await waitFor(() => expect(saveTask).toHaveBeenCalledWith({ title: '复盘' }));
});

test('task estimates are optional and can be picked quickly when editing', async () => {
  const task = { id: 'est-1', title: '实验报告', description: '', status: 'todo' as const,
    dueOn: null, estimatedMinutes: null, scheduled: false };
  vi.mocked(listTasks).mockResolvedValueOnce([task]).mockResolvedValue([{ ...task, estimatedMinutes: 60 }]);
  vi.mocked(saveTask).mockResolvedValue(undefined);
  render(<ScheduleView view="tasks" onNavigate={vi.fn()} />);
  fireEvent.click(await screen.findByRole('button', { name: '实验报告' }));
  const estimate = screen.getByRole('spinbutton', { name: '预计耗时' });
  expect(estimate).toHaveValue(null);
  fireEvent.click(within(screen.getByRole('group', { name: '常用耗时' })).getByRole('button', { name: '1 小时' }));
  expect(estimate).toHaveValue(60);
  fireEvent.click(screen.getByRole('button', { name: '保存' }));
  await waitFor(() => expect(saveTask).toHaveBeenCalledWith(expect.objectContaining({ estimatedMinutes: 60 }), 'est-1'));
  expect(await screen.findByText('约 1 小时')).toBeVisible();

  fireEvent.click(screen.getByRole('button', { name: '实验报告' }));
  fireEvent.change(screen.getByRole('spinbutton', { name: '预计耗时' }), { target: { value: '' } });
  fireEvent.click(screen.getByRole('button', { name: '保存' }));
  await waitFor(() => expect(saveTask).toHaveBeenLastCalledWith(expect.objectContaining({ estimatedMinutes: null }), 'est-1'));
});

test('the task status menu supports keyboard selection, escape and outside dismissal', async () => {
  const task = { id: 'task-1', title: '复盘', description: '', status: 'todo' as const, dueOn: null, estimatedMinutes: null, scheduled: false };
  vi.mocked(listTasks).mockResolvedValueOnce([task]).mockResolvedValueOnce([{ ...task, status: 'doing' }]);
  vi.mocked(moveTask).mockResolvedValue(undefined);
  render(<ScheduleView view="tasks" onNavigate={vi.fn()} />);
  const trigger = await screen.findByRole('button', { name: /更改「复盘」状态/ });
  trigger.focus();
  fireEvent.click(trigger);
  const menu = screen.getByRole('menu', { name: /更改「复盘」状态/ });
  const current = within(menu).getByRole('menuitemradio', { name: '待办', checked: true });
  expect(current).toHaveFocus();

  fireEvent.keyDown(current, { key: 'Escape' });
  expect(trigger).toHaveFocus();
  expect(menu).not.toBeInTheDocument();

  fireEvent.click(trigger);
  fireEvent.pointerDown(document.body);
  expect(screen.queryByRole('menu')).not.toBeInTheDocument();

  fireEvent.keyDown(trigger, { key: 'ArrowDown' });
  fireEvent.keyDown(screen.getByRole('menuitemradio', { name: '待办' }), { key: 'ArrowDown' });
  const next = screen.getByRole('menuitemradio', { name: '进行中' });
  expect(next).toHaveFocus();
  fireEvent.click(next);
  await screen.findByRole('button', { name: '更改「复盘」状态，当前进行中' });
  expect(moveTask).toHaveBeenCalledWith('task-1', 'doing');
});

test('dropping an unscheduled task opens an editor that saves an attached all-day event', async () => {
  // jsdom does not implement the browser's dialog method.
  HTMLDialogElement.prototype.showModal ??= function () { this.setAttribute('open', ''); };
  vi.mocked(listTasks).mockResolvedValueOnce([{
    id: 'task-1', title: '复盘', description: '', status: 'todo', dueOn: null, estimatedMinutes: null, scheduled: false,
  }]).mockResolvedValue([]);
  vi.mocked(listEvents).mockResolvedValue([]);
  vi.mocked(saveEvent).mockResolvedValue(undefined);
  render(<ScheduleView view="calendar" onNavigate={vi.fn()} />);
  const task = await screen.findByRole('button', { name: '复盘' });
  const cell = screen.getAllByRole('button', { name: /在 .* 新建日程/ })[3];
  const date = cell.getAttribute('aria-label')!.split(' ')[1];
  const data = new Map<string, string>();
  const dataTransfer = { setData: (type: string, value: string) => data.set(type, value),
    getData: (type: string) => data.get(type) ?? '' };
  fireEvent.dragStart(task, { dataTransfer });
  fireEvent.drop(cell, { dataTransfer });
  const dialog = screen.getByRole('dialog', { name: '新建日程' });
  expect(within(dialog).getByLabelText('日程标题')).toHaveValue('复盘');
  expect(within(dialog).getByLabelText('开始日期')).toHaveValue(date);
  fireEvent.click(within(dialog).getByRole('button', { name: '保存' }));
  await waitFor(() => expect(saveEvent).toHaveBeenCalledWith(expect.objectContaining({
    taskId: 'task-1', startsAt: date + 'T00:00', allDay: true,
  }), undefined));
  await waitFor(() => expect(screen.queryByRole('button', { name: '复盘' })).not.toBeInTheDocument());
});

test('calendar opens a deadline in place and offers to schedule its task', async () => {
  HTMLDialogElement.prototype.showModal ??= function () { this.setAttribute('open', ''); };
  const today = new Date();
  const due = [today.getFullYear(), today.getMonth() + 1, today.getDate()].map((part) => String(part).padStart(2, '0')).join('-');
  vi.mocked(listTasks).mockResolvedValue([{
    id: 'due-1', title: '数据库作业', description: '检查查询计划', status: 'doing', dueOn: due, estimatedMinutes: null, scheduled: false,
  }]);
  vi.mocked(listEvents).mockResolvedValue([]);
  const onNavigate = vi.fn();
  render(<ScheduleView view="calendar" onNavigate={onNavigate} />);
  const entry = await screen.findByRole('button', { name: '数据库作业 · 截止' });
  fireEvent.click(entry);
  const detail = screen.getByRole('dialog', { name: '数据库作业' });
  expect(within(detail).getByText('检查查询计划')).toBeInTheDocument();
  expect(within(detail).getByText(/进行中/)).toBeInTheDocument();
  expect(onNavigate).not.toHaveBeenCalled();

  fireEvent.keyDown(detail, { key: 'Escape' });
  expect(entry).toHaveFocus();
  expect(detail).not.toBeInTheDocument();
  fireEvent.click(entry);
  fireEvent.click(screen.getByRole('button', { name: '安排日程' }));
  const editor = screen.getByRole('dialog', { name: '新建日程' });
  expect(within(editor).getByLabelText('日程标题')).toHaveValue('数据库作业');
  expect(within(editor).getByLabelText('开始日期')).toHaveValue(due);
});

test('calendar events open read-only details before editing', async () => {
  HTMLDialogElement.prototype.showModal ??= function () { this.setAttribute('open', ''); };
  vi.mocked(listTasks).mockResolvedValue([]);
  vi.setSystemTime(new Date(2026, 11, 17, 12));
  try {
    const event = { id: 'event-1', title: '实验复盘', description: '整理记录', taskId: null, allDay: false,
      startsAt: '2026-12-17T09:15', endsAt: '2026-12-17T10:30' };
    vi.mocked(listEvents).mockResolvedValue([event, { ...event, id: 'old', title: '昨日安排',
      startsAt: '2026-12-16T09:15', endsAt: '2026-12-16T10:30' },
      { ...event, id: 'prior', title: '上周安排', startsAt: '2026-12-10T09:15', endsAt: '2026-12-10T10:30' }]);
    render(<ScheduleView view="calendar" onNavigate={vi.fn()} />);
    const entry = await screen.findByRole('button', { name: /实验复盘/ });
    const week = screen.getAllByRole('button', { name: /^展开 .*的日程/ })[1];
    expect(screen.queryByRole('button', { name: /上周安排/ })).toBeNull();
    fireEvent.click(week);
    expect(screen.getByRole('button', { name: /上周安排/ })).toBeVisible();
    fireEvent.click(week);
    expect(week).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByText(/昨日安排/)).toBeNull();
    expect(screen.queryByRole('button', { name: '在 2026-12-16 新建日程' })).toBeNull();
    fireEvent.click(entry);
  } finally {
    vi.useRealTimers();
  }
  const detail = screen.getByRole('dialog', { name: '实验复盘' });
  expect(within(detail).getByText(/09:15–10:30/)).toBeInTheDocument();
  expect(within(detail).getByText('整理记录')).toBeInTheDocument();
  fireEvent.click(within(detail).getByRole('button', { name: '编辑日程' }));
  expect(screen.getByRole('dialog', { name: '编辑日程' })).toBeInTheDocument();
});

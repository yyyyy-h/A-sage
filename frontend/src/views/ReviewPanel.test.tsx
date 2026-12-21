import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { expect, test, vi } from 'vitest';
import PlanningReview from './PlanningReview';
import { api } from '../api/client';

vi.mock('../api/client', () => ({ api: vi.fn(async () => ({ energy: '', rules: [], patterns: [], revisions: [] })) }));
vi.mock('../api/schedule', () => ({ listEvents: async () => ['一','二'].map(id => ({
  id, title: '任务' + id, startsAt: '2026-12-17T10:00', endsAt: '2026-12-17T11:00', feedbackVersion: 'v' + id,
})) }));

test('review saves only marked rows with the displayed version and actual duration', async () => {
  render(<PlanningReview />);
  const panel = document.querySelector('dialog')!;
  panel.showModal = () => { panel.open = true; };
  panel.close = () => { panel.open = false; };
  fireEvent.click(screen.getByRole('button', { name: /今日回顾|今晚回顾/ }));
  await screen.findByText('任务一');
  fireEvent.click(screen.getAllByText('已完成')[0]);
  fireEvent.change(screen.getByRole('spinbutton'), { target: { value: '50' } });
  fireEvent.click(screen.getByText(/保存回顾/));
  await waitFor(() => expect(panel.open).toBe(false));
  expect(api).toHaveBeenLastCalledWith('/api/workspace/planning-review', {
    method: 'PUT', body: JSON.stringify({ zone: Intl.DateTimeFormat().resolvedOptions().timeZone, marks: [{ id: '一', version: 'v一', outcome: 'done', actualMinutes: 50 }] }),
  });
});

test('daily suggestions only become preferences after an explicit save', async () => {
  vi.mocked(api).mockResolvedValueOnce({ energy: '', rules: [], patterns: [], revisions: [],
    daily: [{day: '2026-12-17', status: 'ready', result: '给阅读留时间', evidence: '阅读 · 已完成'}] });
  render(<PlanningReview />);
  const panel = document.querySelector('dialog')!;
  panel.showModal = () => { panel.open = true; };
  fireEvent.click(screen.getByRole('button', {name: '规划记忆'}));
  fireEvent.click(await screen.findByText('改写为偏好'));
  expect(screen.getByLabelText('规划偏好')).toHaveValue('给阅读留时间');
  expect(vi.mocked(api).mock.calls.at(-1)?.[0]).toContain('planning-review?day=');
});

test('an unsuccessful review can be retried without re-saving feedback', async () => {
  const report = { energy: '', rules: [], patterns: [], revisions: [] };
  vi.mocked(api).mockResolvedValueOnce({ ...report, daily: [{ day: '2026-12-17', status: 'retry' }] })
    .mockResolvedValueOnce(undefined)
    .mockResolvedValueOnce({ ...report, daily: [{ day: '2026-12-17', status: 'ready', result: '复盘已更新' }] });
  render(<PlanningReview />);
  const panel = document.querySelector('dialog')!;
  panel.showModal = () => { panel.open = true; };
  fireEvent.click(screen.getByRole('button', { name: '规划记忆' }));
  fireEvent.click(await screen.findByText('重试复盘'));
  expect(await screen.findByText('复盘已更新')).toBeVisible();
  expect(api).toHaveBeenCalledWith('/api/workspace/planning-review/daily/2026-12-17', { method: 'POST' });
  expect(screen.queryByText('重试复盘')).toBeNull();
});

test('a reflection can be saved without changing a time slot', async () => {
  render(<PlanningReview />);
  const panel = document.querySelector('dialog')!;
  panel.showModal = () => { panel.open = true; };
  panel.close = () => { panel.open = false; };
  fireEvent.click(screen.getByRole('button', { name: /今日回顾|今晚回顾/ }));
  const note = await screen.findByLabelText('补充今天的经过');
  fireEvent.change(note,{target:{value:'机器学习晚上做完了'}});
  fireEvent.click(screen.getByRole('button',{name:'保存回顾'}));
  await waitFor(()=>expect(panel.open).toBe(false));
  expect(JSON.parse(String(vi.mocked(api).mock.calls.at(-1)?.[1]?.body))).toMatchObject({
    reflection:'机器学习晚上做完了',marks:[],day:expect.any(String),
  });
});

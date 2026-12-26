import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import RecentSituation from './RecentSituation';

vi.mock('../api/client', () => ({ api: vi.fn() }));

afterEach(() => { cleanup(); vi.resetAllMocks(); });

it('shows source excerpts on demand and clears them after permission changes', async () => {
  vi.mocked(api).mockResolvedValueOnce({ state: 'ready', items: [
    { kind: 'change', text: '原计划推迟后，当晚补完。', evidence: [
      { day: '2026-12-22', kind: 'calendar', quote: '推迟' },
      { day: '2026-12-22', kind: 'reflection', quote: '晚上全部完成了' },
    ] },
  ] }).mockResolvedValueOnce({ state: 'empty', items: [] });
  const { rerender } = render(<RecentSituation revision={{}} />);
  expect(await screen.findByText('状态变化')).toBeVisible();
  fireEvent.click(screen.getByText('查看依据 · 2'));
  expect(screen.getByText('2026-12-22 · 复盘补记')).toBeVisible();
  rerender(<RecentSituation revision={{}} />);
  expect(await screen.findByText('目前还没有足够的依据。')).toBeVisible();
  expect(screen.queryByText('原计划推迟后，当晚补完。')).toBeNull();
});

it('forces a new request after input rejection and displays the refreshed result', async () => {
  vi.mocked(api).mockReset().mockResolvedValueOnce({ state: 'invalidInput', items: [] })
    .mockResolvedValueOnce({ state: 'ready', items: [
      { kind: 'focus', text: '本周专注项目交付', evidence: [{ day: '2026-12-23', kind: 'note', quote: '项目交付' }] },
    ] });
  render(<RecentSituation revision={{}} />);
  expect(await screen.findByText(/资料格式校验失败/)).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '重新整理' }));
  expect(await screen.findByText('本周专注项目交付')).toBeVisible();
  expect(api).toHaveBeenLastCalledWith(expect.stringContaining('refresh=true'), { method: 'POST' });
});

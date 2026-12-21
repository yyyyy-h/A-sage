import { expect, test, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { api } from '../api/client';
import DailyBrief from './DailyBrief';

vi.mock('../api/client', () => ({ api: vi.fn() }));
const item = { id: 't1', title: '实验报告', level: 'focus', reason: '明天截止' };
const initial = { summary: '先做报告', alerts: ['两项即将截止'], items: [item], analyzed: false };

test('brief shows immediate guidance, automatically enriches once and allows a correction', async () => {
  vi.mocked(api).mockResolvedValueOnce({ ...initial, suggestAnalysis: true })
    .mockResolvedValueOnce({ ...initial, analyzed: true, summary: '先整理数据' })
    .mockResolvedValueOnce({ ...initial, items: [{ ...item, level: 'wait', manual: true }] });
  render(<DailyBrief version={0} />);
  expect(await screen.findByText('先整理数据')).toBeVisible();
  expect(screen.getByText('两项即将截止')).toBeVisible();
  expect(api).toHaveBeenCalledWith(expect.stringContaining('automatic=true'), { method: 'POST' });
  fireEvent.click(screen.getByRole('button', {name: /调整「实验报告」/}));
  fireEvent.click(screen.getByRole('button', {name: '等待'}));
  await waitFor(() => expect(screen.getByText(/已指定/)).toBeVisible());
  expect(api).toHaveBeenLastCalledWith(expect.stringMatching(/brief\/t1.*level=wait/), {method: 'PUT'});
});

test('when enrichment fails the local summary stays readable', async () => {
  vi.mocked(api).mockResolvedValueOnce({ ...initial, suggestAnalysis: true }).mockRejectedValueOnce(new Error());
  render(<DailyBrief version={0} />);
  expect(await screen.findByRole('alert')).toHaveTextContent('保留');
  expect(screen.getByText('先做报告')).toBeVisible();
});

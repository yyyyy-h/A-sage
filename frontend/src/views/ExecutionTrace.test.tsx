import { cleanup, render, screen, fireEvent } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import { ExecutionTrace } from './ExecutionTrace';

vi.mock('../api/client', () => ({ api: vi.fn() }));
afterEach(() => { cleanup(); vi.clearAllMocks(); });
const id = '50697eb6-e30a-412b-a260-deac25f45291';

it.each(['chief','dialogue'] as const)('%s loads its own trace only when expanded', async kind => {
  const resume = vi.fn();
  vi.mocked(api).mockResolvedValue({
    limits: { calls: 50, rounds: 50 },
    events: ['decide','submit','unknown','reconciled','done','limit'].map((stage, seq) => ({
      stage, seq, label: stage === 'done' ? 'APPLIED' : stage === 'submit' ? 'taskAdd' : '',
      elapsedMs: 1250, attempt: 1, budget: { rounds: 48, calls: 49, writes: 19, reads: 40, retries: 3 },
    })),
  });
  render(<details><summary>进度</summary><ExecutionTrace kind={kind} id={id} onContinue={resume} /></details>);
  expect(api).not.toHaveBeenCalled();
  fireEvent.click(screen.getByText('进度'));
  await screen.findByText('已查回原操作回执');
  expect(api).toHaveBeenCalledWith('/api/workspace/trace/' + kind + '/' + id, expect.anything());
  expect(screen.getByText('工具 1 / 50')).toBeTruthy();
  expect(screen.getByText('已提交 · 1.25 秒')).toBeTruthy();
  expect(screen.getByText('新增待办')).toBeTruthy();
  fireEvent.click(screen.getByText('预填继续请求'));
  expect(resume).toHaveBeenCalledTimes(1);
});

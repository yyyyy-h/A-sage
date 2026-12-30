import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { getUserMemory, keepPreviousMemory, listNotebooks, saveUserMemory, type MemoryEntry } from '../api/client';
import { dimensions } from './ProfileGalaxy';
import ProfileView from './ProfileView';

vi.mock('./RecentSituation', () => ({ default: () => null }));
vi.mock('../api/client', () => ({
  getUserMemory: vi.fn(), keepPreviousMemory: vi.fn(), listNotebooks: vi.fn(), saveUserMemory: vi.fn(),
}));
afterEach(() => { cleanup(); vi.resetAllMocks(); });

const old: MemoryEntry = {
  id: 'old', content: '喜欢上午写作', kind: 'tendency', observedOn: '2026-12-20', state: 'confirmed',
  sourceNoteId: null, sourceNoteTitle: null, sourceMessageId: 'a', conversationId: 'c',
  evidence: null, profileTopic: '写作时间', knowledge: 'user_confirmed',
};
const next: MemoryEntry = { ...old, id: 'next', profileTopic: '写作偏好', content: '不喜欢上午写作', state: 'candidate',
  sourceMessageId: 'b', knowledge: 'inference', observedOn: '2026-12-21' };

it.each(['沿用原判断', '采用新判断'])('核对同主题变化并提交所见版本 · %s', async choice => {
  vi.mocked(getUserMemory).mockResolvedValue({ notebookIds: [], entries: [old, next], changes: { next: 'old' } });
  vi.mocked(listNotebooks).mockResolvedValue({ items: [], unfiledCount: 0 });
  vi.mocked(keepPreviousMemory).mockResolvedValue({ notebookIds: [], entries: [old] });
  vi.mocked(saveUserMemory).mockResolvedValue({ notebookIds: [], entries: [{ ...next, state: 'confirmed' }] });
  render(<ProfileView onLogout={vi.fn()} onOpenNote={vi.fn()} onOpenConversation={vi.fn()} />);
  const panel = await screen.findByRole('region', { name: '核对新旧判断' });
  expect(within(panel).getByText(/原判断 · 写作时间/)).toBeVisible();
  expect(within(panel).getByText(/新线索 · 写作偏好/)).toBeVisible();
  expect(within(panel).getByText(old.content)).toBeVisible();
  expect(within(panel).getByText(next.content)).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: choice }));
  await waitFor(() => expect(panel).not.toBeInTheDocument());
  if (choice === '沿用原判断') expect(keepPreviousMemory).toHaveBeenCalledWith('next', 'b', 'old');
  else expect(saveUserMemory).toHaveBeenCalledWith(expect.objectContaining({ expectedMessage: 'b', previous: old.id, previousContent: old.content }), 'next');
});

it('七维图可切换对比并从主题定位到原始记忆', async () => {
  const topic = {
    name: '写作时间', confirmed: ['old'], pending: ['next'], needsCheck: ['old', 'next'],
    sourceCount: 2, lastObserved: next.observedOn,
    understanding: { level: 'FACT' as const, basisId: 'old', repeated: false, reason: false, boundary: false, disputed: true },
  };
  const dimensions = ['行为与习惯', '现实处境', '目标与价值', '情绪与动机', '沟通与相处', '人际关系', '认知与决策']
    .map((label, i) => ({ key: String(i), label, topics: i ? [] : [topic] }));
  vi.mocked(getUserMemory).mockResolvedValue({ notebookIds: [], entries: [old, next], profileIndex: { dimensions, unclassified: [] } });
  vi.mocked(listNotebooks).mockResolvedValue({ items: [], unfiledCount: 0 });
  render(<ProfileView onLogout={vi.fn()} onOpenNote={vi.fn()} onOpenConversation={vi.fn()} />);
  const galaxy = await screen.findByRole('region', { name: '七维认知图' });
  expect(galaxy).toHaveAttribute('data-dark', 'false');
  fireEvent.click(within(galaxy).getByRole('button', { name: '切换深色星云' }));
  expect(galaxy).toHaveAttribute('data-dark', 'true');
  fireEvent.click(within(galaxy).getByRole('button', { name: /对比七维/ }));
  expect(galaxy).toHaveAttribute('data-compare', 'true');
  const star = within(galaxy).getByRole('button', { name: '行为与习惯 · 写作时间' });
  expect(star).not.toHaveAttribute('title');
  expect(galaxy.querySelector('.pg-caption')).toHaveTextContent('写作时间');
  fireEvent.click(star);
  const panel = within(galaxy).getByRole('complementary');
  fireEvent.click(within(panel).getByText(old.content));
  await waitFor(() => expect(document.activeElement?.id).toBe('memory-old'));
});

it('同一维度内记忆去重，跨维度仍各自统计', () => {
  const topic = {
    name: '写作', confirmed: ['old'], pending: ['next'], needsCheck: [] as string[],
    sourceCount: 2, lastObserved: next.observedOn,
    understanding: { level: 'FACT' as const, basisId: 'old', repeated: false, reason: false, boundary: false, disputed: false },
  };
  const index = { dimensions: [
    { key: 'a', label: '行为与习惯', topics: [topic, topic] },
    { key: 'b', label: '现实处境', topics: [topic] },
    { key: 'c', label: '人际关系', topics: [{ ...topic, confirmed: [] }] },
  ], unclassified: [] };
  expect(dimensions(index).map(d => d.count)).toEqual([2, 2, 1]);
  expect(dimensions(index)[0].depth).toBe(1);
});

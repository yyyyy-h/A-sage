import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { reviewProfile, dismissProfilePair, reclassifyProfile, profileHistory, getUserMemory, keepPreviousMemory, listNotebooks, saveUserMemory, type MemoryEntry } from '../api/client';
import { dimensions } from './ProfileGalaxy';
import ProfileView from './ProfileView';

vi.mock('./RecentSituation', () => ({ default: () => null }));
vi.mock('../api/client', () => ({
  reviewProfile: vi.fn(), dismissProfilePair: vi.fn(), reclassifyProfile: vi.fn(), profileHistory: vi.fn(), getUserMemory: vi.fn(), keepPreviousMemory: vi.fn(), listNotebooks: vi.fn(), saveUserMemory: vi.fn(),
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

it('仅在主动开始回溯后提交历史任务', async () => {
  vi.mocked(getUserMemory).mockResolvedValue({ notebookIds: [], entries: [] });
  vi.mocked(listNotebooks).mockResolvedValue({ items: [], unfiledCount: 0 });
  const initial = { available: 3, processed: 0, pending: 0, saved: 0, failed: 0 };
  vi.mocked(profileHistory).mockResolvedValueOnce(initial).mockResolvedValue({ ...initial, available: 0, pending: 3 });
  render(<ProfileView onLogout={vi.fn()} onOpenNote={vi.fn()} onOpenConversation={vi.fn()} />);
  const settings = screen.getByRole('button', { name: '记忆设置' });
  await waitFor(() => expect(settings.hasAttribute('disabled')).toBe(false));
  fireEvent.click(settings);
  const start = await screen.findByText('开始回溯');
  expect(profileHistory).toHaveBeenCalledWith(false);
  fireEvent.click(start);
  expect(await screen.findByText('后台整理中')).toBeTruthy();
  expect(profileHistory).toHaveBeenCalledWith(true);
});

it('仅主动整理旧画像时分批归类并标明留空数量', async () => {
  vi.mocked(getUserMemory).mockResolvedValue({ notebookIds: [], entries: [], pendingDimensions: 17 });
  vi.mocked(listNotebooks).mockResolvedValue({ items: [], unfiledCount: 0 });
  vi.mocked(profileHistory).mockResolvedValue({ available: 0, processed: 0, pending: 0, saved: 0, failed: 0 });
  vi.mocked(reclassifyProfile).mockResolvedValueOnce({ processed: 16, classified: 15 })
    .mockResolvedValueOnce({ processed: 1, classified: 1 });
  render(<ProfileView onLogout={vi.fn()} onOpenNote={vi.fn()} onOpenConversation={vi.fn()} />);
  const settings = screen.getByRole('button', { name: '记忆设置' });
  await waitFor(() => expect(settings.hasAttribute('disabled')).toBe(false));
  fireEvent.click(settings);
  expect(reclassifyProfile).not.toHaveBeenCalled();
  fireEvent.click(await screen.findByText('整理旧画像'));
  expect(await screen.findByText('本次归类 16 条，依据不足暂留空 1 条。')).toBeTruthy();
  expect(reclassifyProfile).toHaveBeenCalledTimes(2);
});

it('复核先列出对照，忽略时保留原记忆', async () => {
  const settings = { notebookIds: [], entries: [old, { ...next, state: 'confirmed' as const }] };
  vi.mocked(getUserMemory).mockResolvedValue(settings);
  vi.mocked(listNotebooks).mockResolvedValue({ items: [], unfiledCount: 0 });
  vi.mocked(profileHistory).mockResolvedValue({ available: 0, processed: 0, pending: 0, saved: 0, failed: 0 });
  vi.mocked(reviewProfile).mockResolvedValue({ ...settings,
    comparisons: [{id:'pair',earlier:old.id,later:next.id,kind:'change'}] });
  vi.mocked(dismissProfilePair).mockResolvedValue(settings);
  render(<ProfileView onLogout={vi.fn()} onOpenNote={vi.fn()} onOpenConversation={vi.fn()} />);
  const button = screen.getByRole('button', {name:'记忆设置'});
  await waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
  fireEvent.click(button);
  fireEvent.click(await screen.findByText('立即复核'));
  expect(await screen.findByText('这个判断还适用吗？')).toBeTruthy();
  fireEvent.click(screen.getByText('保留两条，不再提示'));
  await waitFor(() => expect(screen.queryByText('这个判断还适用吗？')).toBeNull());
  expect(dismissProfilePair).toHaveBeenCalledWith('pair');
  expect(saveUserMemory).not.toHaveBeenCalled();
});

it('同一经历的多份材料只计一次，单条长期候选也能复核', async () => {
  const base = { memoryId: next.id, approved: false, day: '2026-12-21', episode: '0' };
  vi.mocked(getUserMemory).mockResolvedValue({ notebookIds: [], entries: [next], support: [
    { ...base, source: 'event', excerpt: '午间推迟' },
    { ...base, source: 'task', excerpt: '晚上完成' },
    { ...base, episode: '1', source: 'chief', excerpt: '次日反馈' },
  ] });
  vi.mocked(listNotebooks).mockResolvedValue({ items: [], unfiledCount: 0 });
  vi.mocked(profileHistory).mockResolvedValue({ available: 0, processed: 0, pending: 0, saved: 0, failed: 0 });
  render(<ProfileView onLogout={vi.fn()} onOpenNote={vi.fn()} onOpenConversation={vi.fn()} />);
  fireEvent.click(await screen.findByText('2 次独立经历 · 仍待验证'));
  expect(screen.getByText(/任务状态 · 晚上完成/)).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: '记忆设置' }));
  expect(await screen.findByText('立即复核')).toBeEnabled();
});

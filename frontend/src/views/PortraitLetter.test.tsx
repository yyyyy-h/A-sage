import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { api, type MemoryEntry } from '../api/client';
import { PortraitLetter } from './PortraitLetter';

vi.mock('../api/client', async importOriginal => ({
  ...await importOriginal<typeof import('../api/client')>(), api: vi.fn(),
}));
afterEach(() => { cleanup(); vi.resetAllMocks(); });

it('展开段落依据并定位记录，手动刷新后不保留已撤回判断', async () => {
  const onLocate = vi.fn();
  const entries = new Map([['a', {content:'固定周三写作', observedOn:'2026-12-30'} as MemoryEntry]]);
  vi.mocked(api).mockResolvedValueOnce({writtenAt:'2026-12-30', pending:1,
    paragraphs:[{kind:'observation',text:'你为写作留了时间。',refs:['a']}]})
    .mockResolvedValueOnce({writtenAt:null, pending:0, paragraphs:[]});
  render(<PortraitLetter entries={entries} onLocate={onLocate}/>);
  fireEvent.click(await screen.findByText(/依据 · 1/));
  fireEvent.click(screen.getByText('固定周三写作'));
  expect(onLocate).toHaveBeenCalledWith('a');
  fireEvent.click(screen.getByText('重新写一封'));
  await waitFor(() => expect(screen.queryByText('你为写作留了时间。')).toBeNull());
  expect(vi.mocked(api).mock.calls.map(([path]) => path)).toEqual([
    '/api/user-memory/portrait?refresh=false','/api/user-memory/portrait?refresh=true']);
});

import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { expect, test, vi } from 'vitest';
import { api } from '../api/client';
import WeeklyGoals from './WeeklyGoals';
vi.mock('../api/client', () => ({ api: vi.fn() }));
vi.mock('../api/schedule', () => ({ listTasks: async () => [{id:'t',title:'阅读第一章',status:'todo'}] }));

test('budget only uses reported minutes and a new goal can link a task', async () => {
  vi.mocked(api).mockImplementation(async (path: string, init?: RequestInit) => ({
    start: path.split('day=')[1], goals: !init ? [] : [{id:'g',title:'读书',budget:180,completed:false,
      tasks:[{id:'t',title:'阅读第一章',done:false}],actualMinutes:30,scheduledMinutes:60,missingDurations:0}],
  }));
  const refresh=vi.fn();
  render(<WeeklyGoals version={0} onChanged={refresh}/>);
  const panel=document.querySelector('dialog')!;
  panel.showModal=()=>{panel.open=true;};
  panel.close=()=>{panel.open=false;};
  await screen.findByText(/这周最想/);
  fireEvent.click(screen.getByText('添加目标'));
  await screen.findByText('阅读第一章');
  fireEvent.change(screen.getByLabelText('希望达成什么？'),{target:{value:'读书'}});
  fireEvent.click(screen.getByText('3 小时'));
  fireEvent.click(screen.getByRole('checkbox'));
  fireEvent.click(screen.getByText('保存目标'));
  await waitFor(()=>expect(refresh).toHaveBeenCalled());
  expect(JSON.parse(String(vi.mocked(api).mock.calls.at(-1)?.[1]?.body))).toEqual({
    title:'读书',budget:180,completed:false,taskIds:['t'],
  });
  expect(screen.getByText(/剩余 2 小时 30 分钟/)).toBeVisible();
  expect(screen.getByText(/未反馈排期 1 小时/)).toBeVisible();
  fireEvent.click(screen.getByRole('button',{name:'下一周目标'}));
  await screen.findByText(/这周最想/);
  expect(screen.queryByText('读书')).toBeNull();
});

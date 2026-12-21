import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { expect, test, vi } from 'vitest';
import { api } from '../api/client';
import GoalPeriods from './GoalPeriods';

vi.mock('../api/client', () => ({api:vi.fn()}));

test('links a monthly outcome to its stage and jumps to a cross-year week', async () => {
  const stage={id:'s',kind:'stage',title:'实习准备',starts:'2026-12-01',ends:'2027-02-01',total:0,achieved:0};
  const action={id:'w',title:'面试练习',week:'2026-12-28',parent:null};
  const month={id:'m',kind:'month',title:'两次模拟面试',parent:'s',total:1,achieved:0};
  vi.mocked(api).mockResolvedValueOnce({month:'2027-01-01',goals:[stage],actions:[action]})
    .mockResolvedValueOnce({month:'2027-01-01',goals:[stage,month],actions:[{...action,parent:'m'}]});
  const jump=vi.fn();
  render(<GoalPeriods start="2027-01-04" onWeek={jump} onChanged={vi.fn()}/>);
  const dialog=document.querySelector('dialog')!;
  dialog.showModal=()=>{dialog.open=true;};
  dialog.close=()=>{dialog.open=false;};
  fireEvent.click(screen.getByText('月度与阶段'));
  fireEvent.click(await screen.findByText('添加月目标'));
  expect(screen.getByText('实习准备')).toHaveAttribute('aria-pressed','true');
  fireEvent.change(screen.getByLabelText('目标名称'),{target:{value:'两次模拟面试'}});
  fireEvent.click(screen.getByLabelText(/面试练习/));
  fireEvent.click(screen.getByText('保存'));
  await waitFor(()=>expect(screen.getByText('两次模拟面试')).toBeVisible());
  expect(JSON.parse(String(vi.mocked(api).mock.calls.at(-1)?.[1]?.body))).toMatchObject({
    actions:['w'],parent:'s',starts:'2027-01-01',ends:'2027-01-01',
  });
  fireEvent.click(screen.getByRole('button',{name:/面试练习/}));
  expect(jump).toHaveBeenCalledWith('2026-12-28');
});

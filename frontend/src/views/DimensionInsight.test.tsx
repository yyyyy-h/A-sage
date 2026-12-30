import {cleanup,fireEvent,render,screen} from '@testing-library/react';
import {afterEach,expect,it,vi} from 'vitest';
import {api,type MemoryEntry} from '../api/client';
import {DimensionInsight} from './DimensionInsight';

vi.mock('../api/client',async original=>({...await original<typeof import('../api/client')>(),api:vi.fn()}));
afterEach(()=>{cleanup();vi.resetAllMocks();});
const entries=new Map(['支持记录','反例记录'].map((content,i)=>[String(i),{content,id:String(i)} as MemoryEntry]));
const core={kind:'core',title:'边界',text:'你通常先确认风险。',support:['0'],counter:['1'],boundary:'紧急时不同。'};

it('显示核心与张力，规律折叠，反向依据可定位',async()=>{
  const onLocate=vi.fn();
  vi.mocked(api).mockResolvedValue({writtenAt:'2026-12-30',reviewed:2,total:2,findings:[
    core,{...core,kind:'pattern',title:'先评估',text:'规律内容'},{...core,kind:'tension',title:'速度与风险',text:'张力内容'}]});
  render(<DimensionInsight entries={entries} dimension="decisions" onLocate={onLocate}/>);
  expect(await screen.findByText(core.text)).toBeVisible();
  expect(screen.getByText('张力内容')).toBeVisible();
  expect(screen.getByText('规律内容').closest('details:not(.pg-references)')).not.toHaveAttribute('open');
  fireEvent.click(screen.getAllByText(/反向依据 1/)[0]);
  fireEvent.click(screen.getAllByText('反例记录')[0]);
  expect(onLocate).toHaveBeenCalledWith('1');
});

it('没有证据时不虚构理解', async()=>{
  vi.mocked(api).mockResolvedValue({writtenAt:null,reviewed:0,total:1,findings:[]});
  render(<DimensionInsight entries={entries} dimension="habits" onLocate={vi.fn()}/>);
  expect(await screen.findByText(/还需要来自不同出处/)).toBeVisible();
  expect(screen.queryByText('反复出现的规律')).toBeNull();
});

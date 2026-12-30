import { DimensionInsight } from './DimensionInsight';
import { PortraitLetter } from './PortraitLetter';
import { useEffect, useMemo, useRef, useState, type CSSProperties } from 'react';
import { ArrowDown, Moon, Pause, Play, RotateCcw, Sun, X } from 'lucide-react';
import type { MemoryEntry, ProfileIndex } from '../api/client';
import { createSky } from './profileSky';
import './profileGalaxy.css';

const levels = { UNKNOWN: 0, FACT: 1, PATTERN: 2, REASON: 3, BOUNDARY: 4 };
const names = ['尚不了解','初步认识','发现规律','理解原因','理解边界'];
const night = ['#f0c78b','#ceb6ff','#ffafcb','#87e2c6','#7fdced','#ffc299','#9dc7ff'];
const day = ['#97651f','#74549f','#a44267','#297963','#18778b','#ad5932','#376692'];
const fmt = (n:number) => Number(n.toFixed(2));

export function dimensions(index: ProfileIndex) {
  return index.dimensions.map(d => {
    const ids = new Set(d.topics.flatMap(t=>[...t.confirmed,...t.pending]));
    const total = d.topics.reduce((n,t)=>n+levels[t.understanding.level],0);
    return {...d, count:ids.size, depth:d.topics.length ? total/d.topics.length : 0};
  });
}

type Props = {index:ProfileIndex; entries:MemoryEntry[]; onLocate:(id?:string)=>void};
export default function ProfileGalaxy({index,entries,onLocate}:Props) {
  const data=useMemo(()=>dimensions(index),[index]);
  const byId=useMemo(()=>new Map(entries.map(e=>[e.id,e])),[entries]);
  const root=useRef<HTMLElement>(null);
  const field=useRef<HTMLDivElement>(null);
  const sky=useRef<ReturnType<typeof createSky>>(undefined);
  const pointer=useRef<{id:number;x:number;y:number;moved:boolean}|null>(null);
  const [selected,setSelected]=useState(-1);
  const [hover,setHover]=useState(-1);
  const [held,setHeld]=useState(false);
  const [locked,setLocked]=useState(false);
  const [paused,setPaused]=useState(()=>window.matchMedia?.('(prefers-reduced-motion: reduce)').matches??false);
  useEffect(() => {
    const media = window.matchMedia?.('(prefers-reduced-motion: reduce)');
    const sync = () => setPaused(!!media?.matches);
    media?.addEventListener?.('change', sync);
    return () => media?.removeEventListener?.('change', sync);
  }, []);
  const [dark,setDark]=useState(false);
  const compare=held||locked;
  const palette=dark?night:day;
  const section=data[selected];
  const active=section ? selected : hover;
  const focused=section && !compare ? selected : -1;
  const [topic,setTopic]=useState<string>();
  function select(i:number,name?:string) {
    setSelected(i);setTopic(name);setHover(-1);
  }
  useEffect(()=>{
    if(!field.current||!window.ResizeObserver||!window.IntersectionObserver)return;
    const scene=createSky(field.current,data);
    sky.current=scene;
    return ()=>scene?.destroy();
  },[data]);
  useEffect(()=>sky.current?.update(active,paused,compare,dark,palette,focused),[data,active,paused,compare,dark,palette,focused]);
  useEffect(()=>{
    const clear=()=>setHeld(false);
    function key(e:KeyboardEvent) {
      if(e.code==='Space'&&e.type==='keyup'){clear();return;}
      if(e.type==='keyup'||e.altKey||e.ctrlKey||e.metaKey||e.defaultPrevented||document.querySelector('dialog[open]'))return;
      const target=e.target as HTMLElement;
      if(target!==document.body&&!root.current?.contains(target))return;
      const rect=root.current?.getBoundingClientRect();
      if(!rect||rect.bottom<100||rect.top>innerHeight)return;
      if(e.key==='Escape'){select(-1);setLocked(false);clear();}
      if(e.code==='Space'&&!target.closest?.('button,summary,input,textarea,[contenteditable]')){
        e.preventDefault();setHeld(true);
      }
    }
    window.addEventListener('keydown',key);window.addEventListener('keyup',key);window.addEventListener('blur',clear);
    return ()=>{window.removeEventListener('keydown',key);window.removeEventListener('keyup',key);window.removeEventListener('blur',clear);};
  },[]);
  useEffect(()=>{
    if(selected!==-1 && root.current && root.current.clientWidth<=880)
      root.current.querySelector('.pg-panel')?.scrollIntoView?.({block:'nearest'});
  },[selected]);
  function release(){
    pointer.current=null;sky.current?.release();
  }
  const style=(i:number)=>({'--pg-tone':palette[i]} as CSSProperties);
  return <section ref={root} aria-label="七维认知图" className="profile-galaxy" data-dark={dark}
    data-reading={!!section || selected===8} data-open={selected!==-1} data-compare={compare} tabIndex={-1}>
    <div className="pg-tools">
      <button aria-label="回正视角" title="回正视角" onClick={()=>{select(-1);sky.current?.reset();}}><RotateCcw/></button>
      <button aria-label={paused?'继续转动':'暂停转动'} onClick={()=>setPaused(!paused)}>{paused?<Play/>:<Pause/>}</button>
      <button aria-label={dark?'切换浅色星云':'切换深色星云'} onClick={()=>setDark(!dark)}>{dark?<Sun/>:<Moon/>}</button>
    </div>
    <div className="pg-layout" onClick={e=>{if(e.target===e.currentTarget)select(-1);}}>
      <div className="pg-field" ref={field}
        onPointerDown={e=>{if(e.button===0&&e.isPrimary)pointer.current={id:e.pointerId,x:e.clientX,y:e.clientY,moved:false};}}
        onPointerMove={e=>{
          const p=pointer.current;
          if(!p||p.id!==e.pointerId||!e.buttons)return;
          const dx=e.clientX-p.x,dy=e.clientY-p.y;
          if(!p.moved&&Math.hypot(dx,dy)<4)return;
          if(!p.moved){e.currentTarget.setPointerCapture(e.pointerId);setHover(-1);}
          p.moved=true;p.x=e.clientX;p.y=e.clientY;sky.current?.rotate(dx,dy);
        }}
        onPointerCancel={release} onLostPointerCapture={release}
        onPointerUp={e=>{if(!pointer.current?.moved&&e.target===e.currentTarget)select(-1);release();}}>
        <canvas aria-hidden="true"/>
        <button className="pg-core" aria-label={selected===8?"返回全局":"我眼中的你"} onClick={()=>select(selected===8?-1:8)}><img src="/a-sage-icon.png?v=3" alt=""/></button>
        {data.map((d,i)=>{
          const focus=active===i;
          const angle=2*Math.PI*i/7;
          const pos=(r:number)=>({...style(i),left:(50+Math.sin(angle)*r)+'%',top:(50-Math.cos(angle)*r)+'%'});
          const events={onPointerEnter:()=>{if(!pointer.current?.moved)setHover(i);},onPointerLeave:()=>setHover(-1),
            onFocus:()=>setHover(i),onBlur:()=>setHover(-1)};
          return <div key={d.key} className="pg-group" style={style(i)} data-dim={!compare && active>=0 && !focus}
            data-focus={focus}>
            <button className="pg-label" style={pos(39)} {...events} onClick={()=>select(i)}
              aria-pressed={selected===i} aria-label={d.label+'，'+d.count+' 条记忆，理解深度 '+fmt(d.depth)+' / 4'}>
              {d.label}<span className="pg-readout"><span className="pg-meter">{[0,1,2,3].map(k=>
                <i key={k}><b style={{width:Math.min(100,Math.max(0,(d.depth-k)*100))+'%'}}/></i>)}</span>{d.count} 条记忆</span>
              {d.topics.slice(0,3).map((item,j)=>
                <span key={item.name} className="pg-caption" data-slot={j} aria-hidden="true">{item.name}</span>)}
            </button>
            <button className="pg-star" style={pos(19)} {...events} aria-label={'展开'+d.label} onClick={()=>select(i)}/>
            {d.topics.slice(0,3).map((item,j)=><button key={item.name} data-axis={i} data-slot={j} className="pg-satellite"
              {...events} aria-label={d.label+' · '+item.name} onClick={()=>select(i,item.name)}/>)}
          </div>;
        })}
      </div>
      {selected!==-1&&<aside className="pg-panel" key={selected} style={style(selected)} aria-label={selected===8?'我眼中的你':section?.label??'如何读图'}>
        <button className="pg-close" aria-label="关闭详情" onClick={()=>select(-1)}><X/></button>
        {selected===8?<PortraitLetter entries={byId} onLocate={onLocate}/>:section?<><h2>{section.label}</h2>
          {!topic && section.count>0 && <DimensionInsight dimension={section.key} entries={byId} onLocate={onLocate}/>}
          <details className="pg-archive" open={!!topic}>
          <summary>记忆与理解深度<small>{section.count} 条记忆</small></summary>
          <p>{section.count} 条记忆　·　{section.topics.length} 个主题{section.count>0&&'　·　理解深度 '+fmt(section.depth)+' / 4'}</p>
          {!section.count&&<p>这一维度还没有可归类的长期记忆。</p>}
          {section.topics.map(item=><details key={item.name} open={topic===item.name}>
            <summary>{item.name}<small>{item.understanding.disputed?'待核对':names[levels[item.understanding.level]]}</small></summary>
            <p>{item.lastObserved}　·　{item.sourceCount} 个可追溯来源</p>
            {[...item.confirmed,...item.pending].map(id=>{
              const entry=byId.get(id);
              return entry&&<button key={id} className="pg-memory" onClick={()=>onLocate(id)}>
                <small>{item.needsCheck.includes(id)?'待核对':entry.state==='candidate'?'待确认':'已确认'}　·　查看与纠正 ↘</small>
                {entry.content}</button>;
            })}
          </details>)}</details>
          {topic && <button className="pg-memory" onClick={()=>select(selected)}>回到维度理解 ↑</button>}</>:<>
          <h2>如何读图</h2>
          <p>星云越密，当前维度的长期记录越多，包含待确认线索。同一记录在同一维度只计一次，可以关联多个维度。外围星环仅作空间参照。</p>
          <p>理解越深，星点向外延伸得越远。四个圆点展示主题等级的平均值，从尚不了解、初步认识、发现规律、理解原因到理解边界，对应 0 至 4。它表示现有依据的深度，不能评价你的个人能力。</p>
          <p>拖动旋转，Shift 加滚轮缩放。按住空格临时对比，或点击下方按钮保持对比。大亮点代表维度，小亮点可打开该维度的部分主题。</p>
          <p>近期状态单独展示。另有 {index.unclassified.length} 条长期记录暂未归类，可在下方记忆列表查看。</p>
        </>}
      </aside>}
    </div>
    <div className="pg-foot">
      <button aria-pressed={locked} onClick={()=>setLocked(!locked)}><kbd>Space</kbd> 对比七维</button>
      <button onClick={()=>select(selected===7?-1:7)}>如何读图</button>
      <button onClick={()=>onLocate()}>记忆列表 <ArrowDown/></button>
    </div>
  </section>;
}
